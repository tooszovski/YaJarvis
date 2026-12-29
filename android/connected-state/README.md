# :connected-state (YJ-101, integrated by YJ-127)

Pure JVM state writer for the connected build: Yandex scenarios (YJ-052) and the external AI text ask (YJ-057). Source only. This module is **not** a connected runtime and does not make the connected build GO (YJ-111: NO-GO for each runtime slice, a Duo Max install and a release candidate).

- No Android code, no network, no HTTP client, no credential value, no platform key storage, no persistence, no new dependency.
- Registered in `android/settings.gradle.kts` (YJ-127). Its only dependency is `:remote-contract`. No app module depends on it, so the offline APK does not link it. `app/panel_gate.py` scans a fixed module list that does not include it.

Module graph: `:connected-state → :remote-contract`; `:app → :remote-contract`; nothing depends on `:connected-state`.

## What it does

`ConnectedStateRepository` is the single writer of the connected state in one process. It owns one immutable `ConnectedSnapshot`:

| Part | Content | Lifetime |
|---|---|---|
| `allowlist` | `ScenarioAllowlist` of `:remote-contract`, bound to the current Yandex token generation | RAM only, starts empty, never restored |
| `ai` | `AiConfiguration` (provider, reviewed model ID or null, enabled, generation) | RAM only, starts disabled |
| `credential(slot)` | `CredentialState` (status and generation) for each of the four slots | Loaded once from `CredentialStore.loadStatus()` |

The coordinators read it through `allowlistSource`, `aiConfigurationSource` and `credentialStatusSource`. These are the read-only ports that `ScenarioCoordinator` and `ExternalAiCoordinator` already take.

### Write order

Each write runs under one writer lock:

1. Publish a new immutable snapshot.
2. Call the `InvalidationTarget` of each affected coordinator, synchronously.
3. Return a `MutationReceipt`: `Applied(version, revocation)`, `Unchanged`, `Refused(reason)` or `Failed(reason)`. `alreadySending` is true when a request under the old state had passed its send boundary (`Revocation.ALREADY_SENDING`), or when the result is unknown.

This is the writer side of "The exact bound" in `android/remote-contract/README.md`.

### Rules in the code

- **Credential change in two publications.** (1) Publish the slot as `STORAGE_UNAVAILABLE` under the new generation, then announce. (2) `CredentialStore.commit`. (3) Only after a successful commit, publish the new status and announce again. A failed or throwing commit leaves the slot unavailable. There is no fallback to the old value.
- **Yandex token change clears the scenario bindings** (`ScenarioAllowlist.forCredential`). This applies to replace, remove and reject.
- **AI key or AI selection change** raises `AiConfiguration.generation`. The AI invalidation (`ExternalAiCoordinator.invalidate()`) drops the one-shot approval.
- **Rejection only for the sent generation.** `rejectCredential(slot, sentGeneration)` refuses a generation that is no longer current (`STALE_GENERATION`). A late 401/403 never overwrites a newer credential.
- **Overflow.** A version, generation or revision at `Long.MAX_VALUE` gives `GENERATION_EXHAUSTED`. Nothing is published.
- **Fail closed.** Before `open()`, every slot is `STORAGE_UNAVAILABLE` and every write is `NOT_OPEN`. A failing invalidation publishes a closed snapshot (all slots unavailable, AI disabled) and refuses every later write (`CLOSED`). A write from inside an invalidation callback is `BUSY`.
- **No network under the lock.** The lock covers the publication, the invalidation calls and the local `commit`. A request in flight holds no lock of this class, so a write does not wait for it. Readers never take the lock.
- **Model profiles stay empty.** `selectAiModel` accepts only null or an ID of `ModelRegistry.REVIEWED`, which is empty in this build.

### YJ-127 fixes

- **F4, failed load.** If `loadStatus()` throws, `open()` publishes every slot `STORAGE_UNAVAILABLE` at generation 0 with `open = false`, announces it to both coordinators, and returns `Failed(STORAGE_LOAD_FAILED)`. Every later write (credential, allowlist, AI) is `Refused(STORAGE_UNAVAILABLE)` until the process restarts. The slots never leave generation 0, so the process never proposes a generation below the one that the store holds.
- **F4, one corrupt slot.** The store reports a corrupt slot as `STORAGE_UNAVAILABLE` with its generation floor, or with a negative generation when the floor is unknown (then 0). With a known floor the slot accepts only replace and remove; with an unknown floor it accepts neither (YJ-157 M2, below). A rejection of it is `Refused(STORAGE_UNAVAILABLE)`: no request carried its generation. The other slots keep their normal policy.
- **No reused generation (YJ-126 gap 3).** Each change uses the current generation plus one: after a failed commit, after an erase, after a rejection. The F4 start at 0 never advances. The coordinators keep a rejected value, so a reused value would block a new credential.
- **F5, consent per provider.** A provider change sets `enabled = false`. A model change within one provider keeps consent. Each change raises the AI generation, so an A → B → A round trip never restores the generation that an old approval holds.
- **Idempotent rejection (YJ-126 gap 2).** The rejection raises the generation, so a repeated report of the same `rejectedGeneration()` value is `STALE_GENERATION`: no publication, no announcement.

### YJ-157 fixes (C2 review M1–M3)

- **M1, consent bound to the shown provider.** `setAiEnabled(Boolean)` is gone. The UI takes `snapshot().aiConsentPrompt()`, renders the consent text from `prompt.provider` (label and host), and passes the same prompt to `grantAiConsent(prompt)` at the tap. The grant applies only while the repository, the provider and the AI generation are the ones of the prompt; otherwise `Refused(STALE_CONSENT)` and consent stays off. Each AI change (provider, model, AI key, consent) raises the AI generation, so a queued provider change, a provider round trip A → B → A or a key change before the tap makes the prompt stale. A second tap with the same prompt is stale too. `revokeAiConsent()` needs no prompt and is never refused for a mismatch.
- **M2, unknown floor.** A slot that `loadStatus()` reports with a negative generation (or a null entry) opens `STORAGE_UNAVAILABLE` at 0 with `snapshot().floorUnknown(slot) == true`. `replaceCredential` and `removeCredential` are `Refused(FLOOR_UNKNOWN)` before any store call, so no attempt writes or burns a generation below a durable value. The only way out in the process is `recoverCredentialFloor(slot)`: it asks `CredentialStore.provenFloor(slot)` once. No proof (null, negative, exception) is `Refused(FLOOR_UNKNOWN)` with no publication. A proof publishes the slot unavailable at the proven floor, clears `floorUnknown`, moves the Yandex allowlist or the AI generation, and announces. The next change continues above the floor. A failed load (whole store) keeps every slot `floorUnknown` and refuses every write until restart, as before.
- **M3, exact stage.** Provisioning stages a value in the store and gets a `StageId(slot, serial)`. `replaceCredential(stage)` commits exactly that stage through `CredentialStore.commitStaged(stage, generation)`. The repository checks `holdsStage(stage)` before the fence: an unknown, replaced, already applied or pre-restart stage is `Refused(STAGE_UNKNOWN)` and never fences a good credential (closes L3). A stage lost between the check and the commit fails the commit and leaves the slot fenced. Every result other than `Applied` (each refusal, a failed commit, a failed announcement, `BUSY`, `CLOSED`, `NOT_OPEN`) calls `discardStaged(stage)` before the lock is released. The port states that staged values are RAM-only, one per slot, and never survive a restart.
- **Source gate (L7).** `SourcePolicyTest` also refuses `System.`, `Runtime.getRuntime`, `ProcessBuilder`, `kotlin.io`, `File`, `reflect`, `Class.forName`, `Preferences`, `DataStore`, `Serializable`, `toCharArray` and `toByteArray` in the main sources.

#### Consumer changes (no consumer exists yet; nothing outside this module calls it)

| Before | After |
|---|---|
| `setAiEnabled(true)` | `grantAiConsent(snapshot().aiConsentPrompt())`, with the prompt taken when the text was shown |
| `setAiEnabled(false)` | `revokeAiConsent()` |
| `replaceCredential(slot)` | `replaceCredential(stageId)`; the slot comes from `stageId.slot` |
| `CredentialStore.commit(slot, state)` for a value | `CredentialStore.commitStaged(stage, generation)`; `commit` is for `MISSING` and `REJECTED` only |
| — | `CredentialStore.holdsStage`, `discardStaged`, `provenFloor` (default `null`: no proof) |
| — | `ConnectedSnapshot.floorUnknown(slot)`, `recoverCredentialFloor(slot)` |
| — | `MutationRefusal.STALE_CONSENT`, `FLOOR_UNKNOWN`, `STAGE_UNKNOWN` (an exhaustive `when` needs three new branches) |

## Wiring (future connected composition, not done here)

```kotlin
val repo = ConnectedStateRepository(store)            // store: a real CredentialStore, not in this module
val scenario = ScenarioCoordinator(clock, repo.allowlistSource, repo.credentialStatusSource, binding, admission)
val ai = ExternalAiCoordinator(clock, repo.aiConfigurationSource, repo.credentialStatusSource, binding, admission = admission)
repo.open(
    InvalidationTarget { scenario.allowlistOrCredentialChanged() },
    InvalidationTarget { ai.invalidate() }
)                                                      // before remote admission opens
// Consent: keep the prompt that the screen rendered; pass it at the tap.
val prompt = repo.snapshot().aiConsentPrompt()         // render prompt.provider.label and prompt.provider.host
repo.grantAiConsent(prompt)                            // STALE_CONSENT: render the new prompt
// Provisioning: the store stages the value and returns its ID; the writer commits exactly that ID.
repo.replaceCredential(stageId)
// After each return of launch/loadCatalog/send: the worker posts the report to the state-writer thread and waits
// (F7), with RemoteFeatures.busy held, before the next admission:
scenario.rejectedGeneration()?.let { repo.rejectCredential(CredentialSlot.YANDEX_SCENARIO_TOKEN, it) }
ai.rejectedGeneration(ask.provider)?.let { repo.rejectCredential(ask.provider.credential, it) }
```

## Tests

`src/test/kotlin/state/` only. Synthetic canaries, a status-only `FakeCredentialStore` with a scoped value-if-generation lease, and a `FakeYandexTransport` that follows the four-step order of `RemoteTransport` (lease, "connect", consume, write) and can answer a given status. No real token, socket, DNS, file or sleep. Races use latches, transport hooks and the monitor state of a thread.

| Acceptance criterion | Tests |
|---|---|
| Module registered, prototype matches the C1 contract | the whole suite compiles against `:remote-contract` and drives the real coordinators |
| F4: failed load refuses every write until restart | `WriterIntegrationTest.aFailedLoadRefusesEveryWriteUntilRestart`, `aRestartAfterAFailedLoadContinuesAboveTheStoredGeneration`, `ConnectedStateRepositoryTest.anUnreadableStoreOpensWithEverySlotUnavailable` |
| F4: one corrupt slot, overwrite and erase only, other slots unchanged | `oneCorruptSlotPermitsOnlyOverwriteAndEraseAndTheOtherSlotsKeepTheirPolicy` |
| No reused generation | `aSlotNeverUsesAGenerationValueTwice`, `aCatalogRejectionIsReportedAfterTheReturnAndANewTokenGetsAnUnusedGeneration`, `aStorageCommitFailureFailsClosedWithoutFallback` |
| F5: consent off on provider change, all six provider pairs | `eachProviderChangeDisablesConsentAndAnnouncesToAi`, `theSameProviderAgainKeepsConsentAndPublishesNothing`, `anAiSelectionChangeInvalidatesTheRealAiCoordinator` |
| Stale one-use approvals | `aProviderRoundTripNeverRestoresTheApprovedState`, `aYandexReplacementClearsBindingsAndInvalidatesOnlyScenarios`, the race tests of the prototype |
| `rejectCredential` fencing and stale rejection | `aPostRejectionReportedAfterTheReturnAppliesOnceAndARepeatedReportChangesNothing`, `aLateRejectionAfterAReplacementInFlightIsStaleAndTheNewTokenStays`, `aThrownAiKeyCommitFencesTheSlotAndALateRejectionIsStale`, `aStaleRejectionNeverOverwritesANewerCredential` |
| Failed commit, no fallback | `aThrownAiKeyCommitFencesTheSlotAndALateRejectionIsStale`, `aFailedCommitWhileAPostIsPastItsBoundaryReportsAlreadySending`, `aStorageCommitFailureFailsClosedWithoutFallback` |
| Invalidation before return, atomic publication | `eachWriteIsVisibleBeforeItsInvalidationAndCompleteWhenItReturns`, `aFailedAnnouncementAfterTheCommitClosesTheRepository`, `aSecondWriterWaitsForACommitInProgressWhileReadersSeeTheFence` |
| Send-boundary races with the real `ScenarioCoordinator` | prototype tests `aTokenReplacement…`, `anUnbind…`, `aTokenRemoval…`, `aCatalogGet…`, `aWriterDoesNotWaitForARequestInFlight` |
| No credential retention, no canary in text | `SourcePolicyTest` (also refuses `CharArray` and `ByteArray`), `noCanaryReachesPublishedStateReceiptsOrStatus`, `aSlotNeverUsesAGenerationValueTwice`, `HardeningTest.noCanaryReachesAStageIdAPromptOrAReceiptOfTheNewPaths` |
| YJ-157 M1: consent bound to the shown provider, stale or mismatched consent fails | `HardeningTest.aConsentPromptGrantsConsentOnlyForTheProviderItShows`, `aProviderChangeQueuedBeforeTheTapMakesTheShownConsentStaleForEveryPair`, `aProviderRoundTripMakesTheOldPromptStaleAlthoughTheProviderMatches`, `anAiKeyChangeAfterThePromptMakesTheConsentStale`, `aPromptOfAnotherRepositoryIsStale`, `aSecondTapWithTheSamePromptChangesNothing`, `revokingConsentNeedsNoPromptAndIsNeverRefusedForAMismatch`, `aTapQueuedWithAProviderChangeOnTheWriterNeverEnablesTheOtherProvider` |
| YJ-157 M2: unknown floor refuses unsafe writes, recovery only with a proof | `HardeningTest.anUnknownFloorRefusesEveryCredentialWriteAndNeverReachesTheStore`, `aFloorRecoveryWithoutProofChangesNothing`, `aProvenFloorReopensTheSlotAboveIt`, `aProvenYandexFloorMovesTheAllowlistToTheNewGeneration`, `WriterIntegrationTest.oneCorruptSlot…`, `aFailedLoadRefusesEveryWriteUntilRestart` |
| YJ-157 M3: exact stage ID, discard on every non-applied path | `HardeningTest.aReplacementCommitsExactlyItsStage`, `aSecondStageBeforeTheCommitNeverChangesTheCommittedValue`, `aStageReplacedDuringTheCommitFailsClosedAndCommitsNeitherValue`, `aReplacementWithoutAHeldStageNeverFencesAGoodCredential`, `aFailedCommitLeavesNoStage`, `aFailedFenceAnnouncementDiscardsTheStageBeforeAnyCommit`, `aReplacementFromInsideAnInvalidationIsBusyAndDiscardsItsStage`, `WriterIntegrationTest.aFailedLoadRefusesEveryWriteUntilRestart`, `ConnectedStateRepositoryTest.beforeOpenEverySlotIsUnavailableAndNoWriteIsAccepted`, `generationOverflowIsRefusedBeforeAnyPublication` |
| YJ-157 process death model | `HardeningTest.aProcessDeathAfterTheStageDropsTheStagedValue`, `aProcessDeathBetweenTheFenceAndTheCommitKeepsTheOldDurableStateAndNoStage`, `aProcessDeathAfterTheCommitRestoresTheNewValueAndNoStage`, `aProcessDeathAfterAFailedCommitKeepsTheTombstoneAndNeverTheOldValue`, `aRemovalSurvivesARestartAsATombstoneAndGenerationsStayMonotonic`, `WriterIntegrationTest.aRestartAfterAFailedLoadContinuesAboveTheStoredGeneration` |

`FakeCredentialStore` models the port rules: one RAM-only stage per slot under its `StageId`, a durable floor per slot that each commit must exceed, a durable tombstone before a failed commit, `provenFloors` for recovery, and `restart()`, which gives a new store over the durable part only (no stage).

The parent runs `:connected-state:test` on the pinned host. This task ran no build or test.

## Remaining gaps

### Durable vault (C3)

- **No real credential store.** `CredentialStore` is a port. There is no platform key storage, envelope, no-backup file, atomic file replace or crash recovery. The store must also offer the atomic `valueIfGeneration` lease to the transport; only the fake does that.
- **Durable fence (F6).** The fence is in RAM. A process death before `commit` completes restores the old value at restart unless the vault writes a durable tombstone with the new generation first.
- **Durable removal fence.** A process death after the fence of a removal but before its commit brings the removed value back at restart; the owner never got `Applied`. The vault closes this with a durable tombstone before the commit.
- **Generation floor.** `commit` and `commitStaged` must refuse a generation that is not above the highest durable one for the slot. This module cannot check it; since YJ-157 it never proposes a generation for a slot with an unknown floor.
- **Corrupt-slot report.** `loadStatus` must report a corrupt slot as `STORAGE_UNAVAILABLE` with its floor from the envelope header, a negative generation when the floor is unknown, and throw only when the whole store is unreadable.
- **Proven floor.** `provenFloor` must return a value only from a durable record that is independent of the corrupt slot (for example a separate monotonic counter). The default returns `null`, so a slot with an unknown floor stays refused until a restart reports a floor.
- **Stage rules.** The vault must keep staged values in RAM only, one per slot, return a unique `StageId` serial (also across restarts if it can), destroy the stage on each `commitStaged` and `discardStaged`, and never report a stage from `loadStatus`.
- **Erase of a corrupt slot with an unknown floor.** Refused in this module. A vault-level erase that also resets the floor record is a C3 decision.
- **Writer thread (F7).** `commit` runs under the writer lock. The composition must call the writer from one dedicated `state-writer` thread, never from the main thread or the network worker.

### Runtime callers (C5, C8)

- **Report window (YJ-126 gap 1).** The coordinators release `RemoteAdmission` before the caller reads `rejectedGeneration()`. C5 must hold `RemoteFeatures.busy` from before the call until `rejectCredential` returns, with an SE test.
- **Report on every return.** C5 reads the accessor after each return, whatever the outcome, and never from inside the call or the transport.
- **Scenario replacement in flight (gap 4).** A late 401 for the old token gives `Rejected(ACCESS_REJECTED)` from the coordinator; the writer answers `STALE_GENERATION`. C5/C8 must not show the "blocked" text then.
- **Provider label (gap 5).** C8 shows an AI outcome with `ask.provider`, not the current configuration.
- **Positive AI path.** `ModelRegistry` has an internal constructor and `REVIEWED` is empty, so this module cannot build an approved AI ask. AI consent and generation are tested through the real coordinator's refusals only. A positive AI approval and AI 401 report test waits for E2–E4.
- **Process admission.** `RemoteAdmission` covers remote operations only; the exclusion against panel and audio is C6/C5.
- **Restart.** The allowlist and the AI selection are lost at process restart, on purpose.
- **Error after a publication.** An unexpected exception between a publication and its announcement closes the repository. A JVM `Error` is not caught.
