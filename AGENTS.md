# AGENTS.md — afina-core

Сервер AFINA Core: Android-приложение с HTTPS API, локальным ASR/TTS, панелью,
каталогом модулей и SDK для DEX-модулей. Это ядро без доменного функционала:
погода, почта и память — отдельные модули.

> **Границы текущей работы.** Развиваем сервер, его встроенный дашборд и модули
> как единое приложение. `afina-clients` на паузе: не подгоняй маршруты, поля и
> экраны под текущий Android-клиент и не запускай его сборку. Совместимость с ним
> не является критерием приёмки до отдельного решения владельца.

## Сначала прочитай

1. `README.md` — продукт, сборка, установка.
2. `docs/CORE_INDEPENDENCE.md` — границы ядра и модулей, история разделения.
3. `docs/MODULE_CONTRACT.md` — **главный контракт разработки модулей**: манифест,
   SDK, инструменты, триггеры, виджеты, права, сборка, подпись, проверка.
4. `docs/INTEGRATIONS.md` — каталог, установка, подпись, OAuth, эксплуатация.
5. `docs/RELEASING.md` — версии, CI, GitHub Releases, ключи.
6. `docs/API_SPEC.md` и `docs/CLIENT_PROTOCOL.md` — HTTP/WebSocket-контракт.
7. `CONTRIBUTING.md` — правила PR и тестов.

## Архитектурные инварианты

- В `source/android/app/src/main/java/dev/afina/core` не должно быть доменных
  таблиц, сервисов, маршрутов, экранов и голосовых фраз погоды/почты/памяти.
- Память: только `MemoryExtension` (`integrations/ModuleCode.kt`). Ядро вызывает
  `context(request, purpose, maxChars)`, получает `ContextBundle` и не читает
  память само. `ContextBuilder` и core-`MemoryRepository` в ядре отсутствуют.
- Модули получают только `ModuleHost`/`ModuleData`/`ModuleStorage`; `CoreStore`
  им недоступен.
- Интенты и фразы модулей — в `manifest.triggers`. `match: exact` включай только
  для однозначных простых команд; свободный запрос с уточнением или фильтром
  уходит агенту со схемами инструментов. Не добавляй доменные слова в ядро.
- Каталог: `modules/registry.json` встроен в APK как `assets/registry.json` и
  обновляется с `main` GitHub. Установка модуля всегда перечитывает каталог.
- Замок доступа: `AssistantRuntime.isEffectivelyLocked()` — единственная граница
  локальных команд. При старте процесса замок закрыт. Все входы (wake,
  `/query`, `/voice`, `/tools/execute`, модули) должны проверять его, а
  инструменты дополнительно блокироваться в `ToolRuntime`. PIN на отдельную
  команду не используется; локальные запросы дашборда помечаются
  `X-Afina-Local` с процессным секретом.
- Приватность: разблокировка устройства — согласие владельца на работу агента.
  Не блокируй запросы и результаты инструментов по словам «банк», «счёт»,
  «адрес» и подобным. Фильтры допустимы для логов, трасс, экспорта и
  долговременной памяти, но не для пути «запрос → LLM → инструмент». Секреты
  не пиши в логи и трассы.
- LLM auto pool: только `groq`, `openrouter-free`, `kilo-free`,
  `pollinations-free` и другие бесплатные/keyless профили. Платные и
  пользовательские профили автоматически не выбираются; если владелец явно
  выбрал платный профиль (например, `opencode`), он используется основным, а
  бесплатные остаются резервом. Задача агента фиксируется через `snapshot`;
  резервный список строится по здоровью, времени первого текста и весу качества.
- Контракт модулей: ядро не содержит имён модулей, их фраз, подписей
  инструментов, установочных подсказок и префиксов прав. Всё это — в манифесте
  (`title`, `requiresUser`, `triggers`, scopes). Обычная доработка модуля не
  меняет ядро. `ToolCallResult`, `ModuleHost` и `WidgetModule` развиваются
  обратносовместимо (append-only поля, default-методы, скрытые конструкторы);
  ломающее изменение — новый `apiVersion`/`sdkVersion` и одновременный релиз
  ядра и всех официальных модулей. `minServerVersion` — только для
  возможностей уровня приложения.

## Модуль как инструмент агента

Ядро — агент, модуль — MCP-подобный поставщик инструментов. Пользователь
называет цель, а не команду. Если модуль работает только по специальной фразе,
это ошибка дизайна, а не требование к пользователю.

- `triggers` — только быстрый путь для однозначных простых команд. Всё
  остальное ядро отправляет модели вместе с историей и схемами инструментов.
- Один инструмент — одно пользовательское намерение. Не заводи два инструмента,
  между которыми модель должна угадывать (`review`/`cleanup`).
- Описание инструмента: что делает, чего не делает, когда вызывать, откуда
  брать аргументы, чем отличается от соседнего.
- `ToolCallResult.text` — короткая фраза для озвучки; `displayText` — полный
  текст или список для экрана; `modelText` — id и нумерация для модели, не для
  пользователя. Списки не читай голосом.
- Перед изменением — preview, затем подтверждение. Подтверждение привязано
  к точному списку (proposal/request id), а не к факту разблокировки экрана.
  Пока диалог открыт, «да/подтверждаю/отмена» обрабатывает ядро, а не новая
  задача модели.
- Состояние «уже показано» храни в `ModuleStorage` по пользователю. Не меняй
  внешнее состояние (Gmail unread, календарь) без явной просьбы. Виджет
  и фоновой вызов не должны расходовать отметку «новое с прошлой проверки».
- Продумай первый запуск, повторный запрос, «новых нет», частичный сбой
  и отмену. Если пользователь повторил вопрос, он не должен получить тот же
  список.
- Ошибка должна говорить, что сделать дальше; настройка OAuth и ключей —
  в настройках модуля, без публичного HTTPS и туннелей.

Подробные правила и чек-лист — `docs/MODULE_CONTRACT.md`, раздел 8.

## Карта репозитория

```text
source/android/                 Gradle-проект сервера
  app/src/main/java/dev/afina/core/
    integrations/               SDK модулей, манифест, установка, каталог
    orchestrator/               RequestOrchestrator, контекст, LLM
    router/                     IntentRouter и триггеры
    transport/                  HTTPS API, auth, replay
    storage/                    CoreStore (только данные ядра)
    ui/                         Compose-панель
modules/registry.json           каталог модулей (версии, URL, sha256)
scripts/module-build/           сборка DEX модуля без Android-проекта
scripts/package_module.py       подпись модуля и module.zip
scripts/make_release.py         проверка APK и update-manifest
docs/                           архитектура, API, релизы
third_party/                    сторонние модели/лицензии
```

## Сборка и тесты

```powershell
cd C:\Projects\AI_Jarvis\afina-core\source\android
$env:JAVA_HOME='C:\Program Files\Android\Android Studio\jbr'
$env:ANDROID_HOME='C:\Users\zxkil\AppData\Local\Android\Sdk'
.\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`. Минимум: JDK 17, Android SDK 35.
Для релиза используется GitHub Actions и ключ из GitHub Secrets; локальный
`assembleDebug` подписан debug-ключом и для публикации не годится.

## Сборка и выпуск модуля

Полный контракт — [`docs/MODULE_CONTRACT.md`](docs/MODULE_CONTRACT.md). Ниже —
краткий путь; для нового модуля сначала прочитай контракт.

```powershell
cd C:\Projects\AI_Jarvis\afina-core
# 1) собери ядро, чтобы получить SDK-jar
cd source\android; .\gradlew.bat --no-daemon :app:assembleDebug; cd ..\..
# 2) собери DEX модуля
.\source\android\gradlew.bat --no-daemon -p scripts/module-build `
  -PmoduleDir=..\afina-module-weather `
  -PcoreSdk=source\android\app\build\intermediates\compile_app_classes_jar\debug\bundleDebugClassesToCompileJar\classes.jar `
  -PbuildToolsVersion=37.0.0 moduleDex
# 3) подпиши (пароль — в secrets, в Git не коммитить)
$env:AFINA_MODULE_KEY_PASSWORD=(Get-Content ..\secrets\afina-module-signing-2026.password.txt -Raw).Trim()
python scripts/package_module.py ..\afina-module-weather --key ..\secrets\afina-module-signing-2026.pem
```

Результат: `<module>/build/release/{manifest.json,manifest.sig,module.zip}`.
Опубликуй GitHub Release модуля с этими тремя файлами, затем обнови
`modules/registry.json`: `version`, `manifestUrl`, `packageUrl`, `sha256`,
`signature`, при необходимости `minServerVersion`. После этого запушь `main`.
Это обновление только данных каталога: не поднимай версию ядра и не собирай APK
ради релиза модуля. Встроенный `assets/registry.json` — офлайн-fallback; онлайн
ядро читает `modules/registry.json` с `main` и force-refresh при установке.

## Релиз ядра

Пока владелец ведёт одну ветку `main` и одну официальную подпись. Не создавай
релизную ветку и не генерируй новый ключ. Для установки на уже используемый
телефон без потери данных запусти workflow `Signed development APK`
(`.github/workflows/signed-dev.yml`), скачай `afina-core-signed-dev` и обнови
через `adb install -r`: подпись совпадает с GitHub Releases, данные сохраняются.
Локальный debug APK для такого обновления не подходит.

1. Поднять `versionCode` и `versionName` в
   `source/android/app/build.gradle.kts`.
2. Добавить `docs/releases/v<версия>.md`, запись в `CHANGELOG.md`; обновить
   `modules/registry.json`, если менялись модули.
3. `git commit`, `git tag v<версия>`, `git push origin main` и тег.
4. Дождаться GitHub Actions, проверить `gh release list`, скачать APK.
5. Установить на Fold 5 и проверить `/health`, загрузку модулей и ключевые
   сценарии (текст + голос).

## Диалоговый лог

Для разбора реальных запросов и озвученных ответов ядро пишет локальный JSONL в
app-specific external storage: `/sdcard/Android/data/dev.afina.core/files/logs/dialog.jsonl`
(ротация в `dialog.jsonl.1` при 5 МБ). Записи `turn` содержат `request`,
`reply` (озвучка), `displayText`, маршрут и статус; `confirm` — результат
подтверждения. Файл не загружается в сеть и удаляется вместе с приложением.
Забрать на ПК: `adb pull /sdcard/Android/data/dev.afina.core/files/logs/dialog.jsonl`.
Рядом зеркалируются privacy-safe технические логи `core.jsonl` и `errors.jsonl`
(события `llm_config`, `llm_fallback_plan`, `llm_attempt`, `llm_attempt_failed`,
`llm_primary_failed`, `llm_primary_cooling`, `llm_no_available_fallback`,
`llm_fallback_started`, `llm_error`; без ключей и текстов запросов).
Секреты и токены в диалог не попадают; не коммить и не пересылай файл третьим
лицам.

## Проверка на устройстве

```powershell
$adb='C:\Users\zxkil\AppData\Local\Android\Sdk\platform-tools\adb.exe'
& $adb devices -l          # при необходимости: & $adb mdns services
& $adb -s 192.168.31.65:40001 push app-debug.apk /data/local/tmp/afina.apk
& $adb -s 192.168.31.65:40001 shell pm install -r -d --user 0 /data/local/tmp/afina.apk
& $adb -s 192.168.31.65:40001 shell am force-stop dev.afina.core
& $adb -s 192.168.31.65:40001 shell am start --user 0 -n dev.afina.core/.ui.ProductActivity
& $adb -s 192.168.31.65:40001 shell "curl -s http://127.0.0.1:8091/health"
```

Для API нужен токен владельца (device token → `/v1/auth/login`), для
state-changing запросов — `X-Request-Id`, `X-Nonce`, `X-Timestamp` (окно 120 с).
Не оставляй тестовые устройства: отзывай их через `/v1/admin/devices/{id}/revoke`.

## Частые ошибки

- **Модуль не грузится:** проверь `minServerVersion`, подпись Ed25519 и
  `entryPoint`; после установки `refreshToolAdapters()` должен показать модуль в
  `/v1/integrations`.
- **Каталог показывает старую версию:** подожди обновление GitHub raw (до 5 мин)
  или перезапусти приложение; с 0.6.18 установка сама делает force-refresh.
- **Память отвечает «нет сведений»:** проверь, что установлена память 0.4.11+;
  `memory_profile` показывает атрибуты, а при их отсутствии — активные факты.
- **LLM 503:** внешний провайдер (Kilo/Pollinations); маршрутизация и модули
  работают без него, но диалог вернёт `llm_unavailable`.
- **«Установите приложение „Часы“»:** на устройстве нет обработчика
  `android.intent.action.SET_TIMER`/`SET_ALARM`. Установи Samsung Clock
  (`com.sec.android.app.clockpackage`) или другой обработчик и проверь
  `adb shell cmd package resolve-activity --brief -a android.intent.action.SET_TIMER`.
  Ядро не открывает таймер само: оно передаёт его системному приложению.
- **Нет контактов или писем:** проверь, что включены `com.google.android.gms`,
  `com.google.android.gsf`, `com.android.vending`, `com.google.android.gm`,
  `com.samsung.android.app.contacts`; на устройстве должен быть добавлен
  Google-аккаунт, а Gmail OAuth открывается в Chrome. Контакты читаются из
  `ContactsContract`, поэтому нужен провайдер и синхронизация, а не только
  приложение-клиент.
- **Календарь не открывается или пуст:** установи Google Calendar
  (`com.google.android.calendar`) или Samsung Calendar. `calendar.open` передаёт
  `content://com.android.calendar/time` с MIME `time/epoch`; `calendar.list`
  читает `CalendarContract` и требует добавленный Google-аккаунт для синхронизации
  событий.
