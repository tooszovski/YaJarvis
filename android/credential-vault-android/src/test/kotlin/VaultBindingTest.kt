package local.yajarvis.credential.vault.platform

import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import local.yajarvis.credential.vault.CredentialVault
import local.yajarvis.credential.vault.DurableFiles
import local.yajarvis.credential.vault.ReadResult
import local.yajarvis.credential.vault.SealedBox
import local.yajarvis.credential.vault.SlotCipher
import local.yajarvis.credential.vault.WriteOutcome
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.MonotonicClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * YJ-185 (YJ-180 M1, M2): the one-vault rule of the composition and the key aliases, as host tests. No Android API is
 * called: [VaultBinding] and the alias functions have no Android types. The platform behaviour stays for T3.
 */
class VaultBindingTest {

    /** A vault over inert ports: no record and no key. It is never loaded here. */
    private fun inertVault(): CredentialVault {
        val files = object : DurableFiles {
            override fun read(name: String, maxBytes: Int): ReadResult = ReadResult.Unreadable
            override fun replace(name: String, bytes: ByteArray): WriteOutcome = WriteOutcome.NOT_APPLIED
        }
        val cipher = object : SlotCipher {
            override fun seal(slot: CredentialSlot, generation: Long, aad: ByteArray, plaintext: ByteArray): SealedBox =
                throw IllegalStateException("inert")
            override fun open(slot: CredentialSlot, generation: Long, aad: ByteArray, iv: ByteArray, body: ByteArray): ByteArray? = null
            override fun destroyKeysBelow(slot: CredentialSlot, bound: Long) = Unit
        }
        return CredentialVault(files, cipher, MonotonicClock { 0L }, 1L)
    }

    private val clock = MonotonicClock { 0L }

    @Test
    fun theSameDirectoryAndClockGiveTheSameVaultAndMakeRunsOnce() {
        val binding = VaultBinding()
        val made = AtomicInteger()
        val first = binding.bind("/data/a/yajarvis-credential-vault", clock) { made.incrementAndGet(); inertVault() }
        val second = binding.bind("/data/a/yajarvis-credential-vault", clock) { made.incrementAndGet(); inertVault() }
        assertSame(first, second)
        assertEquals(1, made.get())
    }

    @Test
    fun anotherDirectoryOrAnotherClockFailsClosedAndMakesNothing() {
        val binding = VaultBinding()
        val made = AtomicInteger()
        val vault = binding.bind("/data/a/yajarvis-credential-vault", clock) { made.incrementAndGet(); inertVault() }
        for ((directory, otherClock) in listOf(
            "/data/b/yajarvis-credential-vault" to clock,
            "/data/a/yajarvis-credential-vault/" to clock,
            "/data/a/yajarvis-credential-vault" to MonotonicClock { 0L }
        )) {
            try {
                binding.bind(directory, otherClock) { made.incrementAndGet(); inertVault() }
                fail("contradictory bind: $directory")
            } catch (e: VaultBindingConflict) {
                assertEquals("credential vault already bound", e.message)
            }
        }
        assertEquals(1, made.get())
        // The first vault stays bound.
        assertSame(vault, binding.bind("/data/a/yajarvis-credential-vault", clock) { inertVault() })
    }

    @Test
    fun aFailedMakeKeepsNothingAndALaterBindTriesAgain() {
        val binding = VaultBinding()
        try {
            binding.bind("/data/a/yajarvis-credential-vault", clock) { throw IllegalStateException("synthetic") }
            fail("make failed")
        } catch (_: IllegalStateException) {
            // Expected.
        }
        val vault = binding.bind("/data/b/yajarvis-credential-vault", clock) { inertVault() }
        assertSame(vault, binding.bind("/data/b/yajarvis-credential-vault", clock) { inertVault() })
    }

    @Test(timeout = 30_000)
    fun concurrentBindsMakeOneVault() {
        val binding = VaultBinding()
        val made = AtomicInteger()
        val threads = 8
        val barrier = CyclicBarrier(threads)
        val results = Collections.synchronizedList(mutableListOf<CredentialVault>())
        val workers = List(threads) {
            Thread {
                barrier.await(10, TimeUnit.SECONDS)
                results += binding.bind("/data/a/yajarvis-credential-vault", clock) { made.incrementAndGet(); inertVault() }
            }
        }
        workers.forEach { it.start() }
        workers.forEach { it.join(20_000) }
        assertEquals(threads, results.size)
        assertEquals(1, made.get())
        assertTrue(results.all { it === results[0] })
    }

    @Test
    fun eachAliasNamesOneSlotAndOneGenerationAndOnlyThoseParse() {
        val slot = CredentialSlot.OPENAI_OWNER_KEY
        assertEquals("yajarvis.credential-vault.v2.slot2.g7", AndroidKeystoreSlotCipher.alias(slot, 7))
        for (generation in listOf(1L, 7L, 1_000_000_007L, Long.MAX_VALUE)) {
            assertEquals(generation, AndroidKeystoreSlotCipher.generationOf(slot, AndroidKeystoreSlotCipher.alias(slot, generation)))
        }
        val refused = listOf(
            "yajarvis.credential-vault.v2.slot3.g7", // another slot
            "yajarvis.credential-vault.v2.slot2.g", // no generation
            "yajarvis.credential-vault.v2.slot2.g07", // not the exact form
            "yajarvis.credential-vault.v2.slot2.g0", // generation 0 has no value
            "yajarvis.credential-vault.v2.slot2.g-1",
            "yajarvis.credential-vault.v2.slot2.g7.x",
            "yajarvis.credential-vault.v2.slot2.g99999999999999999999", // above Long.MAX_VALUE
            "yajarvis.credential-vault.slot2.v1", // the earlier fixed alias
            "other.app.key"
        )
        for (alias in refused) assertNull(alias, AndroidKeystoreSlotCipher.generationOf(slot, alias))
        // The prefix of slot 1 is never read as a prefix of slot 1x.
        assertNull(AndroidKeystoreSlotCipher.generationOf(CredentialSlot.YANDEX_SCENARIO_TOKEN, "yajarvis.credential-vault.v2.slot12.g3"))
        try {
            AndroidKeystoreSlotCipher.alias(slot, 0)
            fail("generation 0")
        } catch (_: IllegalArgumentException) {
            // Expected.
        }
    }
}
