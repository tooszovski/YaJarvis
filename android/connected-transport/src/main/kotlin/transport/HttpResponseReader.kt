package local.yajarvis.connected.transport

import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult

/**
 * The end of one attempt with a typed error. It has no message, no cause and no stack trace, so no network detail and
 * no header value can reach a text.
 */
internal class Halt(val error: TransportError) : Exception(null, null, false, false)

internal fun halt(error: TransportError): Nothing = throw Halt(error)

/**
 * A strict, bounded reader of exactly one HTTP/1.1 answer (YJ-111 section 4, HTTP parser). It never follows a redirect,
 * never retries, never stores a cookie and never exposes a header, a reason phrase or an error text: the result is a
 * status and a body, or a [Halt] with a [TransportError].
 *
 * Rules:
 * - Status line `HTTP/1.1 SSS[ reason]`. Another version (also HTTP/1.0) and each 1xx answer: [TransportError.PROTOCOL].
 *   A 3xx answer: [TransportError.REDIRECT_REFUSED], without reading its body.
 * - Head up to [HEAD_LIMIT_BYTES] bytes and [MAX_FIELDS] fields. Each line ends with CR LF; a bare LF or CR, an obs-fold
 *   line, a space before the colon, a name that is not a token or a control character in a value is PROTOCOL.
 * - The body only by one `Content-Length` (digits only) or by `Transfer-Encoding: chunked` alone. Both forms, a second
 *   `Content-Length` (also with the same value), another or a listed transfer coding, or no length at all is PROTOCOL.
 *   A 204 answer has no body.
 * - `Content-Encoding` absent or `identity`; any other coding: [TransportError.COMPRESSED_REFUSED], body not read.
 * - Chunked: hex size only (no extension, at most 8 digits), CR LF after each chunk, no trailer field.
 * - At most [maxBody] body bytes. A length above it fails before a byte of it is stored: BODY_TOO_LARGE.
 * - Bytes after the framed body are not read; the caller closes the connection.
 *
 * Each read checks the cancel signal and the deadline first, and sets the read timeout to the time left.
 */
internal class HttpResponseReader(
    private val channel: SecureChannel,
    private val maxBody: Int,
    private val clock: MonotonicClock,
    private val deadlineAt: Long,
    private val cancel: CancelSignal
) {
    private val buffer = ByteArray(BUFFER_BYTES)
    private var position = 0
    private var limit = 0
    private var headBytes = 0
    private var zeroReads = 0

    /** One answer, or a [Halt]. */
    fun read(): TransportResult.Response {
        try {
            return parse()
        } finally {
            buffer.fill(0)
        }
    }

    private fun parse(): TransportResult.Response {
        val status = statusLine(headLine())
        var fields = 0
        var contentLength: Long? = null
        var transferEncoding: String? = null
        var contentEncoding: String? = null
        while (true) {
            val line = headLine()
            if (line.isEmpty()) break
            if (++fields > MAX_FIELDS) halt(TransportError.PROTOCOL)
            val (name, value) = field(line)
            when {
                name.equals("Content-Length", ignoreCase = true) -> {
                    if (contentLength != null) halt(TransportError.PROTOCOL)
                    contentLength = length(value)
                }
                name.equals("Transfer-Encoding", ignoreCase = true) -> {
                    if (transferEncoding != null) halt(TransportError.PROTOCOL)
                    transferEncoding = value
                }
                name.equals("Content-Encoding", ignoreCase = true) -> {
                    if (contentEncoding != null) halt(TransportError.PROTOCOL)
                    contentEncoding = value
                }
                // Location, Set-Cookie and every other field: checked for syntax, never used.
            }
        }
        if (status in 100..199) halt(TransportError.PROTOCOL)
        if (status in 300..399) halt(TransportError.REDIRECT_REFUSED)
        if (contentLength != null && transferEncoding != null) halt(TransportError.PROTOCOL)
        if (transferEncoding != null && !transferEncoding.equals("chunked", ignoreCase = true)) halt(TransportError.PROTOCOL)
        if (contentEncoding != null && !contentEncoding.equals("identity", ignoreCase = true)) {
            halt(TransportError.COMPRESSED_REFUSED)
        }
        val body = when {
            status == 204 -> {
                if (transferEncoding != null || (contentLength != null && contentLength != 0L)) halt(TransportError.PROTOCOL)
                ByteArray(0)
            }
            contentLength != null -> fixed(contentLength)
            transferEncoding != null -> chunked()
            // A body that ends only at the connection close is ambiguous: refused.
            else -> halt(TransportError.PROTOCOL)
        }
        try {
            return TransportResult.Response(status, body)
        } finally {
            body.fill(0)
        }
    }

    /** `HTTP/1.1 SSS` with an optional reason phrase. The reason phrase is checked and dropped. */
    private fun statusLine(line: String): Int {
        if (!line.startsWith("HTTP/1.1 ") || line.length < 12) halt(TransportError.PROTOCOL)
        val code = line.substring(9, 12)
        if (!code.all { it in '0'..'9' }) halt(TransportError.PROTOCOL)
        if (line.length > 12 && line[12] != ' ') halt(TransportError.PROTOCOL)
        if (line.length > 13 && !line.substring(13).all { fieldChar(it) }) halt(TransportError.PROTOCOL)
        val status = code.toInt()
        if (status !in 100..599) halt(TransportError.PROTOCOL)
        return status
    }

    private fun field(line: String): Pair<String, String> {
        // obs-fold: a continuation line is refused.
        if (line[0] == ' ' || line[0] == '\t') halt(TransportError.PROTOCOL)
        val colon = line.indexOf(':')
        if (colon <= 0) halt(TransportError.PROTOCOL)
        val name = line.substring(0, colon)
        // No space before the colon (RFC 9112 section 5.1): the name must be a token.
        if (!RequestHead.token(name)) halt(TransportError.PROTOCOL)
        val value = line.substring(colon + 1).trim(' ', '\t')
        if (!value.all { fieldChar(it) }) halt(TransportError.PROTOCOL)
        return name to value
    }

    /** Decimal digits only: no sign, no list, no space inside. */
    private fun length(value: String): Long {
        if (value.isEmpty() || value.length > MAX_LENGTH_DIGITS || !value.all { it in '0'..'9' }) {
            halt(TransportError.PROTOCOL)
        }
        return value.toLong()
    }

    private fun fixed(length: Long): ByteArray {
        if (length > maxBody) halt(TransportError.BODY_TOO_LARGE)
        val body = ByteArray(length.toInt())
        try {
            readExact(body, 0, body.size)
        } catch (failure: Throwable) {
            body.fill(0)
            throw failure
        }
        return body
    }

    private fun chunked(): ByteArray {
        val body = GrowingBytes(maxBody)
        try {
            var chunks = 0
            while (true) {
                val sizeLine = line(MAX_CHUNK_SIZE_DIGITS)
                // An extension (";"), a space or a sign is not a hex digit.
                if (sizeLine.isEmpty() || !sizeLine.all { hexDigit(it) }) halt(TransportError.PROTOCOL)
                val size = sizeLine.toLong(16)
                if (size == 0L) break
                if (++chunks > MAX_CHUNKS) halt(TransportError.PROTOCOL)
                if (body.size + size > maxBody) halt(TransportError.BODY_TOO_LARGE)
                body.append(size.toInt()) { target, offset, count -> readExact(target, offset, count) }
                if (line(0).isNotEmpty()) halt(TransportError.PROTOCOL)
            }
            // The last chunk: no trailer field, only the final CR LF.
            if (line(0).isNotEmpty()) halt(TransportError.PROTOCOL)
            return body.toByteArray()
        } finally {
            body.erase()
        }
    }

    /** One head line. The whole head, with each CR LF, stays within [HEAD_LIMIT_BYTES]. */
    private fun headLine(): String {
        val text = line(HEAD_LIMIT_BYTES - headBytes - 2)
        headBytes += text.length + 2
        return text
    }

    /** One line of at most [max] bytes before its CR LF, as ISO-8859-1 characters (one char per byte). */
    private fun line(max: Int): String {
        if (max < 0) halt(TransportError.PROTOCOL)
        val text = StringBuilder()
        while (true) {
            val b = next()
            if (b < 0) halt(TransportError.CONNECTION_LOST)
            when (b) {
                CR -> {
                    val lf = next()
                    if (lf < 0) halt(TransportError.CONNECTION_LOST)
                    if (lf != LF) halt(TransportError.PROTOCOL)
                    return text.toString()
                }
                LF -> halt(TransportError.PROTOCOL)
                else -> {
                    if (text.length >= max) halt(TransportError.PROTOCOL)
                    text.append(b.toChar())
                }
            }
        }
    }

    private fun next(): Int {
        if (position == limit && !refill()) return -1
        return buffer[position++].toInt() and 0xFF
    }

    private fun readExact(target: ByteArray, offset: Int, count: Int) {
        var done = 0
        while (done < count) {
            if (position == limit && !refill()) halt(TransportError.CONNECTION_LOST)
            val n = minOf(limit - position, count - done)
            System.arraycopy(buffer, position, target, offset + done, n)
            position += n
            done += n
        }
    }

    /** False at the end of the stream. */
    private fun refill(): Boolean {
        while (true) {
            stopReason()?.let { halt(it) }
            val n = try {
                channel.setReadTimeout(deadlineAt - clock.nowMillis())
                channel.read(buffer, 0, buffer.size)
            } catch (_: PhaseTimeoutException) {
                halt(stopReason() ?: TransportError.TIMEOUT)
            } catch (_: Exception) {
                halt(stopReason() ?: TransportError.CONNECTION_LOST)
            }
            when {
                n < 0 -> return false
                n == 0 -> if (++zeroReads > MAX_ZERO_READS) halt(TransportError.CONNECTION_LOST)
                n > buffer.size -> halt(TransportError.CONNECTION_LOST)
                else -> {
                    zeroReads = 0
                    position = 0
                    limit = n
                    return true
                }
            }
        }
    }

    private fun stopReason(): TransportError? = when {
        cancel.cancelled -> TransportError.CANCELLED
        clock.nowMillis() >= deadlineAt -> TransportError.TIMEOUT
        else -> null
    }

    /** A body buffer that grows up to its limit and erases each old array. */
    private class GrowingBytes(private val max: Int) {
        private var bytes = ByteArray(minOf(max, INITIAL_BYTES))
        var size = 0
            private set

        fun append(count: Int, fill: (ByteArray, Int, Int) -> Unit) {
            val needed = size + count
            if (needed > bytes.size) {
                val grown = ByteArray(maxOf(needed, minOf(max, bytes.size * 2)))
                System.arraycopy(bytes, 0, grown, 0, size)
                bytes.fill(0)
                bytes = grown
            }
            fill(bytes, size, count)
            size = needed
        }

        fun toByteArray(): ByteArray = bytes.copyOf(size)

        fun erase() = bytes.fill(0)

        private companion object {
            const val INITIAL_BYTES = 8 * 1024
        }
    }

    companion object {
        /** YJ-111 section 4: head limit 16 KiB and 64 fields. */
        const val HEAD_LIMIT_BYTES = 16 * 1024
        const val MAX_FIELDS = 64
        const val MAX_CHUNK_SIZE_DIGITS = 8
        const val MAX_CHUNKS = 8 * 1024
        const val MAX_LENGTH_DIGITS = 10

        /** A read that returns 0 bytes is no progress. More than this many in a row ends the attempt. */
        const val MAX_ZERO_READS = 64
        private const val BUFFER_BYTES = 4 * 1024
        private const val CR = 0x0D
        private const val LF = 0x0A

        /** HTAB, SP, VCHAR and obs-text. No other control character. */
        fun fieldChar(c: Char) = c == '\t' || c.code in 0x20..0x7E || c.code in 0x80..0xFF

        fun hexDigit(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
    }
}
