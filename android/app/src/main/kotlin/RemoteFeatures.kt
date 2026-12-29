package local.yajarvis.kotlin.app

import android.content.Context
import androidx.compose.runtime.Composable
import local.yajarvis.settings.DisplayPreferences

/*
 * YJ-181 / C6: the one seam between MainActivity and the remote features of the connected 0.6 plan (architecture D4).
 *
 * - One implementation per build, selected at compile time by the source set: src/offline in the default build and
 *   src/connected only with -Pyajarvis.connected=true. Each source set declares `remoteFeatures(host)` once.
 *   Nothing reads a build flag, an intent, a preference or a debug setting at runtime.
 * - Main thread only. MainActivity creates one instance before its Session and owns its lifecycle.
 * - Nothing starts by itself: only [RemoteFeatures.enter], from an explicit tap on the idle command screen, can make
 *   it busy. No service, no receiver, no alarm and no work after the Activity leaves the screen.
 * - MainActivity calls [RemoteFeatures.leave] in the callbacks that close the settings (window focus loss, pause,
 *   stop) and [RemoteFeatures.close] at destroy and at the process close.
 * - While [RemoteFeatures.busy], every local admission of MainActivity refuses: voice and typed commands, the audio
 *   screen, the background probe, the foreground wake check and the settings. The audio state machines of :domain
 *   do not change.
 *
 * In C6 neither implementation can enter: offline answers UNAVAILABLE_IN_BUILD, and the connected stub is closed at
 * compile time (app/panel_gate.py refuses RemoteEntry.ENTERED in src/connected).
 *
 * Planned wiring, not in this change:
 * - C7: src/connected composes the runtime behind RuntimeGates (all false) from the reviewed modules credential-vault,
 *   credential-vault-android (C3) and connected-transport (C4), added only as connectedImplementation. It reports
 *   each change of busy or blocked through [RemoteFeaturesHost.remoteChanged]. A cleanup that it cannot confirm in
 *   2 s sets blocked: busy then ends, the local features continue, and remote stays closed until the process ends.
 * - C8: the native connected screens (credential entry, Yandex scenarios, external AI) in this FLAG_SECURE window,
 *   shown by MainActivity while busy, with Back as RemoteLeave.BACK. The panel gate rule for ENTERED changes there.
 */

/** The remote features of this build. See the file comment for the contract. */
internal interface RemoteFeatures {
    /** An entered remote operation, or its cleanup, is not finished yet. Local admissions refuse while it holds. */
    val busy: Boolean

    /** A remote cleanup was not confirmed in time. Remote stays closed until the process ends; local work continues. */
    val blocked: Boolean

    /** This build may open the local web panel. False in the connected build (F10): native settings stay. */
    val webPanel: Boolean

    @Composable fun Content(display: DisplayPreferences, onLeave: () -> Unit)

    /** One explicit owner tap. Checks [RemoteFeaturesHost.remoteAdmitted] itself; a refusal changes nothing. */
    fun enter(): RemoteEntry

    /** Ends the remote operation and drops its transient state. Idempotent; never starts anything. */
    fun leave(reason: RemoteLeave)

    /** Terminal for this Activity instance: leaves, and every later [enter] answers [RemoteEntry.CLOSED]. */
    fun close()
}

/** What the Activity gives to the remote features. Both calls run on the main thread. */
internal interface RemoteFeaturesHost {
    val context: Context
    /** The idle, visible, focused command screen with the settings admission: the only place of a remote entry. */
    fun remoteAdmitted(): Boolean

    /** [RemoteFeatures.busy] or [RemoteFeatures.blocked] changed. The Activity reads its admissions again. */
    fun remoteChanged()
}

internal enum class RemoteEntry { ENTERED, NOT_ADMITTED, UNAVAILABLE_IN_BUILD, BLOCKED, CLOSED }

internal enum class RemoteLeave { BACK, USER, WINDOW, PAUSE, BACKGROUND }
