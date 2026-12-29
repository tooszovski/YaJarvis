package local.yajarvis.credential.vault.platform

import android.content.Context
import java.io.File
import java.security.SecureRandom
import local.yajarvis.credential.vault.CredentialVault
import local.yajarvis.remote.MonotonicClock

/**
 * Composition of the vault on Android (YJ-172, YJ-185). For the future connected variant only: no app module calls it
 * yet, and the runtime gate `VAULT` (YJ-111 D6) stays false until the API 30 proof (T3, G3).
 *
 * - Records: `noBackupFilesDir/yajarvis-credential-vault/`, app-private and excluded from backup by the platform.
 * - Keys: the platform key store, one key for each slot and generation ([AndroidKeystoreSlotCipher]).
 * - Stage serials: a random base for each process, so that a stage ID never repeats across a restart (C2 review L3).
 *
 * One vault for each process (YJ-180 M1): [create] makes the vault once and gives the same instance to each later
 * call with the same directory and the same clock. A call with another directory (by canonical path) or another
 * clock instance throws [VaultBindingConflict] and makes nothing: two vaults would each trust their own floor in RAM.
 * One process for the directory stays a rule of the app (no second process uses this module).
 *
 * Call [create] from the `state-writer` thread (YJ-111 F7).
 */
object AndroidCredentialVault {
    const val DIRECTORY = "yajarvis-credential-vault"

    private val binding = VaultBinding()

    /**
     * The vault of this process. Throws [VaultBindingConflict] for a contradictory call, an I/O error when the
     * canonical path of the directory cannot be found, and [VaultDirectoryUnavailable] when the directory cannot be
     * made or its entry cannot be synced (YJ-194). None of them makes a vault; a later call tries again.
     */
    fun create(context: Context, clock: MonotonicClock): CredentialVault {
        val directory = File(context.noBackupFilesDir, DIRECTORY).canonicalFile
        return binding.bind(directory.path, clock) {
            // Non-negative and far from Long.MAX_VALUE, so that the serial never overflows in one process.
            val serialBase = SecureRandom().nextLong() ushr 2
            CredentialVault(AndroidDurableFiles.prepare(directory), AndroidKeystoreSlotCipher(), clock, serialBase)
        }
    }
}

/** A second vault was asked for with another directory or another clock. No message with a path or a value. */
class VaultBindingConflict internal constructor() : IllegalStateException("credential vault already bound")

/**
 * The one-vault rule of a process, without Android types, so a host test can check it. Thread-safe.
 *
 * - The first [bind] makes the vault with [make] and keeps it with its directory and clock.
 * - A later [bind] with the same directory and the same clock instance returns the same vault; [make] does not run.
 * - A later [bind] with another directory or another clock throws [VaultBindingConflict]; [make] does not run.
 * - When [make] throws, nothing is kept, and a later [bind] tries again.
 */
internal class VaultBinding {
    private class Bound(val directory: String, val clock: MonotonicClock, val vault: CredentialVault)

    private val lock = Any()
    private var bound: Bound? = null

    fun bind(directory: String, clock: MonotonicClock, make: () -> CredentialVault): CredentialVault = synchronized(lock) {
        bound?.let { held ->
            if (held.directory != directory || held.clock !== clock) throw VaultBindingConflict()
            return held.vault
        }
        val vault = make()
        bound = Bound(directory, clock, vault)
        vault
    }
}
