package local.yajarvis.connected.transport

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteHost

/**
 * The content-free result of one diagnostic. [READY] only when the handshake facts passed, the watch stopped, the
 * channel closed and released without error, the resolver call is known to have ended, and the final cancel and
 * deadline check still allowed it.
 */
enum class HandshakeResult {
    READY, PROTOCOL_REJECTED, PEER_REJECTED, HOSTNAME_REJECTED, ALPN_REJECTED, CONNECT_FAILED, TIMEOUT, CANCELLED,

    /** Another diagnostic runs, or the resolver call of an earlier one did not end yet. Nothing was opened. */
    BUSY,

    /** The watch stop, the close, the release or the drain check failed, the drain is unknown, or the resolver still runs. */
    CLEANUP_FAILED,

    /** An earlier attempt failed its cleanup or had an unknown drain: no diagnostic runs again in this process. */
    LOCKED_OUT
}

/**
 * Diagnostic-only port of a [SecureChannel]. True only when the channel is closed and no resolver call of it still
 * runs. A cancelled lookup task is no proof: the implementation counts the lookup threads that did not return yet.
 */
internal fun interface CleanupConfirmation {
    fun cleanupConfirmed(): Boolean
}

internal fun interface ResolverDrain {
    fun resolverDrained(): Boolean
}

/**
 * Admission of diagnostics. One attempt at a time; no attempt while the resolver call of an earlier attempt still runs;
 * no attempt at all after a cleanup failure or an unknown drain. The public [HandshakeDiagnostic] constructor uses one
 * lock per process, so the lockout lasts for the process lifetime.
 */
internal class DiagnosticLock {
    private var running = false
    private var lockedOut = false
    private var draining: ResolverDrain? = null

    /** Null when the attempt may start; the caller must then call [exit] exactly once. */
    @Synchronized
    fun enter(): HandshakeResult? {
        if (lockedOut) return HandshakeResult.LOCKED_OUT
        if (running) return HandshakeResult.BUSY
        val prior = draining
        if (prior != null) {
            val drained = try {
                prior.resolverDrained()
            } catch (_: Exception) {
                null
            }
            if (drained == null) {
                lockedOut = true
                return HandshakeResult.LOCKED_OUT
            }
            if (!drained) return HandshakeResult.BUSY
            draining = null
        }
        running = true
        return null
    }

    @Synchronized
    fun exit(pending: ResolverDrain?, lockOut: Boolean) {
        if (lockOut) lockedOut = true
        draining = pending
        running = false
    }
}

/**
 * Call explicitly on a worker after the owner gesture. One call makes one attempt: resolve, connect and handshake on
 * one channel of the fixed [RemoteHost], then close and release. No retry. No application byte: the diagnostic never
 * writes, reads or sets a read timeout. The result is chosen only after the cleanup and a last cancel and deadline check.
 */
class HandshakeDiagnostic internal constructor(
    private val clock: MonotonicClock,
    private val channels: SecureChannelFactory,
    private val watchdog: Watchdog,
    private val lock: DiagnosticLock
) {
    constructor(clock: MonotonicClock, hostnameCheck: HostnameCheck) :
        this(clock, PlatformTlsChannels(hostnameCheck), PollingWatchdog(), PROCESS_LOCK)

    fun run(host: RemoteHost, cancel: CancelSignal, timeoutMillis: Long): HandshakeResult {
        if (cancel.cancelled) return HandshakeResult.CANCELLED
        if (timeoutMillis !in 1..MAX_TIMEOUT_MILLIS) return HandshakeResult.TIMEOUT
        lock.enter()?.let { return it }
        val attempt = Attempt(cancel, timeoutMillis)
        var finished = false
        try {
            val result = attempt.run(host)
            finished = true
            return result
        } finally {
            // An Error inside the attempt leaves the state of its resources unknown: lock out.
            lock.exit(attempt.pending, attempt.lockOut || !finished)
        }
    }

    private inner class Attempt(private val cancel: CancelSignal, private val timeoutMillis: Long) : WatchGuard {
        private var started = 0L
        private var startedNanos = 0L
        private val callbacks = CallbackBarrier(this)
        private val closeFailed = AtomicBoolean(false)
        private val stopReason = AtomicReference<HandshakeResult?>(null)
        @Volatile private var channel: SecureChannel? = null
        private var resolving = false
        private var clean = true
        private var drained = true

        var lockOut = false
            private set
        var pending: ResolverDrain? = null
            private set

        private fun latch(reason: HandshakeResult): HandshakeResult {
            stopReason.compareAndSet(null, reason)
            return stopReason.get()!!
        }

        private fun readClock(): Long? = try {
            clock.nowMillis()
        } catch (_: Exception) {
            stopReason.set(HandshakeResult.TIMEOUT)
            null
        }

        private fun stop(): HandshakeResult? {
            stopReason.get()?.let { return it }
            if (cancel.cancelled) return latch(HandshakeResult.CANCELLED)
            val now = readClock() ?: return HandshakeResult.TIMEOUT
            if (now - started !in 0 until timeoutMillis) return latch(HandshakeResult.TIMEOUT)
            return stopReason.get()
        }

        override fun shouldAbort() = stop() != null

        override fun abort() {
            try {
                channel?.close()
            } catch (_: Exception) {
                closeFailed.set(true)
            }
        }

        fun run(host: RemoteHost): HandshakeResult {
            var facts: TlsFacts? = null
            var failure: HandshakeResult? = null
            var watch: AutoCloseable? = null
            try {
                try {
                    startedNanos = System.nanoTime()
                    started = readClock() ?: throw DiagnosticStop(HandshakeResult.TIMEOUT)
                    stop()?.let { throw DiagnosticStop(it) }
                    val opened = channels.open(host)
                    channel = opened
                    watch = watchdog.start(callbacks)
                    step {
                        resolving = true
                        opened.resolve(it)
                    }
                    step { opened.connect(it) }
                    facts = step { opened.handshake(it) }
                } catch (e: DiagnosticStop) {
                    failure = e.result
                } catch (_: PhaseTimeoutException) {
                    failure = stop() ?: HandshakeResult.TIMEOUT
                } catch (_: Exception) {
                    failure = stop() ?: HandshakeResult.CONNECT_FAILED
                }
            } finally {
                cleanup(watch)
            }
            val late = stop()
            return when {
                !clean -> HandshakeResult.CLEANUP_FAILED
                stopReason.get() == HandshakeResult.TIMEOUT -> HandshakeResult.TIMEOUT
                failure != null -> failure
                late != null -> late
                !drained -> HandshakeResult.CLEANUP_FAILED
                else -> classify(facts)
            }
        }

        private fun <T> step(block: (Long) -> T): T {
            stop()?.let { throw DiagnosticStop(it) }
            val now = readClock() ?: throw DiagnosticStop(HandshakeResult.TIMEOUT)
            val remaining = timeoutMillis - (now - started)
            if (remaining !in 1..timeoutMillis) throw DiagnosticStop(latch(HandshakeResult.TIMEOUT))
            val value = block(remaining)
            stop()?.let { throw DiagnosticStop(it) }
            return value
        }

        /** Watch stop, then close and release on this thread, then the drain check. Never throws an Exception. */
        private fun cleanup(watch: AutoCloseable?) {
            try {
                watch?.close()
            } catch (_: Exception) {
                clean = false
            }
            callbacks.stopAdmission()
            val opened = channel
            if (opened != null) {
                try {
                    opened.close()
                } catch (_: Exception) {
                    clean = false
                }
                try {
                    opened.release()
                } catch (_: Exception) {
                    clean = false
                }
            }
            if (opened is CleanupConfirmation) {
                try {
                    if (!opened.cleanupConfirmed()) clean = false
                } catch (_: Exception) {
                    clean = false
                }
            }
            val elapsed = System.nanoTime() - startedNanos
            val clockNow = readClock()
            val clockRemaining = if (clockNow == null) 0L else
                (timeoutMillis - (clockNow - started)).coerceIn(0L, timeoutMillis)
            val budget = minOf(TimeUnit.MILLISECONDS.toNanos(timeoutMillis) - elapsed,
                TimeUnit.MILLISECONDS.toNanos(clockRemaining))
            if (!callbacks.drain(budget)) clean = false
            if (closeFailed.get()) clean = false
            if (opened is CleanupConfirmation) {
                try {
                    if (!opened.cleanupConfirmed()) clean = false
                } catch (_: Exception) {
                    clean = false
                }
            }
            if (resolving) {
                val drain = opened as? ResolverDrain
                val state = try {
                    drain?.resolverDrained()
                } catch (_: Exception) {
                    null
                }
                when (state) {
                    null -> clean = false
                    false -> {
                        drained = false
                        pending = drain
                    }
                    true -> drained = true
                }
            }
            lockOut = !clean
        }
    }

    private class CallbackBarrier(private val delegate: WatchGuard) : WatchGuard {
        private val monitor = java.lang.Object()
        private var stopped = false
        private var active = 0

        private fun enter(): Boolean = synchronized(monitor) {
            if (stopped) false else { active++; true }
        }

        private fun leave() = synchronized(monitor) {
            active--
            monitor.notifyAll()
        }

        override fun shouldAbort(): Boolean {
            if (!enter()) return false
            try { return delegate.shouldAbort() } finally { leave() }
        }

        override fun abort() {
            if (!enter()) return
            try { delegate.abort() } finally { leave() }
        }

        fun stopAdmission() = synchronized(monitor) { stopped = true }

        fun drain(budgetNanos: Long): Boolean = synchronized(monitor) {
            val start = System.nanoTime()
            var remaining = budgetNanos
            while (active != 0) {
                if (remaining <= 0) return@synchronized false
                try {
                    TimeUnit.NANOSECONDS.timedWait(monitor, remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@synchronized false
                }
                remaining = budgetNanos - (System.nanoTime() - start)
            }
            true
        }
    }

    private class DiagnosticStop(val result: HandshakeResult) : Exception()

    companion object {
        const val MAX_TIMEOUT_MILLIS = 15_000L

        /** One lock for all diagnostics of the process: the lockout lasts until the process ends. */
        private val PROCESS_LOCK = DiagnosticLock()

        private fun classify(facts: TlsFacts?): HandshakeResult = when {
            facts == null -> HandshakeResult.CONNECT_FAILED
            facts.protocol !in BoundedTlsTransport.TLS_PROTOCOLS -> HandshakeResult.PROTOCOL_REJECTED
            facts.peerCertificates <= 0 -> HandshakeResult.PEER_REJECTED
            !facts.hostnameVerified -> HandshakeResult.HOSTNAME_REJECTED
            !facts.applicationProtocol.isNullOrEmpty() && facts.applicationProtocol != BoundedTlsTransport.ALPN_HTTP_11 ->
                HandshakeResult.ALPN_REJECTED
            BoundedTlsTransport.acceptable(facts) -> HandshakeResult.READY
            else -> HandshakeResult.CONNECT_FAILED
        }
    }
}
