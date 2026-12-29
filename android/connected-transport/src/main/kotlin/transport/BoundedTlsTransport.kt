package local.yajarvis.connected.transport

import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteTransport
import local.yajarvis.remote.SendPermit
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult
import local.yajarvis.remote.WireRequest

/**
 * The bounded transport of the connected build (YJ-173; plan YJ-111 C4, decision D1). One [execute] is one request on
 * one new connection, with no retry, no redirect, no proxy, no cookie, no compression and no free URL.
 *
 * Send order of one [execute]:
 * 1. [RouteTable] and [RequestHead]: a request outside the five reviewed routes is `ROUTE_REFUSED, false`. No port is
 *    called.
 * 2. The head is built in RAM without the credential (limit [RequestHead.MAX_HEAD_BYTES]).
 * 3. [CredentialLeases.leaseIfGeneration] with the exact slot and generation of the request. Null or an exception:
 *    `CREDENTIAL_CHANGED, false`, and no connection is opened.
 * 4. to 6. Resolve (first address), connect (port 443, no proxy) and handshake (SNI, platform trust, HTTPS endpoint
 *    identification) share the connect budget. The handshake facts must show TLS 1.3 or 1.2, ALPN `http/1.1` or none,
 *    a peer certificate and a positive host name check; otherwise `TLS, false`.
 * 7. Only now the lease copies the value into the request buffer, after the last header line; the lease is closed. A
 *    value outside 0x21..0x7E or 1..[MAX_SECRET_BYTES] is `CREDENTIAL_CHANGED, false`.
 * 8. [SendPermit.consume] exactly once, immediately before the first byte. False: `ADMISSION_REVOKED, false`.
 * 9. One write of the full request; the buffer is erased.
 * 10. [HttpResponseReader] reads one bounded answer. The connection is closed on each path.
 *
 * Each failure before step 8 is `mayHaveBeenSent = false`: no HTTP byte left the device (TLS handshake bytes are not
 * request bytes). Each failure from step 8 on is `mayHaveBeenSent = true`; a cancel then only stops the wait.
 *
 * A [Watchdog] runs from step 4 to the end. It closes the channel on cancel, at the deadline, at the connect deadline
 * during steps 4 to 6, and on a permit revoke before step 8. The overall deadline is the smaller of the time that
 * [execute] receives and [local.yajarvis.remote.RemoteBudget.totalMillis], counted on [clock].
 *
 * A [TransportResult.Response] is an HTTP answer only. It does not say that a scenario ran or that an AI text is
 * usable: the codecs of `:remote-contract` decide that. No header, reason phrase or error text leaves this class.
 */
class BoundedTlsTransport(
    private val clock: MonotonicClock,
    private val leases: CredentialLeases,
    private val channels: SecureChannelFactory,
    private val watchdog: Watchdog
) : RemoteTransport {

    override fun execute(request: WireRequest, permit: SendPermit, cancel: CancelSignal, remainingMillis: Long): TransportResult {
        RouteTable.match(request) ?: return notSent(TransportError.ROUTE_REFUSED)
        val head = RequestHead.encode(request) ?: return notSent(TransportError.ROUTE_REFUSED)
        val prefix = RequestHead.credentialPrefix(request.auth) ?: return notSent(TransportError.ROUTE_REFUSED)
        if (cancel.cancelled) return notSent(TransportError.CANCELLED)
        val total = minOf(remainingMillis, request.budget.totalMillis)
        if (total <= 0) return notSent(TransportError.TIMEOUT)
        val start = clock.nowMillis()
        val connectBudget = minOf(request.budget.connectMillis, total)
        return Attempt(request, permit, cancel, head, prefix, start + total, start + connectBudget).run()
    }

    private inner class Attempt(
        private val request: WireRequest,
        private val permit: SendPermit,
        private val cancel: CancelSignal,
        private val head: ByteArray,
        private val prefix: ByteArray,
        private val deadlineAt: Long,
        private val connectDeadlineAt: Long
    ) : WatchGuard {
        /** True until the TLS checks passed. */
        @Volatile private var connecting = true

        /** Set immediately before [SendPermit.consume]; never cleared. */
        @Volatile private var committing = false

        @Volatile private var channel: SecureChannel? = null
        private var lease: CredentialLease? = null

        override fun shouldAbort(): Boolean {
            if (cancel.cancelled) return true
            val now = clock.nowMillis()
            if (now >= deadlineAt) return true
            if (connecting && now >= connectDeadlineAt) return true
            // Read the permit first, then the flag. A consumed permit also reads as revoked, but then the flag was
            // already set before the consume, so this read sees it. A revoke seen here before the flag is a real
            // revoke before the send boundary, and the consume would fail anyway.
            val revoked = permit.revoked
            return revoked && !committing
        }

        override fun abort() {
            try {
                channel?.close()
            } catch (_: Exception) {
                // Closing is best effort; the step that waits fails on its own timeout.
            }
        }

        fun run(): TransportResult {
            var watch: AutoCloseable? = null
            var wire: ByteArray? = null
            var sent = false
            try {
                live()
                // Step 3: exact slot and generation, before any network step.
                val leased: CredentialLease? = try {
                    leases.leaseIfGeneration(request.credential, request.credentialGeneration)
                } catch (_: Exception) {
                    null
                }
                lease = leased
                if (leased == null) halt(TransportError.CREDENTIAL_CHANGED)
                live()
                val opened = try {
                    channels.open(request.host)
                } catch (_: Exception) {
                    halt(TransportError.CONNECT)
                }
                channel = opened
                watch = watchdog.start(this)
                // Steps 4 to 6: the connect budget.
                connectStep(TransportError.CONNECT) { opened.resolve(it) }
                connectStep(TransportError.CONNECT) { opened.connect(it) }
                val facts = connectStep(TransportError.TLS) { opened.handshake(it) }
                if (!acceptable(facts)) halt(TransportError.TLS)
                connecting = false
                live()
                // Step 7: the secret, only after the TLS checks.
                val assembled = assemble()
                val bytes = assembled.first
                val length = assembled.second
                wire = bytes
                closeLease()
                live()
                // Step 8: the send boundary.
                committing = true
                if (!permit.consume()) halt(TransportError.ADMISSION_REVOKED)
                sent = true
                // Step 9: one write, then erase.
                afterSend { opened.write(bytes, 0, length) }
                bytes.fill(0)
                // Step 10: one bounded answer.
                return HttpResponseReader(opened, request.budget.maxResponseBytes, clock, deadlineAt, cancel).read()
            } catch (stop: Halt) {
                return TransportResult.Failure(stop.error, sent)
            } catch (_: Exception) {
                // An unexpected failure of a port. Before the boundary nothing was written.
                return TransportResult.Failure(if (sent) TransportError.CONNECTION_LOST else TransportError.CONNECT, sent)
            } finally {
                wire?.fill(0)
                head.fill(0)
                closeLease()
                try {
                    watch?.close()
                } catch (_: Exception) {
                    // The watch ends with the attempt in any case.
                }
                release()
            }
        }

        /**
         * The end of the channel on this thread, after the watch stopped and after the last step: the plain connection
         * closes first (also when the watchdog already closed it), then the layered resources are freed.
         */
        private fun release() {
            try {
                channel?.release()
            } catch (_: Exception) {
                // Best effort: nothing is written after this point.
            }
        }

        /** The full request: head, credential line, empty line, body. Erased by the caller on each path. */
        private fun assemble(): Pair<ByteArray, Int> {
            val held = lease ?: halt(TransportError.CREDENTIAL_CHANGED)
            val body = request.body() ?: EMPTY
            var bytes: ByteArray? = null
            var complete = false
            try {
                val buffer = ByteArray(head.size + prefix.size + MAX_SECRET_BYTES + END_OF_HEAD.size + body.size)
                bytes = buffer
                var position = 0
                head.copyInto(buffer, position)
                position += head.size
                prefix.copyInto(buffer, position)
                position += prefix.size
                val count = try {
                    held.copyInto(buffer, position, MAX_SECRET_BYTES)
                } catch (_: Exception) {
                    -1
                }
                if (count !in 1..MAX_SECRET_BYTES || !visibleAscii(buffer, position, count)) {
                    halt(TransportError.CREDENTIAL_CHANGED)
                }
                position += count
                END_OF_HEAD.copyInto(buffer, position)
                position += END_OF_HEAD.size
                body.copyInto(buffer, position)
                position += body.size
                val result = buffer to position
                complete = true
                return result
            } finally {
                if (!complete) bytes?.fill(0)
                body.fill(0)
            }
        }

        private fun closeLease() {
            val held = lease ?: return
            lease = null
            try {
                held.close()
            } catch (_: Exception) {
                // The lease erases its own state; a failure here sends nothing.
            }
        }

        /** One step of the connect budget. A failure is a "not sent" failure with the reason that stopped it. */
        private inline fun <T> connectStep(error: TransportError, step: (Long) -> T): T {
            live()
            val timeout = connectDeadlineAt - clock.nowMillis()
            if (timeout <= 0) halt(TransportError.TIMEOUT)
            val result = try {
                step(timeout)
            } catch (stop: Halt) {
                throw stop
            } catch (_: PhaseTimeoutException) {
                halt(stopBeforeSend() ?: TransportError.TIMEOUT)
            } catch (_: Exception) {
                halt(stopBeforeSend() ?: error)
            }
            live()
            return result
        }

        private inline fun afterSend(step: () -> Unit) {
            try {
                step()
            } catch (_: PhaseTimeoutException) {
                halt(stopAfterSend() ?: TransportError.TIMEOUT)
            } catch (_: Exception) {
                halt(stopAfterSend() ?: TransportError.CONNECTION_LOST)
            }
        }

        private fun live() {
            stopBeforeSend()?.let { halt(it) }
        }

        private fun stopBeforeSend(): TransportError? {
            if (cancel.cancelled) return TransportError.CANCELLED
            val now = clock.nowMillis()
            if (now >= deadlineAt || (connecting && now >= connectDeadlineAt)) return TransportError.TIMEOUT
            if (permit.revoked) return TransportError.ADMISSION_REVOKED
            return null
        }

        private fun stopAfterSend(): TransportError? = when {
            cancel.cancelled -> TransportError.CANCELLED
            clock.nowMillis() >= deadlineAt -> TransportError.TIMEOUT
            else -> null
        }
    }

    companion object {
        /** The largest credential value the transport writes (the vault limit of YJ-111 D3). */
        const val MAX_SECRET_BYTES = 4096

        /** The TLS versions of the design (YJ-111 D1 step 5). */
        val TLS_PROTOCOLS: Set<String> = setOf("TLSv1.3", "TLSv1.2")

        const val ALPN_HTTP_11 = "http/1.1"

        private val EMPTY = ByteArray(0)
        private val END_OF_HEAD = byteArrayOf(0x0D, 0x0A, 0x0D, 0x0A)

        private fun notSent(error: TransportError) = TransportResult.Failure(error, mayHaveBeenSent = false)

        internal fun acceptable(facts: TlsFacts): Boolean =
            facts.protocol in TLS_PROTOCOLS &&
                (facts.applicationProtocol.isNullOrEmpty() || facts.applicationProtocol == ALPN_HTTP_11) &&
                facts.peerCertificates > 0 &&
                facts.hostnameVerified

        private fun visibleAscii(bytes: ByteArray, offset: Int, count: Int): Boolean {
            for (i in offset until offset + count) if ((bytes[i].toInt() and 0xFF) !in 0x21..0x7E) return false
            return true
        }
    }
}
