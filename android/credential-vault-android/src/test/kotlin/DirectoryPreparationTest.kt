package local.yajarvis.credential.vault.platform

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * YJ-194: the vault directory is accepted only after a successful sync of its parent, also when it already existed.
 * A host test over scripted [DirectorySteps]: no Android API, no real file, no sync. The platform behaviour of
 * `fsync(2)` on a directory stays for the API 30 proof (YJ-111 T3, G3).
 */
class DirectoryPreparationTest {

    private val parent = File("/data/user/0/app/no_backup")
    private val directory = File(parent, "yajarvis-credential-vault")

    /** Scripted steps: each result is set by the test, and each call is recorded in order. */
    private class ScriptedSteps(
        var exists: Boolean,
        val createResult: Boolean = true,
        val existsAfterFailedCreate: Boolean = false,
        val syncResult: Boolean = true
    ) : DirectorySteps {
        val calls = mutableListOf<String>()

        override fun isDirectory(directory: File): Boolean {
            calls += "isDirectory ${directory.name}"
            return exists
        }

        override fun create(directory: File): Boolean {
            calls += "create ${directory.name}"
            exists = createResult || existsAfterFailedCreate
            return createResult
        }

        override fun sync(directory: File): Boolean {
            calls += "sync ${directory.name}"
            return syncResult
        }
    }

    private fun assertRefused(steps: ScriptedSteps, dir: File = directory) {
        try {
            DirectoryPreparation.prepare(dir, steps)
            fail("accepted an unconfirmed directory: ${steps.calls}")
        } catch (e: VaultDirectoryUnavailable) {
            // No path and no detail leaves through the exception.
            assertNull(e.message)
            assertNull(e.cause)
        }
    }

    @Test
    fun aNewDirectoryIsAcceptedOnlyAfterTheParentIsSynced() {
        val steps = ScriptedSteps(exists = false)
        DirectoryPreparation.prepare(directory, steps)
        assertEquals(listOf("isDirectory yajarvis-credential-vault", "create yajarvis-credential-vault", "sync no_backup"), steps.calls)
    }

    @Test
    fun anExistingDirectoryIsSyncedAgainBeforeItIsAccepted() {
        val steps = ScriptedSteps(exists = true)
        DirectoryPreparation.prepare(directory, steps)
        assertEquals(listOf("isDirectory yajarvis-credential-vault", "sync no_backup"), steps.calls)
    }

    @Test
    fun aFailedSyncOfTheParentFailsClosedForANewDirectory() {
        val steps = ScriptedSteps(exists = false, syncResult = false)
        assertRefused(steps)
        assertEquals(listOf("isDirectory yajarvis-credential-vault", "create yajarvis-credential-vault", "sync no_backup"), steps.calls)
    }

    @Test
    fun aFailedSyncOfTheParentFailsClosedForAnExistingDirectory() {
        // An earlier process may have died after the create and before the sync: the entry is visible, not durable.
        val steps = ScriptedSteps(exists = true, syncResult = false)
        assertRefused(steps)
        assertEquals(listOf("isDirectory yajarvis-credential-vault", "sync no_backup"), steps.calls)
    }

    @Test
    fun aDirectoryThatCannotBeMadeFailsClosedWithoutASync() {
        val steps = ScriptedSteps(exists = false, createResult = false)
        assertRefused(steps)
        assertEquals(
            listOf("isDirectory yajarvis-credential-vault", "create yajarvis-credential-vault", "isDirectory yajarvis-credential-vault"),
            steps.calls
        )
    }

    @Test
    fun aCreateThatLosesARaceIsAcceptedOnlyAfterTheParentIsSynced() {
        val accepted = ScriptedSteps(exists = false, createResult = false, existsAfterFailedCreate = true)
        DirectoryPreparation.prepare(directory, accepted)
        assertEquals("sync no_backup", accepted.calls.last())
        val refused = ScriptedSteps(exists = false, createResult = false, existsAfterFailedCreate = true, syncResult = false)
        assertRefused(refused)
    }

    @Test
    fun aDirectoryWithoutAParentFailsClosedAndTouchesNothing() {
        val steps = ScriptedSteps(exists = true)
        assertRefused(steps, File("yajarvis-credential-vault"))
        assertEquals(emptyList<String>(), steps.calls)
    }
}
