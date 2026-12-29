package local.yajarvis.kotlin.app

/*
 * YJ-181 / C6: the remote seam of the connected build (only with -Pyajarvis.connected=true). Closed at compile time:
 * no runtime, no transport, no vault, no credential and no request exists in this build yet. [enter] checks the
 * lifecycle and the Activity admission and then answers UNAVAILABLE_IN_BUILD; it never answers ENTERED, so busy
 * stays false (app/panel_gate.py refuses RemoteEntry.ENTERED in src/connected).
 *
 * The web panel is refused in this build (architecture F10): the INTERNET permission no longer backs the WebView
 * network block, so only the native settings stay.
 *
 * C7 replaces this stub with ConnectedComposition behind RuntimeGates. See RemoteFeatures.kt for the planned wiring.
 */

internal fun remoteFeatures(host: RemoteFeaturesHost): RemoteFeatures = ConnectedRemoteFeatures(host)

private class ConnectedRemoteFeatures(private val host: RemoteFeaturesHost) : RemoteFeatures {
    private var closed = false

    override val busy: Boolean get() = false
    override val blocked: Boolean get() = false
    override val webPanel: Boolean get() = false

    override fun enter(): RemoteEntry = when {
        closed -> RemoteEntry.CLOSED
        !host.remoteAdmitted() -> RemoteEntry.NOT_ADMITTED
        else -> RemoteEntry.UNAVAILABLE_IN_BUILD
    }

    override fun leave(reason: RemoteLeave) = Unit

    override fun close() {
        closed = true
    }
}
