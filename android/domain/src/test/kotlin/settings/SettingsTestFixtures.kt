package local.yajarvis.settings

/**
 * In-memory [SettingsStore] for tests. It records each write and can fail on demand.
 * [checked] makes the throwing modes throw a checked `IOException` (as a file adapter does) instead of a
 * runtime exception. Kotlin lets an override throw it without a declaration.
 */
class MemoryStore(var text: String? = null) : SettingsStore {
    var writes = 0
    var reads = 0
    var failWrites = false
    var throwOnWrite = false
    var throwOnRead = false
    var checked = false

    private fun failure(what: String): Exception =
        if (checked) java.io.IOException("$what failure fixture") else IllegalStateException("$what failure fixture")

    override fun read(): String? {
        reads++
        if (throwOnRead) throw failure("read")
        return text
    }

    override fun write(text: String): Boolean {
        writes++
        if (throwOnWrite) throw failure("write")
        if (failWrites) return false
        this.text = text
        return true
    }
}

/** A valid stored text with revision 3 and the digits row off. */
object SettingsCodecTestText {
    const val valid =
        "yajarvis-settings 1\n" +
            "revision=3\n" +
            "display.digits_row=false\n"
}

fun flag(on: Boolean): SettingValue = SettingValue.Flag(on)

fun choice(id: String): SettingValue = SettingValue.Choice(id)
