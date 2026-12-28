package local.yajarvis.settings

/** In-memory [SettingsStore] for tests. It records each write and can fail on demand. */
class MemoryStore(var text: String? = null) : SettingsStore {
    var writes = 0
    var failWrites = false
    var throwOnWrite = false
    var throwOnRead = false

    override fun read(): String? {
        if (throwOnRead) throw IllegalStateException("read failure fixture")
        return text
    }

    override fun write(text: String): Boolean {
        writes++
        if (throwOnWrite) throw IllegalStateException("write failure fixture")
        if (failWrites) return false
        this.text = text
        return true
    }
}

fun flag(on: Boolean): SettingValue = SettingValue.Flag(on)

fun choice(id: String): SettingValue = SettingValue.Choice(id)
