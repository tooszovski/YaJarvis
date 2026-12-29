package local.yajarvis.credential.vault

/**
 * The key cleanup result of one slot (YJ-194, YJ-180 M2). It holds no secret, no key material and no alias, so a
 * caller may show it or record it.
 *
 * Each value is about older keys only: keys of generations that the durable floor or a durable tombstone already made
 * unusable through the vault. The key of the current value stays in every case. A change of a slot is a logical
 * revocation whatever this result is; this result tells only whether the key store also confirmed the deletion.
 */
enum class KeyCleanup {
    /**
     * Each deletion that this process asked for the slot, and each key below the floor that it loaded, was reported
     * as done by the key store, and the key of the floor is not unresolved (see [NEEDS_ROTATION]). Not a claim of
     * physical erasure on the medium or in secure hardware.
     */
    CLEAN,

    /**
     * Older keys can remain: a deletion failed, the floor came from an earlier process and no deletion below it ran
     * yet, the floor is unknown, or the slot failed closed. The values of these keys are still unusable through the
     * vault. `CredentialVault.retryKeyCleanup` can try again.
     */
    PENDING,

    /**
     * PENDING, and this process used the retry limit of the slot. A change that makes a new durable floor, a
     * successful deletion by such a change, or a restart resets the limit.
     */
    RETRY_LIMIT,

    /**
     * The key of the current floor F (F >= 1) can remain with no record that uses it, and the vault has no durable
     * proof either way (YJ-203). Causes: after a load or a proof, no value record at exactly F (missing, older, damaged
     * or unreadable); in this process, a value write at F with an unknown result. The vault never deletes that key by
     * itself and `CredentialVault.retryKeyCleanup` never deletes it (a retry can still delete the keys below F). Only
     * an owner change (replace, remove, reject) that makes a new durable floor above F can delete it. This status
     * stays across a restart while the condition stays, also when no such key is actually present. No value of that
     * key is usable through the vault: a value is usable only at G == F, and no such record is known.
     */
    NEEDS_ROTATION
}
