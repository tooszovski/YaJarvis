package local.yajarvis.audio

import android.content.Context
import android.content.res.AssetManager
import java.io.FileNotFoundException
import java.io.InputStream
import local.yajarvis.voice.PhraseBankBackend
import local.yajarvis.voice.ReplyAudioBackend
import local.yajarvis.voice.ReplyBank
import local.yajarvis.voice.ReplyClipSource

/**
 * Reads the fixed reply bank (YJ-162) from the APK assets of this module, `reply-bank/<id>.pcm`, as a stream. Only
 * that directory: no file path, no external storage, no download. [PhraseBankBackend] checks each length and digest
 * against the pinned registry before any sample reaches a player. The application asset manager stays open: the
 * process owns it, so this class never closes it.
 */
class AssetReplyClipSource(private val assets: AssetManager) : ReplyClipSource {
    override fun open(path: String): InputStream? {
        if (!PATH.matches(path)) return null
        return try {
            assets.open(path, AssetManager.ACCESS_STREAMING)
        } catch (_: FileNotFoundException) {
            null
        }
    }

    private companion object {
        val PATH = Regex("${ReplyBank.ASSET_DIR}/[a-z0-9]+(-[a-z0-9]+)*\\.pcm")
    }
}

/** The integration factory of the reply bank backend for `ReplyAudioRunner`. */
object ReplyBankAudio {
    fun backend(context: Context): ReplyAudioBackend =
        PhraseBankBackend(AssetReplyClipSource(context.applicationContext.assets))
}
