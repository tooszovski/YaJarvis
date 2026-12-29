package local.yajarvis.kotlin.app

import androidx.compose.runtime.Composable
import local.yajarvis.settings.DisplayPreferences

/*
 * YJ-181 / C6: the remote seam of the offline build (the default build, without -Pyajarvis.connected). This build has
 * no remote runtime, no connected dependency and no INTERNET permission. It never enters and never gets busy, so
 * every admission of MainActivity behaves as before. The web panel stays available, as in 0.5.
 */

internal fun remoteFeatures(host: RemoteFeaturesHost): RemoteFeatures = OfflineRemoteFeatures

private object OfflineRemoteFeatures : RemoteFeatures {
    override val busy: Boolean get() = false
    override val blocked: Boolean get() = false
    override val webPanel: Boolean get() = true
    @Composable override fun Content(display: DisplayPreferences, onLeave: () -> Unit) = Unit
    override fun enter(): RemoteEntry = RemoteEntry.UNAVAILABLE_IN_BUILD
    override fun leave(reason: RemoteLeave) = Unit
    override fun close() = Unit
}
