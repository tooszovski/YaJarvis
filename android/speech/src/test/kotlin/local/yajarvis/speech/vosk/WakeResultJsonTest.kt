package local.yajarvis.speech.vosk

import local.yajarvis.speech.WakeOutcome
import local.yajarvis.speech.WakeOutcome.FAILURE
import local.yajarvis.speech.WakeOutcome.NO_MATCH
import local.yajarvis.speech.WakeOutcome.WAKE
import org.junit.Assert.assertEquals
import org.junit.Test

class WakeResultJsonTest {
    private val w = WakeResultJson.WAKE_WORD
    private val unk = WakeResultJson.UNKNOWN
    private val backslash = 92.toChar()

    private fun classify(json: String) = WakeResultJson.classify(json.toByteArray(Charsets.UTF_8))
    private fun alts(vararg texts: String) =
        """{"alternatives":[${texts.joinToString(",") { """{"confidence":-12.5,"text":"$it"}""" }}]}"""

    private fun check(expected: WakeOutcome, vararg cases: String) {
        for (json in cases) assertEquals(json.replace(w, "<wake>"), expected, classify(json))
    }

    @Test fun wakeWordIsTheExactCyrillicWord() {
        assertEquals(listOf(0x434, 0x436, 0x430, 0x440, 0x432, 0x438, 0x441), w.codePoints().toArray().toList())
        assertEquals("d0b4d0b6d0b0d180d0b2d0b8d181",
            w.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) })
        assertEquals("[unk]", unk)
        assertEquals(2, WakeResultJson.MAX_ALTERNATIVES)
    }

    @Test fun wakeOnlyWhenEveryHypothesisIsExactlyTheWord() {
        check(WAKE,
            alts(w),
            alts(w, w),
            // The pretty form of the bundled SimpleJSON dump, keys sorted.
            "{\n  \"alternatives\" : [{\n      \"confidence\" : 231.452286,\n      \"text\" : \"$w\"\n    }]\n}",
            """{"alternatives":[{"text":"$w","confidence":0}]}""",
            """ {"alternatives":[{"confidence":-1.5e+2,"text":"$w"},{"confidence":1E-3,"text":"$w"}]} """
        )
    }

    @Test fun anythingElseInsideTheGrammarIsNoMatch() {
        check(NO_MATCH,
            """{"text": ""}""",
            "{\n  \"text\" : \"\"\n}",
            alts(""),
            alts(unk),
            alts("$w $w"),
            alts("$w $unk"),
            alts("$unk $w"),
            alts("$unk $unk"),
            alts(w, ""),
            alts("", w),
            alts(w, unk),
            alts(w, "$w $w")
        )
    }

    @Test fun wordsOutsideTheGrammarAreFailure() {
        val latinA = w.replace(0x430.toChar(), 'a') // Cyrillic U+0430 replaced by Latin U+0061
        assertEquals(w.length, latinA.length)
        assertEquals(false, latinA == w)
        check(FAILURE,
            alts("привет"),
            alts(latinA),
            alts(w.uppercase()),
            alts(w + "ы"),
            alts(w, "привет"),
            alts("$w привет"),
            alts("unk"),
            alts("<unk>")
        )
    }

    @Test fun irregularSpacingAndCharactersAreFailure() {
        check(FAILURE,
            alts(" $w"),
            alts("$w "),
            alts("$w  $w"),
            alts(" "),
            alts("$w\t$w"),
            alts("$w\n"),
            alts("${backslash}u0434"),
            alts("$w${backslash}n"),
            """{"alternatives":[{"confidence":1,"text":"$w${backslash}"}]}"""
        )
    }

    @Test fun unexpectedSchemaIsFailure() {
        check(FAILURE,
            """{"text": "$w"}""",
            """{"text": "$unk"}""",
            """{"partial": "$w"}""",
            """{"alternatives":[]}""",
            alts(w, w, w),
            """{"alternatives":[{"text":"$w"}]}""",
            """{"alternatives":[{"confidence":1}]}""",
            """{"alternatives":[{"confidence":1,"text":"$w","text":"$w"}]}""",
            """{"alternatives":[{"confidence":1,"confidence":2,"text":"$w"}]}""",
            """{"alternatives":[{"confidence":1,"text":"$w","result":[]}]}""",
            """{"alternatives":[{"confidence":1,"text":"$w"}],"text":""}""",
            """{"text":"","alternatives":[{"confidence":1,"text":"$w"}]}""",
            """{"text":"","text":""}""",
            """{"alternatives":[{"confidence":1,"text":"$w"}],"alternatives":[{"confidence":1,"text":"$w"}]}""",
            """{"alternatives":{"confidence":1,"text":"$w"}}""",
            """{"alternatives":[["$w"]]}""",
            """{"alternatives":["$w"]}""",
            """{"alternatives":[{"confidence":1,"text":null}]}""",
            """{"alternatives":[{"confidence":1,"text":1}]}""",
            """{"alternatives":[{"confidence":1,"text":["$w"]}]}""",
            """{"text": null}""",
            """["$w"]""",
            "null",
            "{}",
            "",
            "   ",
            """{"alternatives":[{"confidence":1,"text":"$w"},]}"""
        )
    }

    @Test fun confidenceMustBeAJsonNumber() {
        val bad = listOf("\"1\"", "null", "true", "inf", "-inf", "nan", "-nan", "NaN", "-", "01", "1.", ".5", "+1", "1e", "1e+", "0x1")
        for (value in bad) {
            assertEquals(value, FAILURE, classify("""{"alternatives":[{"confidence":$value,"text":"$w"}]}"""))
        }
        for (value in listOf("0", "-0", "12", "-12.000001", "1e5", "1E+5", "2.5e-3")) {
            assertEquals(value, WAKE, classify("""{"alternatives":[{"confidence":$value,"text":"$w"}]}"""))
        }
    }

    @Test fun malformedJsonIsFailure() {
        val good = alts(w)
        for (end in 0 until good.length) assertEquals("prefix $end", FAILURE, classify(good.substring(0, end)))
        check(FAILURE, "$good x", "$good$good", "$good}", "{$good", good.replace(":", "="), good.replace("\"text\"", "text"))
    }

    @Test fun invalidUtf8IsFailure() {
        val prefix = """{"alternatives":[{"confidence":1,"text":"""".toByteArray()
        val suffix = """"}]}""".toByteArray()
        val invalid = listOf(
            byteArrayOf(0xff.toByte()),
            byteArrayOf(0xc0.toByte(), 0xaf.toByte()), // overlong "/"
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()), // encoded surrogate
            byteArrayOf(0xd0.toByte()), // truncated sequence
            w.toByteArray().copyOf(3)
        )
        for (bytes in invalid) assertEquals(FAILURE, WakeResultJson.classify(prefix + bytes + suffix))
        assertEquals(WAKE, WakeResultJson.classify(prefix + w.toByteArray() + suffix))
    }

    @Test fun sizeBoundIsExact() {
        val base = alts(w)
        val baseBytes = base.toByteArray(Charsets.UTF_8).size
        val atLimit = base + " ".repeat(WakeResultJson.MAX_BYTES - baseBytes)
        assertEquals(WakeResultJson.MAX_BYTES, atLimit.toByteArray(Charsets.UTF_8).size)
        assertEquals(WAKE, classify(atLimit))
        assertEquals(FAILURE, classify("$atLimit "))
        assertEquals(FAILURE, WakeResultJson.classify(ByteArray(1_000_000) { ' '.code.toByte() }))
    }

    @Test fun neverThrowsOnArbitraryBytes() {
        val random = java.util.Random(7)
        repeat(2_000) {
            val bytes = ByteArray(random.nextInt(64)) { random.nextInt(256).toByte() }
            assertEquals(FAILURE, WakeResultJson.classify(bytes))
        }
    }
}
