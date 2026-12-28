# :remote-contract (YJ-064)

Pure JVM contracts for two remote features of YaJarvis 0.5: launching an owner-approved Yandex scenario (YJ-052) and a one-shot external AI text ask (YJ-057). This module has no Android code, no HTTP client, no JSON library, no credential store and no transport implementation.

**Default 0.5 build:** each coordinator is created with `RemoteBinding.UnavailableInBuild`. Every call answers `UNAVAILABLE_IN_BUILD` («…недоступен в этой сборке: нет разрешения на сеть»). Nothing is sent or executed, and no secret is asked for.

## Layout

| Package | File | Content |
|---|---|---|
| `local.yajarvis.remote` | `RemoteContract.kt` | `MonotonicClock`, `CancelSignal`, `RemoteBinding`, `RemoteAdmission`, `CredentialSlot`/`CredentialStatus`/`CredentialState`/`CredentialStatusSource`, `RemoteBudget`, `RemoteHost`, `AuthScheme`, `WireRequest` (internal constructor; slot and approved credential generation, no value), `RemoteTransport` (port only, atomic credential binding required), `TransportResult`, `TransportError.CREDENTIAL_CHANGED` |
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
4. Call `enterForeground()` on resume with focus. Call `leave()` on pause, focus loss, leaving the screen and recreation. On the AI screen, call `invalidate()` on every draft edit and every provider, model or key change.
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

## Known gaps, stated on purpose

- **No transport.** `RemoteTransport` is a documented port. The HTTPS client, single send, redirect refusal, streamed body limit, cancellation and the atomic credential binding are untested until a dependency review picks a client.
- **No credential store.** `CredentialStatusSource` exposes only status and generation. Keystore storage, provisioning and the atomic "value if generation" read that the transport needs belong to a separate connected module.
- **No reviewed model.** `ModelRegistry.REVIEWED` is empty, so even a connected binding answers `MODEL_UNREVIEWED`. Adding a profile is a reviewed patch with the documentation date.
- **No allowlist persistence.** `ScenarioAllowlist` is in memory. The connected repository restores it and clears it when the credential generation changes.
- **Strict JSON is our own code.** It refuses rather than repairs. Provider fields beyond those that the decoders read are ignored, except unknown Gemini part keys and OpenAI item types, which are refused.
- **Provider contracts come from the YJ-052/YJ-057 reviewed design.** They were not checked again against live documentation in this task. Unknown finish reasons are refused as `ProtocolFailure`.
- `RemoteAdmission` covers remote operations only. The app-level exclusion against panel sessions and diagnostics (`OperationAdmission`) stays with the parent.
