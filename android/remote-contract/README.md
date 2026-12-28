# :remote-contract (YJ-064)

Pure JVM contracts for two remote features of YaJarvis 0.5: launching an owner-approved Yandex scenario (YJ-052) and a one-shot external AI text ask (YJ-057). This module has no Android code, no HTTP client, no JSON library, no credential store and no transport implementation.

**Default 0.5 build:** each coordinator is created with `RemoteBinding.UnavailableInBuild`. Every call answers `UNAVAILABLE_IN_BUILD` («…недоступен в этой сборке: нет разрешения на сеть»). Nothing is sent or executed, and no secret is asked for.

## Layout

| Package | File | Content |
|---|---|---|
| `local.yajarvis.remote` | `RemoteContract.kt` | `MonotonicClock`, `CancelSignal`, `RemoteBinding`, `RemoteAdmission`, `CredentialSlot`/`CredentialStatus`/`CredentialState`/`CredentialStatusSource`, `RemoteBudget`, `RemoteHost`, `AuthScheme`, `WireRequest` (internal constructor; slot and approved credential generation, no value), `RemoteTransport` (port only, atomic credential binding and permit consume required), `SendPermit`, `SendGate` (internal), `Revocation`, `TransportResult`, `TransportError.CREDENTIAL_CHANGED`/`ADMISSION_REVOKED`/`ADMISSION_NOT_CONSUMED` |
| | `StrictJson.kt` | Strict bounded RFC 8259 parser and string quoting |
| | `PlainText.kt` | Bounds and hidden-character checks |
| `local.yajarvis.remote.scenario` | `Scenario.kt` | `ScenarioId`, `ScenarioSlot`, `CatalogEntry`, `ScenarioCatalog`, `ScenarioAllowlist`, `AllowlistSource` |
| | `ScenarioCodec.kt` | `GET /v1.0/user/info`, `POST /v1.0/scenarios/{id}/actions`, strict decoders |
| | `ScenarioCoordinator.kt` | Preview → confirmation (30 s, one shot) → check GET → one POST |
| | `ScenarioText.kt` | Russian UI texts |
| `local.yajarvis.remote.ai` | `ExternalAi.kt` | `AiProvider`, `ModelProfile`, `ModelRegistry.REVIEWED` (empty), `AiConfiguration`, `TypedDraft`, `RequestPreview`, `ApprovedTextAsk`, `AiOutcome` |
| | `AiCodecs.kt` | OpenAI Responses, Gemini generateContent, Grok Chat Completions |
| | `ExternalAiCoordinator.kt` | Draft → exact preview → approval (30 s, one shot) → one POST |
| | `AiText.kt` | Russian UI texts |

## App wiring (parent)

1. Add `":remote-contract"` to `android/settings.gradle.kts` and `implementation(project(":remote-contract"))` to the module that holds the command and AI screens.
2. Create one `RemoteAdmission` per process. Pass it to both coordinators.
3. Offline build: `ScenarioCoordinator(clock, allowlistSource)` and `ExternalAiCoordinator(clock, configSource)`. The defaults are `UnavailableInBuild`, `CredentialStatusSource.NONE` and `ModelRegistry.REVIEWED`.
4. Call `enterForeground()` on resume with focus. Call `leave()` on pause, focus loss, leaving the screen and recreation. On the AI screen, call `invalidate()` on every draft edit and every provider, model or key change. Connected only: call `ScenarioCoordinator.allowlistOrCredentialChanged()` after each published allowlist or scenario token change (see "Send admission").
5. Call `launch`, `loadCatalog` and `send` on a worker thread. They block.
6. Create `TypedDraft.fromAiKeyboard` only from the embedded keyboard of the AI screen. Never create it from a transcript, a `Completion`, a scenario command, the panel, a share intent, a deep link or the clipboard.
7. Show `AiOutcome.Text.value` only as plain Compose `Text`. It is not an intent.
8. Keep everything off the web panel: no token, model choice, prompt, answer or action goes into `/api/state`, `/api/settings` or WebMessagePort.

## Admission, credential binding and late results (YJ-078)

These rules are contract code and tests with test-only transports. They are not a connected implementation and do not show that a connected build works.

- **Recheck before the send.** After the check GET and before the scenario POST, the coordinator reads again the credential status and generation, the allowlist revision and binding, the foreground state and the epoch. An unbind, a new binding of any slot, a replaced or removed credential or `leave()` during the GET makes the approval stale: the POST is not sent and the outcome is `Refused`. The AI coordinator makes the same check immediately before its POST.
- **Generation bound to the request.** Every `WireRequest` carries `credentialGeneration`, the generation that the owner approved. A connected transport must read the credential value through one atomic store call that also compares this generation (read-then-compare is not enough). On a mismatch, an empty slot or an unavailable store it sends nothing and returns `Failure(CREDENTIAL_CHANGED, mayHaveBeenSent = false)`; the coordinators map that to `STALE`. The coordinator recheck alone cannot close the window up to the value read; only this transport and store contract can.
- **Late results.** A result that arrives after `leave()` (scenario), or after `stopWaiting()`, `invalidate()` or `leave()` (AI), is checked after the decode. A scenario result is then `Unknown` (the scenario may have run), never `Accepted` or `Rejected`. An AI result is `Cancelled(mayHaveReachedProvider = true)` (the provider may charge), never `Text`. A transport failure that certainly did not leave the device stays `NotSent`/`Cancelled(false)`.
- **Duplicate IDs.** The catalog decoder counts each syntactically valid scenario ID before it checks name and `is_active`. Any repeat of a valid ID, in any order and with any malformed entry, makes the whole catalog `MALFORMED_RESPONSE`. Invalid IDs are skipped and not counted.
- **Unchanged.** No retry, no fallback, no queue. An unknown scenario outcome is never retried. The default build stays `UnavailableInBuild` with `CredentialStatusSource.NONE` and an empty `ModelRegistry.REVIEWED`.

## Send admission (YJ-085)

Contract code and tests with test-only transports. This is not a connected implementation and does not make the connected build GO.

- **One linearization point.** Each coordinator owns a `SendGate`: one `AtomicReference` holds the admission version, the current `SendPermit` and its phase (`IDLE`, `ARMED`, `REVOKED`, `SENDING`). Arm, consume, invalidate and release are each one compare-and-set. A consume and an invalidation are ordered by their successful compare-and-set. There is no lock, nothing waits, and nothing is held across a transport call. A test calls `leave()` and the change method from a second thread while the first thread is inside the transport.
- **Coordinator side.** `launch`, `loadCatalog` and `send` read the gate version *before* they read the credential state, the allowlist, the configuration or the lifecycle state. `exchange()` arms one permit with that version immediately before it calls the transport. If any invalidation came after the read, no permit is armed and the transport is not called. Both requests of one scenario attempt (check GET and POST) use the same version.
- **Invalidation.** Scenario: `leave()` and `allowlistOrCredentialChanged()`. AI: `leave()`, `invalidate()` and `stopWaiting()`. An armed permit becomes revoked. A consumed permit stays committed; the call returns `Revocation.ALREADY_SENDING`, so the UI can say that one request under the old state may have reached the provider.
- **Transport side.** `RemoteTransport.execute` now receives the `SendPermit`. Required order: (1) atomic `valueIfGeneration` credential read; (2) connect and TLS, no request byte; (3) `permit.consume()` immediately before the first request byte, and on `false` write nothing and return `Failure(ADMISSION_REVOKED, mayHaveBeenSent = false)`; (4) write. Only `exchange()` calls a transport (source policy test).
- **May-have-been-sent stays truthful.** `exchange()` treats the permit, not the transport, as the authority. It never downgrades a "may have been sent". It upgrades each failure after a successful consume to `mayHaveBeenSent = true`. A `Response` without a successful consume becomes `Failure(ADMISSION_NOT_CONSUMED, mayHaveBeenSent = true)`: the answer is not used (scenario `Unknown`, AI `TransportFailure(true)`), because the request may have left anyway. A revoked permit maps to `Refused(CANCELLED)` after `leave()`, otherwise `Refused(STALE)` (AI: `Cancelled(false)` or `Blocked(STALE)`).
- **Catalog after leave.** `loadCatalog()` makes its final check after the decode: first the deadline (the attempt budget covers the decode), then the lifecycle state. A catalog never returns to a screen that the owner left during the request or the decode. The test uses the clock read of that final check as the seam and pins the read count.

### The exact bound (why connected stays NO-GO)

The gate orders a change against a send only when the writer announces the change. This module cannot force that, because `AllowlistSource` and `CredentialStatusSource` are read-only ports. Required from the connected wiring:

1. The allowlist repository calls `ScenarioCoordinator.allowlistOrCredentialChanged()` after each bind, unbind, restore and clear, **after** `AllowlistSource.current()` returns the new list. A call before publication is not enough: an attempt can read the version after the call and the old list before the publication.
2. The credential store calls `allowlistOrCredentialChanged()` (scenario token) or `ExternalAiCoordinator.invalidate()` (AI keys) after each replacement or removal, **after** `CredentialStatusSource.state()` returns the new state. Without it, `valueIfGeneration` binds the value to the approved generation only at the moment of the read; a replacement between that read and `consume()` still lets the old value go once.
3. The change operation is complete for the owner only when that call returns. A send committed before the return is ordered before the change; `ALREADY_SENDING` reports it.
4. A real transport implements the four-step order above. The tests show the coordinator side only.

`anUnannouncedChangeAtTheSendBoundaryIsNotSeen` documents item 1: an unannounced unbind after the recheck is not seen and the POST goes. That is the bound, not a wanted behavior.

## Known gaps, stated on purpose

- **No transport.** `RemoteTransport` is a documented port. The HTTPS client, single send, redirect refusal, streamed body limit, cancellation, the atomic credential binding and the `SendPermit.consume()` send boundary are untested until a dependency review picks a client.
- **No announcing writer.** The allowlist repository and the credential store that must call the change methods (see "The exact bound") do not exist yet.
- **No credential store.** `CredentialStatusSource` exposes only status and generation. Keystore storage, provisioning and the atomic "value if generation" read that the transport needs belong to a separate connected module.
- **No reviewed model.** `ModelRegistry.REVIEWED` is empty, so even a connected binding answers `MODEL_UNREVIEWED`. Adding a profile is a reviewed patch with the documentation date.
- **No allowlist persistence.** `ScenarioAllowlist` is in memory. The connected repository restores it and clears it when the credential generation changes.
- **Strict JSON is our own code.** It refuses rather than repairs. Provider fields beyond those that the decoders read are ignored, except unknown Gemini part keys and OpenAI item types, which are refused.
- **Provider contracts come from the YJ-052/YJ-057 reviewed design.** They were not checked again against live documentation in this task. Unknown finish reasons are refused as `ProtocolFailure`.
- `RemoteAdmission` covers remote operations only. The app-level exclusion against panel sessions and diagnostics (`OperationAdmission`) stays with the parent.
