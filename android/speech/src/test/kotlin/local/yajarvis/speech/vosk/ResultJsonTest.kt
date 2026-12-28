package local.yajarvis.speech.vosk

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class ResultJsonTest {
    @Test fun readsVoskResultShapes() {
        assertEquals("привет мир", ResultJson.text("{\n  \"text\" : \"привет мир\"\n}"))
        assertEquals("", ResultJson.text("""{"text" : ""}"""))
        assertEquals("да", ResultJson.text("""{"result":[{"conf":1.0,"end":-1.5e-2,"word":"да"}],"text":"да","x":[true,false,null,{}]}"""))
    }

    @Test fun decodesEscapes() {
        assertEquals("a\"b\\c/d\nд", ResultJson.text("""{"text":"a\"b\\c\/d\nд"}"""))
    }

    @Test fun rejectsMalformedInput() {
        val bad = listOf(
            "", "[]", "{}", """{"text":1}""", """{"text":"a"""", """{"text":"a"} x""",
            """{"text":"a","text":"b"}""", """{"text":"\q"}""", """{"text":"\u12"}""", """{"text":"\u+123"}""", "{\"text\":\"\\u١٢٣٤\"}",
            """{"text":"a",}""", """{"n":01,"text":""}""", "{\"text\":\"a\u0001\"}", """{"text":"a" "b":1}"""
        )
        for (json in bad) {
            try {
                ResultJson.text(json)
                fail("accepted: $json")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }
}
