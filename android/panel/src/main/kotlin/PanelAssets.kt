package local.yajarvis.panel

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest

/**
 * One static file of the page. The bytes are private; [bytes] returns a copy.
 * The type is two validated values (gate A8): [mimeType] without parameters, and [charset], always
 * [PanelApi.CHARSET]. The adapter passes the two values separately to the platform response. [contentType] is
 * only the joined header text.
 */
class PanelAsset internal constructor(val path: String, val mimeType: String, private val data: ByteArray) {
    init {
        PanelApi.requireMimeType(mimeType)
    }

    val charset: String get() = PanelApi.CHARSET

    val contentType: String get() = PanelApi.contentType(mimeType)

    val size: Int get() = data.size

    fun bytes(): ByteArray = data.copyOf()

    /** Lowercase hex SHA-256 of the bytes. `PanelAssetsTest` pins the exact value of each file. */
    val sha256: String by lazy {
        val hex = "0123456789abcdef"
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        buildString(64) { for (byte in digest) append(hex[(byte.toInt() shr 4) and 0xF]).append(hex[byte.toInt() and 0xF]) }
    }
}

/**
 * The three static files of the page, read once from the classpath folder `panel/` of this module.
 * Nothing else is served: no directory, no user file, no generated file.
 */
object PanelAssets {
    const val MAX_ASSET_BYTES = 64 * 1024

    val INDEX: PanelAsset = load("/index.html", "panel/index.html", "text/html")
    val STYLE: PanelAsset = load("/panel.css", "panel/panel.css", "text/css")
    val SCRIPT: PanelAsset = load("/panel.js", "panel/panel.js", "text/javascript")

    val all: List<PanelAsset> = listOf(INDEX, STYLE, SCRIPT)

    fun byPath(path: String): PanelAsset? = all.firstOrNull { it.path == path }

    /**
     * A missing or bad file makes the first use of this object fail with an initializer error. The adapter
     * never touches the panel before `PanelGate.open`, which runs this load in a guard and refuses with
     * [PanelRefusal.ASSETS_UNAVAILABLE].
     */
    private fun load(path: String, resource: String, mimeType: String): PanelAsset {
        val stream = PanelAssets::class.java.getResourceAsStream("/$resource")
            ?: throw IllegalStateException("Missing panel asset $resource")
        val bytes = stream.use { readBounded(it, MAX_ASSET_BYTES + 1) }
        check(bytes.isNotEmpty() && bytes.size <= MAX_ASSET_BYTES) { "Bad size of panel asset $resource" }
        return PanelAsset(path, mimeType, bytes)
    }

    /**
     * Reads at most [limit] bytes, then stops. It uses only `InputStream.read(ByteArray, Int, Int)`, which exists
     * on each API level of the app (minSdk 30). The bulk read helpers of newer API levels are not used; the
     * source policy test forbids them. The caller closes the stream.
     */
    internal fun readBounded(stream: InputStream, limit: Int): ByteArray {
        require(limit >= 0) { "Negative limit" }
        val out = ByteArrayOutputStream(minOf(limit, 8 * 1024))
        val buffer = ByteArray(8 * 1024)
        while (out.size() < limit) {
            val count = stream.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (count < 0) break
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }
}
