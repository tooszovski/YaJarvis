package local.yajarvis.panel

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import local.yajarvis.settings.SettingValue
import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsRegistry
import local.yajarvis.settings.SettingsRepository
import local.yajarvis.settings.SettingsStore
import local.yajarvis.settings.UpdateResult
import local.yajarvis.settings.Writer
import org.junit.Assert.*
import org.junit.Test

/**
 * The transport-independent settings contract (YJ-114). Each test uses synthetic settings data only.
 * [PanelFixture.contract] is a second settings session on the same repository as the WebView session of the fixture.
 */
class PanelSettingsContractTest {
    private val closedJson = "{\"error\":\"closed\"}"
    private val tooLarge = "{\"error\":\"too_large\"}"

    private fun PanelSettingsContract.put(body: String): WriteOutcome = update(body.toByteArray(Charsets.UTF_8))

    private fun badJson(detail: String) = "{\"error\":\"bad_json\",\"detail\":\"$detail\"}"

    private fun assertOutcome(status: Int, json: String, outcome: WriteOutcome) {
        assertEquals(outcome.json, status, outcome.status)
        assertEquals(json, outcome.json)
    }

    private companion object {
        /** The upper limit of each wait in the concurrency tests. */
        const val BOUND_MS = 10_000L
    }

    /**
     * One thread of a concurrency test. It keeps its result and each throwable, so a failure in the thread is
     * never lost. [start] returns only after the body started. The thread is a daemon, so a thread that stays
     * blocked never holds the test JVM.
     */
    private class Worker<T>(val name: String, body: () -> T) {
        private val started = CountDownLatch(1)
        private val result = AtomicReference<T?>()
        private val failure = AtomicReference<Throwable?>()
        val thread = Thread({
            started.countDown()
            try {
                result.set(body())
            } catch (t: Throwable) {
                failure.set(t)
            }
        }, name).apply { isDaemon = true }

        fun start() {
            thread.start()
            assertTrue("$name started", started.await(BOUND_MS, TimeUnit.MILLISECONDS))
        }

        /** A bounded join. It has no effect on a thread that did not start. */
        fun join() = thread.join(BOUND_MS)

        /** The result of the ended thread. Fails when the thread still runs, threw or gave no result. */
        fun result(): T {
            assertFalse("$name ended", thread.isAlive)
            failure.get()?.let { throw AssertionError("$name failed", it) }
            return result.get() ?: throw AssertionError("$name gave no result")
        }
    }

    /**
     * Waits at most [BOUND_MS] until [worker] is blocked on a monitor in [method] of [owner]. This proves that the
     * contender reached the target lock; a timed join proves only that the contender is slow.
     */
    private fun awaitBlockedIn(worker: Worker<*>, owner: Class<*>, method: String) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BOUND_MS)
        while (true) {
            val thread = worker.thread
            val inTarget = thread.stackTrace.any { it.className == owner.name && it.methodName == method }
            if (thread.state == Thread.State.BLOCKED && inTarget) return
            assertTrue("${worker.name} ended before it reached ${owner.simpleName}.$method", thread.isAlive)
            assertTrue("${worker.name} did not block in ${owner.simpleName}.$method in time", System.nanoTime() < deadline)
            Thread.sleep(1)
        }
    }

    /** A store whose writes count down [entered] and then wait for [release], at most [BOUND_MS]. */
    private fun heldStore(entered: CountDownLatch, release: CountDownLatch) = PanelMemoryStore().apply {
        onWrite = {
            entered.countDown()
            check(release.await(BOUND_MS, TimeUnit.MILLISECONDS)) { "release timeout" }
        }
    }

    /** [json] holds exactly the keys of [available], and no other registry key. */
    private fun assertOnlyAvailableKeys(json: String, available: SettingsAvailability) {
        assertEquals(json, available.keys.size, json.occurrences("{\"key\":"))
        for (key in SettingsRegistry.all) assertEquals(key.id, available.isAvailable(key), json.contains("\"${key.id}\""))
    }

    @Test
    fun statusesAndBodyLimitAreFixed() {
        assertEquals(setOf(200, 400, 409, 410, 413, 422, 500), PanelSettingsContract.STATUSES)
        assertEquals(FlatJson.MAX_BYTES, PanelSettingsContract.MAX_BODY_BYTES)
        assertEquals(2048, PanelSettingsContract.MAX_BODY_BYTES)
    }

    @Test
    fun readIsTheSafeReadModelOfTheAvailableKeysOnly() {
        val available = SettingsAvailability.of(listOf(SettingsRegistry.TEXT_SCALE, SettingsRegistry.DIAG_TTS))
        val fixture = PanelFixture(available = available)
        val hidden = fixture.repository.update(0, mapOf(SettingsRegistry.CLARIFY_TIME.id to SettingValue.Flag(false)), Writer.NATIVE)
        assertTrue(hidden.toString(), hidden is UpdateResult.Applied)
        val read = fixture.contract.read()
        assertEquals(200, read.status)
        assertEquals("the same read model as the WebView session", fixture.api.stateJsonOrNull(), read.json)
        assertTrue(read.json, read.json.startsWith("{\"revision\":1,\"settings\":[{\"key\":\"display.text_scale\","))
        assertEquals(2, read.json.occurrences("{\"key\":"))
        for (key in SettingsRegistry.all) assertEquals(key.id, available.isAvailable(key), read.json.contains("\"${key.id}\""))
        assertTrue(read.json.all { it.code in 0x20..0x7E })
        assertEquals(fixture.contract.stateJsonOrNull(), read.json)
        assertEquals("only the native fixture write", 1, fixture.store.writes)
    }

    @Test
    fun updateGivesTheSameOutcomeAsTheWebViewWriteRoute() {
        val base = "{\"revision\":0,\"display.digits_row\":false}"
        val bodies = listOf(
            base,
            "{\"revision\":1,\"display.digits_row\":false}",
            "{\"revision\":0,\"display.text_scale\":\"huge\",\"diagnostics.tts\":false}",
            "{\"revision\":0,\"diagnostics.tts\":true}",
            "{\"revision\":0,\"fixture_unknown\":true}",
            "{\"revision\":0,\"display.answer_seconds\":15}",
            "{\"revision\":0,\"display.answer_seconds\":\"15\"}",
            "{\"revision\":0}",
            "{\"display.digits_row\":false}",
            "{\"revision\":\"0\",\"display.digits_row\":false}",
            "{\"revision\":0,\"display.digits_row\":false,\"display.digits_row\":true}",
            "{\"revision\":0,\"display.digits_row\":null}",
            "[]",
            "",
            base + " ".repeat(FlatJson.MAX_BYTES - base.length),
            base + " ".repeat(FlatJson.MAX_BYTES - base.length + 1)
        )
        for (body in bodies) {
            val contractFixture = PanelFixture()
            val routeFixture = PanelFixture()
            val viaContract = contractFixture.contract.put(body)
            val viaRoute = routeFixture.api.handle(putRequest(body))
            assertEquals(body, viaRoute.status, viaContract.status)
            assertEquals(body, viaRoute.bodyText(), viaContract.json)
            assertEquals(body, routeFixture.store.writes, contractFixture.store.writes)
            assertEquals(body, routeFixture.repository.current(), contractFixture.repository.current())
        }
    }

    @Test
    fun staleRevisionsChangeNothingAndReturnTheCurrentState() {
        val fixture = PanelFixture()
        assertEquals(200, fixture.contract.put("{\"revision\":0,\"display.digits_row\":false}").status)
        val current = fixture.contract.read().json
        assertTrue(current.startsWith("{\"revision\":1,"))
        for (revision in listOf("0", "2", "17", "999999999999999999")) {
            for (patch in listOf("\"display.text_scale\":\"large\"", "\"display.digits_row\":false", "\"diagnostics.tts\":false")) {
                assertOutcome(409, "{\"error\":\"stale\",\"state\":$current}", fixture.contract.put("{\"revision\":$revision,$patch}"))
            }
        }
        assertEquals("an invalid stale patch is rejected first", 422, fixture.contract.put("{\"revision\":0,\"display.text_scale\":\"fixture\"}").status)
        assertEquals(1, fixture.store.writes)
        assertEquals(1L, fixture.repository.current().revision)
        assertEquals("normal", fixture.repository.current().choice(SettingsRegistry.TEXT_SCALE))
        assertTrue(fixture.repository.current().flag(SettingsRegistry.DIAG_TTS))
    }

    @Test
    fun webViewAndSecondSessionWithTheSameRevisionCommitOnlyOnce() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = heldStore(entered, release)
        val fixture = PanelFixture(store)
        val webView = Worker("webview-write") {
            fixture.bridge.onMessage("{\"type\":\"write\",\"id\":1,\"revision\":0,\"display.digits_row\":false}")
        }
        val other = Worker("second-session-write") { fixture.contract.put("{\"revision\":0,\"display.text_scale\":\"huge\"}") }
        try {
            webView.start()
            assertTrue("the WebView write holds the repository", entered.await(BOUND_MS, TimeUnit.MILLISECONDS))
            other.start()
            awaitBlockedIn(other, SettingsRepository::class.java, "update")
            assertEquals("the second session has not written", 1, store.writes)
        } finally {
            release.countDown()
            webView.join()
            other.join()
        }
        val first = webView.result()
        val second = other.result()
        assertTrue(first, first.startsWith("{\"type\":\"result\",\"id\":1,\"status\":200,\"body\":{\"revision\":1,"))
        assertEquals(second.json, 409, second.status)
        assertTrue(second.json.startsWith("{\"error\":\"stale\",\"state\":{\"revision\":1,"))
        assertEquals(1, store.writes)
        assertEquals("normal", fixture.repository.current().choice(SettingsRegistry.TEXT_SCALE))
        assertFalse(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
    }

    @Test
    fun unavailableAndUnknownKeysAreRejectedWithoutEcho() {
        val available = SettingsAvailability.of(listOf(SettingsRegistry.TEXT_SCALE, SettingsRegistry.DIAG_TTS))
        val fixture = PanelFixture(available = available)
        val fresh = fixture.contract.read().json
        val unknownOnly = "{\"error\":\"rejected\",\"rejected\":[{\"reason\":\"unknown_key\"}]}"
        val names = listOf(
            "display.digits_row", "commands.clarify_time", "diagnostics.background_probe", "fixture_hidden_name",
            "<script>", "yandex_token", "revision2", "Display.text_scale", "display.text_scale "
        )
        for (name in names) {
            val outcome = fixture.contract.put("{\"revision\":0,\"display.text_scale\":\"huge\",\"$name\":false}")
            assertOutcome(422, unknownOnly, outcome)
            assertFalse(name, outcome.json.contains(name))
        }
        val value = fixture.contract.put("{\"revision\":0,\"display.text_scale\":\"fixture_value\"}")
        assertOutcome(422, "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"display.text_scale\",\"reason\":\"not_in_list\"}]}", value)
        assertFalse("a rejected value is not echoed", value.json.contains("fixture_value"))
        assertOutcome(
            422, "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"diagnostics.tts\",\"reason\":\"restrict_only\"}]}",
            fixture.contract.put("{\"revision\":0,\"diagnostics.tts\":true}")
        )
        assertOutcome(
            422, "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"diagnostics.tts\",\"reason\":\"wrong_type\"}]}",
            fixture.contract.put("{\"revision\":0,\"diagnostics.tts\":7}")
        )
        assertOutcome(
            422, unknownOnly,
            fixture.contract.put("{\"revision\":0,\"diagnostics.tts\":false,\"display.digits_row\":false,\"display.text_scale\":true}")
        )
        assertOutcome(
            422, "{\"error\":\"rejected\",\"rejected\":[{\"reason\":\"unknown_key\"},{\"reason\":\"unknown_key\"}]}",
            fixture.contract.put("{\"revision\":0,\"fixture_a\":true,\"fixture_b\":\"x\"}")
        )
        assertOutcome(422, unknownOnly, PanelFixture(available = SettingsAvailability.NONE).contract.put("{\"revision\":0,\"display.text_scale\":\"huge\"}"))
        assertEquals(0, fixture.store.writes)
        assertEquals(fresh, fixture.contract.read().json)
    }

    @Test
    fun duplicateJsonKeysAreRejectedBeforeAnyChange() {
        val fixture = PanelFixture()
        val bodies = listOf(
            "{\"revision\":0,\"revision\":1,\"display.digits_row\":false}",
            "{\"revision\":0,\"display.digits_row\":false,\"display.digits_row\":true}",
            "{\"revision\":0,\"display.digits_row\":true,\"display.digits_row\":true}",
            "{\"revision\":0,\"fixture_unknown\":true,\"fixture_unknown\":true}",
            "{\"revision\":0, \"display.text_scale\" : \"huge\" ,\"display.text_scale\":\"large\"}"
        )
        for (body in bodies) assertOutcome(400, badJson("duplicate_key"), fixture.contract.put(body))
        assertEquals(0, fixture.store.writes)
        assertEquals(0L, fixture.repository.current().revision)
        assertTrue(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
    }

    @Test
    fun sizeBoundaries() {
        val fixture = PanelFixture()
        val base = "{\"revision\":0,\"display.digits_row\":false}"
        val atLimit = base + " ".repeat(FlatJson.MAX_BYTES - base.length)
        assertEquals(FlatJson.MAX_BYTES, atLimit.length)
        assertOutcome(413, tooLarge, fixture.contract.put("$atLimit "))
        assertOutcome(413, tooLarge, fixture.contract.update(ByteArray(1_000_000) { ' '.code.toByte() }))
        assertOutcome(400, badJson("empty"), fixture.contract.update(ByteArray(0)))
        assertOutcome(400, badJson("not_ascii"), fixture.contract.put("{\"revision\":0,\"display.text_scale\":\"Крупный\"}"))

        val sixteen = "{\"revision\":0," + (1..15).joinToString(",") { "\"k$it\":true" } + "}"
        val atMembers = fixture.contract.put(sixteen)
        assertEquals(atMembers.json, 422, atMembers.status)
        assertEquals(15, atMembers.json.occurrences("{\"reason\":\"unknown_key\"}"))
        val seventeen = "{\"revision\":0," + (1..16).joinToString(",") { "\"k$it\":true" } + "}"
        assertOutcome(400, badJson("too_many_members"), fixture.contract.put(seventeen))

        assertOutcome(
            422, "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"display.text_scale\",\"reason\":\"not_in_list\"}]}",
            fixture.contract.put("{\"revision\":0,\"display.text_scale\":\"${"a".repeat(FlatJson.MAX_STRING)}\"}")
        )
        assertOutcome(400, badJson("string_too_long"), fixture.contract.put("{\"revision\":0,\"display.text_scale\":\"${"a".repeat(FlatJson.MAX_STRING + 1)}\"}"))
        assertOutcome(400, badJson("string_too_long"), fixture.contract.put("{\"revision\":0,\"${"a".repeat(FlatJson.MAX_STRING + 1)}\":true}"))

        assertEquals(409, fixture.contract.put("{\"revision\":${"9".repeat(18)},\"display.digits_row\":false}").status)
        assertOutcome(400, badJson("number_too_long"), fixture.contract.put("{\"revision\":${"9".repeat(19)},\"display.digits_row\":false}"))
        assertEquals(0, fixture.store.writes)

        assertEquals("a body of exactly the limit commits", 200, fixture.contract.put(atLimit).status)
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun corruptOrUnreadableStoreRefusesEveryWriteAndKeepsTheFile() {
        val corrupt = PanelMemoryStore("garbage\n")
        val fixture = PanelFixture(corrupt)
        val outcome = fixture.contract.put("{\"revision\":0,\"display.digits_row\":false}")
        assertEquals(500, outcome.status)
        assertTrue(outcome.json, outcome.json.startsWith("{\"error\":\"store_failed\",\"state\":{\"revision\":0,"))
        assertEquals(0, corrupt.writes)
        assertEquals("garbage\n", corrupt.text)

        val unreadable = object : SettingsStore {
            override fun read(): String? = throw java.io.IOException("read failure fixture")
            override fun write(text: String): Boolean = throw AssertionError("no write expected")
        }
        val contract = PanelSettingsContract(SettingsRepository(unreadable), ALL_KEYS)
        val refused = contract.put("{\"revision\":0,\"display.digits_row\":false}")
        assertEquals(500, refused.status)
        assertFalse(refused.json.contains("fixture"))
    }

    @Test
    fun failedCommitChangesNothingAndKeepsTheRevision() {
        val store = PanelMemoryStore().apply { failWrites = true }
        val fixture = PanelFixture(store)
        val before = fixture.contract.read().json
        assertOutcome(500, "{\"error\":\"store_failed\",\"state\":$before}", fixture.contract.put("{\"revision\":0,\"display.digits_row\":false}"))
        assertEquals(before, fixture.contract.read().json)
        assertTrue(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
        store.failWrites = false
        assertEquals("the same revision commits after the store recovers", 200, fixture.contract.put("{\"revision\":0,\"display.digits_row\":false}").status)
        assertEquals(2, store.writes)
        assertEquals(1L, fixture.repository.current().revision)
    }

    @Test
    fun throwingStoreWriteIsAFailedCommitWithoutItsMessage() {
        val store = object : SettingsStore {
            var writes = 0
            override fun read(): String? = null
            override fun write(text: String): Boolean {
                writes++
                throw java.io.IOException("write failure fixture")
            }
        }
        val contract = PanelSettingsContract(SettingsRepository(store), ALL_KEYS)
        val outcome = contract.put("{\"revision\":0,\"display.digits_row\":false}")
        assertEquals(500, outcome.status)
        assertTrue(outcome.json.startsWith("{\"error\":\"store_failed\",\"state\":{\"revision\":0,"))
        assertFalse(outcome.json.contains("fixture"))
        assertEquals(1, store.writes)
        assertTrue(contract.read().json.startsWith("{\"revision\":0,"))
    }

    @Test
    fun revisionCeilingRefusesTheCommit() {
        val store = PanelMemoryStore("yajarvis-settings 1\nrevision=999999999999999999\n")
        val fixture = PanelFixture(store)
        val outcome = fixture.contract.put("{\"revision\":999999999999999999,\"display.digits_row\":false}")
        assertEquals(500, outcome.status)
        assertTrue(outcome.json, outcome.json.startsWith("{\"error\":\"store_failed\",\"state\":{\"revision\":999999999999999999,"))
        assertEquals(0, store.writes)
    }

    @Test
    fun closedSessionRefusesReadsAndWritesBeforeAnyParse() {
        val fixture = PanelFixture()
        assertFalse(fixture.contract.isClosed)
        fixture.contract.close()
        fixture.contract.close()
        assertTrue(fixture.contract.isClosed)
        assertOutcome(410, closedJson, fixture.contract.read())
        for (body in listOf("{\"revision\":0,\"display.digits_row\":false}", "garbage", "", "{\"revision\":0,\"revision\":0}")) {
            assertOutcome(410, closedJson, fixture.contract.put(body))
        }
        assertOutcome(410, closedJson, fixture.contract.update(ByteArray(1_000_000)))
        val members = mapOf("revision" to JsonValue.Num(0), "display.digits_row" to JsonValue.Bool(false))
        assertOutcome(410, closedJson, fixture.contract.updateMembers(members))
        assertNull(fixture.contract.stateJsonOrNull())
        assertEquals(0, fixture.store.writes)
        assertTrue(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))
    }

    @Test
    fun closeWaitsForTheAdmittedCommitAndNoCommitStartsAfterIt() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = heldStore(entered, release)
        val fixture = PanelFixture(store)
        val writer = Worker("admitted-write") { fixture.contract.put("{\"revision\":0,\"display.digits_row\":false}") }
        val closer = Worker("closer") { fixture.contract.close() }
        try {
            writer.start()
            assertTrue("the admitted commit holds the session lock", entered.await(BOUND_MS, TimeUnit.MILLISECONDS))
            closer.start()
            awaitBlockedIn(closer, PanelSettingsContract::class.java, "close")
            assertFalse("the closed state is not set before the admitted commit ends", fixture.contract.isClosed)
        } finally {
            release.countDown()
            writer.join()
            closer.join()
        }
        closer.result()
        assertEquals("the admitted commit completes; close does not reverse it", 200, writer.result().status)
        assertTrue(fixture.contract.isClosed)
        assertEquals(1L, fixture.repository.current().revision)
        store.onWrite = null
        assertOutcome(410, closedJson, fixture.contract.put("{\"revision\":1,\"display.digits_row\":true}"))
        assertOutcome(410, closedJson, fixture.contract.read())
        assertEquals(1, store.writes)
    }

    /**
     * Review negative case: the update of a session waits for the repository write of another session, and the
     * session closes in that time. Close waits for the own admitted update, which waits for the other write; so
     * the wait of close is not bounded by one write of its own session (see the PanelApi class text). No call of
     * the closed session starts after close returned, and the other session stays open.
     */
    @Test
    fun closeWaitsWhileTheOwnUpdateWaitsBehindTheWriteOfAnotherSession() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = heldStore(entered, release)
        val fixture = PanelFixture(store)
        val webView = Worker("webview-write") {
            fixture.bridge.onMessage("{\"type\":\"write\",\"id\":1,\"revision\":0,\"display.digits_row\":false}")
        }
        // Revision 1 expects the WebView commit, so the waiting update can commit after it.
        val waiting = Worker("waiting-update") { fixture.contract.put("{\"revision\":1,\"display.text_scale\":\"large\"}") }
        val closer = Worker("closer") { fixture.contract.close() }
        try {
            webView.start()
            assertTrue("the WebView write holds the repository", entered.await(BOUND_MS, TimeUnit.MILLISECONDS))
            waiting.start()
            awaitBlockedIn(waiting, SettingsRepository::class.java, "update")
            closer.start()
            awaitBlockedIn(closer, PanelSettingsContract::class.java, "close")
            assertFalse("close has not returned while the own update waits", fixture.contract.isClosed)
            assertEquals("only the WebView write started", 1, store.writes)
        } finally {
            release.countDown()
            webView.join()
            waiting.join()
            closer.join()
        }
        closer.result()
        val first = webView.result()
        assertTrue(first, first.startsWith("{\"type\":\"result\",\"id\":1,\"status\":200,\"body\":{\"revision\":1,"))
        val admitted = waiting.result()
        assertEquals("the update admitted before close completes", 200, admitted.status)
        assertTrue(admitted.json, admitted.json.startsWith("{\"revision\":2,"))
        assertTrue(fixture.contract.isClosed)
        assertEquals(2, store.writes)
        assertEquals(2L, fixture.repository.current().revision)
        assertEquals("large", fixture.repository.current().choice(SettingsRegistry.TEXT_SCALE))
        assertFalse(fixture.repository.current().flag(SettingsRegistry.DIGITS_ROW))

        store.onWrite = null
        assertOutcome(410, closedJson, fixture.contract.put("{\"revision\":2,\"display.text_scale\":\"huge\"}"))
        assertOutcome(410, closedJson, fixture.contract.read())
        assertEquals("no commit starts after close", 2, store.writes)
        assertFalse("the WebView session stays open", fixture.api.isClosed)
        val state = fixture.bridge.onMessage("{\"type\":\"state\",\"id\":2}")
        assertTrue(state, state.startsWith("{\"type\":\"result\",\"id\":2,\"status\":200,\"body\":{\"revision\":2,"))
    }

    /**
     * Review negative case: the state in a 409 and in a 500 body has the same narrow availability as the read
     * model. A key outside the availability is absent, also when the native code changed it.
     */
    @Test
    fun conflictAndFailedStoreStatesHoldOnlyTheAvailableKeys() {
        val available = SettingsAvailability.of(listOf(SettingsRegistry.TEXT_SCALE, SettingsRegistry.DIAG_TTS))
        val store = PanelMemoryStore()
        val fixture = PanelFixture(store, available)
        val hidden = fixture.repository.update(
            0,
            mapOf(SettingsRegistry.CLARIFY_TIME.id to SettingValue.Flag(false), SettingsRegistry.DIGITS_ROW.id to SettingValue.Flag(false)),
            Writer.NATIVE
        )
        assertTrue(hidden.toString(), hidden is UpdateResult.Applied)
        val narrow = fixture.contract.read().json
        assertTrue(narrow, narrow.startsWith("{\"revision\":1,"))
        assertOnlyAvailableKeys(narrow, available)

        val staleBody = "{\"revision\":0,\"display.text_scale\":\"huge\"}"
        val stale = fixture.contract.put(staleBody)
        assertOutcome(409, "{\"error\":\"stale\",\"state\":$narrow}", stale)
        val staleRoute = fixture.api.handle(putRequest(staleBody))
        assertEquals(409, staleRoute.status)
        assertEquals(stale.json, staleRoute.bodyText())
        assertEquals(
            "{\"type\":\"result\",\"id\":1,\"status\":409,\"body\":${stale.json}}",
            fixture.bridge.onMessage("{\"type\":\"write\",\"id\":1,\"revision\":0,\"display.text_scale\":\"huge\"}")
        )

        store.failWrites = true
        val failedBody = "{\"revision\":1,\"display.text_scale\":\"huge\"}"
        val failed = fixture.contract.put(failedBody)
        assertOutcome(500, "{\"error\":\"store_failed\",\"state\":$narrow}", failed)
        val failedRoute = fixture.api.handle(putRequest(failedBody))
        assertEquals(500, failedRoute.status)
        assertEquals(failed.json, failedRoute.bodyText())
        assertEquals("the native write and two failed writes", 3, store.writes)
        assertEquals(narrow, fixture.contract.read().json)

        val corrupt = PanelFixture(PanelMemoryStore("garbage\n"), available)
        val refused = corrupt.contract.put("{\"revision\":0,\"display.text_scale\":\"huge\"}")
        assertEquals(refused.json, 500, refused.status)
        assertTrue(refused.json, refused.json.startsWith("{\"error\":\"store_failed\",\"state\":{\"revision\":0,"))
        assertEquals(0, corrupt.store.writes)

        for (json in listOf(stale.json, failed.json, refused.json)) {
            val state = json.substringAfter(",\"state\":").dropLast(1)
            assertOnlyAvailableKeys(state, available)
        }
    }

    @Test
    fun sessionsCloseIndependently() {
        val fixture = PanelFixture()
        fixture.contract.close()
        assertEquals("the WebView session stays open", 200, fixture.api.handle(getRequest("/api/state")).status)
        assertTrue(fixture.bridge.onMessage("{\"type\":\"state\",\"id\":1}").startsWith("{\"type\":\"result\",\"id\":1,\"status\":200,"))
        val other = PanelSettingsContract(fixture.repository, ALL_KEYS)
        fixture.bridge.close()
        assertTrue(fixture.api.isClosed)
        assertEquals("another session stays open after the WebView session closed", 200, other.read().status)
        assertEquals(200, other.put("{\"revision\":0,\"display.digits_row\":false}").status)
        assertOutcome(410, closedJson, fixture.contract.read())
        assertEquals(1, fixture.store.writes)
    }

    @Test
    fun theContractWritesOnlyAsTheWebWriter() {
        val fixture = PanelFixture()
        val ids = listOf(SettingsRegistry.DIAG_AUDIO_SCREEN.id, SettingsRegistry.DIAG_TTS.id, SettingsRegistry.DIAG_BACKGROUND_PROBE.id)
        val off = fixture.contract.put("{\"revision\":0," + ids.joinToString(",") { "\"$it\":false" } + "}")
        assertEquals(off.json, 200, off.status)
        assertEquals(3, off.json.occurrences("\"web\":\"restrict_only\",\"kind\":\"flag\",\"value\":false"))
        for (id in ids) {
            assertOutcome(
                422, "{\"error\":\"rejected\",\"rejected\":[{\"key\":\"$id\",\"reason\":\"restrict_only\"}]}",
                fixture.contract.put("{\"revision\":1,\"$id\":true}")
            )
        }
        assertEquals("a no-op keeps the revision", 200, fixture.contract.put("{\"revision\":1,\"diagnostics.tts\":false}").status)
        assertEquals(1, fixture.store.writes)
        assertTrue(fixture.repository.update(1, mapOf(SettingsRegistry.DIAG_TTS.id to SettingValue.Flag(true)), Writer.NATIVE) is UpdateResult.Applied)
        assertTrue(fixture.contract.read().json.contains("\"key\":\"diagnostics.tts\""))
    }

    @Test
    fun everyOutcomeHasAFixedStatusAndAsciiJson() {
        val store = PanelMemoryStore()
        val fixture = PanelFixture(store)
        val outcomes = ArrayList<WriteOutcome>()
        outcomes += fixture.contract.read()
        outcomes += fixture.contract.put("{\"revision\":0,\"display.digits_row\":false}")
        outcomes += fixture.contract.put("{\"revision\":0,\"display.digits_row\":true}")
        outcomes += fixture.contract.put("{\"revision\":1,\"<b>\":true,\"&\":false}")
        outcomes += fixture.contract.put("{\"revision\":1,\"display.text_scale\":\"<i>\"}")
        outcomes += fixture.contract.put("{\"revision\":1,\"a\":1,\"a\":2}")
        outcomes += fixture.contract.put("{\"revision\":1,\"display.text_scale\":\"Крупный\"}")
        outcomes += fixture.contract.update(ByteArray(FlatJson.MAX_BYTES + 1))
        store.failWrites = true
        outcomes += fixture.contract.put("{\"revision\":1,\"display.digits_row\":true}")
        fixture.contract.close()
        outcomes += fixture.contract.read()
        assertEquals(setOf(200, 409, 422, 400, 413, 500, 410), outcomes.map { it.status }.toSet())
        for (outcome in outcomes) {
            assertTrue(outcome.json, outcome.status in PanelSettingsContract.STATUSES)
            assertTrue(outcome.json, outcome.json.all { it.code in 0x20..0x7E })
            assertFalse(outcome.json, outcome.json.contains('<') || outcome.json.contains('>') || outcome.json.contains('&'))
            assertTrue(outcome.json, outcome.json.startsWith("{") && outcome.json.endsWith("}"))
        }
    }
}
