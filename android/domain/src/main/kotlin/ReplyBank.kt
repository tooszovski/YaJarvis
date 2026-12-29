package local.yajarvis.voice

import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * One reviewed clip of the fixed reply bank (YJ-162): the clip id, the SHA-256 of its exact PCM bytes (signed 16-bit
 * little-endian, mono, 24 000 Hz) and its exact frame count. Only [ReplyBankRegistry] creates the production clips;
 * the build gate generates that file from the reviewed manifest.
 */
class ReplyClip internal constructor(val id: String, sha256: String, val frames: Int) {
    init {
        require(ID.matches(id)) { "invalid clip id" }
        require(HEX.matches(sha256)) { "invalid clip digest" }
        require(frames in 1..ReplyAudio.MAX_SAMPLES) { "invalid clip length" }
    }

    /** The pinned digest as bytes. */
    internal val digest: ByteArray = ByteArray(32) { sha256.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** The exact asset path. Built only from a validated registry id: no caller string ever becomes a path. */
    internal val path: String get() = "${ReplyBank.ASSET_DIR}/$id.pcm"

    /** The exact byte count of the asset. */
    internal val bytes: Int get() = frames * 2

    override fun toString() = "ReplyClip($id)"

    private companion object {
        val ID = Regex("[a-z0-9]+(-[a-z0-9]+)*")
        val HEX = Regex("[0-9a-f]{64}")
    }
}

/**
 * The fixed Russian reply bank (YJ-162): a finite set of reviewed recordings of project-authored phrases. It is not a
 * speech synthesizer. It cannot speak arbitrary text, a transcript, a clarification of the core or an AI answer: the
 * only input is a closed [ReplyPayload], and the only output is a list of registry clip ids.
 *
 * The recordings were generated once, outside the app, with a source-built eSpeak NG (original eSpeak by Jonathan
 * Duddington). The app contains only the generated PCM, not the generator, its data or a runtime engine. Attribution,
 * the generator commit and its license are in android/audio/voice-bank/NOTICE.md and RECEIPT.md.
 *
 * [ids] is a pure function. Clocks: the hour clip ("Сейчас N часов"), then the minute clip, or "ровно" for minute 0.
 * Durations: the minute clip if minutes > 0, then the second clip if seconds > 0; a zero part is never spoken. After
 * "на" (proposal, start) a feminine "one" takes its accusative clip ("одну минуту", "двадцать одну секунду"), except
 * 11. A payload without a complete clip list is text only: never a partial or a shortened reply.
 */
object ReplyBank {
    /** The asset directory of the `:audio` module. */
    const val ASSET_DIR = "reply-bank"

    /** 50 ms of silence between two clips. */
    const val GAP_FRAMES = ReplyAudio.SAMPLE_RATE / 20

    /** The exact clip ids of the reviewed bank: 164 ids. The build gate pins the same set. */
    val EXPECTED_IDS: Set<String> = buildSet {
        for (h in 0..23) add("hour-${two(h)}")
        for (n in 1..59) add("minute-${two(n)}")
        for (n in 1..59) add("second-${two(n)}")
        for (n in listOf(1, 21, 31, 41, 51)) add("second-acc-${two(n)}")
        add("minute-acc-01")
        addAll(
            listOf(
                "exactly", "timer-status", "timer-propose", "confirm-screen", "timer-started",
                "timer-end-expired", "timer-end-cancelled", "timer-end-stopped", "cancel-proposal",
                "timer-already-expired", "no-timer", "timer-busy", "proposal-expired", "not-supported",
                "not-executed", "repeat-command"
            )
        )
    }

    /** The production registry by id. */
    internal val CLIPS: Map<String, ReplyClip> by lazy { index(ReplyBankRegistry.CLIPS) }

    internal fun index(clips: List<ReplyClip>): Map<String, ReplyClip> {
        val map = LinkedHashMap<String, ReplyClip>(clips.size * 2)
        for (clip in clips) require(map.put(clip.id, clip) == null) { "duplicate clip id" }
        return map
    }

    /** The clip ids for [payload], in play order. Never empty. Null if the bank has no form for a value. */
    fun ids(payload: ReplyPayload): List<String>? = when (payload) {
        is ReplyPayload.CurrentTime ->
            listOf("hour-${two(payload.hour)}", if (payload.minute == 0) "exactly" else "minute-${two(payload.minute)}")
        is ReplyPayload.TimerRemaining -> duration(payload.seconds, accusative = false)?.let { listOf("timer-status") + it }
        is ReplyPayload.TimerProposal ->
            duration(payload.seconds, accusative = true)?.let { listOf("timer-propose") + it + "confirm-screen" }
        is ReplyPayload.TimerStarted -> duration(payload.seconds, accusative = true)?.let { listOf("timer-started") + it }
        is ReplyPayload.TimerEnded -> listOf(
            when (payload.end) {
                TimerEnd.EXPIRED -> "timer-end-expired"
                TimerEnd.CANCELLED -> "timer-end-cancelled"
                TimerEnd.STOPPED -> "timer-end-stopped"
            }
        )
        ReplyPayload.CancelProposal -> listOf("cancel-proposal")
        // The same fixed sentence as TimerEnded(CANCELLED): "Таймер отменён."
        ReplyPayload.TimerCancelled -> listOf("timer-end-cancelled")
        ReplyPayload.TimerAlreadyExpired -> listOf("timer-already-expired")
        ReplyPayload.NoTimer -> listOf("no-timer")
        ReplyPayload.TimerBusy -> listOf("timer-busy")
        ReplyPayload.ProposalExpired -> listOf("proposal-expired")
        ReplyPayload.NotSupported -> listOf("not-supported")
        ReplyPayload.NotExecuted -> listOf("not-executed")
        ReplyPayload.RepeatCommand -> listOf("repeat-command")
    }

    /**
     * The clips for [payload] in [registry], or null when an id is not in the registry or the reply with its gaps is
     * longer than [ReplyAudio.MAX_SAMPLES]. Null means text only.
     */
    internal fun plan(payload: ReplyPayload, registry: Map<String, ReplyClip> = CLIPS): List<ReplyClip>? {
        val ids = ids(payload) ?: return null
        val clips = ArrayList<ReplyClip>(ids.size)
        for (id in ids) clips += registry[id] ?: return null
        return clips.takeIf { frames(it) <= ReplyAudio.MAX_SAMPLES }
    }

    /** The frame count of [clips] with one [GAP_FRAMES] between two clips. Long: never overflows. */
    internal fun frames(clips: List<ReplyClip>): Long =
        clips.sumOf { it.frames.toLong() } + GAP_FRAMES.toLong() * maxOf(0, clips.size - 1)

    private fun duration(seconds: Int, accusative: Boolean): List<String>? {
        if (seconds <= 0) return null
        val minutes = seconds / 60
        val rest = seconds % 60
        val parts = ArrayList<String>(2)
        if (minutes > 0) parts += unit("minute", minutes, accusative)
        if (rest > 0) parts += unit("second", rest, accusative)
        return parts
    }

    /** "minute-05"; after "на" a feminine "one" (1, 21, 31, 41, 51; not 11) takes "minute-acc-01". */
    private fun unit(name: String, n: Int, accusative: Boolean): String =
        if (accusative && n % 10 == 1 && n % 100 != 11) "$name-acc-${two(n)}" else "$name-${two(n)}"

    private fun two(n: Int): String = if (n in 0..9) "0$n" else n.toString()
}

/**
 * Opens one bank asset as a stream: on Android, the APK assets through `AssetManager`. [path] is always
 * `reply-bank/<id>.pcm` of a registry clip. Returns null, or throws [FileNotFoundException], if the asset does not
 * exist. No other location: no files, no external storage, no network.
 */
fun interface ReplyClipSource {
    fun open(path: String): InputStream?
}

/**
 * The phrase bank backend of [ReplyAudioRunner]. [open] allocates nothing outside the renderer object, so it never
 * returns null for a resource reason. It returns null only if the registry is not the exact reviewed id set.
 */
class PhraseBankBackend internal constructor(
    private val source: ReplyClipSource,
    private val registry: () -> Map<String, ReplyClip>
) : ReplyAudioBackend {
    constructor(source: ReplyClipSource) : this(source, { ReplyBank.CLIPS })

    override fun open(): ReplyRenderer? {
        val clips = registry()
        if (clips.keys != ReplyBank.EXPECTED_IDS) return null
        return PhraseBankRenderer(source, clips)
    }
}

/**
 * One renderer for one run. [render] maps the payload to clips, reads and verifies every clip, and only then writes
 * the whole reply to the sink in one write. Per clip: at most [ReplyClip.bytes] bytes are read in bounded chunks, the
 * stream must end exactly there, the SHA-256 must equal the pin, and only then the bytes are decoded. A missing clip
 * is [RenderStatus.UNSUPPORTED]; a short, long, changed or unreadable clip is [RenderStatus.FAILED]. In both cases
 * the sink gets nothing. The cancellation flag is read before each clip, after each read chunk and before the write.
 * Transient byte and sample buffers are zero-filled on every exit.
 *
 * [release] confirms that no asset stream stays open: a stream whose close threw counts as open, and [release] then
 * throws, so the runner closes its release gate. Not thread-safe: the audio worker only.
 */
internal class PhraseBankRenderer(
    private val source: ReplyClipSource,
    private val registry: Map<String, ReplyClip>
) : ReplyRenderer {
    override val format: PcmFormat = PcmFormat.REPLY

    /** Streams that were opened and not confirmed closed. */
    private val open = AtomicInteger(0)
    @Volatile private var released = false

    override fun render(payload: ReplyPayload, sink: ReplyPcmSink, cancelled: () -> Boolean): RenderStatus {
        if (released) return RenderStatus.FAILED
        var pcm: ShortArray? = null
        return try {
            val clips = ReplyBank.plan(payload, registry) ?: return RenderStatus.UNSUPPORTED
            val total = ReplyBank.frames(clips).toInt()
            val out = ShortArray(total)
            pcm = out
            var at = 0
            for ((index, clip) in clips.withIndex()) {
                if (cancelled()) return RenderStatus.CANCELLED
                if (index > 0) at += ReplyBank.GAP_FRAMES
                val status = ReplyClipReader.read(source, clip, out, at, cancelled, open)
                if (status != RenderStatus.RENDERED) return status
                at += clip.frames
            }
            if (at != total) return RenderStatus.FAILED
            if (cancelled()) return RenderStatus.CANCELLED
            if (sink.write(out, 0, total)) RenderStatus.RENDERED else RenderStatus.FAILED
        } catch (_: Exception) {
            RenderStatus.FAILED
        } finally {
            pcm?.fill(0)
        }
    }

    override fun release() {
        released = true
        check(open.get() == 0) { "a bank asset stream is not confirmed closed" }
    }
}

/** The verified read of one clip. Internal for the asset test, which runs it over every real clip. */
internal object ReplyClipReader {
    /** The largest single read. */
    const val READ_BYTES = 8_192

    /**
     * Reads [clip] from [source] and decodes it into [into] at [at]. Writes [into] only after the length, the end of
     * the stream and the digest are verified. [open] counts the streams that are not confirmed closed.
     */
    fun read(
        source: ReplyClipSource,
        clip: ReplyClip,
        into: ShortArray,
        at: Int,
        cancelled: () -> Boolean,
        open: AtomicInteger
    ): RenderStatus {
        if (at < 0 || at > into.size - clip.frames) return RenderStatus.FAILED
        val bytes = ByteArray(clip.bytes)
        try {
            val stream = try {
                source.open(clip.path)
            } catch (_: FileNotFoundException) {
                null
            } ?: return RenderStatus.UNSUPPORTED
            open.incrementAndGet()
            val status = try {
                fill(stream, bytes, cancelled)
            } finally {
                // A close that throws leaves the count up: the renderer release then fails closed.
                stream.close()
                open.decrementAndGet()
            }
            if (status != RenderStatus.RENDERED) return status
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            if (!MessageDigest.isEqual(digest, clip.digest)) return RenderStatus.FAILED
            for (i in 0 until clip.frames) {
                val lo = bytes[2 * i].toInt() and 0xFF
                val hi = bytes[2 * i + 1].toInt()
                into[at + i] = ((hi shl 8) or lo).toShort()
            }
            return RenderStatus.RENDERED
        } finally {
            bytes.fill(0)
        }
    }

    /** Reads exactly [into].size bytes, then requires the end of the stream. Never reads more than one extra byte. */
    private fun fill(stream: InputStream, into: ByteArray, cancelled: () -> Boolean): RenderStatus {
        var filled = 0
        while (filled < into.size) {
            if (cancelled()) return RenderStatus.CANCELLED
            val count = stream.read(into, filled, minOf(READ_BYTES, into.size - filled))
            // -1 is a short asset. 0 breaks the InputStream contract for a non-empty read.
            if (count <= 0 || count > into.size - filled) return RenderStatus.FAILED
            filled += count
        }
        if (cancelled()) return RenderStatus.CANCELLED
        return if (stream.read() == -1) RenderStatus.RENDERED else RenderStatus.FAILED
    }
}
