# Контракт разработки модулей AFINA Core

**Версия контракта:** SDK v1
**Актуально для:** AFINA Core 0.6.18+
**Аудитория:** разработчик модуля, автор нового модуля, агент, который впервые
открыл репозиторий.

Этот документ — главный контракт для тех, кто делает **новый модуль**. Он
описывает манифест, SDK, инструменты, триггеры, виджеты, права, сборку, подпись,
релиз и проверку. Каталог, установка и обслуживание ядра — в
[INTEGRATIONS.md](INTEGRATIONS.md); границы ядра — в
[CORE_INDEPENDENCE.md](CORE_INDEPENDENCE.md).

> Главное правило: **в ядре нет доменного кода**. Если твоя функция — погода,
> почта, память, заметки, календарь, покупки или что-то ещё, она живёт в модуле.
> Ядро даёт только SDK, манифест, диспетчеризацию, права и UI-каркас.

---

## 1. Как устроен модуль

```text
┌──────────────────────────── AFINA Core (APK) ────────────────────────────┐
│  ToolRuntime → проверки прав/подтверждений → BuiltinModule.execute()      │
│  IntentRouter → trigger phrase → ModuleSkill → ToolRuntime                │
│  WidgetService → WidgetModule.render() или tool-виджет                    │
│                                                                          │
│  InMemoryDexClassLoader ← module.zip (manifest.json + manifest.sig +      │
│                            classes.dex), подпись официального ключа       │
└──────────────────────────────────────────────────────────────────────────┘
```

- Модуль — это **один DEX-файл** и манифест. Он выполняется в процессе ядра,
  а не в отдельном APK/сервисе.
- По роли модуль — **MCP-подобный сервер инструментов**: он публикует `tools[]`
  со схемами аргументов, а ядро-агент вызывает их и возвращает результат модели.
  Отличие от сетевого MCP — транспорт: подписанный DEX в процессе ядра, а не
  отдельный процесс с JSON-RPC.
- Точка входа — класс с публичным конструктором без аргументов, реализующий
  `ModuleFactory`. Пакет точки входа обязан начинаться с `dev.afina.modules.`.
- Код модуля получает `ModuleHost` и объекты SDK. `CoreStore` и таблицы ядра в
  SDK не входят. Модуль — доверенный подписанный код, поэтому границы хранения
  и прав он соблюдает сам (см. раздел 10).
- DEX-модули принимаются только с подписью ключа из `modules/public-key.txt`
  и флагом `official: true`. Это защита от подмены кода.

---

## 2. Быстрый старт

1. Возьми самый простой модуль как образец: `afina-module-weather`.
2. Выбери `id` (например, `dev.example.notes`) и пакет
   `dev.afina.modules.notes`.
3. Создай `manifest.json`, `src/main/kotlin/.../EntryPoint.kt` и реализацию
   `BuiltinModule`.
4. Опиши инструменты, `intents` и `triggers` в манифесте. Перед этим прочитай
   раздел 8: инструменты проектируются под агента и ежедневные сценарии, а не
   под набор специальных фраз.
5. Собери ядро (нужен SDK-jar), затем DEX модуля.
6. Подпиши пакет `scripts/package_module.py`.
7. Опубликуй GitHub Release и обнови `afina-core/modules/registry.json`.
8. Установи модуль на Fold 5 и проверь текст, голос и негативные сценарии.

Минимальный пример — в разделе 15. Полный список полей — в разделе 4.

---

## 3. Структура репозитория модуля

```text
afina-module-notes/
  manifest.json          контракт модуля (версия, инструменты, триггеры)
  README.md              что делает модуль и как его собрать
  AGENTS.md              инструкция для агента/разработчика
  src/main/kotlin/dev/afina/modules/notes/
    EntryPoint.kt        ModuleFactory
    NotesModule.kt       BuiltinModule: execute(), authorize(), health()
    ...                  своя логика, БД, клиенты
  build/                 генерируется; в Git не коммитить
```

`build/dex/classes.dex` и `build/release/*` — артефакты сборки. В Git их не
добавляй.

---

## 4. Манифест модуля

Манифест — JSON-объект. Обязательные поля проверяются при установке и при
запуске. Неизвестные поля игнорируются для совместимости.

### 4.1. Поля

| Поле | Тип | Обязательно | Смысл |
|---|---|---|---|
| `manifestVersion` | int | да | `1` |
| `apiVersion` | int | да | `1` |
| `id` | string | да | Уникальный id: `[a-z0-9][a-z0-9._-]{1,63}` |
| `name` | string | да | Человеческое имя |
| `version` | string | да | Semver: `0.1.0`, `1.2.3-beta.1` |
| `author` | string | нет | Автор/организация |
| `description` | string | нет | Краткое описание для каталога |
| `icon` | string | нет | Метаданные; панель сейчас использует имя |
| `type` | string | да | Для нового модуля — `dex` |
| `category` | string | нет | `weather`, `memory`, `email`, `other`… |
| `minServerVersion` | string | нет | Минимальная версия ядра (semver) |
| `permissions` | string[] | нет | Общие scopes модуля |
| `tools` | object[] | да* | Инструменты (см. 4.2) |
| `widgets` | object[] | нет | Виджеты (см. 8) |
| `settings` | object | нет | JSON Schema настроек пользователя |
| `auth` | object | нет | OAuth2-описание (см. 7) |
| `health` | object | нет | HTTP-health; для DEX используй `health()` |
| `endpoints` | object | нет | HTTP-модули; для DEX не нужно |
| `intents` | object | да* | `intent → tool name` |
| `triggers` | object[] | нет | Фразы для голосового/текстового роутинга |
| `official` | bool | да | Для DEX — `true` |
| `defaultEnabled` | bool | нет | `false` для приватных модулей |
| `requiresUser` | bool | нет | `true` для персональных данных: инструменты доступны только после входа пользователя. Старые модули с `memory.*`, `email.*`, `calendar.*` поддерживаются автоматически. |
| `sdkVersion` | int | да | `1` |
| `entryPoint` | string | да | `dev.afina.modules...` |
| `dexSha256` | string | в релизе | Добавляет `package_module.py` |

\* Должен быть хотя бы один инструмент или виджет. Если есть `intents`, каждый
интент должен указывать на существующий инструмент.

### 4.2. Инструмент (`tools[]`)

| Поле | Тип | Смысл |
|---|---|---|
| `name` | string | `snake_case`, опционально одна точка: `notes.list` |
| `description` | string | Понятное описание для LLM и панели |
| `args` | object | JSON Schema аргументов (см. 5.2) |
| `result` | object | Необязательная схема результата |
| `confirmation` | string | `never` / `always` / `sensitive` |
| `permissions` | string[] | Дополнительные scopes инструмента |
| `timeoutMs` | int | 500..30000; по умолчанию 5000 |
| `http` | object | Только для `type: "http"` |
| `title` | string | Короткая человеческая подпись для панели и промпта; до 80 символов. Если нет — ядро берёт имя модуля. |

Правила:
- `never` — обычное чтение; ядро всё равно применяет общие права и identity.
- `always` — ядро **гарантированно** попросит подтверждение перед вызовом.
- `sensitive` — помечает действие как чувствительное/с side effects; используй
  для записи, удаления, отправки. Гарантированный prompt даёт `always`.
- Инструменты с `delete`, `write`, `control` в scopes получают риск MEDIUM;
  остальные — LOW.
- Таймаут по умолчанию 5000 мс. Не делай долгие операции без необходимости.
- Лимит вызовов: 30 вызовов одного инструмента на пользователя в минуту.
- Инструменты без side effects могут быть повторены ядром один раз; для
  неидемпотентных операций ставь `confirmation != "never"` или write/delete
  scope.

Начиная с Core 0.6.19, scope `client.direct` в `tools[].permissions` оставляет
инструмент доступным для авторизованного клиента через `GET /v1/tools` и
`POST /v1/tools/execute`. Адаптеры для LLM и виджеты его не получают.
Ядро отклоняет вызов из других контекстов. Для модулей с этим scope укажите
`minServerVersion` не ниже `0.6.19`. Проверки владельца, уровня авторизации
и подтверждения действий по-прежнему обязательны в соответствии с контрактом
конкретного инструмента.

Если модуль возвращает `null` из `authorize`, действуют общие проверки ядра.
При исключении ядро возвращает `authorization_failed`, фиксирует отказ в аудите
и пропускает `execute`. Отмена корутины передаётся вызывающему коду.

### 4.3. Минимальный манифест

```json
{
  "manifestVersion": 1,
  "apiVersion": 1,
  "id": "dev.example.echo",
  "name": "Эхо",
  "version": "0.1.0",
  "author": "Example",
  "description": "Повторяет текст. Демонстрационный модуль.",
  "type": "dex",
  "category": "other",
  "minServerVersion": "0.6.18",
  "official": true,
  "defaultEnabled": true,
  "sdkVersion": 1,
  "entryPoint": "dev.afina.modules.echo.EntryPoint",
  "permissions": [],
  "tools": [
    {
      "name": "echo_text",
      "title": "Повторить текст",
      "description": "Повторяет переданный текст.",
      "timeoutMs": 3000,
      "confirmation": "never",
      "permissions": [],
      "args": {
        "type": "object",
        "properties": {
          "text": {
            "type": "string",
            "title": "Текст",
            "minLength": 1,
            "maxLength": 200
          }
        },
        "required": ["text"]
      }
    }
  ],
  "intents": {
    "echo.say": "echo_text"
  },
  "triggers": [
    {
      "intent": "echo.say",
      "phrases": ["повтори за мной"]
    }
  ]
}
```

`dexSha256` в исходном манифесте можно не указывать: `package_module.py`
добавит его в `build/release/manifest.json` и подпишет уже с ним.

---

## 5. Точка входа и инструменты

### 5.1. `ModuleFactory` и `BuiltinModule`

```kotlin
package dev.afina.modules.echo

import dev.afina.core.integrations.BuiltinModule
import dev.afina.core.integrations.ModuleFactory
import dev.afina.core.integrations.ModuleHost
import dev.afina.core.integrations.ModuleManifest
import dev.afina.core.integrations.ToolCallContext
import dev.afina.core.integrations.ToolCallResult
import dev.afina.core.integrations.ToolManifest
import kotlinx.serialization.json.JsonPrimitive

class EntryPoint : ModuleFactory {
    override fun create(host: ModuleHost, manifest: ModuleManifest): BuiltinModule =
        EchoModule(manifest)
}

class EchoModule(
    override val manifest: ModuleManifest,
) : BuiltinModule {
    override suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult =
        when (tool.name) {
            "echo_text" -> {
                val text = (context.args["text"] as? JsonPrimitive)?.content.orEmpty().trim()
                if (text.isEmpty()) ToolCallResult.failure("invalid_args", "Нужен текст.")
                else ToolCallResult(true, text)
            }
            else -> ToolCallResult.failure("unknown_tool", "Неизвестный инструмент.")
        }
}
```

Требования:
- Класс `EntryPoint` — `public`, без аргументов конструктора.
- `create()` возвращает модуль с **тем же** `manifest`, который передан ядром
  (сравнение по `==`). Не создавай новый манифест с другими значениями.
- `execute()` вызывается в корутине; не блокируй main thread. Сеть/БД — через
  `withContext(Dispatchers.IO)`.
- Не бросай исключения для ожидаемых ошибок — возвращай
  `ToolCallResult.failure(code, text)`. Исключение ядро превратит в
  `module_error`.
- Не перехватывай `CancellationException`: ядро отменяет вызов по таймауту.
- Не используй Compose, Activity, Service, BroadcastReceiver и ресурсы
  Android. Модуль — фоновая логика.

### 5.2. JSON Schema аргументов

Поддерживается подмножество:
`object`, `array`, `string`, `number`, `integer`, `boolean`, `properties`,
`required`, `enum`, `minimum`, `maximum`, `minLength`, `maxLength`, `items`,
`additionalProperties: false`. Аннотации `title`, `description`, `format`
игнорируются валидатором, но используются панелью/виджетами. Строки
коэрцятся в числа/boolean, если схема этого ожидает.

```json
{
  "type": "object",
  "properties": {
    "query": {"type": "string", "title": "Запрос", "minLength": 1, "maxLength": 200},
    "limit": {"type": "integer", "title": "Сколько", "minimum": 1, "maximum": 20}
  },
  "required": ["query"],
  "additionalProperties": false
}
```

### 5.3. `ToolCallContext`

| Поле | Что даёт |
|---|---|
| `requestId` | ID запроса; используй для логов/идемпотентности |
| `principal` | Пользователь, роль, authLevel, deviceId |
| `userId` | Владелец или `null` |
| `deviceId` | Устройство |
| `request` | `CoreRequest?`: исходный текст, сессия, identity |
| `sessionId` | Сессия диалога |
| `args` | Валидированные аргументы |
| `intent` | Интент, если вызов пришёл из триггера |
| `confirmed` | Пользователь уже подтвердил действие |
| `cloudTarget` | Вызов идёт в облачный LLM-контекст |
| `settings` | Несекретные настройки пользователя (`JsonObject?`) |
| `secrets` | Расшифрованные секреты (`JsonObject?`); **никогда не логируй** |
| `clientTool` | Для device-модулей; обычному модулю не нужен |

Исходный текст запроса: `context.request?.content`. Статические параметры
триггера приходят в `args`; сырой текст автоматически не разбирается.

### 5.4. `ToolCallResult`

```kotlin
ToolCallResult(ok = true, text = "Готово", data = null)
ToolCallResult.failure("not_configured", "Заполните настройки модуля.")
ToolCallResult.confirmation("Подтвердить удаление?")
```

Коды, которые ядро/панель умеют объяснять: `not_configured`, `unauthorized`,
`permission_denied`, `invalid_args`, `timeout`, `rate_limited`. Остальные
показываются как `text`.

`text` — короткая фраза: её читает голос и показывает чат. Необязательный
`displayText` — длинный текст только для экрана (список, таблица); голос его не
читает. `ToolCallResult.confirmation(prompt)` показывает `prompt` в диалоге с
кнопками «Подтвердить/Отмена» и повторяет вызов с `context.confirmed = true`.
Это удобно для двухшаговой чистки: модуль строит список, возвращает
`confirmation(prompt = список)`, а после подтверждения удаляет именно его.

---

## 6. `ModuleHost`: что доступно модулю

| Поле/метод | Назначение |
|---|---|
| `host.context` | `android.content.Context` (application context) |
| `host.data` | `ModuleData`: пользователь, сообщения, сессия, настройки, random |
| `host.storage(moduleId, userId)` | `ModuleStorage`: файлы и key-value модуля |
| `host.oauth` | `OAuthService`: OAuth2-токены и авторизация |
| `host.events` | `EventBus`: события модуля (без секретов) |
| `host.metrics` | `MetricsRegistry`: `inc`, `gauge`, `observe` |
| `host.llm` | `LlmGateway`: опционально для извлечения/классификации |
| `host.scope` | `CoroutineScope` приложения |
| `host.isEnabled(userId, moduleId)` | Включён ли модуль у пользователя |
| `host.permissionManager` | Проверка прав, если нужен нестандартный сценарий |

Если модулю нужен фоновый цикл (индексация, синхронизация), реализуй
`ModuleLifecycle` и храни `Job`:

```kotlin
class NotesModule(
    private val host: ModuleHost,
    override val manifest: ModuleManifest,
) : BuiltinModule, ModuleLifecycle {
    private var job: Job? = null

    override fun start() {
        if (job?.isActive == true) return
        job = host.scope.launch {
            while (isActive) { sync(); delay(60_000) }
        }
    }

    override fun stop() {
        job?.cancel()
        job = null
    }
}
```

`start/stop` вызываются при переключении фонового режима/остановке ядра;
сделай их идемпотентными.

### 6.1. `ModuleData`

```kotlin
val user = host.data.user(userId)
val messages = host.data.recentMessages(conversationId, userId, 20)
val session = host.data.sessionForConversation(conversationId)
val conversation = host.data.conversationForSession(sessionId, userId, deviceId)
val value = host.data.setting("notes:last_run")
host.data.putSetting("notes:last_run", System.currentTimeMillis().toString())
val id = "note_" + host.data.random(12)
```

Важно:
- `setting`/`putSetting` — **общие** key-value ядра. Всегда префиксуй ключи
  именем модуля (`notes:`), иначе столкнёшься с другим модулем.
- `recentMessages` отдаёт только указанный диалог и пользователя.
- `recentMessageRecords(conversationId, userId, limit)` — аддитивный метод SDK
  (default-реализация сохраняет совместимость старых `ModuleData`). Возвращает
  `ModuleMessageRecord(id, role, text, createdAt)` в хронологическом порядке:
  стабильные id и даты позволяют дедуплицировать перекрывающиеся окна истории.
  Ядро с этим методом отдаёт настоящие id/время; модуль обязан иметь fallback
  на `recentMessages`, если установлено старое ядро.
- Для пользовательских настроек модуля используй `context.settings`
  (см. раздел 7), для данных — `host.storage`.
- Не пытайся читать чужие диалоги/пользователей: API этого не позволяет.

### 6.1a. Запланированные вызовы модуля

Модуль, которому нужен отложенный вызов (напоминание, контроль срока, повтор),
реализует `ScheduledModule` и использует `host.scheduler` (`ModuleScheduler`):

```kotlin
class NotesModule(...) : BuiltinModule, ScheduledModule {
    override suspend fun onScheduledCall(call: ModuleScheduledCall): ModuleCallOutcome =
        handleReminder(call) // вернуть done=true, либо retryAt для технического повтора
}
val taskId = host.scheduler.schedule(
    userId = userId, moduleId = manifest.id, key = "note:$id",
    kind = "reminder", data = id, dueAt = dueAt,
)
host.scheduler.cancel(userId, manifest.id, "note:$id")
```

- `key` — ключ идемпотентности: повторный `schedule` с тем же ключом и теми же
  параметрами возвращает существующий вызов, с новым временем — заменяет старый,
  поэтому после переноса старое срабатывание не считается.
- Ядро хранит вызов в `tasks` (шифрованно), исполняет его после перезапуска,
  восстанавливает зависшие задачи и в момент выполнения проверяет пользователя,
  включённость модуля и передаёт `accessLocked` для приватной доставки.
- Модуль обязан сам защищаться от повторной доставки одного `dueAt`/ключа
  (например, помнить последний доставленный токен) и различать технический сбой
  доставки (повтор) от состоявшегося обращения к владельцу.
- Изменение SDK аддитивное (default-реализации, `apiVersion`/`sdkVersion` 1);
  старые модули продолжают работать без изменений.
- `host.accessLocked()` отдаёт реальное состояние блокировки устройства
  (для хоста без него default — `true`, fail-closed). Модуль не должен доверять
  переданному из аргументов инструмента признаку блокировки или приватности:
  для локального канала проверяй реальный контекст, а личные темы не раскрывай
  при блокировке/неприватном канале; без фактической доставки не списывай
  лимит инициативы.

### 6.1b. Мосты между модулями и панели (Core 0.8.0–0.8.2, аддитивно)

Модули не читают хранилище и базы друг друга. Для обмена через ядро есть
опциональные интерфейсы SDK v1; старые DEX и старые ядра продолжают работать.

| Возможность | Кто реализует | Как пользоваться |
|---|---|---|
| `ModuleDiaryBridge` (`host.diary`, 0.7.32) | Модуль памяти | Записать эпизод с `sourceRef`/`dedupKey` или отозвать все эпизоды источника |
| `ModuleInitiativeBridge` (`host.initiatives`, 0.7.32) | Модуль поручений | Поставить тему инициативы или закрыть темы по `sourceRef` |
| `ModuleObservationBridge` (`host.observations`, 0.7.33) | Модуль памяти | Получить ограниченный список наблюдений, уже разрешённых политикой облака/LLM |
| `ModuleProjectBridge` (`host.projectBridge`, 0.8.1) | Модуль проектов | Идемпотентно передать одно согласованное поручение стратегии в личный проект этапа 6 |
| `FeedProvider` / `ModuleFeeds` (`host.feeds`, 0.8.0) | Модуль-владелец источника | Read-only проекция для другого модуля |
| `PanelModule` (0.8.0) | Любой установленный модуль | Панель управления в разделе «Окружение и автоматизация» |
| `ModuleVisualBridge` (`host.visualBridge`, 0.9.0) | Модуль-владелец образа | Отдать векторную сцену для общего рендерера с учётом устройства, режима и приватности |

`ModuleProjectBridge.handoffProject(userId, handoffId, title, goal, constraints,
deadlineAt, budgetLimit, facts)` возвращает id созданного или уже существующего
проекта либо `null`. Ядро до вызова проверяет блокировку устройства и
включённость целевого модуля; повтор с тем же `handoffId` не создаёт второй
проект. Целевой модуль сам проверяет права, хранит данные и не получает из
моста внешних полномочий: бронь, оплата, сообщения и экран остаются под его
собственными подтверждениями. Если целевой модуль не установлен, выключен или
вернул ошибку, вызывающий модуль обязан честно сообщить о недоступности и не
имитировать поручение. В Core 0.8.2 `ModuleHost.projectBridge` — аддитивное
свойство (как `feeds`), а не параметр конструктора: сигнатура конструктора
SDK v1 сохранена, `scoped()` копирует мост вместе с `feeds`.

`FeedProvider` объявляет `feedId` (например `mail` или `plans`) и `readTool` —
существующий read-only инструмент владельца. Потребитель указывает в манифесте
разрешение `feed.<feedId>` и вызывает `host.feeds.read(user, source, since, ref)`.
Ядро до и после вызова проверяет блокировку, включённость обоих модулей и
разрешение `readTool` у владельца, ограничивает выдачу 100 записями (текст до
400 символов), отклоняет локальные/чужие/будущие записи и не пропускает
исключения наружу. Провайдер не имеет права менять состояние источника (флаги
письма, чекпоинт «показано», задачи) и возвращает `null` при недоступности.

`PanelModule.panels()` возвращает метаданные панелей, а
`renderPanel(WidgetContext)` — `PanelPayload.Cards` с обычными `WidgetPayload.Card`.
Действия — `WidgetAction(tool=...)` только из инструментов **своего** модуля;
UI ядра вызывает их через `ToolRuntime` с теми же правами, подтверждением и
единым `requestId` при подтверждении. Доменные названия и содержимое остаются в
модуле; ядро знает только общие карточки и кнопки.

`ModuleVisualBridge.visualFrame(userId, deviceId, speech)` (Core 0.9.0, аддитивно)
вызывает только модуль, реализующий интерфейс, при разблокированном ядре и
включённом модуле. Модуль сам фильтрует содержимое по приватности/устройству и
возвращает `VisualFrame` (векторная JSON-сцена, `visible`, `staticMode`,
`title`, `styleId`) или `null`. Ядро не хранит стили и контент комнаты: оно лишь
рисует сцену общим Canvas/Bitmap-рендерером и хранит локальный режим экрана.
Сцена не должна содержать секретов; скрытый на устройстве визуальный режим не
отключает голос и инструменты.

Аддитивный `ModuleVisualBridgeContext.visualFrame(VisualFrameRequest)` (Core
0.9.0) предпочтителен для новых модулей: ядро передаёт проверенный контекст —
фактического вошедшего владельца (`userId`), запрошенный экран (`deviceId`),
локальное устройство (`localDeviceId`) и `trustedPrivate`, который истинен
только для разблокированного личного экрана владельца на локальном устройстве.
Чужой `userId` не получает кадр, другой экран — только общую сцену, локальный
режим `hidden` — `null`/минимальную сцену без личных данных. Устаревший
3-аргументный `ModuleVisualBridge` ядро вызывает только для проверенного личного
локального экрана; его сигнатура и ABI сохранены. `afina-module-life` реализует
оба интерфейса и дополнительно проверяет, что `trustedPrivate` относится именно
к переданному `deviceId == localDeviceId`.

### 6.2. `ModuleStorage`

```kotlin
val storage = host.storage(manifest.id, userId)
storage.putString("cursor", "2026-12-12")
val cursor = storage.getString("cursor")
val dbFile = storage.file("notes.db")   // путь внутри каталога модуля/пользователя
```

`file(name)` запрещает `..` и абсолютные пути. Каталог:
`files/module-data/<moduleId>/<userId>/`. Для SQLite используй
`storage.file("notes.db")` и обычный `SQLiteOpenHelper` с этим путём.

Ядро не проверяет, что переданный `moduleId` — твой: всегда передавай
`manifest.id`. Это контракт доверенного кода, а не sandbox.

### 6.3. События и метрики

```kotlin
host.metrics.inc("notes.saved")
host.metrics.observe("notes.search_ms", elapsedMs)
host.events.publish("NotesUpdated", mapOf("count" to "3"), persistent = false)
```

Не передавай в события и метрики содержимое заметок, секреты и персональные
данные. Имена метрик/событий префиксуй модулем.

### 6.4. LLM

`host.llm` существует для задач вроде извлечения структурированных фактов
(пример — модуль памяти). Если можно обойтись детерминированным кодом — так и
делай. При использовании:
- не отправляй секреты и лишние персональные данные;
- обрабатывай `LlmException`/`null` (провайдер может быть недоступен, 503);
- не вызывай LLM на hot path инструмента, если это можно сделать асинхронно.

---

## 7. Настройки, секреты и OAuth

### 7.1. `settings` (JSON Schema)

```json
"settings": {
  "type": "object",
  "properties": {
    "address": {
      "type": "string",
      "title": "Адрес"
    },
    "clientSecret": {
      "type": "string",
      "title": "Client Secret",
      "format": "password"
    }
  }
}
```

- Панель строит форму по `properties`; у каждого свойства должен быть `title`.
  Необязательное `description` показывается под полем как подсказка, а
  `description` на верхнем уровне схемы — под заголовком «Настройки».
- Необязательный массив `links` на верхнем уровне схемы рисует кнопки-ссылки
  под подсказкой. Формат: `{"title": "Включить API", "url": "https://..."}`;
  принимается только `https`, кнопка открывает браузер.
- Поля с `"format": "password"` сохраняются как секреты (шифруются) и приходят
  в `context.secrets`, а не в `context.settings`.
- Никогда не храни секреты в `manifest.json`, коде, логах или Git.
- Для пользовательских данных, не являющихся настройками, используй
  `host.storage`.

### 7.2. OAuth2

```json
"auth": {
  "type": "oauth2",
  "authorizationUrl": "https://accounts.google.com/o/oauth2/v2/auth",
  "tokenUrl": "https://oauth2.googleapis.com/token",
  "scopes": ["https://www.googleapis.com/auth/gmail.readonly"],
  "pkce": true
}
```

- `clientId`, `clientSecret`, `redirectUri` задаются в настройках модуля
  (секрет — `format: password`) или в `auth` для несекретных значений.
- Ядро принимает callback на `/v1/oauth/callback/{moduleId}` и по умолчанию
  возвращает браузер на локальный `http://127.0.0.1:8091/...`: это loopback-
  редирект по RFC 8252, публичный сервер и проброс портов не нужны. Для
  мобильного сценария используйте OAuth-клиент провайдера типа **Desktop app**
  (Google) — он разрешает loopback и не требует регистрировать redirect URI.
- Явный `settings.redirectUri` или `auth.redirectUri` перекрывает значение по
  умолчанию. Разрешён HTTPS на любом хосте и HTTP только на `127.0.0.1` или
  `localhost`. Публичный адрес (`public_base_url` в ядре) нужен лишь владельцам
  reverse proxy с настоящим сертификатом.
- В коде:

```kotlin
override suspend fun authorize(context: ToolCallContext, tool: ToolManifest): PermissionDecision? {
    val userId = context.userId ?: return PermissionDecision(false, reason = "user_required")
    if (!host.oauth.isAuthorized(userId, manifest.id)) {
        return PermissionDecision(false, reason = "oauth")
    }
    return null // дальше действуют общие проверки ядра
}

val token = host.oauth.token(userId, manifest)
if (!token.ok) return ToolCallResult.failure("unauthorized", token.message ?: "Нужна авторизация.")
```

`token.token` — access token; не сохраняй его в своём хранилище без
необходимости, не логируй.

---

## 8. Интенты и триггеры

`intents` связывает имя интента с инструментом:

```json
"intents": {
  "notes.list": "notes_list",
  "notes.add": "notes_add"
},
"triggers": [
  {
    "intent": "notes.list",
    "match": "exact",
    "phrases": ["мои заметки", "покажи заметки"]
  },
  {
    "intent": "notes.add",
    "phrases": ["добавь заметку"],
    "params": {"source": "voice"}
  }
]
```

Как работает роутер:
- Для готовой команды укажи `"match": "exact"` (ядро 0.7.12+). Сравнивается
  вся нормализованная фраза без конечной пунктуации. Например, «покажи заметки
  за среду» оставляет выбор инструмента и фильтра агенту.
- Для модулей, которые сами разбирают параметры из произвольной фразы,
  сохранён режим `"match": "contains"` по умолчанию. Он ищет подстроку.
- Отключённые модули и запрещённые инструменты пропускаются при выборе триггера.
- Если совпало несколько фраз, побеждает **самая длинная**; это снимает
  конфликт «письма» vs «последние письма».
- `params` триггера подмешиваются в аргументы инструмента.
- `ModuleSkill` берёт `intents[intent]`; если интента нет — единственный/
  первый инструмент. Поэтому всегда заполняй `intents`.
- Сырой текст доступен в `context.request?.content`; статические параметры —
  в `args`.
- Каждый `intent` из `triggers` обязан быть в `intents`, иначе манифест не
  пройдёт валидацию.
- Не добавляй фразы в ядро. Только манифест модуля.

Правила фраз:
- 2–5 слов, нижний регистр, без лишней пунктуации.
- Не используй одно общее слово, которое может встретиться в другом контексте
  («письма» лучше, чем «письмо»; «последние письма» — ещё точнее).
- Избегай пересечений с другими модулями; проверяй в каталоге.
- Проверяй точную фразу, отрицание, уточнение с фильтром и следующую реплику.

### Выбор инструмента агентом

Если однозначной команды нет, ядро передаёт модели историю, запрос и схемы
доступных инструментов. Имя функции образуется заменой точки на подчёркивание.
Опиши назначение, ограничения, источники аргументов и отличие от соседних
инструментов. Просмотр и изменение должны различаться по смыслу. Доменная
логика и работа с внешним сервисом остаются внутри модуля.

На каждом шаге ядро проверяет доступность и параметры, вызывает инструмент и
возвращает результат с его `tool_call_id`. Модель может запросить следующий
шаг. Результат с `needsConfirmation` приостанавливает задачу. Разблокировка
экрана сама по себе не даёт согласия на действие. При подтверждении повторяется
только выбранный вызов с исходным `requestId` и `confirmed = true`. Для групповой
операции привязывай показанные объекты к пользователю и этому запросу. Если
список утерян или истёк, откажись от изменения.

В `ToolCallResult` поле `text` предназначено для озвучки, `displayText` для экрана,
`confirmationPrompt` для диалога согласия. Через `modelText` можно вернуть
модели нумерацию и идентификаторы объектов в порядке показа. Эти данные из
последнего ответа доступны следующей реплике в том же диалоге до 10 минут,
из ожидающего подтверждения до 10 минут. Они уходят модели как есть. Не включай
в них токены, ключи и пароли: секреты не должны попадать в логи, трассы, экспорт
и долговременную память.

### Проектирование инструментов

Модуль — это не набор голосовых команд, а MCP-подобный набор инструментов.
Пользователь формулирует цель; агент выбирает инструмент. Если для работы нужна
специальная фраза, это ошибка дизайна, а не требование к пользователю.

- Один инструмент — один результат для пользователя. Не дроби сценарий на
  `review` и `cleanup`, если оба показывают один список: модель будет выбирать
  неправильно.
- Имя и описание должны отвечать: что делает, чего не делает, когда вызывать,
  откуда брать аргументы, чем отличается от соседнего инструмента.
- Просмотр и изменение — разные инструменты. Изменение сначала показывает
  точный список и ждёт подтверждения.
- Аргументы — простые и явные. Идентификаторы объектов бери из `modelText`
  предыдущего результата, не выдумывай и не проси пользователя.
- Инструмент должен быть безопасен при повторе: preview ничего не меняет,
  confirmed-вызов идемпотентен или честно сообщает о частичном результате.

Типичные ошибки:

| Плохо | Почему | Как надо |
|---|---|---|
| `review` + `cleanup` на один список | модель угадывает инструмент | один `cleanup` с подтверждением |
| `match: contains` для слова «письма» | перехватывает «удали письма от банка» | `exact` только для простых команд, остальное — агенту |
| весь список в `text` | TTS читает простыню | `text` 1–2 фразы, список в `displayText` |
| авто-отметка Gmail `UNREAD` | письмо исчезает из непрочитанных | локальная отметка «показано» + явная команда |
| виджет сдвигает baseline | «новых нет» навсегда | baseline двигает только интерактивная проверка |

### Ответ: речь, экран и модель

`ToolCallResult` разделяет три аудитории:

- `text` — 1–2 короткие фразы для TTS. Не перечисляй здесь длинный список.
- `displayText` — полный текст, список и детали для экрана и диалога.
- `modelText` — id, нумерация и скрытые детали для следующего шага модели.
  Пользователю это не показывается и не озвучивается.

Порядок в `displayText` и `modelText` должен совпадать: «первое», «второе»,
«удали это» относятся к тому, что человек видит на экране. Списки показывай
в чате или диалоге, а не читай вслух. Для подтверждения используй
прокручиваемый диалог с кнопками; голосом — только короткий вопрос.

### Состояние и ежедневное использование

Продумай не только первый вызов, но и второй, и десятый:

- Первый запуск: покажи снимок и запомни baseline.
- Следующий: только новое с прошлой проверки; если нового нет — так и скажи.
- Явный период (`since`) — разовый запрос, он не сдвигает baseline.
- `ModuleStorage` — per-user; состояние переживает перезапуск и обновление.
- Внешнее состояние (Gmail `UNREAD`, календарь) не меняй автоматически.
  «Показано Афиной» и «прочитано в Gmail» — разные вещи.
- Виджет и фоновой вызов не должны расходовать отметку: иначе пользователь
  никогда не увидит «новое».
- Повторный запрос не должен повторять тот же список. Проверь сценарий
  «сегодня спросил — завтра спросил».
- Для destructive actions нужен undo или восстановление и точный отчёт
  о частичном сбое.

### Подтверждение и безопасность

- Preview не меняет данные. Confirmed-вызов получает тот же `requestId`
  и `confirmed = true`.
- Пока подтверждение открыто, «да», «подтверждаю», «удаляй», «отмена»
  обрабатывает ядро, а не новая задача модели. Не отправляй эту реплику в LLM
  как новый запрос.
- Привяжи подтверждение к точному списку (proposal id или request id): экран
  мог измениться, список — нет.
- Одно подтверждение — одно изменение. Повторное нажатие не должно удалять
  дважды.
- Частичный сбой: скажи, что изменено, а что нет; не повторяй вслепую.
- Не блокируй команды и результаты инструментов фильтрами «финансов»,
  «здоровья» или «адресов». Разблокировка устройства — граница согласия
  владельца: он уже разрешил агенту работать с этими данными. Фильтры допустимы
  для логов, трасс, экспорта и долговременной памяти, но не для пути
  «запрос → LLM → инструмент». Иначе модель видит «список на экране», но не
  может назвать или удалить письмо.
- Секреты (токены, пароли, ключи) не пиши в логи и трассы. Если владелец сам
  вставил их в задачу, не сохраняй их в память и экспорт.
- Ошибка объясняет следующий шаг: «включите Gmail API», «подключите аккаунт»,
  «повторите», а не только код.

### Чек-лист инструмента

Перед релизом модуля проверь:

1. 5–7 живых формулировок: агент выбирает инструмент без специальных фраз.
2. Точные триггеры не перехватывают свободные запросы с фильтром или уточнением.
3. Первый и повторный запрос: второй раз не повторяет старый список.
4. Preview → confirm → cancel → повторный confirm; до согласия данные
   не меняются.
5. Истёкший или чужой proposal, частичный сбой, недоступный сервис.
6. TTS читает только `text`; список виден на экране.
7. Виджет и фон не сдвигают отметку «новое».
8. Ошибки без сети, без OAuth, без прав — с действием.
9. Запрос со словом «банк»/«счёт» не блокируется; фильтр не вырезает id из
   результатов. Ограничения — только логи, трассы, экспорт и долговременная
   память, не выполнение задачи.
10. Тесты на фейковом транспорте; реальные письма или календарь не трогать.
11. Версия, `minServerVersion`, registry и release обновлены.

---

## 9. Виджеты

### 9.1. Простой виджет через инструмент

```json
"widgets": [
  {
    "id": "notes.recent",
    "name": "Заметки",
    "description": "Последние заметки",
    "sizes": ["small", "medium", "large"],
    "defaultSize": "medium",
    "refreshSec": 900,
    "tool": "notes_list",
    "args": {"limit": 5},
    "settings": {
      "type": "object",
      "properties": {
        "limit": {"type": "integer", "title": "Сколько", "minimum": 1, "maximum": 20}
      }
    }
  }
]
```

- `tool` обязан существовать в этом же манифесте.
- `args` — значения по умолчанию; настройки экземпляра переопределяют их.
- `refreshSec` — 30..86400; ядро может обновлять реже.
- `sizes` — `small`/`medium`/`large`; `defaultSize` обязан быть в `sizes`.
- `settings` — JSON Schema для настроек экземпляра; для tool-виджета можно
  не указывать, тогда берётся схема `args` инструмента.
- Виджет не добавляется на дашборд автоматически: пользователь выбирает его
  в «Виджеты → Изменить → Добавить».

### 9.2. Свой рендер (`WidgetModule`)

Если карточки недостаточно, реализуй `WidgetModule` и в манифесте поставь
`"provider": true`:

```kotlin
class NotesModule(...) : BuiltinModule, WidgetModule {
    override fun widgetProvider(widgetId: String): WidgetProvider? =
        if (widgetId == "notes.recent") WidgetProvider { ctx ->
            WidgetPayload.Card(
                title = "Заметки",
                value = "${loadNotes(ctx.userId).size}",
                lines = loadNotes(ctx.userId).take(3).map { it.title },
                actions = listOf(
                    WidgetAction("refresh", "Обновить", tool = "notes_list", args = buildJsonObject { put("limit", 3) })
                ),
                updatedAt = System.currentTimeMillis(),
            )
        } else null
}
```

`WidgetContext` даёт `moduleId`, `widgetId`, `instanceId`, `userId`, `size`,
`settings`, `moduleSettings`, `secrets`, `locale`, `storage`. Возвращай только
`WidgetPayload.Card`, `Empty` или `Error`; произвольный Compose-код не
поддерживается. Действий — до трёх; `tool` должен принадлежать этому модулю,
`openPage` открывает страницу панели.

Идентичность уже размещённого виджета — пара `(moduleId, widgetId)`, а не
`kind`. Если модуль переводит виджет из manifest-инструмента в `WidgetModule`
с тем же id, карточка на дашборде должна продолжить работать; это покрыто
`WidgetEntryMigrationTest`. Новый виджет не требует правок ядра.

---

## 10. Права и безопасность

**Модель доверия:** DEX-модуль выполняется в процессе ядра и является доверенным
кодом. Граница доверия — подпись официального ключа; SDK не является sandbox
против вредоносного модуля. Не устанавливай модули, подписанные недоверенным
ключом, и не добавляй чужие ключи в `modules/public-key.txt` без проверки.

- Объявляй **минимальные** scopes. Формат:
  `^[a-z][a-z0-9_.*-]{1,48}$` (например, `notes.read`, `notes.write`,
  `network`).
- Права инструмента = `manifest.permissions + tool.permissions`.
- Ядро проверяет: модуль включён → инструмент разрешён пользователю → общая
  политика/identity → `authorize()` модуля → `confirmation == "always"` →
  JSON Schema → таймаут → аудит.
- `authorize()` — место для OAuth, владельца, step-up. Верни
  `PermissionDecision(false, requiresConfirmation = true, reason = "...")`,
  если нужно подтверждение; `null` — пусть решают общие проверки.
- `secrets` приходят только для текущего пользователя. Не логируй, не
  возвращай в `text`, не сохраняй в открытом виде.
- Не пиши в логи содержимое заметок/писем/памяти и токены. Логируй коды,
  счётчики и тайминги.
- Для сетевых запросов объявляй `network`; используй только HTTPS; не ходи
  на localhost/LAN без явной необходимости.
- Не читай файлы вне `host.storage`; не пытайся обойти sandbox.
- DEX-модуль без официальной подписи не установится — это нормально.

---

## 11. Особый случай: модуль памяти

`MemoryExtension` — не общий API для всех модулей. Его реализует только
официальный модуль с id `memory`; ядро подключает его как источник контекста
LLM.

Если ты действительно заменяешь память:
- `ownsRepository = true`;
- реализуй `search`, `context`, `apply`, `index`, `item`, `attributes`,
  `projects`, `policy` и остальные методы контракта;
- `context(request, purpose, maxChars)` обязан сам применить owner/cloud
  политики, `contextAllowed`/`cloudAllowed`, `SECRET` и opt-out;
- не переноси эту логику в ядро и не читай `CoreStore`.

Обычному модулю (погода, заметки, календарь) `MemoryExtension` не нужен.
Если нужен контекст пользователя — используй `host.data` и свои данные.

---

## 12. Сборка, упаковка и подпись

### 12.1. Требования

- JDK 17.
- Android SDK 35 (`ANDROID_HOME`).
- Android Build Tools 35.0.0+ (в примерах 37.0.0).
- Python 3 + `cryptography` для подписи.
- Официальный приватный ключ Ed25519 (в этой рабочей папке —
  `secrets/afina-module-signing-2026.pem`; пароль в файле рядом).

### 12.2. Сборка

Сначала собери ядро, чтобы получить SDK-jar:

```powershell
cd C:\Projects\AI_Jarvis\afina-core\source\android
$env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'
$env:ANDROID_HOME='C:\Users\zxkil\AppData\Local\Android\Sdk'
.\gradlew.bat --no-daemon :app:assembleDebug
```

Затем DEX модуля:

```powershell
cd C:\Projects\AI_Jarvis\afina-core
.\source\android\gradlew.bat --no-daemon -p scripts/module-build `
  -PmoduleDir=..\afina-module-notes `
  -PcoreSdk=source\android\app\build\intermediates\compile_app_classes_jar\debug\bundleDebugClassesToCompileJar\classes.jar `
  -PbuildToolsVersion=37.0.0 moduleDex
```

Результат: `afina-module-notes/build/dex/classes.dex`.

Ограничения пакета:
- один `classes.dex`, min API 28, DEX ≤ 4 МБ;
- `module.zip` ≤ 5 МБ, манифест ≤ 256 КБ;
- только DEX; ресурсы/нативные библиотеки не поддерживаются (ONNX Runtime
  доступен как compileOnly для эмбеддингов, как в модуле памяти).

### 12.3. Подпись

```powershell
cd C:\Projects\AI_Jarvis\afina-core
$env:AFINA_MODULE_KEY_PASSWORD=(Get-Content ..\secrets\afina-module-signing-2026.password.txt -Raw).Trim()
python scripts/package_module.py ..\afina-module-notes --key ..\secrets\afina-module-signing-2026.pem
```

Скрипт:
1. читает `manifest.json` и `build/dex/classes.dex`;
2. добавляет `dexSha256`;
3. подписывает канонический JSON (UTF-8, `indent=2`, перевод строки);
4. пишет `build/release/manifest.json`, `manifest.sig`, `module.zip`.

`module.zip` содержит ровно `manifest.json`, `manifest.sig`, `classes.dex`.
Не редактируй `build/release/manifest.json` вручную — подпись станет неверной.

---

## 13. Релиз и каталог

1. Подними `version` в `manifest.json`; при использовании нового SDK —
   `minServerVersion`.
2. Собери и подпиши пакет.
3. Коммит, тег `v<version>`, пуш `main` и тега в репозиторий модуля.
4. Создай GitHub Release с тремя файлами:
   `manifest.json`, `manifest.sig`, `module.zip`.
5. Обнови запись в каталоге `afina-core/modules/registry.json`. Это данные
   каталога, а не код ядра: не меняй версию и код ядра ради обычного релиза
   модуля. Переход каталога в отдельный артефакт — цель contract v2.

Пример записи:

```json
{
  "id": "dev.example.notes",
  "name": "Заметки",
  "version": "0.1.0",
  "minServerVersion": "0.6.18",
  "repositoryUrl": "https://github.com/<owner>/afina-module-notes",
  "manifestUrl": "https://github.com/<owner>/afina-module-notes/releases/download/v0.1.0/manifest.json",
  "sha256": "<sha256 module.zip>",
  "signature": "<base64 manifest.sig>",
  "official": true,
  "executable": {
    "version": "0.1.0",
    "minServerVersion": "0.6.18",
    "manifestUrl": "https://github.com/<owner>/afina-module-notes/releases/download/v0.1.0/manifest.json",
    "packageUrl": "https://github.com/<owner>/afina-module-notes/releases/download/v0.1.0/module.zip",
    "sha256": "<sha256 module.zip>",
    "signature": "<base64 manifest.sig>"
  }
}
```

- `executable` — источник истины для установки; верхние `version`/
  `minServerVersion` держи синхронными для отображения.
- `sha256` — хэш `module.zip`, не DEX.
- `signature` — содержимое `manifest.sig` (base64).
- `official: true` и подпись официального ключа обязательны для DEX.
- Стороннему разработчику нужен доверенный ключ: владелец добавляет публичную
  часть в `modules/public-key.txt` и выпускает ядро. Без этого DEX-модуль не
  установится — это осознанная граница безопасности.
- Версия модуля не может быть ниже установленной; ядро отклонит downgrade.
- `minServerVersion` сравнивается по числовым частям semver; если ядро старше,
  установка отклоняется.
- После публикации GitHub raw может отдавать старый registry до 5 минут.
  С 0.6.18 установка модуля сама делает force-refresh каталога.
- Офлайн-каталог в APK — опциональный bootstrap. Установка всегда перечитывает
  актуальный `modules/registry.json`; обновление кода ядра для этого не нужно.

### 13.1. Совместимость и версии контракта

- `apiVersion` — версия контракта модуля, `sdkVersion` — версия ABI SDK.
  `minServerVersion` — крайняя мера для возможности уровня приложения, которую
  нельзя выразить контрактом; не поднимай его на каждую доработку модуля.
- Модуль, использующий только возможности своего `apiVersion`, должен
  устанавливаться и работать без изменений ядра. Ядро не знает имён модулей,
  их фраз, подписей инструментов, установочных подсказок и префиксов прав:
  всё это приходит из манифеста (`title`, `requiresUser`, `triggers`, scopes).
- Новые поля манифеста и `ToolCallResult` добавляются только в конец, с
  default-значениями. Для старых DEX-модулей сохраняются скрытые конструкторы
  и default-методы интерфейсов; нельзя менять порядок существующих параметров.
- Ломающее изменение ABI повышает `sdkVersion`; ядро и все модули обновляются
  одним релизом, а старые модули продолжают работать через compatibility-слой.
  В CI должен быть fixture-модуль, собранный против предыдущего SDK, и проверка
  его загрузки на новом ядре.
- Идентичность размещённого виджета — `(moduleId, widgetId)`, а не `kind`.
  Переход manifest→provider с тем же id не должен ломать уже добавленную
  карточку; новые виджеты не требуют правок ядра.
- Если для новой возможности действительно нужен новый контракт — сначала
  меняются `MODULE_CONTRACT.md`, SDK и ядро, затем все официальные модули
  переводятся на новую версию. Доработка только модуля не должна тянуть релиз
  ядра и обновление `modules/registry.json`.

---

## 14. Проверка модуля

### 14.1. Установка

- Через панель: «Возможности → Каталог модулей → Установить/Обновить».
- Или `POST /v1/integrations/catalog/{id}/install` с пользовательским токеном
  и заголовками replay-защиты.
- Для локальной итерации: `POST /v1/integrations/install` с
  `packageBase64` и `official: true` (нужен официальный ключ).

### 14.2. Что проверить

1. `GET /v1/integrations` — модуль есть, версия правильная, `connected`.
2. `GET /v1/tools` — инструменты вида `<moduleId>:<toolName>`.
3. `POST /v1/tools/execute` с `{"toolId":"<moduleId>:<tool>","args":{...}}` —
   успешный вызов, понятная ошибка при неверных аргументах.
4. `POST /v1/query` с текстом фразы — route/intent и ответ модуля.
5. Голос: `/v1/voice` или телефон; синтетический голос не пройдёт
   identity-проверку для приватных действий — это нормально.
6. Негативные сценарии: нет настроек, нет OAuth, нет прав, таймаут,
   неверный аргумент, повторный вызов, отключённый модуль.
7. Переустановка/обновление: настройки и данные пользователя сохраняются.
8. Удаление: пакет удаляется, пользовательские данные модуля не попадают в
   ядро.

### 14.3. Логи

```powershell
$adb='C:\Users\zxkil\AppData\Local\Android\Sdk\platform-tools\adb.exe'
& $adb -s 192.168.31.65:40001 logcat -s <YourTag>:D
```

Не логируй `context.secrets`, содержимое писем/заметок/памяти и токены.
Для диагностики используй коды ошибок и счётчики.

---

## 15. Полный минимальный пример

### 15.1. `manifest.json`

См. раздел 4.3. Для сборки положи его в корень `afina-module-echo/`.

### 15.2. `EntryPoint.kt`

См. раздел 5.1. Файл:
`src/main/kotlin/dev/afina/modules/echo/EntryPoint.kt`.

### 15.3. Сборка

```powershell
cd C:\Projects\AI_Jarvis\afina-core
# ядро уже собрано
.\source\android\gradlew.bat --no-daemon -p scripts/module-build `
  -PmoduleDir=..\afina-module-echo `
  -PcoreSdk=source\android\app\build\intermediates\compile_app_classes_jar\debug\bundleDebugClassesToCompileJar\classes.jar `
  -PbuildToolsVersion=37.0.0 moduleDex
$env:AFINA_MODULE_KEY_PASSWORD=(Get-Content ..\secrets\afina-module-signing-2026.password.txt -Raw).Trim()
python scripts/package_module.py ..\afina-module-echo --key ..\secrets\afina-module-signing-2026.pem
```

### 15.4. Проверка

После установки:

```json
POST /v1/tools/execute
{"toolId":"dev.example.echo:echo_text","args":{"text":"привет"}}
```

Ожидаемо: `{"ok":true,"text":"привет"}`.

---

## 16. Частые ошибки

| Симптом | Причина / что делать |
|---|---|
| `unsupported_module_sdk` | `sdkVersion` не 1 |
| `bad_entry_point` | Пакет не `dev.afina.modules.*` |
| `Нужен сервер X или новее` | Поднять ядро или снизить `minServerVersion` |
| `Подпись пакета отсутствует или неверна` | Собрать через `package_module.py`, не редактировать release-manifest |
| `Модуль не грузится` | Проверить `entryPoint`, `manifest ==` переданному, DEX, подпись |
| `tool_not_registered` | Инструмент не объявлен в манифесте или модуль не загрузился |
| `permission_denied` | Нет scope/включения/OAuth; проверить `authorize()` |
| `invalid_args` | Схема args не совпала; смотреть `required`/типы |
| Триггер не срабатывает | Фраза не в манифесте, перекрыта более длинной, или intent не в `intents` |
| `clarify` вместо модуля | Две фразы одинаковой длины/конфликт; сделать фразу конкретнее |
| Виджет не появляется | Нет `widgets`, `tool` не существует, `provider` без кода |
| Виджет пустой | Инструмент вернул пустой текст или ошибку; проверить `WidgetPayload` |
| Секреты в логах | Немедленно убрать; использовать `context.secrets` только в памяти |

---

## 17. Совместимость и изменение контракта

- SDK v1 — текущий. Добавлять новые методы/поля можно совместимо; не ломай
  существующие сигнатуры.
- Если модулю нужен новый метод SDK, подними `minServerVersion` до версии
  ядра, где метод появился.
- Ломающее изменение контракта → `sdkVersion: 2` и отдельный релиз ядра;
  старые модули должны продолжать работать.
- Не используй внутренние классы ядра вне пакетов SDK
  (`dev.afina.core.integrations`, `dev.afina.core.model`,
  `dev.afina.core.memory` DTO). Они могут меняться.
- Манифест должен быть самодостаточным: не рассчитывай на порядок загрузки
  модулей и на глобальное состояние ядра.
- Модуль должен переживать перезапуск приложения: данные — в
  `host.storage`, фоновые задачи — в `ModuleLifecycle.start/stop`.

---

## 18. Куда смотреть в коде

| Файл | Что внутри |
|---|---|
| `integrations/ModuleCode.kt` | `ModuleFactory`, `ModuleHost`, `ModuleLifecycle`, `MemoryExtension` |
| `integrations/ModuleManifest.kt` | поля манифеста и валидация |
| `integrations/ToolRuntime.kt` | `BuiltinModule`, `ToolCallContext`, `ToolCallResult`, проверки |
| `integrations/Widgets.kt` | `WidgetManifest`, `WidgetModule`, `WidgetPayload`, `ModuleStorage` |
| `integrations/ModuleSkill.kt` | связка intent → tool |
| `integrations/JsonSchema.kt` | поддерживаемое подмножество JSON Schema |
| `integrations/ModuleInstaller.kt` | проверка пакета, подписи, downgrade |
| `integrations/OAuthService.kt` | OAuth2 и токены |
| `integrations/IntegrationService.kt` | настройки/секреты, список интеграций |
| `modules/registry.json` | каталог и версии модулей |

Живые примеры:
- `afina-module-weather` — минимальный модуль с инструментом и триггером;
- `afina-module-email` — OAuth, настройки, секреты, инструменты;
- `afina-module-memory` — своя БД, контекст LLM, `MemoryExtension`, виджеты.

Если сомневаешься — сначала прочитай `AGENTS.md` своего модуля, затем этот
контракт, затем соответствующий исходник SDK. Не копируй доменную логику в ядро.
