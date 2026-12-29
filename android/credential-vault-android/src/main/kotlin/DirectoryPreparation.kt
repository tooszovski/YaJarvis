package local.yajarvis.credential.vault.platform

import java.io.File
import java.io.IOException

/**
 * The directory steps that [DirectoryPreparation] needs (YJ-194). Without Android types, so a host test can drive
 * each failure; the platform steps live in `AndroidDurableFiles`.
 */
internal interface DirectorySteps {
    /** True when [directory] exists and is a directory. */
    fun isDirectory(directory: File): Boolean

    /** Creates [directory] in its parent. True only when this call created it. */
    fun create(directory: File): Boolean

    /** `fsync(2)` on [directory]. True only when the sync succeeded. */
    fun sync(directory: File): Boolean
}

/**
 * The vault directory cannot be confirmed: it is missing and cannot be made, or the sync of its parent failed. No
 * message and no path. The composition makes no vault; a later call tries again.
 */
class VaultDirectoryUnavailable internal constructor() : IOException()

/**
 * Accepts the vault directory only after its entry in the parent is durable (YJ-194).
 *
 * 1. When the directory is missing, create it. A failed create is accepted only when the directory now exists.
 * 2. Sync the parent directory, ALSO for a directory that already existed: an earlier process may have died after
 *    the create and before the sync, so its entry can be visible and not durable.
 * 3. Accept only after a successful sync. Each other result throws [VaultDirectoryUnavailable] (fail closed): no
 *    record write can then report DURABLE under a directory entry that was never synced.
 */
internal object DirectoryPreparation {
    fun prepare(directory: File, steps: DirectorySteps) {
        val parent = directory.parentFile ?: throw VaultDirectoryUnavailable()
        if (!steps.isDirectory(directory) && !steps.create(directory) && !steps.isDirectory(directory)) {
            throw VaultDirectoryUnavailable()
        }
        if (!steps.sync(parent)) throw VaultDirectoryUnavailable()
    }
}
