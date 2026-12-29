# :credential-vault and :credential-vault-android (YJ-172)

Local credential vault for the future connected variant (C3 of YJ-111). Source and synthetic tests only. This is **not** a connected runtime: no app module depends on these modules, the offline APK does not link them, and the runtime gate `VAULT` (YJ-111 D6) stays closed. No real credential, device, network or emulator was used.

| Module | Kind | Content |
|---|---|---|
| `:credential-vault` | pure JVM | `CredentialVault` (implements `CredentialStore` of `:connected-state`), `VaultFormat`, `CredentialLease`, the ports `DurableFiles` and `SlotCipher` |
| `:credential-vault-android` | Android library, minSdk 30 | `AndroidDurableFiles` (no-backup directory, atomic durable replace), `AndroidKeystoreSlotCipher` (AES-256-GCM key in the platform key store for each slot and generation), `AndroidCredentialVault` (composition, one vault for each process), `VaultBinding` (the one-vault rule without Android types) |

Graph: `:credential-vault-android → :credential-vault → :connected-state → :remote-contract`. `:credential-vault-android` exposes `:credential-vault` and `:remote-contract` with `api`, because `CredentialVault` and `MonotonicClock` are in its public API (YJ-180 L7). No new external dependency; no permission (the library manifest is empty).

## Durable state of one slot

Two separate records in one private directory (`noBackupFilesDir/yajarvis-credential-vault/`):

- `slot<N>.fence`: the floor F, the highest generation that was ever reserved. 20 bytes, CRC-32.
- `slot<N>.value`: the envelope `magic | schema | slot | status | iv length | generation G | body length | iv | ciphertext+tag | CRC-32`. The 20-byte header is the AAD. `MISSING` and `REJECTED` are tombstones without iv and body. Limit 8 KiB, checked before the read.
- `vault.ready`: written once, after the first fence records. After it exists, a missing fence record is a lost record (floor unknown), never "never held" (C2 review L6).

The CRC finds damage only. Integrity and confidentiality of a value come from the GCM tag and the key in the platform key store.

## Keys (YJ-185, YJ-180 M2)

- One key for each slot AND generation: the value at G is sealed with a new key under the alias `yajarvis.credential-vault.v2.slot<N>.g<G>`. `seal` refuses an alias that exists, so a key never seals a second value; `open` uses only the key of the asked generation, so an old ciphertext never opens with a new key, and the reverse.
- One reservation allows one commit attempt, so the vault never seals twice at one generation.
- Deletion (`SlotCipher.destroyKeysBelow`) runs only after a durable floor:
  - after `reserveFloor(g)` is `DURABLE`: each key below g;
  - after a durable tombstone (`MISSING` or `REJECTED`) at g: the key of g too;
  - after a commit at g that certainly wrote no record (seal failed, or the value write was `NOT_APPLIED`): the key of g.
- No deletion after an `UNCERTAIN` or `NOT_WRITTEN` floor, and none after an `UNCERTAIN` value write (the new record can be visible after a restart). No deletion at load: the floor that a load reads is visible, not proven durable.
- A failed deletion does not fail the change. The durable floor already hides those values (logical revocation). The failure is no longer silent (YJ-194): see "Key cleanup" below.
- Effect, once the cleanup of the slot is `CLEAN`: a removed, rejected or replaced value, a `.tmp` remnant of it, or an older snapshot of both records that comes back, has no key in the provider, so the app cannot decrypt it. This is a crypto tombstone for the app UID. It is **not** a claim of physical erasure on the medium or in secure hardware, and hardware backing of the key is not claimed. While the cleanup is `PENDING`, the protection of an older value is the durable floor only.
- In Android, `deleteEntry` is called in exactly one place (`destroyKeysBelow`), only for an alias of this scheme for the slot, parsed back exactly, below the bound. The source policy test pins it.
- The earlier fixed alias `…slot<N>.v1` is not read or deleted. It was never used on a device (the `VAULT` gate stayed closed).

## Key cleanup (YJ-194, YJ-180 M2)

A change (`Applied` receipt) is a **logical revocation**: the durable floor, and for a removal or rejection the durable tombstone, make each older value unusable through the vault. Key destruction is a separate, non-secret result for each slot:

- `CredentialVault.keyCleanup(slot)` → `KeyCleanup.CLEAN | PENDING | RETRY_LIMIT | NEEDS_ROTATION`. No key material, no alias, no value. No port call.
  - `CLEAN`: the key store reported each deletion that this process asked for the slot as done, nothing is pending below the floor that it loaded, and the key of the floor is not unresolved. Not a claim of physical erasure or of retention.
  - `PENDING`: older keys can remain. Causes: a `destroyKeysBelow` call threw; the floor came from an earlier process (above 1) and no deletion below it ran in this process; the floor is unknown; the slot failed closed; the vault is not loaded.
  - `RETRY_LIMIT`: `PENDING`, and the retry limit of the slot is used.
  - `NEEDS_ROTATION` (YJ-203): the key of the current floor F (F >= 1) can remain with no record that uses it, and the vault has no durable proof either way. Causes: a load (or a proven floor) found no value record at exactly F (missing, older, damaged or unreadable); a value write at F in this process had an `UNCERTAIN` result. A visible old or missing record after a restart does not show that an uncertain write cannot come back, so the vault never deletes the key of F then. `retryKeyCleanup` can still delete the keys below F but never the key of F, and the slot stays `NEEDS_ROTATION`. Only an owner change (replace, remove, reject) whose new floor above F is `DURABLE` deletes it; at `Long.MAX_VALUE` no such change is possible, so it stays blocked; the vault makes no change by itself. The status is computed again at each load, so it stays across restarts while the condition stays, also when no such key is actually present (for example after an uncertain fence of a removal, which made no key). A value record at exactly F settles the key: a value at F uses it, and a tombstone at F shows that the one commit attempt at F made no key.
- `CredentialVault.retryKeyCleanup(slot)`: one explicit attempt by the owner. The vault never calls it by itself, runs no timer and deletes nothing at load. Bounded: one `destroyKeysBelow` call for each call, and at most `MAX_CLEANUP_ATTEMPTS` (3) counted calls for each slot until the slot is clean, a change makes a new durable floor, or the process restarts. Only for a slot with no change in progress and a known floor.
- A floor that this process did not make durable itself (loaded, or proven after an unreadable fence) is checked and written again before the deletion: the fence record must show the floor in RAM (else the slot fails closed, as for a lease), and only a `DURABLE` write allows the deletion. `NOT_APPLIED` or `UNCERTAIN` deletes nothing; the record holds the same floor in either case, so the slot stays usable.
- A later change also deletes: its durable floor is at or above each pending bound, so a successful deletion of that change makes the slot `CLEAN`.
- The retry never changes a status or a lease: the values of the deleted keys are already unusable.
- `SlotCipher.destroyKeysBelow` returns normally only when the key store reported each key as deleted. The Android cipher checks `containsAlias` after each `deleteEntry` and throws when the alias is still there.
- A commit at g that certainly wrote nothing (seal failed, or `NOT_APPLIED`) is proof in this process only: a retry in the same process can delete the key of g. After a restart that proof is gone (`NEEDS_ROTATION`).
- C5/C8 must show "removed; key cleanup pending" for `PENDING`, "key cleanup needs a new credential change" for `NEEDS_ROTATION` (offer the owner replace or remove; do not offer the retry as a fix), and must not show "key destroyed" for any state other than `CLEAN`. The enum is the whole projection: no generation, alias or key detail leaves the vault.

## Protocol

Each change of a slot (replace, remove, reject):

1. `reserveFloor(slot, g)`: refuse `Long.MAX_VALUE` before changing the floor; otherwise read the fence record again; it must show the floor in RAM (else the slot fails closed, `UNCERTAIN`). Then replace the fence record with F = g. After `DURABLE`, delete the keys below g. The repository publishes nothing before this returns.
2. Only after `DURABLE`: the repository publishes and announces the RAM fence.
3. `commitStaged(stage, g)` (seal with the new key of g) or `commit(slot, MISSING|REJECTED at g)`: replace the value record at exactly G = g.
4. The repository publishes and announces the new status.

Load rule: a value is usable only when G == F and the status is `CONFIGURED_UNVERIFIED`. G < F, a missing value record under F > 0, or a damaged value record is `STORAGE_UNAVAILABLE` at F. A damaged, missing (after `vault.ready`) or unreadable fence record, or G > F, is an unknown floor (generation -1): the repository refuses writes to that slot. An unreadable `vault.ready`, or a first set-up that cannot be made durable, makes `loadStatus` throw (YJ-111 F4).

`DurableFiles.replace` on Android: write `<name>.tmp`, `fsync` it, `rename(2)` it over `<name>`, `fsync` the directory. A failure before the rename is `NOT_APPLIED`; at or after it, `UNCERTAIN`.

Directory (YJ-194): `AndroidDurableFiles.prepare` creates the vault directory when it is missing and then syncs the parent directory, also when the directory already existed (an earlier process can have died between the create and the sync). It makes the adapter only after a successful sync; else it throws `VaultDirectoryUnavailable` (no message, no path), `AndroidCredentialVault.create` makes no vault, and a later call tries again. The logic is `DirectoryPreparation` over the `DirectorySteps` port, without Android types. `android.util.AtomicFile` is not used, because the vault needs the directory sync after the rename and a three-way result; I did not check whether `AtomicFile` syncs the directory.

## Runtime rules

- **Uncertain fence.** `UNCERTAIN` (or an exception) blocks the slot until restart: no lease, no stage, no write, no `provenFloor`. The repository publishes it unavailable with an unknown floor and never retries it.
- **Not written.** `NOT_APPLIED` of the fence: the old fence record is certainly in place; the old value stays usable; nothing is published.
- **Failed commit.** The durable F already hides the old value. An uncertain commit also blocks leases until a new commit. A retry at g + 1 is safe.
- **Stages.** RAM only, one per slot, 1 to 4096 characters of `0x21..0x7E`, copied into a byte array that each path erases. Lifetime 120 s (C2 review L4). Each vault call erases the expired stages of all slots (YJ-180 L1); an idle timer is still a caller task (C5). `discardAllStages()` for leaving provisioning. The serial base is random for each process (`SecureRandom` in `AndroidCredentialVault`), so a stage ID never repeats across a restart (L3). `stage()` takes the vault lock: not for the main thread.
- **Lease.** `leaseIfGeneration(slot, g)` reads the value record and the fence record and decrypts with the key of g for each request, only when this process knows G == F == g, the status is configured and no change is in progress. Both records must show g (YJ-180 M1). `CredentialLease` is single-use: `consumeInto(buffer, offset)` copies once and erases; `close()` erases; no String, no CharArray, `toString` shows slot and generation only. A failed tag, a lost key or a damaged record blocks leases of the slot until a new commit; a thrown cipher error or an unreadable fence record does not. A lease taken before a change keeps its old value of its old generation (it is ordered before the fence); no lease of an old generation is made after the fence.
- **Fence contradiction.** A fence record that is missing, damaged or shows another floor than the RAM floor (a second writer, a rollback) fails the slot closed until restart: no lease, stage, write or proof; `reserveFloor` gives `UNCERTAIN`, so the repository publishes the floor as unknown. The vault writes nothing, so it never lowers a floor that another writer raised.
- **Proven floor.** Only for a fence record that was unreadable (I/O) at load, by a successful read again. Never for a damaged or missing record or an uncertain slot. The slot then stays unusable for leases until a new commit.
- **One vault.** The engine refuses a second vault over the same `DurableFiles` instance (`IllegalStateException`). `AndroidCredentialVault.create` returns one vault for each process; a call with another canonical directory or another clock instance throws `VaultBindingConflict` and makes nothing. The fence reads above are a second line against a second writer; they cannot stop two writers that write at exactly the same time, which the one-vault rule prevents. One process for the directory is an app rule (no multi-process lock).
- **Set-up.** Before `vault.ready`, each slot with no value record and a fence record of 0 (or none) gets its fence record written again, so a fence record of an interrupted set-up that is visible but not synced is durable before `vault.ready`.
- **Locks.** Writer lock of the repository, then the vault lock. All port calls run under the vault lock, so no lease runs while a floor write is in progress.

## Crash matrix

`CrashMatrixTest` runs the real repository over the real vault and a simulated disk (`SimulatedDisk`): for each change kind (first replace, replace, remove, reject), a process death before each of the 8 disk steps and an I/O fault at each step (also "rename fails after its effect"), each restarted from a process-death image (every rename kept) and from a power-loss image (only synced data kept). g is the new generation, "old" is the state before the change.

Timelines (YJ-194): after an I/O fault, the process that continues and its two restart images are three alternative timelines of one moment. Each image gets its own copy of the disk **and** of the test key store (`VaultProcess.forkAfterProcessDeath` / `forkAfterPowerLoss`, `ForkableCipher.fork`), so a key that one timeline makes or deletes never reaches a sibling. Sequential restarts of one timeline (`afterProcessDeath` / `afterPowerLoss`) share the key store. `siblingTimelinesHaveIndependentKeyStores…` pins this.

| Point | Result in the process | Restart, process death image | Restart, power loss image |
|---|---|---|---|
| Death before fence temp write or sync | none (died); nothing published | old (old value usable) | old |
| Fault at fence temp write or sync | `Refused(FENCE_NOT_WRITTEN)`; nothing published; old value usable; retry works | old | old |
| Death before fence rename | none; nothing published | old | old |
| Fault at fence rename, no effect | `Failed(FENCE_UNCERTAIN)`; unavailable at g, floor unknown, slot blocked | old | old |
| Fault at fence rename, after effect | `Failed(FENCE_UNCERTAIN)`; as above | unavailable at g | old |
| Death before fence directory sync | none; nothing published | unavailable at g | old |
| Fault at fence directory sync | `Failed(FENCE_UNCERTAIN)` | unavailable at g | old |
| Death before value temp write or sync | none; fence published | unavailable at g | unavailable at g |
| Fault at value temp write or sync | `Failed(STORAGE_COMMIT_FAILED)`; old value never leased; retry at g + 1 works | unavailable at g | unavailable at g |
| Death before value rename | none; fence published | unavailable at g | unavailable at g |
| Fault at value rename, no effect | `Failed(STORAGE_COMMIT_FAILED)` | unavailable at g | unavailable at g |
| Fault at value rename, after effect | `Failed(STORAGE_COMMIT_FAILED)` (result unknown) | new state at g | unavailable at g |
| Death before value directory sync | none; fence published | new state at g | unavailable at g |
| Fault at value directory sync | `Failed(STORAGE_COMMIT_FAILED)` (result unknown) | new state at g | unavailable at g |
| No death, no fault | `Applied` | new state at g | new state at g |

In every row: the old value is usable after a restart only when the fence record is not on the disk and no durable fence was acknowledged; a new value is leased only at g and only from its own record; no stage survives; the floor stays known; the next change in the new process gets a higher generation and is the only value that is leased.

## Tests (host, synthetic)

| Area | Tests |
|---|---|
| Golden records, damage, AAD | `VaultFormatTest` (golden fence, ready, tombstone and value layouts; each damaged byte refused; shape checks; a changed header fails a real AES-GCM tag of the host JCE) |
| Load table | `CredentialVaultTest.aFreshVault…`, `aSetUpThatIsNotDurable…`, `anUnreadableReadyRecord…`, `aRestartReports…`, `aDamagedValueRecord…`, `aValueRecordBelowTheFloor…`, `aValueRecordAboveTheFloor…`, `aDamagedOrLostFloorRecord…`, `anUnreadableFloorRecord…` |
| Order, lease, commit rules | `eachChangeWritesTheFloorRecordBeforeTheValueRecord`, `aLeaseMatchesOnlyTheExactGenerationAndIsSingleUse`, `noLeaseRunsWhileAChangeWaitsForItsCommit`, `aLostKeyOrADamagedRecordBlocksLeasesUntilANewCommit`, `theVaultRefusesACommitThatIsNotAtTheReservedFloor`, `aSealFailureFailsTheCommitAndTheOldValueNeverComesBack` |
| Stages | `aStageAccepts…`, `aSlotHoldsOneStage…`, `aStageEndsAfterItsLifetime`, `aStageIdOfAnEarlierProcessNeverMatchesAStageOfALaterOne`, `aStageIsRefusedBeforeTheLoad` |
| Crash matrix | `CrashMatrixTest` (above) |
| Privacy | `noCanaryReachesAnyTextOrAnyRecordWithEitherCipher` (texts and stored bytes, toy cipher and JCE AES-GCM) |
| Second vault (YJ-185, M1) | `VaultReadinessTest.aSecondVaultOverTheSameFilesInstanceIsRefused`, `aSecondVaultNeverLeasesAValueThatTheFirstOneFenced…` (value record and old key still there, only the fence changed), `aStaleVaultNeverLowersAFloorThatAnotherVaultRaised`, `aFenceRecordThatWentBackFailsTheSlotClosed`, `aFenceRecordThatCannotBeReadNow…`; `:credential-vault-android` `VaultBindingTest` (same instance, contradictory directory or clock fails closed, failed make, 8 threads at a barrier make one vault) |
| Keys (YJ-185, M2) | `eachValueGetsItsOwnKeyAndEachChangeDeletesTheOlderKeysAfterItsDurableFloor` (a check inside each deletion: the key is at most the durable floor and no visible or durable record is a value of it), `anOldCiphertextNeverOpensWithTheNewKey…`, `aRollbackOfBothRecordsToAnOlderSnapshotFindsNoKey`, `aReservationAllowsOneCommitAttemptAndNoKeyIsEverMadeTwice`, `aCommitThatCertainlyWroteNothingDeletesItsKeyAndAnUncertainOneKeepsIt`, `anUncertainFenceDeletesNoKey…`, `aProcessDeathAtEachStepDeletesNoKeyBeforeTheDurableFloor` (replace, remove, reject × 9 death points × 2 images), `aStaleGenerationNeverGetsTheNewValue`; `VaultFormatTest` (real AES-GCM: another generation key fails); `VaultBindingTest.eachAliasNames…` (alias parse) |
| Key cleanup (YJ-194, M2) | `KeyCleanupTest`: a failed deletion after a removal is `PENDING` (the key is still there, the value is revoked), a failed retry stays `PENDING`, a successful retry is `CLEAN`, and no older key comes back after a restart or a rollback of both records; the retry is explicit and bounded (no deletion from leases, stages, expiry or status reads; `RETRY_LIMIT` after 3 calls and no key store call after it; a new durable floor cleans up); after a restart the load deletes nothing and reports `PENDING`, and the retry writes the loaded floor again and deletes only after that write is durable (also after "process death, cache not written"); a fence record that contradicts the floor at the retry fails the slot closed and deletes nothing (also in the same process); a fresh slot and a loaded floor of 1 are `CLEAN`. YJ-203: a failed value write and failed deletions, then a restart, at floor 1 and at floors 2 and 3 give `NEEDS_ROTATION` after each restart, and no retry deletes the key of the floor (the process that continues has the proof and deletes it); an uncertain write keeps the key of the floor in the process and in both restart images (usable when its record is visible); an owner replace or remove with the next durable floor deletes it and gives `CLEAN`; a contradictory fence record at the retry deletes no key, with and without a restart |
| Directory (YJ-194) | `:credential-vault-android` `DirectoryPreparationTest` (scripted steps: new and existing directory accepted only after the parent sync; a failed sync fails closed for both; a directory that cannot be made fails closed without a sync; a lost create race; no parent), `AndroidVaultSourcePolicyTest.theAdapterIsMadeOnlyAfterTheDirectoryEntryIsSynced` |
| Erasure (YJ-185, M3) | `everyStagePathErasesTheStagedBytes` (commit, newer stage, discard, discard all, other stage ID, expiry swept by another slot, seal failure, write failure, late expiry, uncertain fence, refused stage), `aStageBeforeTheLoadIsErased`, `everyLeasePathErasesThePlaintext` (consume, close, no room, `use` on a failure, wrong-size provider output). The test vault gets its stage buffers from an internal allocator, so the test holds the same arrays. |
| Interleave (YJ-185, M3) | `aLeaseOnAnotherThreadWaitsWhileTheFloorIsWrittenAndThenGetsNoOldValue`, `aChangeOnAnotherThreadWaitsForALeaseInProgress` (latch, then the test waits until the other thread is `BLOCKED` on the vault lock), `racingLeasesAndChangesNeverGiveTheValueOfAnotherGeneration` (`CyclicBarrier`, 149 rounds) |
| Set-up crashes (YJ-185, M3) | `aDeathOrAFaultAtEachSetUpStepNeverLosesAFloor` (20 set-up steps × death or fault × 3 images, also "process death, cache not written", then a power loss) |
| Source rules | `VaultSourcePolicyTest` (engine: no `javax.`, `android.`, `java.io`, `java.nio`, network, log, `String(` from bytes, test doubles); `:credential-vault-android` `AndroidVaultSourcePolicyTest` (manifest has no permission or component; crypto only in the cipher; `android.system` only in the file adapter; `noBackupFilesDir`; sync, rename, directory sync order; exactly one controlled `deleteEntry`; a key only from `seal` after a `containsAlias` guard; the vault made only inside the binding of the canonical directory) |

`ToyCipher` is a deterministic test double and not cryptography; it models a key store with one key for each slot and generation, no reuse and `destroyKeysBelow`. `JceTestCipher` is host AES-GCM with synthetic keys for each slot and generation; neither one stands for the platform key store.

The parent runs `:connected-state:test`, `:credential-vault:test` and `:credential-vault-android:testDebugUnitTest` (plus compile and lint of the Android module) on the pinned host. The tasks YJ-194 and YJ-203 ran no build or test.

## Open gates (not proven by this slice)

1. **API 30 proof (YJ-111 T3, G3).** Not run: key creation, seal and open with the platform key store, the key is not exportable, `aliases()`, `containsAlias` and `deleteEntry` behave as the cipher expects, records are under `noBackupFilesDir`, and `Os.rename`/`Os.fsync` work on the directory. Hardware backing of the key on Duo Max: UNKNOWN. A key deleted through the provider is not proven to be erased in secure hardware.
2. **Storage durability.** What `fsync` and `rename` promise on the device storage under a real power loss is not proven; the crash matrix models the POSIX contract only.
3. **Composition (C7).** One vault for each process is enforced (`AndroidCredentialVault` binding, engine check for one `DurableFiles` instance) and the fence reads stop a stale second vault. One process for the directory stays an app rule: there is no file lock across processes. One repository over the vault is a caller rule (L5: `loadStatus` returns the cached report). Calls must come from the `state-writer` thread (F7); there is no time limit for a key store call under the writer lock.
4. **Unknown-floor erase.** No vault-level erase or floor reset. A slot with an unknown floor stays refused until the owner clears the app data. Owner decision.
5. **Remnants.** A removal replaces the value record with a tombstone; the old ciphertext is unlinked, not erased on the medium. A `.tmp` record of a failed write can remain until the next write of that name; it holds ciphertext or a header only. Since YJ-185 the key of such a remnant is deleted after the next durable floor of the slot (see Keys), so the app cannot decrypt it; the bytes stay on the medium until the file system reuses them. A key of a change that died after its seal stays until the next durable floor of that slot or an explicit `retryKeyCleanup` (no deletion at load); the slot reports `PENDING` meanwhile (YJ-194). The pending state is in RAM only: after a restart, each slot with a floor above 1 reports `PENDING` again until a deletion runs. A key at the floor itself with no value record at that floor (a change that died or failed after its seal) is `NEEDS_ROTATION` after each restart and stays until the next owner change of that slot (YJ-203); there is no durable record that could prove it unused, and this slice adds none.
6. **Directory sync on the device.** `prepare` requires a successful `fsync` of the parent directory (YJ-194), but whether `fsync` on a directory makes the entry durable on the device storage, and whether `noBackupFilesDir` itself is durable, is part of the API 30 proof (T3, G3).
7. **Status after a lease failure.** A lost key or a damaged record blocks leases, but the vault cannot tell the writer; the published status stays configured. C4/C5 must map the null lease (`CREDENTIAL_CHANGED`) to an owner message or a status change.
8. **Transport binding (C4).** `leaseIfGeneration` is the lease of D1 step 3; no transport uses it yet.
9. **Callers (C5, C8).** Wire `discardAllStages()` to leaving provisioning; show "result unknown" for `FENCE_UNCERTAIN`, `STORAGE_COMMIT_FAILED` and `ANNOUNCE_FAILED` (C2 review L2); C2 review L5.
10. **Gates of the connected variant (C6).** `app/panel_gate.py` does not scan these modules; when the connected variant links them, C6 must add rules for them.
