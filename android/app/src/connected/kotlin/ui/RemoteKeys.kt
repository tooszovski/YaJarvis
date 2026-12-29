package local.yajarvis.kotlin.app.remoteui

import local.yajarvis.remote.ai.TypedDraft

/*
 * YJ-198 / C8a: the bounds and the alphabets of the two embedded keyboards of the connected screens (architecture
 * section 5). Pure Kotlin, no state, no Compose. The two keyboards are separate: a credential key never reaches the
 * AI draft, and an AI key never reaches the credential buffer (two action types, see RemoteUiAction.kt).
 */

/**
 * The credential keyboard: ASCII `a–z`, `A–Z`, `0–9`, `-`, `_`, `.`; a value of 1..512 characters. The UI never
 * holds the value: each key is one [CredentialAction.Key] to the runtime-owned `CharArray`, and the UI gets back the
 * count only ([CredentialEntryView.count]).
 */
internal object CredentialKeys {
    const val MIN_CHARS = 1
    const val MAX_CHARS = 512
    const val DIGITS = "1234567890"
    val LETTER_ROWS: List<String> = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    const val SYMBOLS = "-_."

    fun allowed(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '.'

    /** One more character fits. */
    fun keyEnabled(count: Int): Boolean = count < MAX_CHARS

    fun saveEnabled(count: Int): Boolean = count in MIN_CHARS..MAX_CHARS
}

/**
 * The AI prompt keyboard: lower-case Russian and Latin letters, digits, a short punctuation set and a single space.
 * The draft bound is exactly [TypedDraft.MAX_UNITS] of `:remote-contract`; the runtime makes the [TypedDraft] at
 * "Показать запрос" (the single call site of `TypedDraft.fromAiKeyboard` is in the adapter, never in this UI).
 */
internal object PromptKeys {
    const val MAX_UNITS = TypedDraft.MAX_UNITS
    const val DIGITS = "1234567890"
    val CYRILLIC_ROWS: List<String> = listOf("йцукенгшщзхъ", "фывапролджэ", "ячсмитьбюё")
    val LATIN_ROWS: List<String> = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
    const val PUNCTUATION = ",.?!-:"

    fun allowed(c: Char): Boolean =
        c in 'а'..'я' || c == 'ё' || c in 'a'..'z' || c in '0'..'9' || c in PUNCTUATION

    /** A draft holds only keyboard characters and single spaces. */
    fun validDraft(draft: String): Boolean = draft.length <= MAX_UNITS && draft.all { it == ' ' || allowed(it) }

    fun keyEnabled(draft: String): Boolean = draft.length < MAX_UNITS

    /** No leading space and no double space, as the local command keyboard. */
    fun spaceEnabled(draft: String): Boolean = draft.isNotEmpty() && !draft.endsWith(' ') && draft.length < MAX_UNITS

    fun previewEnabled(draft: String): Boolean = draft.isNotBlank() && draft.length <= MAX_UNITS
}
