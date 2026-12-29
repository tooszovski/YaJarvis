package local.yajarvis.credential.vault.platform

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Collections
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import local.yajarvis.credential.vault.SealedBox
import local.yajarvis.credential.vault.SlotCipher
import local.yajarvis.remote.CredentialSlot

/**
 * [SlotCipher] on the Android Keystore provider (YJ-172, YJ-185, YJ-111 D3): one AES-256-GCM key for each slot AND
 * generation, under the alias `yajarvis.credential-vault.v2.slot<N>.g<generation>`. [seal] creates the key of its
 * generation in the provider and refuses an alias that already exists, so a key never seals a second value. The key
 * is never exported. The provider creates a random 12-byte nonce for each seal (randomized encryption required), and
 * the tag is 128 bits. The value header is the AAD.
 *
 * [destroyKeysBelow] deletes, with `KeyStore.deleteEntry`, only the aliases of this class for one slot with a
 * generation below the bound, and throws when the provider fails or still lists a deleted alias, so the vault reports
 * the cleanup as pending (YJ-194). The vault calls it only after a durable floor (see `CredentialVault`). A deleted key
 * makes its old ciphertext and each `.tmp` remnant of it unreadable for the app through the provider. This is not a
 * claim of physical erasure on the medium or in the secure hardware, and whether the key is hardware-backed on the
 * target device is UNKNOWN until an observation on the device (YJ-111 section 9, item 5).
 *
 * Not set on purpose: user authentication (the speaker has no lock screen flow for it), StrongBox (availability on
 * the target device is unknown), unlocked-device requirement.
 *
 * The plaintext that [open] returns is the only copy that this class makes; the vault erases it. Buffers inside the
 * provider are outside the control of this class.
 */
class AndroidKeystoreSlotCipher internal constructor() : SlotCipher {
    private val lock = Any()

    override fun seal(slot: CredentialSlot, generation: Long, aad: ByteArray, plaintext: ByteArray): SealedBox {
        val key = synchronized(lock) { createKey(slot, generation) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        val body = cipher.doFinal(plaintext)
        val iv = cipher.iv ?: throw IllegalStateException("no nonce")
        return SealedBox(iv.copyOf(), body)
    }

    override fun open(slot: CredentialSlot, generation: Long, aad: ByteArray, iv: ByteArray, body: ByteArray): ByteArray? {
        val key = synchronized(lock) { existingKey(slot, generation) } ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad)
        return try {
            cipher.doFinal(body)
        } catch (_: AEADBadTagException) {
            null
        }
    }

    override fun destroyKeysBelow(slot: CredentialSlot, bound: Long) {
        synchronized(lock) {
            val store = keyStore()
            for (alias in Collections.list(store.aliases())) {
                val generation = generationOf(slot, alias) ?: continue
                if (generation < bound) store.deleteEntry(alias) else continue
                // The provider must confirm the deletion; else the vault keeps the cleanup pending (YJ-194).
                check(!store.containsAlias(alias)) { "key remains" }
            }
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun existingKey(slot: CredentialSlot, generation: Long): SecretKey? =
        keyStore().getKey(alias(slot, generation), null) as? SecretKey

    private fun createKey(slot: CredentialSlot, generation: Long): SecretKey {
        val alias = alias(slot, generation)
        // No key reuse: an existing key of this slot and generation never seals a second value.
        check(!keyStore().containsAlias(alias)) { "key exists" }
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(spec)
        return generator.generateKey()
    }

    internal companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val TAG_BITS = 128
        const val ALIAS_PREFIX = "yajarvis.credential-vault.v2.slot"

        /** A fixed code for each slot; the codes match the record names of the vault. */
        private fun code(slot: CredentialSlot): Int = when (slot) {
            CredentialSlot.YANDEX_SCENARIO_TOKEN -> 1
            CredentialSlot.OPENAI_OWNER_KEY -> 2
            CredentialSlot.GEMINI_OWNER_KEY -> 3
            CredentialSlot.GROK_OWNER_KEY -> 4
        }

        /** The alias of the key of [slot] at [generation]. */
        fun alias(slot: CredentialSlot, generation: Long): String {
            require(generation > 0)
            return ALIAS_PREFIX + code(slot) + ".g" + generation
        }

        /**
         * The generation of [alias] when it is exactly an alias of this class for [slot], or null. Any other alias
         * (another slot, another app scheme, a changed form) is null, so [destroyKeysBelow] never deletes it.
         */
        fun generationOf(slot: CredentialSlot, alias: String): Long? {
            val head = ALIAS_PREFIX + code(slot) + ".g"
            if (!alias.startsWith(head)) return null
            val digits = alias.substring(head.length)
            if (digits.isEmpty() || digits.length > 19 || !digits.all { it in '0'..'9' }) return null
            val generation = digits.toLongOrNull() ?: return null
            return if (generation > 0 && alias(slot, generation) == alias) generation else null
        }
    }
}
