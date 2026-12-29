package local.yajarvis.kotlin.app

import android.content.Context
import android.os.SystemClock
import javax.net.ssl.HttpsURLConnection
import local.yajarvis.connected.session.AudioActivity
import local.yajarvis.connected.session.ConnectedSession
import local.yajarvis.connected.session.LeaseHealth
import local.yajarvis.connected.session.SessionGates
import local.yajarvis.connected.session.SingleThreadRunner
import local.yajarvis.connected.session.VaultCredentialLeases
import local.yajarvis.connected.session.VaultProvisioning
import local.yajarvis.connected.state.ConnectedStateRepository
import local.yajarvis.connected.transport.BoundedTlsTransport
import local.yajarvis.connected.transport.HostnameCheck
import local.yajarvis.connected.transport.PlatformTlsChannels
import local.yajarvis.connected.transport.PollingWatchdog
import local.yajarvis.credential.vault.platform.AndroidCredentialVault
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteBinding

internal fun connectionHostnameCheck(): HostnameCheck {
    val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
    return HostnameCheck { host, session -> verifier.verify(host, session) }
}

internal object ConnectedClock : MonotonicClock {
    override fun nowMillis(): Long = SystemClock.elapsedRealtime()
}

internal class ConnectedComposition private constructor(
    val session: ConnectedSession,
    private val writer: SingleThreadRunner,
    private val remote: SingleThreadRunner
) : AutoCloseable {
    fun closeAfterCleanup(done: (Boolean) -> Unit) {
        session.setListener(null)
        session.shutdown()
        if (!remote.submit(Runnable {
            if (!writer.submit(Runnable { val ok = session.cleanupSucceeded(); writer.close(); done(ok) })) done(false)
        })) done(false)
        remote.close()
    }

    override fun close() = closeAfterCleanup { writer.close() }

    companion object {
        fun create(context: Context, audio: AudioActivity, complete: (ConnectedComposition?) -> Unit) {
            val writer = SingleThreadRunner("connected-state-writer")
            val remote = SingleThreadRunner("connected-remote")
            val queued = writer.submit(Runnable {
                val composition = try {
                    val vault = AndroidCredentialVault.create(context.applicationContext, ConnectedClock)
                    val repository = ConnectedStateRepository(vault)
                    val health = LeaseHealth()
                    val channels = PlatformTlsChannels(connectionHostnameCheck())
                    val transport = BoundedTlsTransport(ConnectedClock,
                        VaultCredentialLeases(vault, repository.credentialStatusSource, health), channels, PollingWatchdog())
                    val session = ConnectedSession(repository, VaultProvisioning(vault), ConnectedClock, writer, remote,
                        SessionGates.CLOSED, RemoteBinding.Connected(transport), audio, health)
                    ConnectedComposition(session, writer, remote)
                } catch (_: Exception) {
                    null
                }
                if (composition == null) {
                    writer.close()
                    remote.close()
                }
                complete(composition)
            })
            if (!queued) {
                writer.close()
                remote.close()
                complete(null)
            }
        }
    }
}
