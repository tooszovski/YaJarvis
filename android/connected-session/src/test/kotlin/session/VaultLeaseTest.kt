package local.yajarvis.connected.session

import java.io.ByteArrayOutputStream
import java.io.IOException
import local.yajarvis.connected.state.MutationReceipt
import local.yajarvis.connected.transport.BoundedTlsTransport
import local.yajarvis.connected.transport.SecureChannel
import local.yajarvis.connected.transport.SecureChannelFactory
import local.yajarvis.connected.transport.TlsFacts
import local.yajarvis.connected.transport.Watchdog
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.ai.AiText
import local.yajarvis.remote.ai.DraftResult
import local.yajarvis.remote.ai.TypedDraft
import local.yajarvis.remote.scenario.ScenarioSlot
import local.yajarvis.remote.scenario.ScenarioText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The vault lease adapter of the transport (C4 Fable lease finding) and the session over the REAL bounded transport
 * with canned channels: no socket, no DNS, no TLS, no real credential.
 */
class VaultLeaseTest {

    /** One canned connection. Hooks run on the thread of the transport. */
    class CannedChannel(private val response: ByteArray) : SecureChannel {
        val written = ByteArrayOutputStream()
        var onHandshake: () -> Unit = {}
        var onWrite: () -> Unit = {}
        private var served = 0
        var closed = false

        override fun resolve(timeoutMillis: Long) {
            if (closed) throw IOException()
        }

        override fun connect(timeoutMillis: Long) {
            if (closed) throw IOException()
        }

        override fun handshake(timeoutMillis: Long): TlsFacts {
            onHandshake()
            return TlsFacts("TLSv1.3", "http/1.1", 1, true)
        }

        override fun setReadTimeout(timeoutMillis: Long) = Unit

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            written.write(bytes, offset, length)
            onWrite()
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (served >= response.size) return -1
            val n = minOf(length, response.size - served)
            System.arraycopy(response, served, target, offset, n)
            served += n
            return n
        }

        override fun close() {
            closed = true
        }

        fun text(): String = written.toByteArray().toString(Charsets.UTF_8)
    }

    /** One new canned channel for each request, from a list of answers. */
    class CannedChannels(answers: List<ByteArray>) : SecureChannelFactory {
        private val queue = ArrayDeque(answers)
        val opened = mutableListOf<CannedChannel>()
        val hosts = mutableListOf<RemoteHost>()
        var onOpen: (Int, CannedChannel) -> Unit = { _, _ -> }

        override fun open(host: RemoteHost): SecureChannel {
            hosts += host
            val channel = CannedChannel(queue.removeFirst())
            opened += channel
            onOpen(opened.size, channel)
            return channel
        }
    }

    private fun http(json: String): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        return "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1) + body
    }

    private fun draft(text: String): TypedDraft = (TypedDraft.fromAiKeyboard(text) as DraftResult.Valid).draft

    private fun realRig(channels: CannedChannels): Rig = Rig(wire = { leases, clock ->
        BoundedTlsTransport(clock, leases, channels, Watchdog { AutoCloseable {} })
    })

    private fun occurrences(text: String, part: String): Int = text.windowed(part.length).count { it == part }

    @Test
    fun aLeaseIsPinnedToItsGenerationHoldsNoPlaintextAndNoVaultLockBeforeTheCopy() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        val old = rig.state(YANDEX).generation
        val opens = rig.cipher.opens
        val lease = checkNotNull(rig.leases.leaseIfGeneration(YANDEX, old))
        assertEquals("no decrypt at lease time", opens, rig.cipher.opens)

        // A replacement completes on another thread while the lease is open: the lease holds no vault lock.
        var receipt: MutationReceipt? = null
        val worker = Thread {
            SessionThreads.runAs(Role.WRITER) {
                val stage = checkNotNull(rig.vault.stage(YANDEX, NEW_TOKEN_CANARY.toCharArray()))
                receipt = rig.repository.replaceCredential(stage)
            }
        }
        worker.start()
        worker.join(10_000)
        assertFalse(worker.isAlive)
        assertTrue(receipt is MutationReceipt.Applied)
        val fresh = rig.state(YANDEX).generation
        assertTrue(fresh > old)

        // The old lease never gives the new value: the copy fails and writes nothing.
        val target = ByteArray(4096)
        assertEquals(-1, lease.copyInto(target, 0, target.size))
        assertTrue(target.all { it.toInt() == 0 })
        lease.close()

        // A stale generation never opens a lease, so the transport opens no connection for it.
        assertNull(rig.leases.leaseIfGeneration(YANDEX, old))
        val current = checkNotNull(rig.leases.leaseIfGeneration(YANDEX, fresh))
        val count = current.copyInto(target, 0, target.size)
        assertEquals(NEW_TOKEN_CANARY, String(target, 0, count, Charsets.US_ASCII))
        // Single use.
        assertEquals(-1, current.copyInto(target, 0, target.size))
        current.close()
    }

    @Test
    fun aValueThatTheVaultCannotReadIsShownAsUnreadableAndSendsNothing() {
        val rig = Rig()
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        rig.cipher.loseKeys(YANDEX)
        rig.session.enter(SessionScreen.SCENARIOS)
        accepted(rig.session.requestCatalogLoad())
        accepted(rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial))
        rig.remote.runAll()
        rig.writer.runAll()
        assertTrue(rig.transport.sent.isEmpty())
        val slot = rig.slot(YANDEX)
        assertTrue(slot.unreadable)
        assertEquals(SessionText.UNREADABLE, slot.statusText)
        // A new value clears it: the mark belongs to the old generation.
        rig.saveCredential(YANDEX, NEW_TOKEN_CANARY)
        assertFalse(rig.slot(YANDEX).unreadable)
    }

    @Test
    fun overTheRealTransportTheKeyIsDecryptedOnlyAfterTlsAndWrittenOnceAsTheLastHeader() {
        val channels = CannedChannels(listOf(http(AI_ANSWER_JSON)))
        val rig = realRig(channels)
        var opensAtHandshake = -1
        channels.onOpen = { _, channel -> channel.onHandshake = { opensAtHandshake = rig.cipher.opens } }
        rig.readyAi()
        val opensBefore = rig.cipher.opens
        accepted(rig.session.previewAi(draft(PROMPT)))
        accepted(rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial))
        rig.remote.runAll()
        rig.writer.runAll()

        assertEquals("no decrypt before or during TLS", opensBefore, opensAtHandshake)
        assertEquals("exactly one decrypt, after TLS", opensBefore + 1, rig.cipher.opens)
        assertEquals(listOf(RemoteHost.OPENAI), channels.hosts)
        val wire = channels.opened.single().text()
        assertEquals(1, occurrences(wire, KEY_CANARY))
        assertTrue(wire.contains("Authorization: Bearer $KEY_CANARY\r\n\r\n"))
        assertTrue(wire.contains("\"input\":\"$PROMPT\""))
        assertTrue(channels.opened.single().closed)
        val result = checkNotNull(rig.projection().ai.result)
        assertTrue(result.isAnswer)
        assertEquals(ANSWER, result.text)
    }

    @Test
    fun overTheRealTransportACancelBeforeTheSendBoundaryWritesZeroBytes() {
        val channels = CannedChannels(listOf(http(AI_ANSWER_JSON)))
        val rig = realRig(channels)
        rig.readyAi()
        var ticket: OperationTicket? = null
        channels.onOpen = { _, channel -> channel.onHandshake = { accepted(rig.session.cancelOperation(checkNotNull(ticket))) } }
        val opensBefore = rig.cipher.opens
        accepted(rig.session.previewAi(draft(PROMPT)))
        ticket = accepted(rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial))
        rig.remote.runAll()
        rig.writer.runAll()
        assertEquals(0, channels.opened.single().written.size())
        assertEquals("the key was never decrypted", opensBefore, rig.cipher.opens)
        assertEquals(AiText.outcome(local.yajarvis.remote.ai.AiOutcome.Cancelled(false)), rig.projection().ai.result?.text)
        assertNull(rig.projection().warning)
    }

    @Test
    fun overTheRealTransportACancelAfterTheSendBoundaryIsATruthfulUnknown() {
        val channels = CannedChannels(listOf(http(CATALOG_JSON), http(CATALOG_JSON), http(LAUNCH_JSON)))
        val rig = realRig(channels)
        rig.boundScenario()
        accepted(rig.session.previewScenario(ScenarioSlot.ONE))
        var ticket: OperationTicket? = null
        channels.onOpen = { index, channel ->
            // The third connection is the launch POST: cancel once its bytes are written.
            if (index == 3) channel.onWrite = { accepted(rig.session.cancelOperation(checkNotNull(ticket))) }
        }
        ticket = accepted(rig.session.launchScenario(checkNotNull(rig.projection().scenarios.card).serial))
        rig.remote.runAll()
        rig.writer.runAll()
        assertEquals(3, channels.opened.size)
        assertTrue(channels.opened[2].text().startsWith("POST /v1.0/scenarios/scn-light/actions HTTP/1.1\r\n"))
        assertEquals(ScenarioText.UNKNOWN, rig.projection().scenarios.result)
        // The scenario screen is usable again after the cancelled operation completed.
        assertFalse(rig.session.isRemoteBusy())
        accepted(rig.session.previewScenario(ScenarioSlot.ONE))
    }

    @Test
    fun aReplacementDuringTlsNeverSendsTheOldOrTheNewValue() {
        val channels = CannedChannels(listOf(http(CATALOG_JSON)))
        val rig = realRig(channels)
        rig.saveCredential(YANDEX, TOKEN_CANARY)
        channels.onOpen = { _, channel ->
            channel.onHandshake = {
                SessionThreads.runAs(Role.WRITER) {
                    val stage = checkNotNull(rig.vault.stage(YANDEX, NEW_TOKEN_CANARY.toCharArray()))
                    assertTrue(rig.repository.replaceCredential(stage) is MutationReceipt.Applied)
                }
            }
        }
        rig.session.enter(SessionScreen.SCENARIOS)
        accepted(rig.session.requestCatalogLoad())
        accepted(rig.session.confirmCatalogLoad(checkNotNull(rig.projection().scenarios.catalogNotice).serial))
        rig.remote.runAll()
        rig.writer.runAll()
        val wire = channels.opened.single().text()
        assertEquals(0, wire.length)
        assertFalse(wire.contains(TOKEN_CANARY))
        assertFalse(wire.contains(NEW_TOKEN_CANARY))
        assertNull(rig.projection().scenarios.catalog)
    }
}
