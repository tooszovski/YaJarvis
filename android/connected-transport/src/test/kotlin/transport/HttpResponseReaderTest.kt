package local.yajarvis.connected.transport

import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.TransportError
import local.yajarvis.remote.TransportResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The strict bounded HTTP/1.1 answer reader (YJ-111 section 4, HTTP parser). In-memory bytes only. */
class HttpResponseReaderTest {
    private val iso = Charsets.ISO_8859_1

    private class Read(val result: TransportResult, val channel: FakeChannel)

    private fun read(
        bytes: ByteArray,
        max: Int = 1024,
        piece: Int = Int.MAX_VALUE,
        zero: Int = 0,
        clock: FakeClock = FakeClock(),
        cancel: CancelSignal = CancelSignal(),
        arrange: (FakeChannel) -> Unit = {}
    ): Read {
        val channel = FakeChannel(ManualWatchdog(), mutableListOf())
        channel.response = bytes
        channel.readPiece = piece
        channel.zeroReads = zero
        arrange(channel)
        val result = try {
            HttpResponseReader(channel, max, clock, clock.now + 10_000, cancel).read()
        } catch (stop: Halt) {
            TransportResult.Failure(stop.error, true)
        }
        return Read(result, channel)
    }

    private fun read(text: String, max: Int = 1024, piece: Int = Int.MAX_VALUE) =
        read(text.toByteArray(iso), max, piece).result

    private fun assertError(error: TransportError, result: TransportResult) {
        assertEquals("$result", error, failure(result).error)
    }

    private fun body(result: TransportResult) = response(result).body().toString(iso)

    @Test
    fun aContentLengthAnswerInOneReadAndInOneByteReads() {
        val text = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 13\r\n\r\n{\"status\":1}\n"
        for (piece in listOf(Int.MAX_VALUE, 1, 2, 7)) {
            val result = read(text, piece = piece)
            assertEquals(200, response(result).status)
            assertEquals("{\"status\":1}\n", body(result))
        }
    }

    @Test
    fun zeroProgressReadsAreBounded() {
        val text = http("HTTP/1.1 200 OK", listOf("Content-Length: 2"), "{}")
        assertEquals("{}", body(read(text, zero = HttpResponseReader.MAX_ZERO_READS).result))
        assertEquals("{}", body(read(text, piece = 1, zero = HttpResponseReader.MAX_ZERO_READS).result))
        assertError(TransportError.CONNECTION_LOST, read(text, zero = HttpResponseReader.MAX_ZERO_READS + 1).result)
    }

    @Test
    fun theStatusLineIsHttp11WithAThreeDigitCode() {
        assertEquals(200, response(read("HTTP/1.1 200\r\nContent-Length: 0\r\n\r\n")).status)
        assertEquals(200, response(read("HTTP/1.1 200 \r\nContent-Length: 0\r\n\r\n")).status)
        for (line in listOf(
            "HTTP/1.0 200 OK", "HTTP/2 200", "http/1.1 200 OK", "HTTP/1.1 20 OK", "HTTP/1.1 2000 OK", "HTTP/1.1 20x OK",
            "HTTP/1.1 600 X", "HTTP/1.1 099 X", "HTTP/1.1  200 OK", "HTTP/1.1 200\tOK", "HTTP/1.1 200 O\u0001K", ""
        )) {
            assertError(TransportError.PROTOCOL, read("$line\r\nContent-Length: 0\r\n\r\n"))
        }
    }

    @Test
    fun anInterimAnswerIsRefused() {
        assertError(TransportError.PROTOCOL, read("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"))
        assertError(TransportError.PROTOCOL, read("HTTP/1.1 101 Switching Protocols\r\nUpgrade: h2c\r\n\r\n"))
        assertError(TransportError.PROTOCOL, read("HTTP/1.1 103 Early Hints\r\nLink: </a>\r\n\r\n"))
    }

    @Test
    fun aRedirectIsRefusedWithoutReadingItsBody() {
        for (status in listOf(300, 301, 302, 303, 304, 307, 308)) {
            val outcome = read("HTTP/1.1 $status X\r\nLocation: https://$SECRET_CANARY.invalid/\r\nContent-Length: 5\r\n\r\n".toByteArray(iso))
            assertError(TransportError.REDIRECT_REFUSED, outcome.result)
            assertFalse(outcome.result.toString().contains(SECRET_CANARY))
        }
        // No body bytes are needed: the answer is refused after the head.
        assertError(TransportError.REDIRECT_REFUSED, read("HTTP/1.1 302 Found\r\nLocation: /x\r\n\r\n"))
    }

    @Test
    fun lineEndsAreExactlyCrLf() {
        assertError(TransportError.PROTOCOL, read("HTTP/1.1 200 OK\nContent-Length: 0\n\n"))
        assertError(TransportError.PROTOCOL, read("HTTP/1.1 200 OK\r\nContent-Length: 0\n\r\n"))
        assertError(TransportError.PROTOCOL, read("HTTP/1.1 200 OK\r\nX-A: 1\rX-B: 2\r\nContent-Length: 0\r\n\r\n"))
        assertError(TransportError.PROTOCOL, read("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\n"))
    }

    @Test
    fun malformedFieldsAreRefused() {
        val fields = listOf(
            "X-A: 1\r\n continued",
            "X-A: 1\r\n\tcontinued",
            "Content-Length : 0",
            " Content-Length: 0",
            ": empty",
            "No colon",
            "X(A): 1",
            "X-A: a\u0000b",
            "X-A: a\u007Fb",
            "X-A: a\u001Bb"
        )
        for (field in fields) {
            assertError(TransportError.PROTOCOL, read("HTTP/1.1 200 OK\r\n$field\r\nContent-Length: 0\r\n\r\n"))
        }
        // obs-text and a tab inside a value are allowed, and never exposed.
        val ok = read("HTTP/1.1 200 OK\r\nX-A: a\tbé\r\nContent-Length: 0\r\n\r\n")
        assertEquals(200, response(ok).status)
    }

    @Test
    fun theBodyIsFramedByOneContentLengthOrByChunkedOnly() {
        val ambiguous = listOf(
            listOf("Content-Length: 2", "Content-Length: 2"),
            listOf("Content-Length: 2", "Content-Length: 3"),
            listOf("Content-Length: 2", "content-length: 2"),
            listOf("Content-Length: 2", "Transfer-Encoding: chunked"),
            listOf("Transfer-Encoding: chunked", "Content-Length: 2"),
            listOf("Transfer-Encoding: chunked", "Transfer-Encoding: chunked"),
            listOf("Transfer-Encoding: gzip"),
            listOf("Transfer-Encoding: gzip, chunked"),
            listOf("Transfer-Encoding: chunked, chunked"),
            listOf("Transfer-Encoding: identity"),
            listOf("Content-Length: 1,1"),
            listOf("Content-Length: +2"),
            listOf("Content-Length: -1"),
            listOf("Content-Length: 0x2"),
            listOf("Content-Length: 2 2"),
            listOf("Content-Length:"),
            listOf("Content-Length: 12345678901"),
            // No length at all: the body would end only at the close.
            listOf("Content-Type: application/json")
        )
        for (headers in ambiguous) {
            assertError(TransportError.PROTOCOL, read(http("HTTP/1.1 200 OK", headers, "{}\r\n0\r\n\r\n"), max = 1024).result)
        }
        // Spaces around the value are optional whitespace, and the field name is case-insensitive.
        assertEquals("{}", body(read(http("HTTP/1.1 200 OK", listOf("content-length:   2  "), "{}")).result))
    }

    @Test
    fun aCompressedBodyIsRefusedButIdentityPasses() {
        for (coding in listOf("gzip", "br", "deflate", "x-gzip", "identity, gzip")) {
            assertError(
                TransportError.COMPRESSED_REFUSED,
                read(http("HTTP/1.1 200 OK", listOf("Content-Encoding: $coding", "Content-Length: 2"), "{}")).result
            )
        }
        assertEquals("{}", body(read(http("HTTP/1.1 200 OK", listOf("Content-Encoding: identity", "Content-Length: 2"), "{}")).result))
        assertError(
            TransportError.PROTOCOL,
            read(http("HTTP/1.1 200 OK", listOf("Content-Encoding: identity", "Content-Encoding: identity", "Content-Length: 0"))).result
        )
    }

    @Test
    fun chunkedBodies() {
        val ok = "HTTP/1.1 200 OK\r\nTransfer-Encoding: Chunked\r\n\r\n2\r\n{\"\r\nA\r\n0123456789\r\n1\r\n}\r\n0\r\n\r\n"
        for (piece in listOf(Int.MAX_VALUE, 1, 3)) assertEquals("{\"0123456789}", body(read(ok, piece = piece)))
        val head = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
        val bad = listOf(
            "2;ext=1\r\n{}\r\n0\r\n\r\n",
            "2 \r\n{}\r\n0\r\n\r\n",
            " 2\r\n{}\r\n0\r\n\r\n",
            "+2\r\n{}\r\n0\r\n\r\n",
            "\r\n{}\r\n0\r\n\r\n",
            "000000002\r\n{}\r\n0\r\n\r\n",
            "2\r\n{}X\r\n0\r\n\r\n",
            "2\r\n{}\n0\r\n\r\n",
            "2\r\n{}\r\n0\r\nX-Trailer: 1\r\n\r\n",
            "2\r\n{}\r\n0;ext\r\n\r\n",
            "g\r\n{}\r\n0\r\n\r\n"
        )
        for (chunks in bad) assertError(TransportError.PROTOCOL, read(head + chunks))
        // A body cut before the last chunk: the connection was lost.
        assertError(TransportError.CONNECTION_LOST, read(head + "2\r\n{}\r\n"))
        assertError(TransportError.CONNECTION_LOST, read(head + "5\r\n{}"))
    }

    @Test
    fun theBodyLimitHoldsAtTheEdgeAndFailsBeforeStoring() {
        val max = 16
        val exact = "a".repeat(max)
        assertEquals(exact, body(read(http("HTTP/1.1 200 OK", listOf("Content-Length: $max"), exact), max = max).result))
        // One byte more: refused from the length alone. No body byte is in the answer, so a read would hit the end.
        assertError(
            TransportError.BODY_TOO_LARGE,
            read(http("HTTP/1.1 200 OK", listOf("Content-Length: ${max + 1}")), max = max).result
        )
        // Chunked: the limit counts all chunks, and the chunk above it is refused before its data is read.
        val head = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
        assertEquals(exact, body(read("$head${max.toString(16)}\r\n$exact\r\n0\r\n\r\n", max = max)))
        assertError(TransportError.BODY_TOO_LARGE, read("$head${(max + 1).toString(16)}\r\n", max = max))
        assertError(TransportError.BODY_TOO_LARGE, read("${head}10\r\n$exact\r\n1\r\n", max = max))
    }

    @Test
    fun theHeadLimitIs16KiBAnd64Fields() {
        fun headOf(total: Int): String {
            val fixed = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nX-Pad: \r\n\r\n".length
            return "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nX-Pad: ${"a".repeat(total - fixed)}\r\n\r\n"
        }
        assertEquals(16_384, headOf(16_384).length)
        assertEquals(200, response(read(headOf(HttpResponseReader.HEAD_LIMIT_BYTES))).status)
        assertError(TransportError.PROTOCOL, read(headOf(HttpResponseReader.HEAD_LIMIT_BYTES + 1)))
        fun fields(count: Int) = http("HTTP/1.1 200 OK", (1 until count).map { "X-F$it: v" } + "Content-Length: 0")
        assertEquals(200, response(read(fields(HttpResponseReader.MAX_FIELDS)).result).status)
        assertError(TransportError.PROTOCOL, read(fields(HttpResponseReader.MAX_FIELDS + 1)).result)
    }

    @Test
    fun errorStatusesAreAnswersWithTheirBody() {
        for (status in listOf(400, 401, 403, 404, 429, 500, 503)) {
            val result = read(http("HTTP/1.1 $status $SECRET_CANARY", listOf("X-Error: $SECRET_CANARY", "Content-Length: 2"), "{}")).result
            assertEquals(status, response(result).status)
            assertEquals("{}", body(result))
            assertFalse(result.toString().contains(SECRET_CANARY))
        }
    }

    @Test
    fun noContentHasNoBody() {
        assertEquals(0, response(read("HTTP/1.1 204 No Content\r\n\r\n")).size)
        assertEquals(0, response(read("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n")).size)
        assertError(TransportError.PROTOCOL, read("HTTP/1.1 204 No Content\r\nContent-Length: 2\r\n\r\n{}"))
        assertError(TransportError.PROTOCOL, read("HTTP/1.1 204 No Content\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n"))
    }

    @Test
    fun onlyOneAnswerIsReadAndBytesAfterItAreIgnored() {
        val outcome = read(http("HTTP/1.1 200 OK", listOf("Content-Length: 2"), "{}HTTP/1.1 200 OK\r\n\r\n"), piece = 1)
        assertEquals("{}", body(outcome.result))
        // With one-byte reads, the reader stopped at the end of the framed body.
        val headLength = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n".length
        assertEquals(headLength + 2, outcome.channel.served)
    }

    @Test
    fun aTruncatedAnswerIsALostConnection() {
        assertError(TransportError.CONNECTION_LOST, read(""))
        assertError(TransportError.CONNECTION_LOST, read("HTTP/1.1 200 OK\r\nContent-Len"))
        assertError(TransportError.CONNECTION_LOST, read("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\n{}"))
        assertError(TransportError.CONNECTION_LOST, read("HTTP/1.1 200 OK\r"))
    }

    @Test
    fun eachReadChecksCancelAndDeadlineAndSetsTheTimeLeft() {
        val text = http("HTTP/1.1 200 OK", listOf("Content-Length: 2"), "{}")
        val cancelled = CancelSignal().apply { cancel() }
        assertError(TransportError.CANCELLED, read(text, cancel = cancelled).result)
        // The deadline passes during the head: the next read stops.
        val clock = FakeClock()
        val late = read(text, piece = 4, clock = clock) { channel -> channel.hook = { clock.now += 6_000 } }
        assertError(TransportError.TIMEOUT, late.result)
        // The read timeout is the time left to the deadline.
        val timed = read(text, piece = 4, clock = FakeClock()) { channel ->
            channel.hook = {}
        }
        assertEquals(10_000L, timed.channel.readTimeouts.first())
        // A platform read timeout and a read failure.
        assertError(TransportError.TIMEOUT, read(text) { it.timeoutAt = Step.READ }.result)
        assertError(TransportError.CONNECTION_LOST, read(text) { it.failAt = Step.READ }.result)
    }
}
