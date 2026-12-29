package local.yajarvis.credential.vault

import java.util.zip.CRC32
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialStatus

/**
 * The byte layout of the vault records (YJ-172). All integers are big-endian. Each record ends with a CRC-32 of all
 * bytes before it; the CRC finds damage, it is not a security check. Integrity of a value comes from the GCM tag,
 * which also covers the value header as AAD.
 *
 * Fence record `slot<N>.fence` (20 bytes), the durable floor of one slot, separate from the value:
 * `magic "YJF1" (4) | schema (1) | slot code (1) | 0 (2) | floor generation (8) | crc (4)`.
 *
 * Value record `slot<N>.value`, the envelope:
 * `magic "YJV1" (4) | schema (1) | slot code (1) | status code (1) | iv length (1) | generation (8) |
 *  body length (4) | iv | body (ciphertext and tag) | crc (4)`.
 * The first 20 bytes are the header and the AAD. A tombstone (MISSING or REJECTED) has no iv and no body.
 *
 * Ready record `vault.ready` (12 bytes), written once after the first fence records:
 * `magic "YJR1" (4) | schema (1) | 0 (3) | crc (4)`.
 */
internal object VaultFormat {
    const val SCHEMA = 1
    const val MAX_RECORD_BYTES = 8 * 1024
    const val MIN_SECRET = 1
    const val MAX_SECRET = 4096
    const val IV_BYTES = 12
    const val TAG_BYTES = 16
    const val HEADER_BYTES = 20
    const val FENCE_BYTES = 20
    const val READY_BYTES = 12
    const val READY = "vault.ready"

    private const val VALUE_MAGIC = 0x594A5631
    private const val FENCE_MAGIC = 0x594A4631
    private const val READY_MAGIC = 0x594A5231
    private const val CRC_BYTES = 4

    /** A fixed code for each slot. It never follows the enum order, so a new slot never moves an old record. */
    fun code(slot: CredentialSlot): Int = when (slot) {
        CredentialSlot.YANDEX_SCENARIO_TOKEN -> 1
        CredentialSlot.OPENAI_OWNER_KEY -> 2
        CredentialSlot.GEMINI_OWNER_KEY -> 3
        CredentialSlot.GROK_OWNER_KEY -> 4
    }

    fun fenceName(slot: CredentialSlot) = "slot${code(slot)}.fence"

    fun valueName(slot: CredentialSlot) = "slot${code(slot)}.value"

    /** Only these names reach [DurableFiles]. */
    fun names(): Set<String> = CredentialSlot.entries.flatMap { listOf(fenceName(it), valueName(it)) }.toSet() + READY

    // Fence record.

    fun encodeFence(slot: CredentialSlot, generation: Long): ByteArray {
        require(generation >= 0)
        val out = ByteArray(FENCE_BYTES)
        putInt(out, 0, FENCE_MAGIC)
        out[4] = SCHEMA.toByte()
        out[5] = code(slot).toByte()
        putLong(out, 8, generation)
        putCrc(out)
        return out
    }

    /** The floor of a valid fence record of [slot], or null for any damage or mismatch. */
    fun decodeFence(slot: CredentialSlot, bytes: ByteArray): Long? {
        if (bytes.size != FENCE_BYTES || !crcMatches(bytes)) return null
        if (getInt(bytes, 0) != FENCE_MAGIC || bytes[4].toInt() != SCHEMA || bytes[5].toInt() != code(slot)) return null
        if (bytes[6].toInt() != 0 || bytes[7].toInt() != 0) return null
        val generation = getLong(bytes, 8)
        return if (generation < 0) null else generation
    }

    // Ready record.

    fun encodeReady(): ByteArray {
        val out = ByteArray(READY_BYTES)
        putInt(out, 0, READY_MAGIC)
        out[4] = SCHEMA.toByte()
        putCrc(out)
        return out
    }

    fun isReady(bytes: ByteArray): Boolean =
        bytes.size == READY_BYTES && crcMatches(bytes) && getInt(bytes, 0) == READY_MAGIC &&
            bytes[4].toInt() == SCHEMA && bytes[5].toInt() == 0 && bytes[6].toInt() == 0 && bytes[7].toInt() == 0

    // Value record.

    /** The 20-byte header of a value record. It is also the AAD of the ciphertext. */
    fun header(slot: CredentialSlot, status: CredentialStatus, generation: Long, ivBytes: Int, bodyBytes: Int): ByteArray {
        require(generation > 0 && ivBytes in 0..255 && bodyBytes >= 0)
        val out = ByteArray(HEADER_BYTES)
        putInt(out, 0, VALUE_MAGIC)
        out[4] = SCHEMA.toByte()
        out[5] = code(slot).toByte()
        out[6] = statusCode(status).toByte()
        out[7] = ivBytes.toByte()
        putLong(out, 8, generation)
        putInt(out, 16, bodyBytes)
        return out
    }

    fun encodeValue(header: ByteArray, iv: ByteArray, body: ByteArray): ByteArray {
        val out = ByteArray(HEADER_BYTES + iv.size + body.size + CRC_BYTES)
        header.copyInto(out, 0)
        iv.copyInto(out, HEADER_BYTES)
        body.copyInto(out, HEADER_BYTES + iv.size)
        putCrc(out)
        return out
    }

    /** A valid value record of [slot], or null for any damage, mismatch or size outside the limits. */
    fun decodeValue(slot: CredentialSlot, bytes: ByteArray): Envelope? {
        if (bytes.size < HEADER_BYTES + CRC_BYTES || bytes.size > MAX_RECORD_BYTES || !crcMatches(bytes)) return null
        if (getInt(bytes, 0) != VALUE_MAGIC || bytes[4].toInt() != SCHEMA || bytes[5].toInt() != code(slot)) return null
        val status = statusOf(bytes[6].toInt()) ?: return null
        val ivBytes = bytes[7].toInt() and 0xFF
        val generation = getLong(bytes, 8)
        val bodyBytes = getInt(bytes, 16)
        if (generation <= 0 || bodyBytes < 0) return null
        if (bytes.size.toLong() != HEADER_BYTES.toLong() + ivBytes + bodyBytes + CRC_BYTES) return null
        val shapeOk = if (status == CredentialStatus.CONFIGURED_UNVERIFIED) {
            ivBytes == IV_BYTES && bodyBytes in (MIN_SECRET + TAG_BYTES)..(MAX_SECRET + TAG_BYTES)
        } else {
            ivBytes == 0 && bodyBytes == 0
        }
        if (!shapeOk) return null
        return Envelope(
            status,
            generation,
            bytes.copyOfRange(0, HEADER_BYTES),
            bytes.copyOfRange(HEADER_BYTES, HEADER_BYTES + ivBytes),
            bytes.copyOfRange(HEADER_BYTES + ivBytes, HEADER_BYTES + ivBytes + bodyBytes)
        )
    }

    /** The stored statuses. STORAGE_UNAVAILABLE is never stored: it is what the vault reports for damage. */
    fun statusCode(status: CredentialStatus): Int = when (status) {
        CredentialStatus.CONFIGURED_UNVERIFIED -> 1
        CredentialStatus.MISSING -> 2
        CredentialStatus.REJECTED -> 3
        CredentialStatus.STORAGE_UNAVAILABLE -> throw IllegalArgumentException("not a stored status")
    }

    private fun statusOf(code: Int): CredentialStatus? = when (code) {
        1 -> CredentialStatus.CONFIGURED_UNVERIFIED
        2 -> CredentialStatus.MISSING
        3 -> CredentialStatus.REJECTED
        else -> null
    }

    // Integers and CRC.

    private fun putInt(out: ByteArray, at: Int, value: Int) {
        for (i in 0 until 4) out[at + i] = (value ushr (24 - 8 * i)).toByte()
    }

    private fun putLong(out: ByteArray, at: Int, value: Long) {
        for (i in 0 until 8) out[at + i] = (value ushr (56 - 8 * i)).toByte()
    }

    private fun getInt(bytes: ByteArray, at: Int): Int {
        var value = 0
        for (i in 0 until 4) value = (value shl 8) or (bytes[at + i].toInt() and 0xFF)
        return value
    }

    private fun getLong(bytes: ByteArray, at: Int): Long {
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
        return value
    }

    fun crcOf(bytes: ByteArray, length: Int): Int {
        val crc = CRC32()
        crc.update(bytes, 0, length)
        return crc.value.toInt()
    }

    /** Writes the CRC of all bytes before the last four into the last four. */
    private fun putCrc(out: ByteArray) = putInt(out, out.size - CRC_BYTES, crcOf(out, out.size - CRC_BYTES))

    private fun crcMatches(bytes: ByteArray): Boolean =
        getInt(bytes, bytes.size - CRC_BYTES) == crcOf(bytes, bytes.size - CRC_BYTES)
}

/** One decoded value record. [header] is the AAD. */
internal class Envelope(
    val status: CredentialStatus,
    val generation: Long,
    val header: ByteArray,
    val iv: ByteArray,
    val body: ByteArray
) {
    override fun toString() = "Envelope($status, generation=$generation, iv=${iv.size}, body=${body.size})"
}
