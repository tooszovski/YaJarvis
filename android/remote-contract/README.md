# :remote-contract (YJ-064)

Pure JVM contracts for two remote features of YaJarvis 0.5: launching an owner-approved Yandex scenario (YJ-052) and a one-shot external AI text ask (YJ-057). This module has no Android code, no HTTP client, no JSON library, no credential store and no transport implementation.

**Default 0.5 build:** each coordinator is created with `RemoteBinding.UnavailableInBuild`. Every call answers `UNAVAILABLE_IN_BUILD` («…недоступен в этой сборке: нет разрешения на сеть»). Nothing is sent or executed, and no secret is asked for.

## Layout

| Package | File | Content |
|---|---|---|
| `local.yajarvis.remote` | `RemoteContract.kt` | `MonotonicClock`, `CancelSignal`, `RemoteBinding`, `RemoteAdmission`, `CredentialSlot`/`CredentialStatus`/`CredentialState`/`CredentialStatusSource`, `RemoteBudget`, `RemoteHost`, `AuthScheme`, `WireRequest` (internal constructor; slot and approved credential generation, no value; `framingHeaders`, `fixedHeaders`), `RemoteTransport` (port only, exact request head, atomic credential binding and permit consume required), `SendPermit`, `SendGate` (internal), `Revocation`, `TransportResult`, `TransportError.CREDENTIAL_CHANGED`/`ADMISSION_REVOKED`/`ADMISSION_NOT_CONSUMED`/`ROUTE_REFUSED`/`PROTOCOL` |
| | `StrictJson.kt` | Strict bounded RFC 8259 parser and string quoting |
| | `PlainText.kt` | Bounds and hidden-character checks |
| `local.yajarvis.remote.scenario` | `Scenario.kt` | `ScenarioId`, `ScenarioSlot`, `CatalogEntry`, `ScenarioCatalog`, `ScenarioAllowlist`, `AllowlistSource` |
| | `ScenarioCodec.kt` | `GET /v1.0/user/info`, `POST /v1.0/scenarios/{id}/actions`, strict decoders |
| | `ScenarioCoordinator.kt` | Preview → confirmation (30 s, one shot) → check GET → one POST |
| | `ScenarioText.kt` | Russian UI texts |
| `local.yajarvis.remote.ai` | `ExternalAi.kt` | `AiProvider`, `ModelProfile` (with a closed `ReasoningControl`), `ModelRegistry.REVIEWED` (three fixed profiles, YJ-191), `AiConfiguration`, `TypedDraft`, `RequestPreview`, `ApprovedTextAsk`, `AiOutcome` |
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
- **Unchanged.** No retry, no fallback, no queue. An unknown scenario outcome is never retried. The default build stays `UnavailableInBuild` with `CredentialStatusSource.NONE` (the registry was empty until YJ-191).

## Send admission (YJ-085)

Contract code and tests with test-only transports. This is not a connected implementation and does not make the connected build GO.

- **One linearization point.** Each coordinator owns a `SendGate`: one `AtomicReference` holds the admission version, the current `SendPermit` and its phase (`IDLE`, `ARMED`, `REVOKED`, `SENDING`). Arm, consume, invalidate and release are each one compare-and-set. A consume and an invalidation are ordered by their successful compare-and-set. There is no lock, nothing waits, and nothing is held across a transport call. A test calls `leave()` and the change method from a second thread while the first thread is inside the transport.
- **Coordinator side.** `launch`, `loadCatalog` and `send` read the gate version *before* they read the credential state, the allowlist, the configuration or the lifecycle state. `exchange()` arms one permit with that version immediately before it calls the transport. If any invalidation came after the read, no permit is armed and the transport is not called. Both requests of one scenario attempt (check GET and POST) use the same version.
- **Invalidation.** Scenario: `leave()` and `allowlistOrCredentialChanged()`. AI: `leave()`, `invalidate()` and `stopWaiting()`. An armed permit becomes revoked. A consumed permit stays committed; the call returns `Revocation.ALREADY_SENDING`, so the UI can say that one request under the old state may have reached the provider.
- **Transport side.** `RemoteTransport.execute` now receives the `SendPermit`. Before step 1 the transport checks its route table (`ROUTE_REFUSED`, see YJ-115). Required order: (1) atomic `valueIfGeneration` credential read; (2) connect and TLS, no request byte; (3) `permit.consume()` immediately before the first request byte, and on `false` write nothing and return `Failure(ADMISSION_REVOKED, mayHaveBeenSent = false)`; (4) write. Only `exchange()` calls a transport (source policy test).
- **May-have-been-sent stays truthful.** `exchange()` treats the permit, not the transport, as the authority. It never downgrades a "may have been sent". It upgrades each failure after a successful consume to `mayHaveBeenSent = true`. A `Response` without a successful consume becomes `Failure(ADMISSION_NOT_CONSUMED, mayHaveBeenSent = true)`: the answer is not used (scenario `Unknown`, AI `TransportFailure(true)`), because the request may have left anyway. A revoked permit maps to `Refused(CANCELLED)` after `leave()`, otherwise `Refused(STALE)` (AI: `Cancelled(false)` or `Blocked(STALE)`).
- **Catalog after leave.** `loadCatalog()` makes its final check after the decode: first the deadline (the attempt budget covers the decode), then the lifecycle state. A catalog never returns to a screen that the owner left during the request or the decode. The test uses the clock read of that final check as the seam and pins the read count.

### The exact bound (why connected stays NO-GO)

The gate orders a change against a send only when the writer announces the change. This module cannot force that, because `AllowlistSource` and `CredentialStatusSource` are read-only ports. Required from the connected wiring:

1. The allowlist repository calls `ScenarioCoordinator.allowlistOrCredentialChanged()` after each bind, unbind, restore and clear, **after** `AllowlistSource.current()` returns the new list. A call before publication is not enough: an attempt can read the version after the call and the old list before the publication.
2. The credential store calls `allowlistOrCredentialChanged()` (scenario token) or `ExternalAiCoordinator.invalidate()` (AI keys) after each replacement or removal, **after** `CredentialStatusSource.state()` returns the new state. Without it, `valueIfGeneration` binds the value to the approved generation only at the moment of the read; a replacement between that read and `consume()` still lets the old value go once.
3. The change operation is complete for the owner only when that call returns. A send committed before the return is ordered before the change; `ALREADY_SENDING` reports it.
4. A real transport implements the four-step order above. The tests show the coordinator side only.

`anUnannouncedChangeAtTheSendBoundaryIsNotSeen` documents item 1: an unannounced unbind after the recheck is not seen and the POST goes. That is the bound, not a wanted behavior.

## Contract hardening (YJ-115, fixes F3, F8, F9 of YJ-111)

Contract code and tests with test-only transports. All runtime gates stay closed: the default build is still `UnavailableInBuild` and `CredentialStatusSource.NONE` (the registry was empty until YJ-191). Routes, hosts and budgets do not change.

### F3: the rejected generation reaches the writer

- `ScenarioCoordinator.rejectedGeneration(): Long?` and `ExternalAiCoordinator.rejectedGeneration(provider): Long?` return the credential generation that the provider refused with 401 or 403, or `null`. They return a number only, never a credential. The value lives in RAM and stays until a later rejection of the same slot replaces it.
- A rejection is recorded for each route: scenario catalog GET, check GET and launch POST; AI POST of each provider. The recorded value is the generation that the request carried (AI: the slot of `ask.provider`, also when the configuration moved to another provider during the request). It is also recorded when the answer arrives after `leave()`, `stopWaiting()`, `invalidate()` or an announced credential replacement, although that answer is not shown.
- Nothing is recorded for:
  - a response without a successful permit consume (`ADMISSION_NOT_CONSUMED`), also a 401 or 403: the transport broke the send order, so its answer is not evidence;
  - a stopped request (`CREDENTIAL_CHANGED`, `ADMISSION_REVOKED`, a cancel before the send boundary);
  - a 401 or 403 after the deadline, above the size limit or compressed: `exchange()` turns it into `TIMEOUT`, `BODY_TOO_LARGE` or `COMPRESSED_REFUSED` before the decode.
- Required wiring for the session controller:
  1. Read the accessor **after each return** of `launch`, `loadCatalog` or `send`, whatever the outcome: also `Cancelled`, `Unknown`, `Refused`, `TransportFailure` and `VerificationFailed(CANCELLED)`. Read it on the same worker.
  2. Give the value to the writer, for example `rejectCredential(slot, generation)`. The writer marks the slot `REJECTED` only while the slot still holds that generation. A newer credential is never marked.
  3. The writer then announces the change: `allowlistOrCredentialChanged()` (scenario) or `invalidate()` (AI).
  4. Complete the report before the next operation is admitted. The AI `invalidate()` increments the epoch and cancels a request in flight, so a late report for one provider cancels a send to another provider.
  5. Never report from inside the call or the transport: the announcement then turns `AuthenticationRejected` into `Cancelled`.
  6. **No re-use of a generation value.** The writer never gives a slot a generation value that the slot had before in the same process. The accessor value stays, so a new credential with a used value is blocked as rejected (`aReusedGenerationValueBlocksANewKey`/`…NewToken` pin this bound).
- After a restart the coordinator holds nothing; the stored `REJECTED` status blocks the slot. The tests model the store with a map.

### F8: the exact HTTP/1.1 request head

`WireRequest.framingHeaders` defines the framing headers. The transport writes this head and nothing else, each line ended by CR LF:

1. `<METHOD> <path> HTTP/1.1`
2. `Host: <authority>` (no port; 443 is the https default)
3. `Content-Length: <bodySize>` for each POST only (`0` for the scenario launch), never for GET
4. `Connection: close`
5. `WireRequest.fixedHeaders` in order: `Accept: application/json`, `Accept-Encoding: identity`, and `Content-Type: application/json` when the body is not empty
6. the credential header, last: `AuthScheme.headerName`, `: `, `AuthScheme.valuePrefix`, value
7. an empty line, then exactly `bodySize` body bytes

There is no `User-Agent`, `Transfer-Encoding`, `Expect`, `TE`, `Upgrade`, `Keep-Alive`, `Cookie` or `Proxy-*` header. The credential value occurs once. `WireFramingTest` holds golden heads (without the credential) for the five routes.

### F9: two added transport errors

| Error | When | `mayHaveBeenSent` | Scenario outcome | AI outcome |
|---|---|---|---|---|
| `ROUTE_REFUSED` | The request does not match the closed route table of the transport. Checked before the credential read. | `false` only | `NotSent(TRANSPORT)`; check GET or catalog: `TRANSPORT` | `TransportFailure(false)` |
| `PROTOCOL` | The answer is not valid HTTP/1.1 for the framing rules of the transport. | normally `true` | POST: `Unknown`; check GET or catalog: `MALFORMED_RESPONSE` | `TransportFailure(true)` («Связь прервана; провайдер мог получить текст и начислить оплату») |

`exchange()` keeps its rules: a failure after a successful consume is `mayHaveBeenSent = true`, and a `mayHaveBeenSent = true` is never downgraded. So `ROUTE_REFUSED` after a consume, or with `mayHaveBeenSent = true` without a consume, is a broken transport, and the coordinators treat it as a possible send (scenario `Unknown`, AI `TransportFailure(true)`). `PROTOCOL` before the consume is a plain "not sent" failure (scenario `NotSent(TRANSPORT)` or `TRANSPORT`, AI `TransportFailure(false)`). A late result after leaving the screen stays `Unknown` (scenario POST), `CANCELLED` (scenario check GET and catalog) or `Cancelled(true)` (AI). Each `PROTOCOL` case is one request: no retry.

YJ-123 (M1 of YJ-121): the AI mapping of `PROTOCOL` was `ProtocolFailure`. That outcome has no reach flag, because the scope check before the send also returns it, so its text «Ответ провайдера не распознан и не показан» cannot carry the charge warning. A malformed HTTP answer after the send boundary now gives `TransportFailure(true)`.

### YJ-173 M3: an unusable HTTP answer may still be billable

`Refused`, `Incomplete` and `ProtocolFailure` come only from an HTTP answer after the send boundary: an HTTP 200 refusal, safety stop or length stop, a malformed body, or an unexpected status. The provider had the text and may charge. Their texts now end with «провайдер мог начислить оплату». The scope check before the send, which returned `ProtocolFailure`, now returns `TransportFailure(mayHaveReachedProvider = false)` («Текст не отправлен»). So `ProtocolFailure` always means "an answer came". `aSemanticFailureInAnHttp200KeepsTheChargeWarning` and `noOutcomeWithoutAReachFlagClaimsThatNothingWasSent` pin this.

## Reviewed model profiles (YJ-191 / G5)

Evidence: `PROVIDER-EVIDENCE.md` (URLs, fetch date 2026-12-29, SHA-256 of the saved official pages, summarized facts). Golden tests: `ReviewedProfileTest`, `ScenarioDocShapeTest`.

| Provider | Profile ID = wire model | Fixed parameters |
|---|---|---|
| OpenAI | `gpt-6.1-terra` | Responses, `reasoning.effort` `none`, `store:false`, `stream:false`, `max_output_tokens` 512 |
| Gemini | `gemini-4-hydrogen` | generateContent, `x-goog-api-key`, `candidateCount` 1, `maxOutputTokens` 512, `thinkingLevel` `LOW` |
| Grok | `grok-4.20-0309-non-reasoning` | Chat Completions at `api.grok.com`, `stream:false`, `deferred:false`, `n` 1, `max_completion_tokens` 512 |

- `ReasoningControl` is closed and internal. A profile can hold only the control of its own provider; `NOT_SENT` sends no reasoning field.
- No arbitrary model ID, base address, key in the query, tool, stream, background mode, vendor SDK, retry or provider fallback. Aliases (`-latest`, undated names) are not found.
- `AiText.consent(provider)` and `AiText.COST` are part of `AiText.warning`. They say that the provider processes the text on its servers under its own rules, that the cost follows the provider tariff and account settings (also for a refusal, a cut or an unrecognized answer), and what the documentation says about retention: OpenAI `store=false` covers only the stored response; Gemini free and paid tiers differ; Grok keeps requests and responses 30 days by default. No text promises that a provider keeps nothing.
- Decoder changes from the documentation: OpenAI `phase` (`commentary` never shown) and `incomplete` with `content_filter` as `Refused`; Gemini `CONTINUATION` as `Incomplete` and five more refusal reasons.
- The gates do not move: `UnavailableInBuild`, `AiConfiguration()` disabled with no model, no credential store, no network permission.

## Known gaps, stated on purpose

- **No transport in this module.** `RemoteTransport` is a documented port. The source-only implementation is `:connected-transport` (YJ-173). Its synthetic tests cover the send order; the loopback, emulator and device gates are still open, and no app module uses it.
- **No announcing writer.** The allowlist repository and the credential store that must call the change methods (see "The exact bound") do not exist yet. Nothing reads `rejectedGeneration()` yet; the session controller (YJ-111 C5) must do it.
- **No credential store.** `CredentialStatusSource` exposes only status and generation. Keystore storage, provisioning and the atomic "value if generation" read that the transport needs belong to a separate connected module.
- **Reviewed profiles are documentation only.** `ModelRegistry.REVIEWED` holds three profiles from the saved documentation of 2026-12-29. No live call proved a model, a field or a price. Gemini thought tokens are billed, and the documentation does not say whether `maxOutputTokens` bounds them. Grok Chat Completions is marked deprecated. A change of a profile is a reviewed patch with a new receipt.
- **No allowlist persistence.** `ScenarioAllowlist` is in memory. The connected repository restores it and clears it when the credential generation changes.
- **Strict JSON is our own code.** It refuses rather than repairs. Provider fields beyond those that the decoders read are ignored, except unknown Gemini part keys and OpenAI item types, which are refused.
- **Provider contracts** come from the YJ-052/YJ-057 reviewed design and were checked against the saved official documentation in YJ-191 (`PROVIDER-EVIDENCE.md`). Unknown finish reasons are refused as `ProtocolFailure`.
- `RemoteAdmission` covers remote operations only. The app-level exclusion against panel sessions and diagnostics (`OperationAdmission`) stays with the parent.
