# :connected-session (YJ-184)

The runtime session orchestration of the connected build: plan YJ-111, task C5. A pure JVM module over the actual modules `:remote-contract`, `:connected-state`, `:credential-vault` and `:connected-transport`. The single-module layout of the plan (`connected-runtime/session`) is not used.

**Status: source only. NO-GO for runtime.** No app module depends on this module, so the offline APK does not link it. Every runtime gate is closed by default (`SessionGates.CLOSED`, `RemoteBinding.UnavailableInBuild`). No test opens a socket, resolves a name, reads a real credential or uses a device. The baseline is the provisional local stack `75af23f`. It is not approved for release. The parent rebases this module onto the final reviewed C3, C6 and profiles.

## Layout

| File | Content |
|---|---|
| `ConnectedSession.kt` | The orchestrator: both coordinators, the repository writes, admission, tickets, cancel, visibility, hung cleanup, projection |
| `VaultCredentialLeases.kt` | `CredentialLeases` of the transport over the real vault (C4 Fable lease finding), `LeaseHealth` |
| `SessionPorts.kt` | `SessionGates`, `SerialRunner` (+ `SingleThreadRunner`), `AudioActivity`, `SessionListener`, `CredentialProvisioning` (+ `VaultProvisioning`), the worker role check |
| `CredentialEntry.kt` | The `CharArray` buffer of the embedded keyboard |
| `SessionProjection.kt` | The immutable, redacted projection for the native UI (C8) |
| `SessionActions.kt` | `SessionScreen`, `OperationTicket`, `ActionAck`, `ActionRefusal` |
| `SessionText.kt` | Russian texts: the Yandex owner pilot notice, the AI consent, revocation and key cleanup, receipts |

## Threads

- **Main thread:** the facade only. It never writes to the repository or the vault and never waits for a worker.
- **Writer (`state-writer`, YJ-111 F7):** every `ConnectedStateRepository` write (open, replace, remove, reject, bind, unbind, clear, select, consent) and every vault call (`stage`, `discardAllStages`, `keyCleanup`, `retryKeyCleanup`).
- **Remote worker:** every `loadCatalog`, `launch` and `send` of the coordinators.
- A thread-local role is checked before each write and each send. A repository write on the main thread or inside a network send fails at once. The tests record the role of every store, vault and transport call.
- Lock order: session lock, then coordinator lock. A writer task never calls the repository or the vault while it holds the session lock. The transport never holds the session lock.

## Remote admission and results

- At most one remote operation. A second one is refused (`BUSY`), never queued. The writer queue is bounded (`MAX_PENDING_WRITES = 4` owner actions).
- Each remote operation needs: the repository open on the writer, its gate, its screen in front (`enter`), no audio operation (`AudioActivity`), no hung cleanup.
- **Rejection report (YJ-111 F3):** after the coordinator returns, the remote worker reads `rejectedGeneration`, whatever the outcome. The writer then calls `rejectCredential(slot, generation)` with exactly the sent generation, and the repository refuses a stale one. The operation stays active until that writer task completes, so the next operation is admitted only after the report. The report never runs inside `send`, so `AuthenticationRejected` stays visible.
- A 404, or a scenario missing at the check GET, unbinds its slot on the writer. This happens only while the slot still holds the same ID.
- **Tickets and cancel:** each remote operation has an `OperationTicket`, and `cancelOperation(ticket)` cancels exactly that operation:
  - A queued operation never starts.
  - Scenario: `ScenarioCoordinator.leave()`. The coordinator re-enters the foreground when the operation completes.
  - AI: `ExternalAiCoordinator.invalidate()`, not `stopWaiting()`. `stopWaiting()` does not drop the approval, so a send that has not yet read its gate version could still go out.
  - Before the send boundary, zero bytes are written. After it, the result is `ScenarioOutcome.Unknown` or `AiOutcome.Cancelled(mayHaveReachedProvider = true)`.
- **Visibility:** a result is shown only when the session epoch, the operation, the screen and the foreground state all match. A hidden result that may have reached a provider leaves the content-free warning `HIDDEN_RESULT`.
- **Hung cleanup (D4):** `leave` or `cancel` with an operation in flight starts a 2 s deadline. If the operation has not returned by then, remote operations close until the process ends (`remoteClosed`). Local writes stay open.
- No retry, no background work, no history, no credential reveal, no telemetry, no automatic launch. Nothing remote follows a save, a bind, an `enter` or a catalog load.

## Gates (YJ-111 D6)

`SessionGates(transport, vault, yandex, ai)` has no setter and no parser, and every gate is false by default. A coordinator receives the binding only when its slice gate is open (`scenarios = transport && vault && yandex`, `externalAi = transport && vault && ai`). Credential entry needs `transport && vault`. This module has no `RemoteBinding.Connected(` call site; C7 keeps the single guarded one and passes the binding in.

## Credential entry

- Embedded keyboard only: `a–z A–Z 0–9 - _ .`, 1 to 512 characters, in one `CharArray` owned by the session. The projection shows the length only.
- Each slot starts at a notice step:
  - Yandex: the owner pilot notice from `provider-evidence.md`. It reads "тестовый OAuth-токен владельца", "not Alice login", "not access inherited from the station" and states the scopes `iot:view` and `iot:control`. It states the app restriction to at most three active scenarios. It states that a token change clears the bindings, that there is no app secret, and that an expired token is rejected.
  - AI: owner API key, fixed host, billing by the owner key.
- A replacement needs a second confirmation that names its effect.
- The buffer is erased on save (a copy goes to the writer, which erases it after `stage`), cancel, `leave`, `shutdown` and after 120 s idle (`tick()` or the next key press).
- **Save operation (YJ-224):** one `PendingSave` with the steps `QUEUED → STAGING → COMMITTING → DONE`. The writer task holds the save object, never a separate copy.
  - Admission 1, under a short session lock: the save is current and not cancelled, in its own epoch on the credential screen, and before its deadline. The writer then takes the buffer and moves to `STAGING`. Without a `tick()`, an expired save is erased here and never staged.
  - `stage` runs outside the session lock, and the copy is erased in `finally`.
  - Admission 2, under a short lock again: the same checks. A refusal makes no repository call, and the stage is discarded outside the lock. A pass moves the save to `COMMITTING`. This is the commit admission.
  - `replaceCredential` and the cleanup read run outside the session lock.
  - `leave`, `shutdown` and the timeout never wait for the writer. A `QUEUED` buffer is erased at once. A `STAGING` save is only marked cancelled, because the stage call can still read the array. A `COMMITTING` save is admitted: it ends with its real receipt, with no rollback and no second attempt.
  - The notice of a save is shown only in its own epoch, and only when no newer save exists. A cancelled save never erases or commits a newer one.
- **C3 failures fail closed:**
  - A refused `stage` changes nothing.
  - Each non-`Applied` receipt discards every stage.
  - `FENCE_UNCERTAIN`, `STORAGE_COMMIT_FAILED`, `ANNOUNCE_FAILED` and `INTERNAL_ERROR` read "Результат неизвестен" (C2 review L2).
  - A slot with an unknown floor is blocked until restart (`SLOT_BLOCKED`).
  - An unreadable store refuses every write and every remote operation (`STORAGE_UNAVAILABLE`).
- **Revocation vs key removal (YJ-194):** a removal, replacement or rejection is reported as a *logical revocation* ("приложение его больше не использует"). Key cleanup is a separate statement:
  - `CLEAN`: "хранилище ключей сообщило… физическое стирание не утверждается";
  - `PENDING`: "не подтверждено… повтор только по вашей кнопке";
  - `RETRY_LIMIT`.
  - No text says "key destroyed". `retryKeyCleanup(slot)` is the only call site of the vault retry. It runs only on an explicit owner action and only while `PENDING`.
- **Unreadable value (C3 README gate 7):** the vault can refuse a lease while the published state is still configured (lost key, damaged record). `LeaseHealth` then marks the slot, and the projection shows `UNREADABLE` until the generation changes.

## Vault lease adapter (C4 Fable lease finding)

`VaultCredentialLeases.leaseIfGeneration(slot, g)` reads only the published repository state. It takes no vault lock, decrypts nothing and keeps no plaintext. A stale generation returns null, so the transport opens no connection. `copyInto` makes one vault lease for exactly `(slot, g)`, after the TLS checks of the transport, copies once and erases the vault lease. So:
- No plaintext exists, and no vault lock is held, during DNS, TCP or TLS.
- The generation is pinned. A replacement after step 1 makes the copy fail (`CREDENTIAL_CHANGED, mayHaveBeenSent = false`). It never yields the value of another generation.
- The adapter only reads, so a replacement can never produce a new generation through it.

## C7 composition (later)

```
vault        = AndroidCredentialVault.create(...)                // C3
repository   = ConnectedStateRepository(vault)                   // must be new
health       = LeaseHealth()
leases       = VaultCredentialLeases(vault, repository.credentialStatusSource, health)
transport    = BoundedTlsTransport(clock, leases, PlatformTlsChannels(...), PollingWatchdog(...))
binding      = if (RuntimeGates.TRANSPORT && …) RemoteBinding.Connected(transport) else RemoteBinding.UnavailableInBuild
session      = ConnectedSession(repository, VaultProvisioning(vault), clock,
                                SingleThreadRunner("state-writer"), SingleThreadRunner("remote-worker"),
                                SessionGates(RuntimeGates.TRANSPORT, RuntimeGates.VAULT, RuntimeGates.YANDEX, RuntimeGates.AI),
                                binding, audioActivity, health)
session.start()
```

`MainActivity` calls `enter(screen)` when a protected screen is resumed and focused. It calls `leave()` in the four callbacks that close the settings, `tick()` about once a second while a screen is open, and `shutdown()` at process stop. The app admission predicates add `!session.isRemoteBusy()`.

Shutdown result: after `shutdown()` the composition queues one remote task, and that task queues one writer task that reads `cleanupSucceeded()`. It is true only when the session is shut down, no remote operation is active, no session writer task is pending, and no cleanup step failed. A failure is latched for the session lifetime: a refused discard or completion queue, a discard that threw (also on an earlier `leave`), or a writer task that threw after `shutdown()`. The call alone does not prove the shutdown order; only this remote-then-writer barrier does.

## C8 contract (native UI, later)

- Render only `projection()`; re-read it on `SessionListener.changed()`, on the main thread.
- Credential rows: `providerLabel`, `host`, `statusText`, `revocationText`, `canEnter`/`canRemove`/`canRetryCleanup`. Keyboard: `entry.step`, `entry.noticeText`, `entry.length`, `entry.effectText`.
- Scenarios: `catalogNotice` → `confirmCatalogLoad(serial)`; `catalog.entries` (active only) → `bindScenario(slot, serial, index)`; `previewScenario(slot)` → `card` (name, ID, `checkText`, `remainingMillis`) → `launchScenario(card.serial)`.
- AI: `providers`/`profiles` radio → `selectAiModel`; `consent.text` → `grantAiConsent(consent.prompt)`; `TypedDraft.fromAiKeyboard(...)` (C8 holds the single call site) → `previewAi(draft)` → `preview` (exact text, provider, model, host) → `sendAi(preview.serial)`; every edit → `aiDraftChanged()`; `operation.cancelLabel` → `cancelOperation(operation.ticket)`; `result.text` as plain `Text` only.
- Owner content (scenario names, exact AI text, answer) appears only in the display fields and never in a `toString`.

## Tests (T1, synthetic JVM)

`./gradlew :connected-session:test`. The tests use the real repository over the real vault (RAM records, toy cipher), the real lease adapter, a fake clock and manual workers. A scripted transport follows the send order. `VaultLeaseTest` also runs the real `BoundedTlsTransport` over canned channels. No sleep, no socket, no DNS, no file.

| Class | Covers |
|---|---|
| `CredentialFlowTest` | writer-only stage and commit, buffer and copy erased, no request after save, alphabet and 512 limit, replacement confirmation, leave and idle erase, Yandex pilot notice, stage refusal, uncertain fence (stage cleared, slot blocked), failed commit (old value never leased), unreadable store, removal with logical revocation vs `CLEAN`, `PENDING` with explicit bounded retry and no automatic retry, bounded writer queue, entry closed without TRANSPORT and VAULT |
| `ScenarioFlowTest` | notice then one GET and no launch, active-only binds, three slots, duplicate refused, check GET then at most one POST, card one-shot, 30 s expiry, failed check stops the POST, missing scenario unbound, 401 reported after the outcome on the writer with the exact generation (busy until reported), late rejection never marks a newer token, `alreadySending` text |
| `AiFlowTest` | consent off at start and after a provider change, reviewed profiles only, preview then separate send, exact text in the body, plain answer, no history, edit drops the approval, no consent sends nothing, 401 reported after the outcome, cancel before the boundary writes nothing, cancel after it is "may have reached", queued cancel starts nothing |
| `SaveAdmissionTest` | YJ-224, ordered by latches only (a paused writer continues only on an explicit release from the test thread, in `finally`; bounded waits run on the test thread only; each check confirms that the writer is still on its latch, and a writer failure goes to the test): a queued save erased by leave, shutdown, or timeout with or without `tick()` before the writer runs (no stage, no repository call, old generation kept); leave, shutdown and timeout during a blocked `stage` return while the stage is blocked (copy erased, stage removed, no commit); leave before the commit admission wins (no repository call); an admitted commit blocked in the store completes with exactly one real write and no stale notice; a cancelled stage leaves the next save intact, and only the new value is committed, once; `NEEDS_ROTATION` at the terminal generation (no retry button or call, save and removal refused with `GENERATION_EXHAUSTED`, no fence or commit, copy erased, stage removed) |
| `LifecycleTest` | closed by default even with a connected binding, one slice gate opens one slice, nothing before the writer opens the repository, audio refusal, second operation refused, result hidden after leave with a warning, leave and re-entry after the catalog admission decision send nothing until a new confirmation, new AI preview before publication hides the old answer, late catalog never shown, hung cleanup closes remote until process end, timely cleanup keeps it open, refusing workers fail closed, new repository required, shutdown |
| `CleanupResultTest` | `cleanupSucceeded()` after the remote-then-writer barrier: true after a shutdown with a confirmed discard; false without shutdown (also after `leave`), while the discard is pending, while an operation is active or its completion is pending; a latched false after a refused discard, a refused completion, or a discard that threw (on shutdown or on an earlier `leave`), also after a later discard works |
| `VaultLeaseTest` | pinned generation, no decrypt and no vault lock before the copy (replacement on another thread completes while the lease is open), unreadable value, real transport: one decrypt only after TLS and the key once as the last header, cancel before the boundary writes zero bytes and never decrypts, cancel after the POST write is `Unknown`, replacement during TLS sends neither value |
| `SessionPolicyTest` | no secret in any projection text, toString or vault record along the whole flow, no owner content in a toString, source rules (no network, storage, crypto, log, telemetry, sleep, reflection, test double, secret String, own consume or binding or draft, background timer), one call site each for open, rejection report, cleanup retry, stage and the three sends, check GET never switched off, gates and binding closed by default |

This task ran no build and no test. The parent runs `:connected-session:test` together with the tests of the four dependency modules on the pinned host.

## Residual gates (not proven here)

1. C7: platform composition, `RuntimeGates`, the `SystemClock` clock, real `SingleThreadRunner` threads, `MainActivity` callbacks, `RemoteFeatures` admission. Not run.
2. C8: the native UI that renders this projection, with the single `TypedDraft.fromAiKeyboard(` call site.
3. T2/T3/T4 gates of the transport and the vault (G2, G3) and every owner gate (G4–G7) stay open. Nothing here proves that TLS, the key store or a provider works.
4. A writer that blocks inside a key store call delays the vault lease of the remote worker, which waits on the vault lock after TLS. This is bounded local work, but not time-limited.
5. `LeaseHealth` can show a false mark for a moment while a change is in progress. It is ignored once the published generation moves.
6. The Yandex token is an owner-provisioned debug OAuth token (pilot). There is no OAuth flow, no refresh and no app secret. Token expiry shows as a rejection.
