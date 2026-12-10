# Каталог модулей

В ядро входят `time` и `android-device`. Второй модуль выполняет системные команды на телефоне с Афиной. Если запрос пришёл от сопряжённого клиента, его старые Android-инструменты продолжают работать через объявленные возможности этого клиента.

[Манифест каталога](../modules/registry.json) хранит ID, версии, разрешения и ссылки на исходные репозитории расширений. Каталог доступен в панели и через `GET /v1/integrations/catalog`. Для установки панель вызывает `POST /v1/integrations/catalog/{id}/install` с пользовательским токеном и заголовками защиты от повтора.

| Расширение | Репозиторий | После установки |
|---|---|---|
| Погода | [afina-module-weather](https://github.com/zxkill/afina-module-weather) | Прогноз через Open-Meteo |
| Память | [afina-module-memory](https://github.com/zxkill/afina-module-memory) | Локальные факты, профиль, проекты и поиск с политикой облачного контекста |
| Почта | [afina-module-email](https://github.com/zxkill/afina-module-email) | Gmail после настройки OAuth и выдачи доступа |

Начиная с Афины Core 0.2.0 каталог читает секцию `executable`. Она указывает на `module.zip` из релиза выбранного репозитория. Пакет содержит `manifest.json`, `manifest.sig` и `classes.dex`. На 0.1.0 работают прежние записи каталога. При обновлении до 0.2.0 Афина скачивает код ранее установленных модулей и сохраняет их настройки и состояние. Сторонние интеграции с собственным сервером используют тип `http`.

Афина проверяет SHA‑256 архива из каталога, подпись Ed25519 над исходным манифестом и записанный в манифесте SHA‑256 файла `classes.dex`. Проверки подписи и DEX повторяются при запуске. Исполняемый пакет использует SDK v1 с точкой входа `ModuleFactory`. Код выполняется в процессе Афины, поэтому для таких пакетов принимается только [ключ официального каталога](../modules/public-key.txt).

Ядро предоставляет системный интерфейс, OAuth, общую базу, журнал диалогов и механизмы резервного копирования. Поиск, извлечение и обработку воспоминаний выполняет скачанный модуль. Установленные для пользователя модули и их настройки хранятся отдельно. После удаления у последнего пользователя Афина удаляет пакет с кодом. Сохранённые воспоминания можно снова открыть после установки модуля.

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
