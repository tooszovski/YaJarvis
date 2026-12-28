package local.yajarvis.speech.vosk

/**
 * Strict parser for Vosk result objects. Returns the top-level "text" string and validates the
 * rest of the document. Throws IllegalArgumentException for any malformed input.
 */
internal object ResultJson {
    fun text(json: String): String {
        val p = Parser(json)
        p.space()
        val text = p.topObject()
        p.space()
        p.require(p.pos == json.length)
        return text
    }

    private class Parser(val s: String) {
        var pos = 0

        fun require(ok: Boolean) { if (!ok) throw IllegalArgumentException("malformed Vosk result") }
        fun peek(): Char { require(pos < s.length); return s[pos] }
        fun expect(c: Char) { require(peek() == c); pos++ }
        fun space() { while (pos < s.length && s[pos] in " \t\r\n") pos++ }

        fun topObject(): String {
            var text: String? = null
            members { key ->
                if (key == "text") {
                    require(text == null && peek() == '"')
                    text = string()
                } else value()
            }
            return text ?: throw IllegalArgumentException("malformed Vosk result")
        }

        fun members(member: (String) -> Unit) {
            expect('{'); space()
            if (peek() == '}') { pos++; return }
            while (true) {
                space(); val key = string(); space(); expect(':'); space()
                member(key); space()
                if (peek() == ',') { pos++; continue }
                expect('}'); return
            }
        }

        fun value() {
            when (peek()) {
                '{' -> members { value() }
                '[' -> {
                    pos++; space()
                    if (peek() == ']') { pos++; return }
                    while (true) {
                        space(); value(); space()
                        if (peek() == ',') { pos++; continue }
                        expect(']'); return
                    }
                }
                '"' -> string()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                else -> number()
            }
        }

        fun literal(word: String) { require(s.startsWith(word, pos)); pos += word.length }

        fun number() {
            if (peek() == '-') pos++
            if (peek() == '0') pos++ else digits()
            if (pos < s.length && s[pos] == '.') { pos++; digits() }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                pos++
                if (peek() == '+' || peek() == '-') pos++
                digits()
            }
        }

        fun digits() {
            val start = pos
            while (pos < s.length && s[pos] in '0'..'9') pos++
            require(pos > start)
        }

        fun string(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                val c = peek(); pos++
                when {
                    c == '"' -> return out.toString()
                    c < ' ' -> require(false)
                    c != '\\' -> out.append(c)
                    else -> {
                        val e = peek(); pos++
                        when (e) {
                            '"', '\\', '/' -> out.append(e)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000c')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                require(pos + 4 <= s.length)
                                val hex = s.substring(pos, pos + 4)
                                require(hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
                                out.append(hex.toInt(16).toChar()); pos += 4
                            }
                            else -> require(false)
                        }
                    }
                }
            }
        }
    }
}
