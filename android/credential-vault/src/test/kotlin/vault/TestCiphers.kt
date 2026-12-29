package local.yajarvis.credential.vault

import java.util.EnumSet
import java.util.zip.CRC32
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import local.yajarvis.remote.CredentialSlot

/*
 * Test ciphers (YJ-172, YJ-185). Neither one is the platform key store, and neither one claims any protection: they
 * only drive the [SlotCipher] boundary of the vault in host tests. Every key here is a synthetic test value.
 *
 * Both model a key store that survives a process death (the tests give the same instance to the next process), with
 * one key for each slot and generation, no key reuse and [SlotCipher.destroyKeysBelow].
 *
 * One instance is one timeline of the key store. Sequential processes of one timeline share it. Alternative timelines
 * (two restart images of the same moment, or the process that continues after that moment) each get their own
 * [ForkableCipher.fork], so that a key that one timeline makes or deletes never reaches a sibling timeline (YJ-194).
 */

/** A test key store that can copy its state at one moment into an independent timeline. */
internal interface ForkableCipher : SlotCipher {
    /** An independent copy of the key store state (keys and counters) at this moment. Test hooks are not copied. */
    fun fork(): ForkableCipher
}

/**
 * A deterministic toy cipher, NOT cryptography: XOR with a stream that depends on the key, and a 16-byte check made
 * of CRC-32 values over the key, the slot, the AAD, the nonce and the plaintext. It detects each change of the key,
 * the AAD, the nonce, the body or the slot, which is all that the vault logic needs from a test double. Each key is
 * a new number, so a key made again for the same slot and generation is a different key. Nonces are a counter.
 */
internal class ToyCipher : ForkableCipher {
    private var counter = 0L
    private var keyCounter = 0L

    /** The key store: a synthetic key number for each (slot, generation). */
    private val keys = LinkedHashMap<Pair<CredentialSlot, Long>, Long>()

    override fun fork(): ToyCipher = ToyCipher().also { copy ->
        copy.counter = counter
        copy.keyCounter = keyCounter
        copy.keys.putAll(keys)
    }

    /** Slots whose keys are "lost": [open] returns null. */
    val lostKeys: MutableSet<CredentialSlot> = EnumSet.noneOf(CredentialSlot::class.java)

    /** [seal] throws, as a platform key store error would. */
    var sealThrows = false

    /** [open] throws, as a platform key store error would. */
    var openThrows = false

    /** [destroyKeysBelow] throws after it deleted nothing, as a platform key store error would. */
    var destroyThrows = false

    /** [open] returns a plaintext one byte too short (a broken provider). */
    var openWrongSize = false

    /** Runs at the start of each [destroyKeysBelow], with the slot and the bound. */
    var onDestroy: ((CredentialSlot, Long) -> Unit)? = null

    /** Runs at the start of each [open]. */
    var onOpen: (() -> Unit)? = null

    var seals = 0
    var opens = 0

    /** Each [destroyKeysBelow] that deleted: the slot and the bound. */
    val destroyed = mutableListOf<Pair<CredentialSlot, Long>>()

    /** Each plaintext array that [open] returned or erased, for erasure checks. */
    val plaintexts = mutableListOf<ByteArray>()

    /** Each plaintext array that [seal] received, for erasure checks. */
    val sealed = mutableListOf<ByteArray>()

    fun hasKey(slot: CredentialSlot, generation: Long): Boolean = (slot to generation) in keys

    fun keyGenerations(slot: CredentialSlot): List<Long> = keys.keys.filter { it.first == slot }.map { it.second }

    override fun seal(slot: CredentialSlot, generation: Long, aad: ByteArray, plaintext: ByteArray): SealedBox {
        if (sealThrows) throw IllegalStateException("synthetic seal failure")
        // No key reuse: a key of this slot and generation that exists is never used for a second value.
        check((slot to generation) !in keys) { "synthetic key exists" }
        sealed += plaintext
        seals++
        counter++
        keyCounter++
        val key = keyCounter
        keys[slot to generation] = key
        val iv = ByteArray(VaultFormat.IV_BYTES) { (counter ushr (8 * (it % 8))).toByte() }
        val body = ByteArray(plaintext.size + VaultFormat.TAG_BYTES)
        for (i in plaintext.indices) body[i] = (plaintext[i].toInt() xor stream(key, slot, iv, i)).toByte()
        tag(key, slot, aad, iv, plaintext).copyInto(body, plaintext.size)
        return SealedBox(iv, body)
    }

    override fun open(slot: CredentialSlot, generation: Long, aad: ByteArray, iv: ByteArray, body: ByteArray): ByteArray? {
        onOpen?.invoke()
        if (openThrows) throw IllegalStateException("synthetic open failure")
        opens++
        val key = keys[slot to generation] ?: return null
        if (slot in lostKeys || body.size < VaultFormat.TAG_BYTES) return null
        val size = body.size - VaultFormat.TAG_BYTES
        val plaintext = ByteArray(size)
        plaintexts += plaintext
        for (i in 0 until size) plaintext[i] = (body[i].toInt() xor stream(key, slot, iv, i)).toByte()
        val expected = tag(key, slot, aad, iv, plaintext)
        for (i in expected.indices) {
            if (expected[i] != body[size + i]) {
                plaintext.fill(0)
                return null
            }
        }
        if (openWrongSize) {
            val short = plaintext.copyOf(size - 1)
            plaintext.fill(0)
            plaintexts += short
            return short
        }
        return plaintext
    }

    override fun destroyKeysBelow(slot: CredentialSlot, bound: Long) {
        onDestroy?.invoke(slot, bound)
        if (destroyThrows) throw IllegalStateException("synthetic delete failure")
        destroyed += slot to bound
        keys.keys.removeIf { it.first == slot && it.second < bound }
    }

    private fun stream(key: Long, slot: CredentialSlot, iv: ByteArray, i: Int): Int =
        (0x5A + 31 * VaultFormat.code(slot) + 7 * i + 13 * key.toInt() + iv[i % iv.size]) and 0xFF or 0x01

    private fun tag(key: Long, slot: CredentialSlot, aad: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray {
        val out = ByteArray(VaultFormat.TAG_BYTES)
        for (part in 0 until 4) {
            val crc = CRC32()
            crc.update(part)
            for (b in 0 until 8) crc.update((key ushr (8 * b)).toInt())
            crc.update(VaultFormat.code(slot))
            crc.update(aad)
            crc.update(iv)
            crc.update(plaintext)
            val value = crc.value
            for (b in 0 until 4) out[part * 4 + b] = (value ushr (24 - 8 * b)).toByte()
        }
        return out
    }
}

/**
 * Real AES-256-GCM of the host JCE with a synthetic test key for each slot and generation and a counter nonce. Each
 * key that [seal] makes is new (a counter is part of the synthetic key bytes). It shows that the envelope layout
 * works with a real AEAD and that a changed AAD or another key fails the tag. It is not the platform key store.
 */
internal class JceTestCipher : ForkableCipher {
    private var counter = 0L
    private var keyCounter = 0
    private val keys = LinkedHashMap<Pair<CredentialSlot, Long>, SecretKeySpec>()

    override fun fork(): JceTestCipher = JceTestCipher().also { copy ->
        copy.counter = counter
        copy.keyCounter = keyCounter
        copy.keys.putAll(keys)
    }

    override fun seal(slot: CredentialSlot, generation: Long, aad: ByteArray, plaintext: ByteArray): SealedBox {
        check((slot to generation) !in keys) { "synthetic key exists" }
        keyCounter++
        val made = keyCounter
        val key = SecretKeySpec(ByteArray(32) { (it + 16 * VaultFormat.code(slot) + 7 * generation.toInt() + 3 * made).toByte() }, "AES")
        keys[slot to generation] = key
        counter++
        val iv = ByteArray(VaultFormat.IV_BYTES) { (counter ushr (8 * (it % 8))).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return SealedBox(iv, cipher.doFinal(plaintext))
    }

    override fun open(slot: CredentialSlot, generation: Long, aad: ByteArray, iv: ByteArray, body: ByteArray): ByteArray? {
        val key = keys[slot to generation] ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return try {
            cipher.doFinal(body)
        } catch (_: AEADBadTagException) {
            null
        }
    }

    override fun destroyKeysBelow(slot: CredentialSlot, bound: Long) {
        keys.keys.removeIf { it.first == slot && it.second < bound }
    }
}
