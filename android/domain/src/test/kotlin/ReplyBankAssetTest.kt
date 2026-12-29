package local.yajarvis.voice

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import local.yajarvis.command.AssistantIntent
import local.yajarvis.session.ReleaseGate
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/**
 * The real reply bank on the host (YJ-162): the reviewed manifest, the 164 staged PCM assets of `:audio` and the
 * asset adapter source. `:audio` has no host test source set, so android/domain/build.gradle.kts passes the exact
 * paths as system properties and declares them as test inputs. The test reads bytes only; nothing plays. The
 * spoken quality is a device gate.
 */
class ReplyBankAssetTest {
    private fun property(name: String): File {
        val path = requireNotNull(System.getProperty(name)) { "Gradle must set $name" }
        return File(path)
    }

    private val assets: File by lazy {
        property(ASSETS).also {
            assertEquals("assets", it.name)
            assertEquals("audio", it.parentFile.parentFile.parentFile.name)
            assertTrue("assets not found at ${it.absolutePath}", it.isDirectory)
        }
    }

    private val manifestBytes: ByteArray by lazy {
        property(MANIFEST).also { assertEquals("manifest.json", it.name) }.readBytes()
    }

    private class Entry(val id: String, val text: String, val sha256: String, val frames: Int)

    /** The manifest entries in file order. A plain pattern: the Python gate parses the same file as JSON. */
    private val entries: List<Entry> by lazy {
        val pattern = Regex(
            """\{\s*"id": "([a-z0-9-]+)",\s*"text": "([^"]*)",.*?"pcm_sha256": "([0-9a-f]{64})",\s*"frames": (\d+)""",
            RegexOption.DOT_MATCHES_ALL
        )
        pattern.findAll(manifestBytes.toString(Charsets.UTF_8))
            .map { Entry(it.groupValues[1], it.groupValues[2], it.groupValues[3], it.groupValues[4].toInt()) }
            .toList()
    }

    private val texts: Map<String, String> by lazy { entries.associate { it.id to it.text } }

    private class FileSource(private val root: File) : ReplyClipSource {
        val opened: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun open(path: String): InputStream? {
            opened += path
            val file = File(root, path)
            return if (file.isFile) file.inputStream() else null
        }
    }

    private fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    @Test fun theManifestIsThePinnedReviewedFileAndTheRegistryEqualsIt() {
        assertEquals(PINNED_MANIFEST, sha256(manifestBytes))
        assertEquals(PINNED_MANIFEST, ReplyBankRegistry.MANIFEST_SHA256)
        assertEquals(164, entries.size)
        assertEquals(entries.map { it.id }, ReplyBankRegistry.CLIPS.map { it.id })
        for ((entry, clip) in entries.zip(ReplyBankRegistry.CLIPS)) {
            assertEquals(entry.id, entry.frames, clip.frames)
            assertEquals(entry.id, entry.sha256, clip.digest.joinToString("") { "%02x".format(it) })
        }
    }

    @Test fun theAssetsAreExactlyTheRegistryFiles() {
        assertEquals(listOf(ReplyBank.ASSET_DIR), assets.list()!!.sorted())
        val bank = File(assets, ReplyBank.ASSET_DIR)
        assertEquals(ReplyBankRegistry.CLIPS.map { "${it.id}.pcm" }.sorted(), bank.list()!!.sorted())
        var bytes = 0L
        for (clip in ReplyBankRegistry.CLIPS) {
            val file = File(assets, clip.path)
            assertEquals(clip.id, clip.bytes.toLong(), file.length())
            bytes += file.length()
        }
        assertEquals(11_886_186L, bytes)
    }

    @Test fun everyRealClipPassesTheRuntimeVerificationAndIsNotSilent() {
        val source = FileSource(assets)
        val open = AtomicInteger(0)
        for (clip in ReplyBankRegistry.CLIPS) {
            val pcm = ShortArray(clip.frames)
            assertEquals(clip.id, RenderStatus.RENDERED, ReplyClipReader.read(source, clip, pcm, 0, { false }, open))
            assertTrue(clip.id, pcm.any { it.toInt() != 0 })
        }
        assertEquals(0, open.get())
        assertEquals(ReplyBankRegistry.CLIPS.map { it.path }, source.opened)
    }

    @Test fun theLongestRealReplyRendersWithinTheLimit() {
        val source = FileSource(assets)
        val renderer = requireNotNull(PhraseBankBackend(source).open())
        val sink = ReplyPcmSink()
        assertEquals(RenderStatus.RENDERED, renderer.render(ReplyPayload.TimerProposal(274), sink) { false })
        renderer.release()
        sink.seal()
        assertEquals(137_982, sink.frames())
        assertEquals(
            listOf("timer-propose", "minute-04", "second-34", "confirm-screen").map { "reply-bank/$it.pcm" },
            source.opened
        )
    }

    /** The clip texts of the manifest carry the same grammar as the fixed screen-independent [SpokenText]. */
    @Test fun theClipTextsMatchTheSpokenTextUnits() {
        fun last(id: String) = texts.getValue(id).trimEnd('.').substringAfterLast(' ')
        for (h in 0..23) for (m in 0..59) {
            val spoken = SpokenText.render(ReplyPayload.CurrentTime(h, m)).trimEnd('.').split(' ')
            val ids = ReplyBank.ids(ReplyPayload.CurrentTime(h, m))!!
            assertTrue(texts.getValue(ids[0]).startsWith("Сейчас "))
            assertEquals(spoken[2], last(ids[0]))
            assertEquals(if (m == 0) "ровно" else spoken[4], last(ids[1]))
        }
        for (s in AssistantIntent.MIN_SECONDS..AssistantIntent.MAX_SECONDS) for (accusative in listOf(false, true)) {
            val units = SpokenText.duration(s, accusative).split(' ').chunked(2).map { it[1] }
            val payload = if (accusative) ReplyPayload.TimerStarted(s) else ReplyPayload.TimerRemaining(s)
            assertEquals("$s $accusative", units, ReplyBank.ids(payload)!!.drop(1).map { last(it) })
        }
        val fixed = listOf(
            ReplyPayload.TimerEnded(TimerEnd.EXPIRED), ReplyPayload.TimerEnded(TimerEnd.CANCELLED),
            ReplyPayload.TimerEnded(TimerEnd.STOPPED), ReplyPayload.CancelProposal, ReplyPayload.TimerCancelled,
            ReplyPayload.TimerAlreadyExpired, ReplyPayload.NoTimer, ReplyPayload.TimerBusy,
            ReplyPayload.ProposalExpired, ReplyPayload.NotSupported, ReplyPayload.NotExecuted,
            ReplyPayload.RepeatCommand
        )
        for (payload in fixed) assertEquals(SpokenText.render(payload), texts.getValue(ReplyBank.ids(payload)!!.single()))
        assertEquals("Таймер на", texts["timer-propose"])
        assertEquals("Подтвердите на экране.", texts["confirm-screen"])
        assertEquals("Таймер запущен на", texts["timer-started"])
        assertEquals("До конца таймера", texts["timer-status"])
        assertEquals("одну минуту", texts["minute-acc-01"])
    }

    // The real bank through the real runner, with the scripted device of the runner tests. Nothing plays.

    private val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val worker = Executors.newSingleThreadExecutor()
    private val main = LinkedBlockingQueue<Runnable>()

    @After fun stopWorker() {
        worker.shutdownNow()
    }

    private fun play(backend: ReplyAudioBackend, device: FakeReplyDevice, payload: ReplyPayload): ReplyAudioCompletion {
        val runner = ReplyAudioRunner(device, backend, worker, { main.add(it) }, ReleaseGate(), ReplyAlarms(), pollMillis = 1)
        val done = mutableListOf<ReplyAudioCompletion>()
        assertEquals(ReplyStart.STARTED, runner.play(VoiceEffect.Play(ReplyRequest(1, 1, payload)), 1) { done += it })
        requireNotNull(main.poll(5, TimeUnit.SECONDS)) { "no report" }.run()
        return done.single()
    }

    @Test fun theRunnerPlaysTheVerifiedRealReplyAndReleasesTheBackend() {
        val device = FakeReplyDevice(log)
        val payload = ReplyPayload.CurrentTime(21, 1)
        val completion = play(PhraseBankBackend(FileSource(assets)), device, payload)
        assertEquals(ReplyAudioResult.COMPLETED, completion.result)
        assertTrue(completion.released)
        val clips = ReplyBank.plan(payload)!!
        val frames = ReplyBank.frames(clips).toInt()
        assertEquals(frames, device.playedCount)
        assertTrue(log.contains("player:$frames"))
        // The played PCM is the hour clip, 50 ms of silence, then the minute clip.
        val hour = ShortArray(clips[0].frames)
        ReplyClipReader.read(FileSource(assets), clips[0], hour, 0, { false }, AtomicInteger())
        assertArrayEquals(hour, device.played.copyOfRange(0, hour.size))
        assertTrue(device.played.copyOfRange(hour.size, hour.size + ReplyBank.GAP_FRAMES).all { it.toInt() == 0 })
    }

    @Test fun theRunnerPlaysNothingForAChangedOrMissingRealClip() {
        val changed = object : ReplyClipSource {
            override fun open(path: String): InputStream? {
                val data = File(assets, path).readBytes()
                if (path.endsWith("minute-01.pcm")) data[data.size / 2] = (data[data.size / 2] + 1).toByte()
                return data.inputStream()
            }
        }
        val device = FakeReplyDevice(log)
        val failed = play(PhraseBankBackend(changed), device, ReplyPayload.CurrentTime(21, 1))
        assertEquals(ReplyAudioResult.FAILED, failed.result)
        assertTrue(failed.released)
        assertEquals(0, device.playedCount)
        assertFalse(log.any { it == "focus" || it.startsWith("player") })

        val missing = ReplyClipSource { path -> if (path.endsWith("exactly.pcm")) null else File(assets, path).inputStream() }
        val other = FakeReplyDevice(log)
        val unavailable = play(PhraseBankBackend(missing), other, ReplyPayload.CurrentTime(7, 0))
        assertEquals(ReplyAudioResult.UNAVAILABLE, unavailable.result)
        assertTrue(unavailable.released)
        assertEquals(0, other.playedCount)
    }

    private val adapter: String by lazy {
        property(ADAPTER).also {
            assertEquals("ReplyBankAssets.kt", it.name)
            assertEquals("audio", it.parentFile.parentFile.parentFile.parentFile.name)
        }.readText()
    }

    private val bankSource: String by lazy {
        property(BANK_SOURCE).also { assertEquals("ReplyBank.kt", it.name) }.readText()
    }

    @Test fun theAssetAdapterReadsOnlyTheBankDirectoryOfTheApkAssets() {
        assertEquals(1, Regex("""\.open\(""").findAll(adapter).count())
        assertTrue(adapter.contains("assets.open(path, AssetManager.ACCESS_STREAMING)"))
        assertTrue(adapter.contains("Regex(\"\${ReplyBank.ASSET_DIR}/[a-z0-9]+(-[a-z0-9]+)*\\\\.pcm\")"))
        assertTrue(adapter.contains("PhraseBankBackend(AssetReplyClipSource(context.applicationContext.assets))"))
    }

    @Test fun theBankSourcesHaveNoNetworkFileEngineOrInstallPath() {
        val forbidden = listOf(
            "java.net", "javax.net", "URL", "Socket", "http", "File(", "FileInputStream", "RandomAccessFile",
            "openFd", "openNonAsset", "getExternal", "Environment", "filesDir", "cacheDir", "TextToSpeech",
            "MediaPlayer", "SoundPool", "Runtime.", "ProcessBuilder", "loadLibrary", "System.load", "Intent",
            "PackageInstaller", "DownloadManager", "Log.", "println", "printStackTrace", "ClassLoader"
        )
        for ((name, text) in listOf("ReplyBankAssets.kt" to adapter, "ReplyBank.kt" to bankSource)) {
            for (token in forbidden) assertFalse("$name contains $token", text.contains(token))
        }
    }

    private companion object {
        const val ASSETS = "yajarvis.replyBankAssets"
        const val MANIFEST = "yajarvis.replyBankManifest"
        const val ADAPTER = "yajarvis.replyBankAdapterSource"
        const val BANK_SOURCE = "yajarvis.replyBankSource"
        const val PINNED_MANIFEST = "8ced5b7bd68b6fe2491f1d1f4a4e9f4887339485a98da8b2b8b17a60eb15ebca"
    }
}
