# Каталог модулей

> **Разработка нового модуля:** начни с [MODULE_CONTRACT.md](MODULE_CONTRACT.md).
> Там манифест, SDK, инструменты, триггеры, виджеты, права, сборка, подпись и
> проверка. Этот файл — про каталог, установку и эксплуатацию.

В ядро входят `time` и `android-device`. Второй модуль выполняет системные команды на телефоне с Афиной. Если запрос пришёл от сопряжённого клиента, его старые Android-инструменты продолжают работать через объявленные возможности этого клиента.

[Манифест каталога](../modules/registry.json) хранит ID, версии, разрешения и ссылки на исходные репозитории расширений. Каталог доступен в панели и через `GET /v1/integrations/catalog`. Для установки панель вызывает `POST /v1/integrations/catalog/{id}/install` с пользовательским токеном и заголовками защиты от повтора.

| Расширение | Репозиторий | После установки |
|---|---|---|
| Погода | [afina-module-weather](https://github.com/zxkill/afina-module-weather) | Прогноз через Open-Meteo |
| Память | [afina-module-memory](https://github.com/zxkill/afina-module-memory) | Локальные факты, профиль, проекты и поиск с политикой облачного контекста |
| Почта | [afina-module-email](https://github.com/zxkill/afina-module-email) | Gmail после настройки OAuth и выдачи доступа |

### Почта (Gmail)

1. В [Google Cloud Console](https://console.cloud.google.com/apis/credentials) создайте
   OAuth client ID типа **Desktop app** (не «Web application»).
2. В [APIs & Services → Library](https://console.cloud.google.com/apis/library/gmail.googleapis.com)
   включите **Gmail API** для того же проекта.
3. В панели «Возможности → Интеграции → Почта» вставьте Client ID и Client Secret.
4. Нажмите «Подключить аккаунт» и разрешите доступ в браузере.

Те же три страницы Google Cloud открываются кнопками-ссылками в настройках
модуля: «Создать OAuth-клиент», «Включить Gmail API» и «Добавить свой Gmail в
Test users».

Redirect URI в Google указывать не нужно: браузер возвращает код на
`http://127.0.0.1:8091/v1/oauth/callback/dev.afina.email` — это loopback-редирект
по RFC 8252, он работает без публичного адреса и проброса портов. Публичный
HTTPS Redirect URI нужен только тем, кто публикует ядро через reverse proxy:
тогда его можно задать в настройках модуля через API.

Начиная с Афины Core 0.2.0 каталог читает секцию `executable`. Она указывает на `module.zip` из релиза выбранного репозитория. Пакет содержит `manifest.json`, `manifest.sig` и `classes.dex`. На 0.1.0 работают прежние записи каталога. При обновлении до 0.2.0 Афина скачивает код ранее установленных модулей и сохраняет их настройки и состояние. Сторонние интеграции с собственным сервером используют тип `http`.

Афина проверяет SHA‑256 архива из каталога, подпись Ed25519 над исходным манифестом и записанный в манифесте SHA‑256 файла `classes.dex`. Проверки подписи и DEX повторяются при запуске. Исполняемый пакет использует SDK v1 с точкой входа `ModuleFactory`. Код выполняется в процессе Афины, поэтому для таких пакетов принимается только [ключ официального каталога](../modules/public-key.txt).

В `public-key.txt` можно хранить несколько ключей, по одному на строку. Это нужно
для ротации: старый ключ остаётся доверенным, пока установлены подписанные им
модули, а новые версии подписываются следующим ключом. Строки, начинающиеся с
`#`, игнорируются. Приватный ключ хранится вне Git; пароль передаётся через
`AFINA_MODULE_KEY_PASSWORD`.

### Ротация ключа

Ключ — обычная пара Ed25519. Приватная часть не входит в репозиторий; публичная
лежит в `modules/public-key.txt` и попадает в APK. Новый ключ можно создать так:

```bash
openssl genpkey -algorithm ED25519 -aes256 -out module-signing.pem
openssl pkey -in module-signing.pem -pubout -outform DER | tail -c 32 | base64
```

Порядок ротации:

1. Добавьте новую публичную строку в `modules/public-key.txt`, не удаляя старую.
2. Соберите модули и подпишите их новым ключом:
   `AFINA_MODULE_KEY_PASSWORD=... python scripts/package_module.py <module> --key module-signing.pem`.
3. Опубликуйте `module.zip`, `manifest.json` и `manifest.sig`, обновите
   `modules/registry.json` (URL, SHA-256 архива и подпись манифеста).
4. Выпустите ядро с обновлённым `public-key.txt`; старые модули продолжат
   работать, новые установятся поверх.
5. Удаляйте старую строку из `public-key.txt` только когда все установленные
   модули переподписаны и обновлены.

Ядро предоставляет системный интерфейс, OAuth, общую базу, журнал диалогов и механизмы резервного копирования. Поиск, извлечение и обработку воспоминаний выполняет скачанный модуль. Установленные для пользователя модули и их настройки хранятся отдельно. После удаления у последнего пользователя Афина удаляет пакет с кодом. Сохранённые воспоминания можно снова открыть после установки модуля.

## Виджеты

Манифест модуля может объявить виджеты. Установка модуля **не добавляет** их на
дашборд: пользователь открывает **Виджеты → Изменить → Добавить** и выбирает
нужные. Так 100–500 модулей не превращают экран в свалку.

```json
"widgets": [
  {
    "id": "weather.current",
    "name": "Погода",
    "description": "Текущая погода и прогноз",
    "sizes": ["small", "medium", "large"],
    "defaultSize": "medium",
    "refreshSec": 900,
    "tool": "weather_now",
    "args": {"city": "Магнитогорск"},
    "settings": {
      "type": "object",
      "properties": {
        "city": {"type": "string", "title": "Город"}
      }
    }
  }
]
```

`tool` — существующий инструмент этого же модуля; ядро вызовет его и покажет
результат в общей карточке. `args` — аргументы по умолчанию: они
подмешиваются под настройки конкретного экземпляра, поэтому пользователь может
переопределить город, лимит и другие параметры.

Для более сложного вида модуль может реализовать `WidgetModule` и вернуть
`WidgetPayload.Card`, `Empty` или `Error`; произвольный Compose-код в ядре не
выполняется. Размеры, отступы, тема и доступность принадлежат ядру.

В `WidgetPayload.Card` модуль может вернуть `actions` — до трёх кнопок. У
действия есть подпись и либо `tool` этого же модуля, либо `openPage`:

```kotlin
WidgetPayload.Card(
    title = "Погода",
    value = "−12°",
    actions = listOf(
        WidgetAction(
            id = "refresh",
            label = "Обновить",
            tool = "weather_now",
            args = buildJsonObject { put("city", "Челябинск") },
        ),
        WidgetAction(id = "journal", label = "Журнал", openPage = "journal"),
    ),
)
```

Нажатие на tool-действие проходит обычные проверки `ToolRuntime`: права,
подтверждение и аудит. Если инструмент требует подтверждения, ядро показывает
диалог и повторяет вызов только после согласия. `openPage` открывает страницу
панели. Ядро также показывает `updatedAt` карточки, если модуль его заполнил.

Если у установленного модуля нет секции `widgets`, его безопасные read-only
инструменты всё равно можно добавить как tool-виджет. Аргументы инструмента
становятся настройками экземпляра виджета, поэтому у каждого свойства нужен
`title`: панель показывает его в диалоге настроек. Изменяющие инструменты
(`write`, `delete`, `send`, `optout` и т. п.) в каталог виджетов не попадают.

## Данные модуля

Для общих данных используйте `host.data`. `host.store` удалён из SDK в
Афине Core 0.6.1: модуль больше не может читать произвольные таблицы ядра.

```kotlin
val user = host.data.user(userId)
val messages = host.data.recentMessages(conversationId, userId, 20)
val session = host.data.sessionForConversation(conversationId)
val model = host.data.setting("embedding_model")
host.data.putSetting("last_run", System.currentTimeMillis().toString())
val id = "item_" + host.data.random(12)
```

Собственные файлы, кеши и базы модуль держит в `host.storage(moduleId, userId)`.
Значения из `ModuleData` не дают доступа к таблицам других модулей или к
произвольным настройкам ядра.

## Сборка и выпуск модуля

Соберите JAR интерфейсов из соответствующей версии ядра. В примере `MODULE_DIR` и `CORE_SDK` содержат абсолютные пути к репозиторию модуля и сгенерированному JAR.

```bash
./source/android/gradlew -p source/android :app:bundleDebugClassesToCompileJar
CORE_SDK="$PWD/source/android/app/build/intermediates/compile_app_classes_jar/debug/bundleDebugClassesToCompileJar/classes.jar"
MODULE_DIR="$PWD/../afina-module-weather"
./source/android/gradlew -p scripts/module-build -PmoduleDir="$MODULE_DIR" -PcoreSdk="$CORE_SDK" moduleDex
python scripts/package_module.py "$MODULE_DIR" --key "$SIGNING_KEY_PATH"
```

Для сборки нужны JDK 17, Android SDK 35 и Android Build Tools 35.0.0. Версию Build Tools можно задать через `-PbuildToolsVersion`. Для упаковки нужен Python с `cryptography`. Пароль зашифрованного ключа передаётся через `AFINA_MODULE_KEY_PASSWORD`. Приватный ключ хранится вне Git.

Опубликуйте `module.zip`, `manifest.json` и `manifest.sig` из `build/release/` под новым тегом в репозитории модуля. Обновите версию, URL и SHA‑256 пакета в секции `executable` файла `modules/registry.json`. Каталог покажет установленным пользователям доступное обновление. Для обычного выпуска модуля достаточно обновить этот манифест в `main`.
