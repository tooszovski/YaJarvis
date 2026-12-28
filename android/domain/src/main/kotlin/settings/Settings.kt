package local.yajarvis.settings

/*
 * The typed nonsensitive settings of ЯДжарвис 0.5 (YJ-053 slice A, YJ-063).
 *
 * Rules of this package:
 * - Each value is a bool or a member of a fixed list. No free text, address or path exists.
 * - A setting never starts or stops an operation, and never changes a limit, a gate or a consent.
 *   The diagnostic settings only control whether the native screen shows the entry of a diagnostic. The
 *   diagnostic gate stays as it is.
 * - The registry below is the single source for the native screen, the local panel page and the validation.
 * - This package has no platform, file, network or text-format dependency. Adapters live in other modules.
 */

/** Who writes a patch. Only [NATIVE] can set a [WebAccess.RESTRICT_ONLY] key to true. */
enum class Writer { NATIVE, WEB }

enum class SettingGroup(val id: String, val label: String) {
    DISPLAY("display", "Экран"),
    COMMANDS("commands", "Уточнения команд Джарвиса"),
    DIAGNOSTICS("diagnostics", "Диагностика Джарвиса")
}

/**
 * What the local panel page may write.
 * [RESTRICT_ONLY]: the page can set the flag to false; only the native screen can set it to true.
 */
enum class WebAccess(val id: String) {
    READ_WRITE("read_write"),
    RESTRICT_ONLY("restrict_only")
}

sealed interface SettingValue {
    data class Flag(val on: Boolean) : SettingValue
    data class Choice(val id: String) : SettingValue
}

data class ChoiceOption(val id: String, val label: String)

sealed class SettingKey(val id: String, val group: SettingGroup, val webAccess: WebAccess, val label: String) {
    abstract val default: SettingValue
    override fun toString(): String = id
}

class FlagKey internal constructor(
    id: String,
    group: SettingGroup,
    webAccess: WebAccess,
    label: String,
    val defaultOn: Boolean
) : SettingKey(id, group, webAccess, label) {
    override val default: SettingValue = SettingValue.Flag(defaultOn)
}

/** A choice key is always [WebAccess.READ_WRITE]: a restrict-only choice has no defined "safe" direction. */
class ChoiceKey internal constructor(
    id: String,
    group: SettingGroup,
    label: String,
    val options: List<ChoiceOption>,
    val defaultId: String
) : SettingKey(id, group, WebAccess.READ_WRITE, label) {
    init {
        require(options.isNotEmpty()) { "No option for $id" }
        require(options.map { it.id }.toSet().size == options.size) { "Duplicate option in $id" }
        require(options.all { OPTION_ID.matches(it.id) }) { "Bad option id in $id" }
        require(options.any { it.id == defaultId }) { "Default of $id is not an option" }
    }

    override val default: SettingValue = SettingValue.Choice(defaultId)

    fun hasOption(optionId: String): Boolean = options.any { it.id == optionId }

    private companion object {
        val OPTION_ID = Regex("^[a-z0-9_]{1,16}$")
    }
}

/**
 * The nine keys of the 0.5 registry (YJ-053). The defaults keep the 0.4 behaviour where 0.4 has the feature.
 * No key is wired to the app yet; each key documents the behaviour that the UI integration must implement.
 */
object SettingsRegistry {
    /** Text size of the command screen. Not wired yet. Integration: scale the body text; "normal" = 0.4 size. */
    val TEXT_SCALE = ChoiceKey(
        "display.text_scale", SettingGroup.DISPLAY, "Размер текста",
        listOf(
            ChoiceOption("normal", "Обычный"),
            ChoiceOption("large", "Крупный"),
            ChoiceOption("huge", "Очень крупный")
        ),
        "normal"
    )

    /** Show the row of digit buttons on the command screen. Not wired yet. Default true. */
    val DIGITS_ROW = FlagKey("display.digits_row", SettingGroup.DISPLAY, WebAccess.READ_WRITE, "Ряд цифр на экране команд", true)

    /** How long the command screen keeps the last answer visible. Not wired yet. Only the display changes. */
    val ANSWER_SECONDS = ChoiceKey(
        "display.answer_seconds", SettingGroup.DISPLAY, "Время показа ответа",
        listOf(
            ChoiceOption("5", "5 секунд"),
            ChoiceOption("10", "10 секунд"),
            ChoiceOption("20", "20 секунд"),
            ChoiceOption("30", "30 секунд")
        ),
        "10"
    )

    /** Local clarification of time commands. Not wired yet. Default true. */
    val CLARIFY_TIME = FlagKey("commands.clarify_time", SettingGroup.COMMANDS, WebAccess.READ_WRITE, "Уточнять команды времени", true)

    /** Local clarification of YouTube commands. Not wired yet. Default true. */
    val CLARIFY_YOUTUBE = FlagKey("commands.clarify_youtube", SettingGroup.COMMANDS, WebAccess.READ_WRITE, "Уточнять команды YouTube", true)

    /** Local clarification of playlist commands. Not wired yet. Default true. */
    val CLARIFY_PLAYLIST = FlagKey("commands.clarify_playlist", SettingGroup.COMMANDS, WebAccess.READ_WRITE, "Уточнять команды плейлиста", true)

    /** Show the entry of the audio screen diagnostic. Not wired yet. Default true (0.4 shows it). */
    val DIAG_AUDIO_SCREEN = FlagKey("diagnostics.audio_screen", SettingGroup.DIAGNOSTICS, WebAccess.RESTRICT_ONLY, "Показывать аудиодиагностику", true)

    /** Show the entry of the TTS diagnostic. Not wired yet. Default true (0.4 shows it). */
    val DIAG_TTS = FlagKey("diagnostics.tts", SettingGroup.DIAGNOSTICS, WebAccess.RESTRICT_ONLY, "Показывать проверку синтеза речи", true)

    /** Show the entry of the background microphone probe. Not wired yet. Default true (0.4 shows it). */
    val DIAG_BACKGROUND_PROBE = FlagKey(
        "diagnostics.background_probe", SettingGroup.DIAGNOSTICS, WebAccess.RESTRICT_ONLY, "Показывать фоновую проверку микрофона", true
    )

    /** All keys in the fixed display order. */
    val all: List<SettingKey> = listOf(
        TEXT_SCALE, DIGITS_ROW, ANSWER_SECONDS,
        CLARIFY_TIME, CLARIFY_YOUTUBE, CLARIFY_PLAYLIST,
        DIAG_AUDIO_SCREEN, DIAG_TTS, DIAG_BACKGROUND_PROBE
    )

    private val index: Map<String, SettingKey> = all.associateBy { it.id }

    init {
        val keyId = Regex("^[a-z]+\\.[a-z_]+$")
        require(index.size == all.size) { "Duplicate key id" }
        for (key in all) {
            require(keyId.matches(key.id)) { "Bad key id ${key.id}" }
            require(key.id.startsWith(key.group.id + ".")) { "Key ${key.id} is not in group ${key.group.id}" }
            if (key.webAccess == WebAccess.RESTRICT_ONLY) require(key is FlagKey) { "Restrict-only key ${key.id} is not a flag" }
        }
    }

    fun byId(id: String): SettingKey? = index[id]
}

/** An immutable, complete set of values: one valid value for each registry key, plus the revision. */
class SettingsSnapshot internal constructor(val revision: Long, values: Map<String, SettingValue>) {
    private val values: Map<String, SettingValue> =
        SettingsRegistry.all.associateTo(LinkedHashMap()) { key ->
            key.id to requireNotNull(values[key.id]) { "No value for ${key.id}" }
        }

    init {
        require(revision >= 0) { "Negative revision" }
        require(values.keys == this.values.keys) { "Unknown key in snapshot" }
        for (key in SettingsRegistry.all) require(SettingsPolicy.reasonFor(key, value(key), Writer.NATIVE) == null) { "Bad value for ${key.id}" }
    }

    fun value(key: SettingKey): SettingValue = values.getValue(key.id)

    fun flag(key: FlagKey): Boolean = (value(key) as SettingValue.Flag).on

    fun choice(key: ChoiceKey): String = (value(key) as SettingValue.Choice).id

    /** The values in registry order, keyed by key id. */
    fun asMap(): Map<String, SettingValue> = LinkedHashMap(values)

    internal fun next(patch: Map<String, SettingValue>): SettingsSnapshot =
        SettingsSnapshot(revision + 1, values + patch)

    override fun equals(other: Any?): Boolean =
        other is SettingsSnapshot && other.revision == revision && other.values == values

    override fun hashCode(): Int = 31 * revision.hashCode() + values.hashCode()

    override fun toString(): String = "SettingsSnapshot(revision=$revision, values=$values)"

    companion object {
        fun defaults(): SettingsSnapshot = SettingsSnapshot(0, SettingsRegistry.all.associate { it.id to it.default })
    }
}

enum class RejectReason(val id: String) {
    EMPTY_PATCH("empty_patch"),
    UNKNOWN_KEY("unknown_key"),
    WRONG_TYPE("wrong_type"),
    NOT_IN_LIST("not_in_list"),
    RESTRICT_ONLY("restrict_only")
}

/** [key] is null only for [RejectReason.EMPTY_PATCH]. For an unknown key it is the id that the writer sent. */
data class Rejection(val key: String?, val reason: RejectReason)

object SettingsPolicy {
    /** Upper bound of keys in one patch: each registry key at most once. */
    val MAX_PATCH_KEYS: Int get() = SettingsRegistry.all.size

    /** Returns every rejection of [patch] in patch order. Empty means that the whole patch is valid. */
    fun validate(patch: Map<String, SettingValue>, writer: Writer): List<Rejection> {
        if (patch.isEmpty()) return listOf(Rejection(null, RejectReason.EMPTY_PATCH))
        val out = ArrayList<Rejection>()
        for ((id, value) in patch) {
            val key = SettingsRegistry.byId(id)
            if (key == null) {
                out += Rejection(id, RejectReason.UNKNOWN_KEY)
                continue
            }
            reasonFor(key, value, writer)?.let { out += Rejection(id, it) }
        }
        return out
    }

    internal fun reasonFor(key: SettingKey, value: SettingValue, writer: Writer): RejectReason? = when (key) {
        is FlagKey -> when {
            value !is SettingValue.Flag -> RejectReason.WRONG_TYPE
            key.webAccess == WebAccess.RESTRICT_ONLY && writer == Writer.WEB && value.on -> RejectReason.RESTRICT_ONLY
            else -> null
        }
        is ChoiceKey -> when {
            value !is SettingValue.Choice -> RejectReason.WRONG_TYPE
            !key.hasOption(value.id) -> RejectReason.NOT_IN_LIST
            else -> null
        }
    }
}
