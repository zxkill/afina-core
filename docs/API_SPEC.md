# API SPECIFICATION

Base URL: `https://<phone-wifi-ip>:8443`. Android in-app client: `http://127.0.0.1:8091` (loopback only).

All request/response bodies are UTF-8 JSON unless stated. Times are epoch milliseconds. Errors use:

```json
{"error":{"code":"permission_denied","message":"voice_requires_client_confirmation","retryable":false,"details":{}}}
```

## Authentication

`Authorization: Bearer <token>` on every endpoint except `/health`, `/v1/devices/register`.

Token kinds:

- device token: registered endpoint; `authLevel=DEVICE`;
- user token: PIN login; `authLevel=USER`;
- strong token: step-up; `authLevel=STRONG`, 5 min.

State-changing endpoints also require:

```
X-Request-Id: <uuid>
X-Nonce: <uuid>
X-Timestamp: <epoch ms>
```

Missing/duplicate/stale values → 409 `replay_protection` / `replay` / `stale_timestamp`. Rate limits → 429.

## Public

### GET /health

```json
{"status":"ok","version":"CORE-000.3.2/0.3.2","apiVersion":"1",
 "serverId":"AB:CD:...","uptimeS":123,"speechReady":true,
 "database":"ok","tlsPort":8443,"httpLoopbackPort":8091}
```

`apiVersion` is the compatibility contract and `serverId` is the SHA-256 of
this installation's TLS certificate. Portable clients must compare `serverId`
with the pinned fingerprint before sending a PIN or token. See
[`CLIENT_PROTOCOL.md`](CLIENT_PROTOCOL.md) and [`openapi.yaml`](openapi.yaml).

## Devices and auth

### POST /v1/devices/register

```json
{"name":"Windows PC","bootstrapCode":"CORE-..."}
```

→ `200 {"deviceId":"dev_...","deviceToken":"...","expiresAt":...}`. Bad code → 403.

### POST /v1/auth/login  (device token)

```json
{"userId":"alice","pin":"1234"}
```

→ `200 {"sessionId":"sess_...","userToken":"...","expiresAt":...,"userId":"alice","role":"USER","authLevel":"USER"}`.
Bad PIN/lockout → 401.

### POST /v1/auth/stepup  (user token)

```json
{"pin":"1234"}
```

→ `200 {"token":"...","expiresAt":...,"authLevel":"STRONG"}`.

### POST /v1/auth/refresh  (any token)

→ `200 {"token":"..."}`; old token is revoked.

### POST /v1/auth/logout

→ `200 {"ok":true}`.

## Dialogue

### POST /v1/query  (device or user token)

Headers: replay headers.

```json
{"text":"добавь молоко в список покупок","sessionId":"sess_...","wantAudio":false,
 "timezone":"Europe/Yekaterinburg","locale":"ru-RU"}
```

`sessionId` optional; when present it must belong to the device (and user when the token has a user). The server creates a session otherwise.

Response is a `CoreResult`:

```json
{
  "requestId":"...",
  "status":"OK",
  "text":"Добавил «молоко» в личный список покупок.",
  "audioWavBase64":null,
  "data":null,
  "requestedActions":[],
  "executedActions":[],
  "requiresConfirmation":false,
  "confirmationId":null,
  "error":null,
  "metrics":{"route":2.1,"skill.shopping":1.6,"total":5.4,"routeConfidence":0.9},
  "processingState":"done",
  "transcript":null,
  "identityStatus":null,
  "effectiveUserId":"alice",
  "authLevel":"USER",
  "skillId":"shopping",
  "route":"shopping_add",
  "sessionId":"sess_..."
}
```

`status` is `OK | NEEDS_CONFIRMATION | DENIED | ERROR | CANCELLED`. `text` is always safe to display. `audioWavBase64` is present only when `/v1/voice` succeeds; TTS failure never removes text.

### POST /v1/voice  (device or user token)

Body: raw 16 kHz mono WAV (up to 15 MB). Query param `sessionId` optional. Headers: replay headers. Response: `CoreResult` with `transcript`, `identityStatus`, `effectiveUserId`, `audioWavBase64`, and `metrics` containing `vad`, `asr`, `speaker`, `tts`, `speechMs`, `total`.

Speaker identity overrides the user token for effective user: an authenticated alice device speaking with bob's voice is bob at `VOICE` assurance, not alice. Personal operations return `NEEDS_CONFIRMATION`.

### POST /v1/voice/transcribe  (device or user token)

Body: raw 16 kHz mono WAV (up to 15 MB). Headers: replay headers. Query
`identify=false|0|no|off` enables dictation mode: only CTC runs, speaker
identification and TTS are skipped, and the route needs only ASR readiness.
The default is `identify=true` for compatibility. Response:

```json
{"transcript":"...","identified":false,"identityStatus":"UNKNOWN","userId":null,
 "speechMs":2400.0,"asrMs":310.0,"timings":{"vad":12.0,"asr":280.0,"speaker":0.0}}
```

`X-ASR-Ms` and `X-Identify` are also returned. A transcript is never proof of
identity; callers must use `identityStatus`/`userId` only from an identifying
request. Dictation is advertised as `dictation`/`voice_transcribe` in
`/v1/capabilities` only while the ASR model is loaded.

### POST /v1/confirm  (user or strong token)

```json
{"confirmationId":"conf_...","approve":true}
```

→ `CoreResult`. Confirmation is single-use, 120 s TTL, owner-only. Wrong user → `ERROR confirmation_expired` (indistinguishable from expired).

## Status and data

### GET /v1/status  (device token)

Returns version, uptime, device/user/role/auth, speech flags, schema/messages, queue depth, background-stopped flag, `locked`, basic metrics. Since 0.6.19 `metrics` also includes `requestP50Ms`/`requestP95Ms`, `asrP50Ms`/`asrP95Ms`, `llmFirstDeltaP50Ms`/`llmFirstDeltaP95Ms`, `firstAudioP50Ms`/`firstAudioP95Ms` and `toolSelectP50Ms`/`toolSelectP95Ms`; empty values mean that stage has no samples yet. No secrets.

### GET /v1/capabilities  (device or user token)

Portable handshake. Returns `apiVersion`, `serverVersion`, `serverId`, `role`,
`authLevel`, `userId`, `deviceId`, `input` (`text`, `voice`, `dictation`,
`streamingVoice`), `features` (`text_query`, `stream_query`, `voice_upload`,
`voice_transcribe`, `dictation`, `confirmation`, `tools`, `integrations`,
`server_overview`, ...), `limits` and the tool ids granted to this token.
Clients hide unsupported modes. `dictation` means ASR is loaded; speaker and
TTS are not required.

### POST /v1/query

Body `{"text":"...","requestId":"<uuid>","wantAudio":false,...}`. When
`requestId` is present it must equal `X-Request-Id`; a mismatch returns
`request_id_mismatch`. The same `X-Request-Id` cannot execute a second time
(`replay` 409).

### GET /v1/server/state  (ADMIN)

Live device stage: `stage` (`IDLE|WAKE|LISTENING|THINKING|TOOL|SPEAKING|CONFIRM|ERROR|CANCELLED`),
`since`, `lastPhrase`, `lastReply`, `activeTool`, `errorCode`, `micLevel`,
`ttsLevel`, `locked`. ADMIN `/ws/device` clients receive the same object as
`{"type":"server_state","state":{...}}`.

When `locked=true`, the local dashboard shows only the clock/cached widgets and
the unlock control. The microphone and command execution are stopped. `/query`,
`/query/stream`, `/voice`, `/voice/transcribe`, `/confirm` and `/tools/execute`
return `403 locked`. Only the dashboard can unlock, using the phone's biometric
or device credential; remote clients cannot unlock. The lock is closed on every
process start.

### GET /v1/server/overview  (ADMIN)

Stable control-panel snapshot: `health` (`ok|attention|error`), `stateLabel`,
`issues[]` with `{id,area,severity,title,detail,action}`, `lastFailure` (last
24 h), `speech`, `llm`, `wake`, `connections[]`, queue, battery and schema.
`action` is a panel page key (`speech`, `llm`, `wake`, `integrations`, `server`,
`display`, `diagnostics`). Full schema: [SERVER_PANEL.md](SERVER_PANEL.md).

`GET /v1/admin/traces?limit=200` (ADMIN) returns command cards with `origin`
(`http`, `http_stream`, `http_voice`, `wake`), `status`, `stages[]`, tools,
`provider` and bounded `attempts[]`. `model`/`provider` show the profile that
actually answered, including a fallback; attempts include latency and the error
code (never prompts or keys). Stage names and statuses are documented in
[SERVER_PANEL.md](SERVER_PANEL.md).

### GET /v1/memory?space=personal|family|assistant  (user token)

→ `{"space":"personal","records":[MemoryRecord...]}`. Personal records are always the token user's own. Family/assistant require a registered user. Guest → 403.

### POST /v1/memory  (user token)

```json
{"space":"personal","type":"fact","content":"Аллергия на орехи","confidence":0.9,"expiresAt":null}
```

→ `MemoryRecord`. Replay headers required.

### DELETE /v1/memory/{id}?space=personal  (user token)

HIGH risk; requires a STRONG token for personal deletion (or confirmation). Returns `{"deleted":true}`.

### GET /v1/memory/export  (user token)

Returns the user's personal facts, personal shopping, reminders and conversations as JSON. No other user's data.

### GET /v1/shopping?scope=personal|family  (user token)

→ `{"scope":"personal","items":[{"id":"...","name":"...","quantity":null,"done":false}]}`.

### GET /v1/reminders  (user token)

→ `[{"taskId":"...","text":"...","dueAt":...,"status":"scheduled"}]`.

## TTS gateway (CORE-002.4)

The phone is the only speech server. `ru.kost.ruvoice` (Silero v5_5_ru) is the
primary local engine; Piper is a fallback. No route sends text to a cloud TTS
provider. The chat transcript is never altered by normalization.

### GET /v1/tts/status  (user or device token)

Returns engine/model/loaded/voice, fallback/error, output and native sample
rates, capabilities, the five voice profiles, last synthesis metrics and RAM.
Dictionary values are not returned; only `dictionaryEntries`.

### POST /v1/tts/sample  (user or device token)

```json
{"text":"Привет!","voice":"aidar-ru","engine":"silero","speed":1.0,"sampleRate":24000}
```

`text` 1–1000 chars, `voice` an installed profile, `engine` `silero|piper`,
`speed` 0.5–2.0, `sampleRate` 24000 or 48000. Response is `audio/wav` plus:

- `X-TTS-Engine`, `X-TTS-Voice`, `X-TTS-Sample-Rate`
- `X-TTS-Audio-Ms`, `X-TTS-Total-Ms`, `X-TTS-RTF`

The endpoint is authenticated and rate-limited (`tts-sample:<deviceId>`).
24 kHz is a gateway output conversion from the engine's 48 kHz rendering.

### GET /v1/tts/config  (admin)

Returns the full persisted `TtsConfig`, including dictionary entries. This route
is admin-only because dictionary values may contain private names.

### POST /v1/tts/config  (admin + STRONG, replay headers)

Accepts a full `TtsConfig` (`engine`, `voice`, `speed`, `sampleRate`,
`autoStress`, `restoreYo`, `expressive`, `pauses`, `dictionary`) and persists it
in the local store. Voice/speed/rate/dictionary changes do not restart the
engine; an engine switch does. Returns `{updated,engine,model,voices,status}`.

## Admin

All admin endpoints require `role=ADMIN` and a USER/STRONG token. Mutating endpoints marked † require STRONG; all require replay headers unless read-only.

| Method | Path | Purpose |
|---|---|---|
| GET | `/v1/admin/devices` | list devices |
| POST† | `/v1/admin/devices` | create `{name,role,ownerUserId}` |
| POST† | `/v1/admin/devices/{id}/revoke` | revoke device and tokens |
| GET | `/v1/admin/users` | list users |
| POST† | `/v1/admin/users` | create `{userId,displayName,role,pin}` |
| GET | `/v1/admin/metrics` | counters/gauges/timings/diagnostics |
| GET | `/v1/admin/audit?limit=` | recent audit rows |
| GET | `/v1/admin/errors` | error ring + log filename |
| GET | `/v1/admin/diagnostics` | RAM, temperature, thermal, models, queues, LLM |
| GET | `/v1/admin/llm/config` | masked config |
| PUT† | `/v1/admin/llm/config` | full `LlmConfig`; blank key preserves old key |
| POST | `/v1/admin/llm/test` | `{prompt}` → provider result |
| POST | `/v1/admin/backup` | base64 backup + sha256/integrity |
| POST† | `/v1/admin/restore` | raw DB body + `X-Checksum` |
| POST | `/v1/admin/stop` | emergency stop background tasks |
| POST | `/v1/admin/resume` | resume scheduler |
| POST | `/v1/admin/speaker/enroll?userId=` | raw WAV, own user or admin STRONG |
| POST | `/v1/admin/speaker/identify` | raw WAV → `SpeakerIdentity` |
| POST | `/v1/admin/tts` | `{text,voice,engine,speed,sampleRate}` → WAV (diagnostic) |
| GET | `/v1/admin/routing/eval?split=dev|test|all` | routing accuracy report |
| GET | `/v1/admin/policy` | machine-readable policy summary |

## WebSocket

### /v1/ws/device  (device token in `Authorization`, never URL)

Server sends `hello`, then `action`:

```json
{"type":"action","actionId":"act_...","action":{
  "type":"set_volume","targetDeviceId":"dev_...","params":{"level":"50"},"risk":"LOW"}}
```

Client applies it and replies:

```json
{"type":"ack","actionId":"act_...","success":true}
```

The volume tool reports success only after this ack. `ping` → `pong`.

### /v1/ws/stream  (device token in `Authorization`)

Text frames: `{"type":"start"}`, `{"type":"end"}`, `{"type":"cancel"}`.
Binary frames: 16-bit little-endian mono PCM at 16 kHz (max 60 s).
Server sends `started`, `partial`, `cancelled`, or a final `CoreResult`.
Push-to-talk `/v1/voice` is the supported primary mode; streaming is available but not required.

## Error codes (selected)

`unauthorized`, `bad_bootstrap_code`, `bad_credentials`, `replay`, `stale_timestamp`, `rate_limit`, `body_too_large`, `bad_json`, `session_mismatch`, `permission_denied`, `confirmation_expired`, `step_up_required`, `llm_budget_exceeded`, `llm_unavailable`, `speech_unavailable`, `asr_failed`, `blocked_intent`, `internal`.


## Memory (CORE-002)

All personal endpoints derive the owner from the token; a `userId` in the body is
never trusted for personal data.

| Method | Path | Auth | Purpose |
|---|---|---|---|
| GET | `/v1/memory/items?space=personal&limit=500` | user | List ACTIVE/DISPUTED memory; owner-filtered. |
| POST | `/v1/memory` | user + replay | Add/merge a personal/assistant memory (`space`,`type`,`content`). |
| DELETE | `/v1/memory/{id}?space=personal` | STRONG for personal | Cascade delete + tombstone. |
| GET | `/v1/memory/search?q=...&space=personal` | user | Hybrid retrieval; personal includes family. |
| GET | `/v1/memory/history?conversationId=...` or `?sessionId=...` | user | Owner-checked dialogue history. |
| POST | `/v1/memory/context-preview` | user + replay | `{query,purpose}` ? structured ContextBundle. |
| GET | `/v1/memory/stats` | user | Personal/family counts, jobs, embedding count/model. |
| GET | `/v1/memory/conflicts` | user | Open/resolved conflict list. |
| POST | `/v1/memory/conflicts/{id}` | user + replay | `{keep:"a"|"b"}` resolve. |
| GET | `/v1/profile` | user | Source-linked profile attributes. |
| GET | `/v1/projects` | user | Active/archived projects. |
| POST | `/v1/memory/extract` | user + replay | Enqueue extraction for a conversation/session. |
| POST | `/v1/memory/process` | admin + replay | Process due jobs synchronously. |
| POST | `/v1/memory/export` | user + replay | `{password}` ? F5CB Base64 + SHA-256 + counts. |
| POST | `/v1/memory/import` | user + replay | `{password,dataBase64}`; 400 on bad archive/password. |
| GET | `/v1/memory/policy?space=&category=` | user | Read category policy. |
| PUT | `/v1/memory/policy` | user + replay | Update context/cloud/auto-extract flags. |

### Admin memory

| Method | Path | Auth | Purpose |
|---|---|---|---|
| POST | `/v1/admin/memory/reindex` | admin STRONG | Re-embed/reindex all users, family and assistant. |
| POST | `/v1/admin/embeddings/model` | admin STRONG | `{model:"rubert-tiny2"|"rubert-tiny"|"hash-ngram-384"}`; restart required. |
| POST | `/v1/admin/backup` | admin STRONG + replay | `{password}` ? portable system archive. |
| POST | `/v1/admin/restore` | admin STRONG + replay | `{password,dataBase64}` ? restored counts. |

### Memory errors

- `403 permission_denied` / `user_required` / `session_mismatch`;
- `409 memory_rejected` (tombstoned/owner mismatch);
- `409 conflict_not_resolved`;
- `400 bad_backup` (wrong password or corrupt archive);
- `429 rate_limit`;
- `503 speech_unavailable` for voice-only paths.

### Example

```
POST /v1/memory
{"space":"personal","type":"preference","content":"Я люблю зелёный чай"}

200 OK
{"id":"mem_...","space":"personal","ownerUserId":"alice","status":"ACTIVE",
 "content":"Я люблю зелёный чай","version":1,...}
```


## CORE-002.1 provider/agent/admin API

Admin STRONG + replay required for writes. See `LLM_PROVIDER_MANAGER.md` for details.

| Method | Path | Purpose |
|---|---|---|
| GET | `/v1/admin/llm/config` | masked profiles, task map, last checks |
| GET | `/v1/admin/llm/templates` | OpenCode Go/DeepSeek/OpenAI/OpenRouter/Gemini/custom |
| POST/PUT/DELETE | `/v1/admin/llm/profiles[/{id}]` | profile CRUD; Base URL change clears old key unless a new key is supplied |
| POST | `/v1/admin/llm/profiles/{id}/duplicate` | copy profile |
| POST | `/v1/admin/llm/profiles/{id}/test` | bounded live probe |
| GET | `/v1/admin/llm/profiles/{id}/models` | provider model list |
| GET | `/v1/admin/llm/profiles/{id}/usage` | OpenCode Go-style usage meters |
| POST | `/v1/admin/llm/select`, `/fallback` | active and fallback profile |
| POST | `/v1/admin/llm/tasks/{task}` | per-task profile assignment |
| GET/PUT | `/v1/admin/web/config` | search provider configuration |
| POST/PUT/DELETE | `/v1/admin/web/profiles[/{id}]` | search profiles |
| POST | `/v1/admin/web/profiles/{id}/test` | search provider test |
| GET/DELETE | `/v1/memory/candidates[/{id}]` | agent-proposed memory candidates |
| POST | `/v1/memory/candidates/{id}/approve` | user approves candidate through MemoryManager |

`/v1/query` now runs the agentic tool loop for `llm.dialog`; tool calls may be multiple
per response and are returned as `executedActions` only when actually executed.
