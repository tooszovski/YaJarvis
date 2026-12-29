package local.yajarvis.credential.vault

import java.util.zip.CRC32
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-172: the byte layout of the vault records. The golden bytes pin every field; the CRC is checked against an
 * independent CRC-32 of the test.
 */
class VaultFormatTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun crc(bytes: ByteArray, length: Int): ByteArray {
        val crc = CRC32()
        crc.update(bytes, 0, length)
        val v = crc.value
        return bytes((v ushr 24).toInt() and 0xFF, (v ushr 16).toInt() and 0xFF, (v ushr 8).toInt() and 0xFF, v.toInt() and 0xFF)
    }

    /** Sets a new CRC, so that a test can change a field and reach the next check. */
    private fun recrc(record: ByteArray): ByteArray {
        val out = record.copyOf()
        crc(out, out.size - 4).copyInto(out, out.size - 4)
        return out
    }

    @Test
    fun theFenceRecordHasTheGoldenLayout() {
        val record = VaultFormat.encodeFence(CredentialSlot.GEMINI_OWNER_KEY, 0x0102030405060708L)
        val head = bytes(
            0x59, 0x4A, 0x46, 0x31, // "YJF1"
            0x01, // schema
            0x03, // slot code of GEMINI_OWNER_KEY
            0x00, 0x00,
            0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08 // floor
        )
        assertArrayEquals(head + crc(head, head.size), record)
        assertEquals(0x0102030405060708L, VaultFormat.decodeFence(CredentialSlot.GEMINI_OWNER_KEY, record))
    }

    @Test
    fun theReadyRecordHasTheGoldenLayout() {
        val head = bytes(0x59, 0x4A, 0x52, 0x31, 0x01, 0x00, 0x00, 0x00)
        assertArrayEquals(head + crc(head, head.size), VaultFormat.encodeReady())
    }

    @Test
    fun aTombstoneHasTheGoldenLayout() {
        val header = VaultFormat.header(CredentialSlot.YANDEX_SCENARIO_TOKEN, CredentialStatus.REJECTED, 2, 0, 0)
        val expected = bytes(
            0x59, 0x4A, 0x56, 0x31, // "YJV1"
            0x01, // schema
            0x01, // slot code of YANDEX_SCENARIO_TOKEN
            0x03, // REJECTED
            0x00, // no iv
            0, 0, 0, 0, 0, 0, 0, 2, // generation
            0, 0, 0, 0 // no body
        )
        assertArrayEquals(expected, header)
        val record = VaultFormat.encodeValue(header, ByteArray(0), ByteArray(0))
        assertArrayEquals(expected + crc(expected, expected.size), record)
        val decoded = VaultFormat.decodeValue(CredentialSlot.YANDEX_SCENARIO_TOKEN, record)!!
        assertEquals(CredentialStatus.REJECTED, decoded.status)
        assertEquals(2L, decoded.generation)
    }

    @Test
    fun aValueRecordHasTheGoldenLayout() {
        val iv = ByteArray(12) { (0xA0 + it).toByte() }
        val body = ByteArray(1 + 16) { (0x10 + it).toByte() }
        val header = VaultFormat.header(CredentialSlot.GROK_OWNER_KEY, CredentialStatus.CONFIGURED_UNVERIFIED, 7, 12, 17)
        val expectedHeader = bytes(0x59, 0x4A, 0x56, 0x31, 0x01, 0x04, 0x01, 0x0C, 0, 0, 0, 0, 0, 0, 0, 7, 0, 0, 0, 17)
        assertArrayEquals(expectedHeader, header)
        val record = VaultFormat.encodeValue(header, iv, body)
        val content = expectedHeader + iv + body
        assertArrayEquals(content + crc(content, content.size), record)
        val decoded = VaultFormat.decodeValue(CredentialSlot.GROK_OWNER_KEY, record)!!
        assertArrayEquals(expectedHeader, decoded.header)
        assertArrayEquals(iv, decoded.iv)
        assertArrayEquals(body, decoded.body)
    }

    @Test
    fun eachDamagedByteOfARecordIsRefused() {
        val fence = VaultFormat.encodeFence(CredentialSlot.OPENAI_OWNER_KEY, 9)
        for (i in fence.indices) {
            val damaged = fence.copyOf().also { it[i] = (it[i].toInt() xor 0x40).toByte() }
            assertNull("fence byte $i", VaultFormat.decodeFence(CredentialSlot.OPENAI_OWNER_KEY, damaged))
        }
        val value = VaultFormat.encodeValue(
            VaultFormat.header(CredentialSlot.OPENAI_OWNER_KEY, CredentialStatus.CONFIGURED_UNVERIFIED, 3, 12, 20),
            ByteArray(12), ByteArray(20)
        )
        for (i in value.indices) {
            val damaged = value.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            assertNull("value byte $i", VaultFormat.decodeValue(CredentialSlot.OPENAI_OWNER_KEY, damaged))
        }
        // A truncated record and a record of another slot are refused.
        assertNull(VaultFormat.decodeFence(CredentialSlot.OPENAI_OWNER_KEY, fence.copyOf(fence.size - 1)))
        assertNull(VaultFormat.decodeFence(CredentialSlot.GROK_OWNER_KEY, fence))
        assertNull(VaultFormat.decodeValue(CredentialSlot.GROK_OWNER_KEY, value))
        assertNull(VaultFormat.decodeValue(CredentialSlot.OPENAI_OWNER_KEY, value.copyOf(value.size - 1)))
    }

    @Test
    fun aRecordWithAValidCrcButAnInvalidShapeIsRefused() {
        val slot = CredentialSlot.OPENAI_OWNER_KEY
        val good = VaultFormat.encodeValue(
            VaultFormat.header(slot, CredentialStatus.CONFIGURED_UNVERIFIED, 3, 12, 17), ByteArray(12), ByteArray(17)
        )
        // An unknown status code.
        assertNull(VaultFormat.decodeValue(slot, recrc(good.copyOf().also { it[6] = 9 })))
        // The stored status STORAGE_UNAVAILABLE does not exist.
        assertNull(VaultFormat.decodeValue(slot, recrc(good.copyOf().also { it[6] = 0 })))
        // Another schema.
        assertNull(VaultFormat.decodeValue(slot, recrc(good.copyOf().also { it[4] = 2 })))
        // Generation 0 and a negative generation.
        assertNull(VaultFormat.decodeValue(slot, recrc(good.copyOf().also { for (i in 8..15) it[i] = 0 })))
        assertNull(VaultFormat.decodeValue(slot, recrc(good.copyOf().also { it[8] = 0x80.toByte() })))
        // A tombstone status with a body.
        assertNull(VaultFormat.decodeValue(slot, recrc(good.copyOf().also { it[6] = 2 })))
        // An iv of the wrong length.
        val shortIv = VaultFormat.encodeValue(
            VaultFormat.header(slot, CredentialStatus.CONFIGURED_UNVERIFIED, 3, 8, 17), ByteArray(8), ByteArray(17)
        )
        assertNull(VaultFormat.decodeValue(slot, shortIv))
        // A body with no value byte (tag only) and a body above the limit.
        val empty = VaultFormat.encodeValue(
            VaultFormat.header(slot, CredentialStatus.CONFIGURED_UNVERIFIED, 3, 12, 16), ByteArray(12), ByteArray(16)
        )
        assertNull(VaultFormat.decodeValue(slot, empty))
        val big = VaultFormat.encodeValue(
            VaultFormat.header(slot, CredentialStatus.CONFIGURED_UNVERIFIED, 3, 12, 4096 + 17), ByteArray(12), ByteArray(4096 + 17)
        )
        assertNull(VaultFormat.decodeValue(slot, big))
        // A negative fence floor.
        val fence = VaultFormat.encodeFence(slot, 1).also { it[8] = 0x80.toByte() }
        assertNull(VaultFormat.decodeFence(slot, recrc(fence)))
    }

    @Test
    fun theLargestValueFitsTheRecordLimit() {
        val slot = CredentialSlot.GEMINI_OWNER_KEY
        val max = VaultFormat.MAX_SECRET + VaultFormat.TAG_BYTES
        val record = VaultFormat.encodeValue(
            VaultFormat.header(slot, CredentialStatus.CONFIGURED_UNVERIFIED, 1, 12, max), ByteArray(12), ByteArray(max)
        )
        assertEquals(20 + 12 + 4096 + 16 + 4, record.size)
        assertNotNull(VaultFormat.decodeValue(slot, record))
        assertTrue(record.size <= VaultFormat.MAX_RECORD_BYTES)
    }

    @Test
    fun aChangedHeaderFailsTheRealGcmTagAlthoughTheCrcIsValid() {
        val cipher = JceTestCipher()
        val slot = CredentialSlot.OPENAI_OWNER_KEY
        val secret = "synthetic-value-1".toByteArray(Charsets.US_ASCII)
        val header = VaultFormat.header(slot, CredentialStatus.CONFIGURED_UNVERIFIED, 5, 12, secret.size + 16)
        val box = cipher.seal(slot, 5, header, secret)
        val record = VaultFormat.encodeValue(header, box.iv, box.body)
        val good = VaultFormat.decodeValue(slot, record)!!
        assertArrayEquals(secret, cipher.open(slot, 5, good.header, good.iv, good.body))
        // Keys of other slots and generations exist, so each check below is a real tag failure, not a missing key.
        for ((otherSlot, generation) in listOf(slot to 6L, CredentialSlot.GEMINI_OWNER_KEY to 5L, CredentialSlot.GROK_OWNER_KEY to 5L)) {
            cipher.seal(otherSlot, generation, VaultFormat.header(otherSlot, CredentialStatus.CONFIGURED_UNVERIFIED, generation, 12, 17), ByteArray(1) { 0x41 })
        }

        // Another generation in the header: the AAD differs, so the tag fails under the key of 5.
        val otherGeneration = recrc(record.copyOf().also { it[15] = 6 })
        val e1 = VaultFormat.decodeValue(slot, otherGeneration)!!
        assertNull(cipher.open(slot, 5, e1.header, e1.iv, e1.body))
        // The same record under the key of generation 6 (YJ-185): another key.
        assertNull(cipher.open(slot, 6, good.header, good.iv, good.body))
        assertNull(cipher.open(slot, 6, e1.header, e1.iv, e1.body))
        // Another slot code, opened as that slot: another key and another AAD.
        val otherSlot = recrc(record.copyOf().also { it[5] = 3 })
        val e2 = VaultFormat.decodeValue(CredentialSlot.GEMINI_OWNER_KEY, otherSlot)!!
        assertNull(cipher.open(CredentialSlot.GEMINI_OWNER_KEY, 5, e2.header, e2.iv, e2.body))
        // The same ciphertext under the key of another slot.
        assertNull(cipher.open(CredentialSlot.GROK_OWNER_KEY, 5, good.header, good.iv, good.body))
        // A deleted key opens nothing.
        cipher.destroyKeysBelow(slot, 6)
        assertNull(cipher.open(slot, 5, good.header, good.iv, good.body))
    }
}
