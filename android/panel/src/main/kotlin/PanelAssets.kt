package local.yajarvis.panel

import java.security.MessageDigest

/** One static file of the page. The bytes are private; [bytes] returns a copy. */
class PanelAsset internal constructor(val path: String, val contentType: String, private val data: ByteArray) {
    val size: Int get() = data.size

    fun bytes(): ByteArray = data.copyOf()

    /** Lowercase hex SHA-256 of the bytes. The release check pins these values. */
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

    val INDEX: PanelAsset = load("/index.html", "panel/index.html", "text/html; charset=utf-8")
    val STYLE: PanelAsset = load("/panel.css", "panel/panel.css", "text/css; charset=utf-8")
    val SCRIPT: PanelAsset = load("/panel.js", "panel/panel.js", "text/javascript; charset=utf-8")

    val all: List<PanelAsset> = listOf(INDEX, STYLE, SCRIPT)

    fun byPath(path: String): PanelAsset? = all.firstOrNull { it.path == path }

    private fun load(path: String, resource: String, contentType: String): PanelAsset {
        val stream = PanelAssets::class.java.getResourceAsStream("/$resource")
            ?: throw IllegalStateException("Missing panel asset $resource")
        val bytes = stream.use { it.readNBytes(MAX_ASSET_BYTES + 1) }
        check(bytes.isNotEmpty() && bytes.size <= MAX_ASSET_BYTES) { "Bad size of panel asset $resource" }
        return PanelAsset(path, contentType, bytes)
    }
}
