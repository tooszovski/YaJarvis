package local.yajarvis.credential.vault

import java.util.Collections
import local.yajarvis.connected.state.ConnectedStateRepository
import local.yajarvis.connected.state.InvalidationTarget
import local.yajarvis.connected.state.MutationReceipt
import local.yajarvis.connected.state.MutationRefusal
import local.yajarvis.connected.state.StageId
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.Revocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/* Shared test support of :credential-vault. Every value is synthetic. */

internal val YANDEX = CredentialSlot.YANDEX_SCENARIO_TOKEN
internal val OPENAI_KEY = CredentialSlot.OPENAI_OWNER_KEY
internal val GEMINI_KEY = CredentialSlot.GEMINI_OWNER_KEY
internal val GROK_KEY = CredentialSlot.GROK_OWNER_KEY

internal inline fun <reified T : MutationReceipt> assertReceipt(receipt: MutationReceipt?): T {
    assertTrue("unexpected receipt $receipt", receipt is T)
    return receipt as T
}

internal fun assertRefused(reason: MutationRefusal, receipt: MutationReceipt?) {
    assertEquals(reason, assertReceipt<MutationReceipt.Refused>(receipt).reason)
}

/** The value of a lease as text, for assertions in tests only. */
internal fun CredentialVault.leased(slot: CredentialSlot, generation: Long): String? =
    leaseIfGeneration(slot, generation)?.use { lease ->
        val out = ByteArray(lease.length)
        lease.consumeInto(out, 0)
        String(out, Charsets.US_ASCII)
    }

/**
 * One process: a vault over [disk] and the real repository over the vault. [serialBase] stands for the random
 * serial base of a process. [open] is true for a repository that is opened at once.
 */
internal class VaultProcess(
    val disk: SimulatedDisk = SimulatedDisk(),
    val cipher: SlotCipher = ToyCipher(),
    serialBase: Long = 1_000_000L,
    open: Boolean = true
) {
    @Volatile
    var now = 10_000L
    val clock = MonotonicClock { now }

    /** Each stage buffer that the vault made, for erasure checks (YJ-180 M3). */
    val stageBuffers: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())
    val vault = CredentialVault(disk, cipher, clock, serialBase, CredentialVault.DEFAULT_STAGE_LIFETIME_MILLIS) { size ->
        ByteArray(size).also { stageBuffers += it }
    }
    val repo = ConnectedStateRepository(vault)
    val announced = mutableListOf<String>()
    val openReceipt: MutationReceipt? = if (open) {
        repo.open(
            InvalidationTarget { announced += "scenario"; Revocation.NONE },
            InvalidationTarget { announced += "ai"; Revocation.NONE }
        )
    } else {
        null
    }

    fun stage(slot: CredentialSlot, canary: String): StageId =
        checkNotNull(vault.stage(slot, canary.toCharArray())) { "stage refused" }

    /** Provisioning stages [canary], then the owner commits exactly that stage. */
    fun replace(slot: CredentialSlot, canary: String): MutationReceipt = repo.replaceCredential(stage(slot, canary))

    /**
     * A new process after a process death of this one, in the SAME timeline: it shares the key store with this
     * process. Use it only when this process does nothing more, or when the test wants the shared key store.
     */
    fun afterProcessDeath(serialBase: Long = 2_000_000L) = VaultProcess(disk.afterProcessDeath(), cipher, serialBase)

    /** A new process after a power loss, in the SAME timeline (see [afterProcessDeath]). */
    fun afterPowerLoss(serialBase: Long = 2_000_000L) = VaultProcess(disk.afterPowerLoss(), cipher, serialBase)

    /**
     * A new process after a process death of this one, in an ALTERNATIVE timeline (YJ-194): its own copy of the
     * disk and its own copy of the key store at this moment. What this process or a sibling image does later
     * (make a key, delete a key, write a record) never reaches it, and the reverse.
     */
    fun forkAfterProcessDeath(serialBase: Long = 2_000_000L) =
        VaultProcess(disk.afterProcessDeath(), forkedCipher(), serialBase)

    /** A new process after a power loss, in an ALTERNATIVE timeline (see [forkAfterProcessDeath]). */
    fun forkAfterPowerLoss(serialBase: Long = 2_000_000L) =
        VaultProcess(disk.afterPowerLoss(), forkedCipher(), serialBase)

    private fun forkedCipher(): SlotCipher =
        checkNotNull(cipher as? ForkableCipher) { "this test cipher cannot fork a timeline" }.fork()
}

/** True when each byte of [bytes] is zero. */
internal fun allZero(bytes: ByteArray): Boolean = bytes.all { it.toInt() == 0 }

/**
 * Another [DurableFiles] instance over the same storage as [disk]: what a second `AndroidDurableFiles` over the same
 * directory is. The engine refuses a second vault over one instance, so this is the only way to get two vaults over
 * one storage in a test (YJ-180 M1).
 */
internal fun sameStorage(disk: SimulatedDisk): DurableFiles = object : DurableFiles by disk {}
