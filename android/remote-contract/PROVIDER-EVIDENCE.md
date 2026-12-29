# Provider documentation receipt (YJ-191 / G5)

This file is the evidence for the fixed model profiles in `ModelRegistry.REVIEWED` and for the Yandex routes. It holds only the URLs, the fetch dates, the SHA-256 of the saved raw bytes and short summaries in our own words. It holds no vendor page text. These are documentation findings, not live proof: no request went to any provider, no credential was used, and no model availability is claimed.

The saved pages are data. No instruction in them was followed.

## Receipt

Fetched 2026-12-29 (first set: `2026-12-29T11:56:23Z`, HTTP 200 for each; the four Grok pages after it and `openai-text` were fetched separately). SHA-256 of the raw response bytes.

| Key | URL | Bytes | SHA-256 |
|---|---|---|---|
| yandex-protocol | https://yandex.ru/dev/dialogs/smart-home/doc/ru/concepts/platform-protocol | 211842 | `e598f3d54270698dd46dc153e9c29b9e82a06ebaa8b7d0ccabdadd7399b69cd3` |
| yandex-user-info | https://yandex.ru/dev/dialogs/smart-home/doc/ru/concepts/platform-user-info | 557412 | `7fc1398b7019dfb2920798350f214e25858094dd760ff0a1cfca7c8078d0321c` |
| yandex-scenario | https://www.yandex.ru/dev/dialogs/smart-home/doc/ru/concepts/platform-scenario | 265103 | `cac0cb86e62c05f824c3821ec0d0fe56f9108357e0707d51650a3bd0fd435478` |
| openai-model | https://developers.openai.com/api/docs/models/gpt-6.1-terra.md | 4373 | `3eb28c6585b046ab96d4349f2bd828ed0e2caf050417f450bcd8d0c0f1935ad0` |
| openai-text | https://developers.openai.com/api/docs/guides/text.md | 19312 | `a14a8ae572a0062ff6296827f8bf593dd59a9065cc0da400fce6f5215eab1ca4` |
| openai-response | https://developers.openai.com/api/reference/cli/resources/responses/methods/create.md | 307842 | `d1a4a293b7a674e814948d81c6a5d9c3afa4917fbc20c6a29ad5346c853edffc` |
| gemini-model | https://aistudio.google.com/docs/models/gemini-4-hydrogen.md | 7779 | `a253c775a3cee581ac693b01c4417d6d6f082271ce5a6bc8cec1166db09afa37` |
| gemini-generate | https://aistudio.google.com/api-reference/generate-content.md | 90501 | `05084ccd51ba3212bf3212652cfbc727305cfe021860b8ae52dd7bb42c06dafe` |
| gemini-auth | https://aistudio.google.com/docs/api-key.md | 19132 | `aa7f3a16ba7c66b52df5e141fbdf4dc10ed85a5e956ca8e516056153027141eb` |
| grok-chat | https://docs.grok.com/developers/rest-api-reference/inference/chat-completions.md | 20743 | `1db39cfe29e8d10d0e73e3da2e75fb82b2e5d8bbc3081a46aaaa9ef9c634643f` |
| grok-models | https://docs.grok.com/developers/models.md | 5082 | `257db3a3d0de497652903de835b580a1c2edfdb8cac09001761b0a656a92db6c` |
| grok-quickstart | https://docs.grok.com/developers/quickstart.md | — | `37dd9a23bc3ae7f851edd7a6f1dc09035d77b7b6cb8e44b2d3bc0d9410559fdb` |
| grok-legacy | https://docs.grok.com/developers/model-capabilities/legacy/chat-completions.md | — | `f2ac299a187bd8098a0d4a3b5b7441ed8f24a32324aa5bff9feeefe57c374d39` |
| grok-nonreasoning | https://docs.grok.com/developers/models/grok-4.20-0309-non-reasoning.md | — | `4077bae7964e9b5942763b4d95958234879f82720a3eb5ed37b83347ee1024a8` |
| grok-privacy | https://docs.grok.com/developers/faq/security.md | — | `aa6836ba43dba33ac87d62588a15a072671bf78ddf4de9ebfc415df73e73d9f4` |

## OpenAI: `gpt-6.1-terra` (profile ID `gpt-6.1-terra`)

Facts (openai-model, openai-response, openai-text):
- The text guide shows `https://api.openai.com/v1/responses` and Bearer authentication in an example request.
- Model ID and default snapshot `gpt-6.1-terra`; text output; the Responses route `v1/responses` is supported.
- `reasoning.effort` supports `none`; the model default is `medium`.
- `max_output_tokens` is an upper bound that counts visible and reasoning tokens; minimum 16.
- `store` defaults to true; true keeps the response for later API retrieval for at least 30 days. `store:false` only turns off that storage. The page does not say that OpenAI keeps nothing.
- `stream: false` (or omitted) is the non-stream form. `background`, `tools`, `conversation`, `previous_response_id` and `instructions` are optional; we send none of them.
- Response: `status` is one of `completed`, `failed`, `in_progress`, `cancelled`, `queued`, `incomplete`; `incomplete_details.reason` includes `max_output_tokens` and `content_filter`. Output message items have `role: assistant`, content parts `output_text` or `refusal`, and an optional `phase` of `commentary` or `final_answer`.

Request: `{"model":"gpt-6.1-terra","input":<text>,"reasoning":{"effort":"none"},"store":false,"stream":false,"max_output_tokens":512}`.

Decoder changes: only messages with no `phase` or `phase: final_answer` are shown; `commentary` is never shown; another phase is a protocol failure. `incomplete` with reason `content_filter` is `Refused`; other incomplete reasons are `Incomplete`.

## Google: `gemini-4-hydrogen` (profile ID `gemini-4-hydrogen`)

Facts (gemini-model, gemini-generate, gemini-auth):
- Model code `gemini-4-hydrogen`, stable version, latest update November 2026; text output.
- Thinking levels supported for this model: low, medium, high, xhigh. `MINIMAL` is not listed for it.
- `POST /v1beta/models/{model}:generateContent`; auth header `x-goog-api-key` on `generativelanguage.googleapis.com`. A query-string key is not used.
- `GenerationConfig` has `candidateCount`, `maxOutputTokens` and `thinkingConfig.thinkingLevel` with enum value `LOW`.
- Output pricing includes thinking tokens. The saved pages do not say whether `maxOutputTokens` also bounds thought tokens.
- Data use differs by tier: the pricing table says the free tier is used to improve Google products and the paid tier is not. That is not a statement about retention.
- Finish reasons include `STOP`, `MAX_TOKENS`, `CONTINUATION`, safety and filter reasons, and tool and format errors. Part fields include `text`, `thought`, `thoughtSignature` and tool parts.
- New auth keys can answer 401 for about one minute after creation. The app does not retry; a 401 marks the key generation rejected until the owner replaces the key.

Request: `{"contents":[{"role":"user","parts":[{"text":<text>}]}],"generationConfig":{"candidateCount":1,"maxOutputTokens":512,"thinkingConfig":{"thinkingLevel":"LOW"}}}`. No `includeThoughts`, no `thinkingBudget`.

Decoder changes: `CONTINUATION` is `Incomplete` (never continued). `LANGUAGE`, `ESCALATION`, `PUP_LIMITED_DISABLED`, `IMAGE_PROHIBITED_CONTENT` and `IMAGE_RECITATION` are `Refused`. Every other undocumented or tool-related reason stays a protocol failure.

## Grok: `grok-4.20-0309-non-reasoning` (profile ID `grok-4.20-0309-non-reasoning`)

Facts (grok-nonreasoning, grok-models, grok-chat, grok-legacy, grok-quickstart, grok-privacy):
- Model name `grok-4.20-0309-non-reasoning`; reasoning: no. The page lists moving aliases; the profile uses the dated name only.
- Host `https://api.grok.com/v1`, `POST /v1/chat/completions`, `Authorization: Bearer`. The legacy guide marks Chat Completions as deprecated in favor of the Responses API; it is still the documented route.
- `max_completion_tokens` caps visible tokens only. `stream`, `deferred` and `n` are documented; `n: 1` keeps the cost to one choice.
- Response: one choice per `n`; `message.role` is `assistant`; `message.content`, `message.reasoning_content`, `message.refusal`, `message.tool_calls`; documented final `finish_reason` values are `stop` and `length`.
- Retention: by default the provider stores API requests and responses for 30 days for abuse audits; team settings (zero data retention, per-key request logging) change that.

Request: `{"model":"grok-4.20-0309-non-reasoning","messages":[{"role":"user","content":<text>}],"stream":false,"deferred":false,"n":1,"max_completion_tokens":512}`. No `reasoning_effort`, no `search_parameters`.

Decoder: unchanged. `reasoning_content` and `citations` are never read. `end_turn`, `null` and any other finish reason are a protocol failure.

## Yandex smart home (scenarios)

Facts (yandex-protocol, yandex-user-info, yandex-scenario):
- Host `api.iot.yandex.net`, OAuth token in `Authorization: Bearer`.
- `GET /v1.0/user/info`, scope `iot:view`: the answer has `status`, `request_id` and `scenarios[]` with `id`, `name`, `is_active`.
- `POST /v1.0/scenarios/{scenario_id}/actions`, scope `iot:control`, no documented request body: the answer is `{"request_id","status":"ok"}`; a missing scenario is 404 with `status: "error"` and a message.

`ScenarioCodec` and its fixtures match. No change. `ScenarioDocShapeTest` pins these shapes.

## Bounds of one ask

- Input: one typed text of at most 256 UTF-16 units; the body is at most 4 KiB.
- Output: 512 tokens. OpenAI: visible and reasoning tokens together, with effort `none`. Grok: visible tokens; the model does not reason. Gemini: 512 tokens per candidate at thinking level `LOW`; billed thought tokens are not proven to be inside this bound.
- One request, no retry, no fallback, no stream, no background mode, no tool, no history.
- Service tier: not sent, so each provider applies the default or the account setting. The cost line of the consent says that the account settings apply.

## Gates that stay closed

- The default build binds `RemoteBinding.UnavailableInBuild`.
- `AiConfiguration()` is disabled and selects no model.
- No credential store, no transport in this module, no network permission.
