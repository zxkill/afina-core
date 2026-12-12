# Протокол клиентов Afina Core

> **Android-клиент на паузе.** Контракт поддерживается для будущих клиентов, но
> текущий `afina-clients` не является критерием приёмки и не обновляется. См.
> `afina-clients/docs/PAUSED.md`.

Версия контракта: `apiVersion = "1"` (CORE-000.3.2). HTTP-описание —
[`openapi.yaml`](openapi.yaml), состояния панели — [`SERVER_PANEL.md`](SERVER_PANEL.md).

## 1. Сопряжение

1. Владелец создаёт на сервере одноразовый код: **Панель → Устройства →
   Создать код сопряжения**. Код живёт 2 минуты, после успешного использования
   или новой генерации старый код недействителен.
2. Клиент получает адрес `https://<host>:8443` и отпечаток TLS-сертификата.
   Отпечаток показывается на экране сервера; клиент обязан сверить его до
   отправки кода.
3. `POST /v1/devices/register`:

```json
{"name":"Windows PC","bootstrapCode":"123456"}
```

→

```json
{"deviceId":"dev_...","deviceToken":"...","expiresAt":1765300000000}
```

`deviceToken` — транспортная идентичность. Она не даёт доступа к личным данным
без `POST /v1/auth/login` с PIN владельца.

### Идентификатор установки

При первом запуске сервер сам создаёт `files/server.p12`: RSA-2048,
self-signed, SAN `afina.local`, `localhost`, `127.0.0.1` и текущий Wi-Fi IP.
Пароль PKCS12 хранится в Android Keystore, файл доступен только приложению.
Предварительная заливка ключа не требуется. Удаление файла создаёт новую
личность установки.

`serverId` — SHA-256 TLS-сертификата установки. Он возвращается в `/health`,
`/v1/status`, `/v1/capabilities`, `/v1/server/summary` и `/v1/server/overview`.
Клиент хранит отпечаток, полученный при сопряжении. Если отпечаток изменился:

- клиент показывает предупреждение и оба отпечатка;
- не отправляет PIN и токены до явного подтверждения нового сертификата;
- после подтверждения обновляет сохранённый отпечаток.

Смена отпечатка ожидаема после переустановки сервера или удаления
`files/server.p12`.

## 2. Handshake возможностей

После регистрации и/или входа клиент вызывает `GET /v1/capabilities`:

```json
{
  "apiVersion": "1",
  "serverVersion": "CORE-000.3.2/0.3.2",
  "serverId": "AB:CD:...",
  "role": "USER",
  "authLevel": "USER",
  "userId": "admin",
  "deviceId": "dev_...",
  "input": {"text": true, "voice": true, "dictation": true, "streamingVoice": false},
  "features": ["text_query", "voice_upload", "voice_transcribe", "dictation", "confirmation", "tools"],
  "limits": {"maxTextChars": 4000, "maxAudioBytes": 15728640, "maxRequestMs": 45000},
  "tools": ["time.now", "weather.now"]
}
```

Клиент не должен показывать голосовой режим, если `input.voice=false`, или
кнопку подтверждения, если `features` не содержит `confirmation`. Для чистой
диктовки используйте `POST /v1/voice/transcribe?identify=false`: нужен только
`input.dictation`, а `identityStatus`/`userId` намеренно пустые. Сервер
проверяет права заново на каждом запросе; handshake — подсказка, не замена
проверке.

## 2.1 Живое состояние устройства (3.6.0)

`GET /v1/server/state` (ADMIN) возвращает `stage`, `since`, `lastPhrase`,
`lastReply`, `activeTool`, `errorCode`, `micLevel`, `ttsLevel` и `locked`.
Если `locked=true`, сервер не выполняет команды: `/query`, `/query/stream`,
`/voice`, `/voice/transcribe`, `/confirm` и `/tools/execute` отвечают
`403 locked`. Разблокировать может только сам дашборд на телефоне через
биометрию или PIN устройства; удалённый клиент этого сделать не может.
Замок закрыт после каждого перезапуска процесса. Стадии:
`IDLE`, `WAKE`, `LISTENING`, `THINKING`, `TOOL`, `SPEAKING`, `CONFIRM`,
`ERROR`, `CANCELLED`. ADMIN-клиент получает тот же объект по `/ws/device`
сообщением `{"type":"server_state","state":{...}}`. Обычным пользователям
личные поля не отправляются.

## 3. HTTP-команда

`POST /v1/query` с заголовками `X-Request-Id`, `X-Nonce`, `X-Timestamp` и
телом:

```json
{"text":"который час","requestId":"<тот же X-Request-Id>","wantAudio":false,
 "timezone":"Asia/Yekaterinburg","locale":"ru-RU"}
```

Если `requestId` в теле указан, он обязан совпадать с `X-Request-Id`, иначе
сервер вернёт `request_id_mismatch`.

Ответ — `CoreResult`:

```json
{"requestId":"...","status":"OK","text":"Сейчас 00:17.","route":"time_now",
 "skillId":"time","requiresConfirmation":false,"metrics":{"total":42.0}}
```

`status`: `OK`, `NEEDS_CONFIRMATION`, `DENIED`, `ERROR`, `CANCELLED`.
Если `requiresConfirmation=true`, клиент показывает `confirmationPrompt` и
вызывает `POST /v1/confirm` с `confirmationId` и `approve`. Подтверждение
одноразовое: повторный запрос вернёт `confirmation_expired` и не выполнит
действие второй раз.

## 4. WebSocket `/ws/device`

Нужен device/user token в `Authorization: Bearer`. Предназначен для доставки
действий на подключённый клиент (будильники, громкость, фонарик и т.п.).

Сервер → клиент:

```json
{"type":"hello","deviceId":"dev_...","version":"CORE-000.3.2/0.3.2"}
{"type":"action","actionId":"act_...","action":{"type":"volume.set","targetDeviceId":"dev_...","params":{"level":50},"risk":"LOW"}}
{"type":"ping"}
```

Клиент → сервер:

```json
{"type":"ack","actionId":"act_...","success":true}
{"type":"ping"}
```

Правила:

- после `close`/`revoked` клиент не переподключается с тем же токеном;
- при обрыве — экспоненциальная задержка 1, 2, 4, 8… секунд с потолком 30 с;
- перед переподключением клиент повторяет `/v1/capabilities`;
- отзыв устройства закрывает активный сокет с кодом `VIOLATED_POLICY` и
  отменяет ожидающие device-tool вызовы;
- `actionId` уникален; повторный `ack` не выполняет действие дважды.

## 5. WebSocket `/ws/stream`

Потоковое распознавание речи. Доступно только если
`capabilities.input.streamingVoice=true`.

- `{"type":"start"}` → `{"type":"started"}`;
- бинарные кадры — PCM16 mono 16 кГц little-endian;
- `{"type":"end"}` → финальный `CoreResult`;
- `{"type":"cancel"}` → `{"type":"cancelled"}`.

Максимальная длительность одной сессии — 60 секунд; превышение возвращает
`audio_too_long` и закрывает сессию.

## 6. Коды ошибок

| Код | Значение |
|---|---|
| `bad_bootstrap_code` | Код сопряжения неверен или истёк. |
| `rate_limit` | Слишком много попыток; подождите. |
| `bad_credentials` | Неверный PIN или временная блокировка. |
| `device_token_required` | Для входа нужен device token. |
| `unauthorized` | Токен отсутствует, отозван или недействителен. |
| `replay_protection` | Заголовки повторного запроса отсутствуют или неверны. |
| `replay` | Этот `X-Request-Id` уже использован. |
| `stale_timestamp` | `X-Timestamp` слишком старый. |
| `confirmation_expired` | Подтверждение использовано или истекло. |
| `confirmation_owner_mismatch` | Подтверждение принадлежит другому пользователю. |
| `certificate_pin_mismatch` | TLS-сертификат не совпал с закреплённым. |
| `asr_failed` | Не удалось распознать аудио. |
| `audio_too_short` | Слишком короткий WAV. |
| `speech_unavailable` | Речевые модели не загружены. |

## 7. Совместимость

- `apiVersion` меняется только при несовместимом изменении контракта.
- Новые поля в JSON добавляются с значениями по умолчанию; клиент игнорирует
  неизвестные поля.
- Старые поля не удаляются в пределах одной major-версии.
- Повтор после обрыва связи безопасен: запросы с тем же `X-Request-Id`
  отклоняются, подтверждения одноразовые, device-tool `ack` идемпотентен.
- Пример клиента: [`examples/minimal_client`](../examples/minimal_client).
