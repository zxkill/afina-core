# Changelog

Все заметные изменения Афины Core. Формат — [Keep a Changelog](https://keepachangelog.com/ru/1.1.0/),
версии соответствуют тегам GitHub Releases.

## [0.6.18] — 2026-12-12

- Bundled memory 0.4.10; `memory_profile` returns remembered facts.
- Memory recall triggers accept common word orders.
- Module installs always refresh the catalog (no stale 5-minute cache).

## [0.6.17] — 2026-12-12

- Manifest triggers now prefer the longest matched phrase, so specific
  commands such as "последние письма" no longer become ambiguous.
- Memory 0.4.8 logs context size at debug level (no content).

## [0.6.16] — 2026-12-12

- Restored catalog, integrations, profile, users and phone permissions links.
- Memory 0.4.7 builds LLM context inside the module.

## [0.6.15] — 2026-12-12

- `MemoryExtension.context(...)`: the memory module builds LLM context itself.
- `ModuleData.conversationForSession(...)`; no memory logic left in the core.
- Memory 0.4.7, weather 0.2.3, mail 0.2.2.

## [0.6.14] — 2026-12-12

- First fully separated core/modules release.
- Manifest triggers, no domain code or tables in the core.
- Weather 0.2.3, memory 0.4.6, mail 0.2.2.

## [0.6.12] — 2026-12-12

- Manifest triggers and module-driven voice routing.
- Weather 0.2.2, memory 0.4.6, mail 0.2.2.
- Core has no shopping/reminder/memory domain tables, routes or services.
- First architecture release; no legacy data migration.

## [0.6.11] — 2026-12-11

- `MemoryRepository` и fallback удалены; память только через extension.
- Старые таблицы памяти в `core.db` пока не используются.
- Схема БД и API не изменились.

## [0.6.9] — 2026-12-11

- Реестр на память 0.4.4: изолированная v3-база и снимок миграции.
- Технический патч без нового функционала.

## [0.6.8] — 2026-12-11

- WAL checkpoint перед миграцией памяти; реестр на память 0.4.3.
- Технический патч без нового функционала.

## [0.6.7] — 2026-12-11

- Встроенный реестр указывает на память 0.4.2 (миграция без `-shm`).
- Технический патч без нового функционала.

## [0.6.6] — 2026-12-11

- Встроенный реестр указывает на память 0.4.1 с чистой миграцией.
- Технический патч без нового функционала.

## [0.6.5] — 2026-12-11

- Обновлён встроенный реестр: исправленный пакет памяти 0.4.0.
- Технический патч без нового функционала.

## [0.6.4] — 2026-12-11

- Память 0.4.0 владеет собственной SQLite-базой и мигрирует старые данные.
- `ModuleHost.memoryRepository` удалён; ядро читает память через extension.
- HTTP, контекст и backup переведены на `MemoryView`.
- Старые таблицы в `core.db` остаются до следующего патча.

## [0.6.3] — 2026-12-11

- HTTP-маршруты памяти и `ContextBuilder` работают через `MemoryView`.
- Память 0.3.0 реализует контракт `MemoryExtension` (`ownsRepository = true`).
- Прямые вызовы репозитория из маршрутов убраны; backup пока остаётся.
- Схема БД и API не изменились.

## [0.6.2] — 2026-12-11

- Контракт `MemoryExtension` для модуля, владеющего репозиторием памяти.
- `ContextBuilder` использует переходный `MemoryView` с fallback на ядро.
- Рефакторинг без изменения поведения; память 0.2.2 на fallback.
- Схема БД и API не изменились.

## [0.6.1] — 2026-12-11

- `ModuleHost.store` удалён: модули видят только `ModuleData` и `ModuleStorage`.
- Рефакторинг без нового функционала; память 0.2.2 уже не использует store.
- Схема БД и API не изменились.

## [0.6.0] — 2026-12-11

- SDK `ModuleData`: пользователь, сообщения, сессия, настройки, ID.
- Модуль памяти 0.2.2 больше не использует `CoreStore` напрямую.
- `ModuleHost.store` помечен deprecated; `memoryRepository` пока сохранён.
- Схема БД и API не изменились.

## [0.5.3] — 2026-12-11

- Перемещение экранов дашборда стрелками в режиме редактирования.
- Кнопка «Обновить» у tool-виджетов.
- Возвращён авто-поворот: портрет и ландшафт снова работают.
- Схема БД и API не изменились.

## [0.5.2] — 2026-12-11

- Старые tool-виджеты продолжают работать после переноса инструмента в `widgets`.
- Такие legacy-инструменты скрыты из списка добавления, но доступны для рендера.
- Схема БД и API не изменились.

## [0.5.1] — 2026-12-11

- Новый официальный ключ подписи модулей; старый остаётся доверенным.
- Поддержка списка Ed25519-ключей в `public-key.txt`.
- Модули 0.2.1: виджеты погоды, почты и памяти, название «Город» в настройках.
- Каталог модулей обновлён на 0.2.1.
- Схема БД и API не изменились.

## [0.5.0] — 2026-12-11

- Кнопки действий виджетов: `actions`, `openPage`, tool-действия с подтверждением.
- Заголовок из `WidgetPayload.Card.title` и время обновления карточки.
- `WidgetManifest.args` подмешиваются под настройки экземпляра.
- Тесты слияния аргументов, документация для авторов модулей.
- Схема БД и API не изменились.

## [0.4.4] — 2026-12-11

- Виджет времени локализует дату по языку интерфейса.
- Тест виджета времени для русского и английского.
- Схема БД и API не изменились.

## [0.4.3] — 2026-12-11

- Имя модуля стало заголовком tool-виджета; описание инструмента осталось подсказкой.
- Правило read-only вынесено в `WidgetToolPolicy` и покрыто тестами.
- Документация для авторов модулей: `title` у аргументов инструмента.
- Схема БД и API не изменились.

## [0.4.2] — 2026-12-11

- Каталог виджетов учитывает права пользователя и не предлагает отключённые инструменты.
- Tool-виджеты ограничены запросами: изменяющие глаголы (`write`, `delete`, `optout`, …) отсекаются.
- Понятные названия и подписи размеров, переустановка модуля из каталога.
- Схема БД и API не изменились.

## [0.4.1] — 2026-12-11

- Дашборд использует текущего пользователя, а не первого администратора.
- Tool-виджеты ограничены read-only инструментами без обязательных аргументов.
- Схема БД и API не изменились.

## [0.4.0] — 2026-12-11

- Редактируемый дашборд: экраны, добавление/удаление/перестановка/размеры
  виджетов; модульные виджеты не добавляются автоматически.
- Манифест модуля получил `widgets`; ядро поддерживает tool-виджеты и
  `WidgetProvider` с декларативным payload.
- Добавлен изолированный `ModuleStorage` для модулей.
- Встроенный `time` получил виджет; старые карточки погоды/почты/напоминаний
  убраны с дашборда.
- Схема БД v8. Перенос памяти/напоминаний/покупок — следующий этап.

## [0.3.2] — 2026-12-11

- Голосовые профили локализованы в английском интерфейсе.
- Финальная правка английских строк перед публикацией скриншотов.

## [0.3.1] — 2026-12-11

- Дополнен английский интерфейс: встроенные модули, подсказки VAD, локальный
  синтез, голос Ксении и текст проверки голоса.
- Исправлены английские единицы измерения и подписи состояния.
- Схема БД и API не изменились.

## [0.3.0] — 2026-12-11

- Русский и английский интерфейс с переключением в **Возможности → Язык
  интерфейса**; перезапуск не требуется.
- Новые установки выбирают язык по системе, с русским запасным вариантом.
- Английские скриншоты для README и отдельная английская страница проекта.
- Голосовые модели остаются русскими; меняются подписи, подсказки и настройки.

## [0.2.1] — 2026-12-10

- Интерфейс и служебные экраны используют название **Афина**.
- Новые установки создают TLS-сертификат с организацией `Afina`; у обновлённых
  установок сертификат и отпечаток сохраняются.
- Подписанная сборка больше не зависит от загрузки lint-зависимостей с Maven
  Central и не падает при HTTP 429.
- Схема БД, `apiVersion=1` и формат каталога модулей не изменились.

## [0.2.0] — 2026-12-10

- Погода, память и Gmail устанавливаются из каталога целиком, отдельными
  подписанными пакетами с кодом.
- Проверка SHA-256 архива, подписи Ed25519 и `classes.dex` при установке и
  каждом запуске.
- При переходе с 0.1.0 Афина скачивает пакеты ранее установленных модулей и
  сохраняет их настройки.
- Каталог умеет обновлять установленные модули.

## [0.1.0] — 2026-12-10

- Первый публичный выпуск с нумерацией 0.x.
- Голосовая активация включена по умолчанию.
- В ядре — время, дата и функции Android: календарь, контакты, настройки,
  громкость, фонарик, будильники и таймеры.
- Погода, память и почта вынесены в каталог модулей.
- LLM работает без ключа через встроенные бесплатные профили.

## [3.8.0] — 2026-12-10

- Первый публичный релиз на GitHub с подписанным APK и манифестом обновлений.
- Автоматическая загрузка речевых моделей, Silero TTS и GigaAM ASR.
- TLS-сопряжение, локальный HTTPS-сервер и API для клиентов.

[0.6.9]: https://github.com/zxkill/afina-core/releases/tag/v0.6.9
[0.6.8]: https://github.com/zxkill/afina-core/releases/tag/v0.6.8
[0.6.7]: https://github.com/zxkill/afina-core/releases/tag/v0.6.7
[0.6.6]: https://github.com/zxkill/afina-core/releases/tag/v0.6.6
[0.6.5]: https://github.com/zxkill/afina-core/releases/tag/v0.6.5
[0.6.4]: https://github.com/zxkill/afina-core/releases/tag/v0.6.4
[0.6.3]: https://github.com/zxkill/afina-core/releases/tag/v0.6.3
[0.6.2]: https://github.com/zxkill/afina-core/releases/tag/v0.6.2
[0.6.1]: https://github.com/zxkill/afina-core/releases/tag/v0.6.1
[0.6.0]: https://github.com/zxkill/afina-core/releases/tag/v0.6.0
[0.5.3]: https://github.com/zxkill/afina-core/releases/tag/v0.5.3
[0.5.2]: https://github.com/zxkill/afina-core/releases/tag/v0.5.2
[0.5.1]: https://github.com/zxkill/afina-core/releases/tag/v0.5.1
[0.5.0]: https://github.com/zxkill/afina-core/releases/tag/v0.5.0
[0.4.4]: https://github.com/zxkill/afina-core/releases/tag/v0.4.4
[0.4.3]: https://github.com/zxkill/afina-core/releases/tag/v0.4.3
[0.4.2]: https://github.com/zxkill/afina-core/releases/tag/v0.4.2
[0.4.1]: https://github.com/zxkill/afina-core/releases/tag/v0.4.1
[0.4.0]: https://github.com/zxkill/afina-core/releases/tag/v0.4.0
[0.3.2]: https://github.com/zxkill/afina-core/releases/tag/v0.3.2
[0.3.1]: https://github.com/zxkill/afina-core/releases/tag/v0.3.1
[0.3.0]: https://github.com/zxkill/afina-core/releases/tag/v0.3.0
[0.2.1]: https://github.com/zxkill/afina-core/releases/tag/v0.2.1
[0.2.0]: https://github.com/zxkill/afina-core/releases/tag/v0.2.0
[0.1.0]: https://github.com/zxkill/afina-core/releases/tag/v0.1.0
[3.8.0]: https://github.com/zxkill/afina-core/releases/tag/v3.8.0
