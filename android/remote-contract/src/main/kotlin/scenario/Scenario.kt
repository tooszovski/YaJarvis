package local.yajarvis.remote.scenario

/**
 * A Yandex smart home scenario ID. Accepted only as one safe path segment: 1..64 characters of [A-Za-z0-9_-].
 * The ID is not a secret, but it comes from a remote catalog, so it is validated before it enters a path.
 */
class ScenarioId private constructor(val value: String) {
    override fun equals(other: Any?) = other is ScenarioId && other.value == value
    override fun hashCode() = value.hashCode()
    override fun toString() = "ScenarioId($value)"

    companion object {
        const val MAX_LENGTH = 64

        fun parse(raw: String): ScenarioId? =
            if (raw.length in 1..MAX_LENGTH && raw.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }) {
                ScenarioId(raw)
            } else null
    }
}

/** The three local slots. A scenario runs only through a slot that the owner bound explicitly. */
enum class ScenarioSlot(val label: String) {
    ONE("сценарий один"),
    TWO("сценарий два"),
    THREE("сценарий три")
}

/** One catalog entry. Only id, name and is_active leave the decoder; rooms, groups and devices never do. */
class CatalogEntry internal constructor(val id: ScenarioId, val name: String, val active: Boolean) {
    /** No name: it is owner content. */
    override fun toString() = "CatalogEntry($id, active=$active)"
}

/**
 * A catalog loaded by an explicit owner action for credential generation [credentialGeneration].
 * [skipped] counts entries with an unsafe ID or name; they are not selectable.
 */
class ScenarioCatalog internal constructor(
    val entries: List<CatalogEntry>,
    val skipped: Int,
    val credentialGeneration: Long
) {
    override fun toString() = "ScenarioCatalog(${entries.size} entries, skipped=$skipped)"
}

/** One owner-approved binding of a slot to a scenario ID. */
class ScenarioBinding internal constructor(val slot: ScenarioSlot, val id: ScenarioId, val name: String) {
    override fun equals(other: Any?) = other is ScenarioBinding && other.slot == slot && other.id == id
    override fun hashCode() = slot.hashCode() * 31 + id.hashCode()
    override fun toString() = "ScenarioBinding($slot, $id)"
}

enum class BindRefusal { NOT_IN_CATALOG, INACTIVE, STALE_CATALOG, DUPLICATE }

sealed interface BindResult {
    class Bound(val allowlist: ScenarioAllowlist) : BindResult
    class Refused(val reason: BindRefusal) : BindResult
}

/**
 * The local allowlist: at most one scenario per slot, at most three. It is an app restriction, not a Yandex
 * scope: the iot:control scope covers every scenario of the account. It belongs to one credential generation;
 * [forCredential] with another generation drops every binding. [revision] changes at each change.
 */
class ScenarioAllowlist private constructor(
    val credentialGeneration: Long,
    val revision: Long,
    private val bySlot: Map<ScenarioSlot, ScenarioBinding>
) {
    val bindings: List<ScenarioBinding> get() = ScenarioSlot.entries.mapNotNull { bySlot[it] }

    fun binding(slot: ScenarioSlot): ScenarioBinding? = bySlot[slot]

    fun contains(binding: ScenarioBinding): Boolean = bySlot[binding.slot]?.id == binding.id

    /** Binds [entry] of [catalog] to [slot] after an explicit owner choice. No match by name, no automatic choice. */
    fun bind(slot: ScenarioSlot, entry: CatalogEntry, catalog: ScenarioCatalog): BindResult {
        if (catalog.entries.none { it === entry }) return BindResult.Refused(BindRefusal.NOT_IN_CATALOG)
        if (catalog.credentialGeneration != credentialGeneration) return BindResult.Refused(BindRefusal.STALE_CATALOG)
        if (!entry.active) return BindResult.Refused(BindRefusal.INACTIVE)
        if (bySlot.values.any { it.id == entry.id && it.slot != slot }) return BindResult.Refused(BindRefusal.DUPLICATE)
        return BindResult.Bound(
            ScenarioAllowlist(credentialGeneration, revision + 1, bySlot + (slot to ScenarioBinding(slot, entry.id, entry.name)))
        )
    }

    fun unbind(slot: ScenarioSlot): ScenarioAllowlist =
        if (slot in bySlot) ScenarioAllowlist(credentialGeneration, revision + 1, bySlot - slot) else this

    /** The allowlist for credential [generation]. A new account or token clears every binding. */
    fun forCredential(generation: Long): ScenarioAllowlist =
        if (generation == credentialGeneration) this else ScenarioAllowlist(generation, revision + 1, emptyMap())

    override fun toString() = "ScenarioAllowlist(generation=$credentialGeneration, revision=$revision, ${bySlot.keys})"

    companion object {
        fun empty(credentialGeneration: Long = 0): ScenarioAllowlist = ScenarioAllowlist(credentialGeneration, 0, emptyMap())
    }
}

/** The current allowlist. A future repository in the connected variant persists it; this module keeps none. */
fun interface AllowlistSource {
    fun current(): ScenarioAllowlist
}
