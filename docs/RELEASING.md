# Выпуск Афины Core

GitHub Actions собирает debug APK и запускает юнит-тесты на изменениях `main` и в pull requests. Тег вида `v0.1.0` запускает отдельную подписанную сборку и публикацию.

## Настройка ключа для своего репозитория

Для первого выпуска нужен PKCS12 или JKS с алиасом `afina` и одинаковым паролем хранилища и ключа. Сохраните резервную копию ключа и пароля вне Git. Один выпуск и все его обновления должны использовать одну и ту же подпись Android.

Добавьте в **Settings → Secrets and variables → Actions** два секрета репозитория.

| Секрет | Значение |
|---|---|
| `AFINA_KEYSTORE_B64` | keystore, закодированный в Base64 |
| `AFINA_KEYSTORE_PASSWORD` | пароль хранилища и ключа |

У форка workflow автоматически указывает свой репозиторий в собранном APK. При локальной релизной сборке канал можно задать напрямую через `-PafinaReleaseRepository=owner/repository`; подпись берётся из `AFINA_KEYSTORE_FILE` и `AFINA_KEYSTORE_PASSWORD`.

## Новый выпуск

1. В `source/android/app/build.gradle.kts` задайте новый `versionName` и увеличьте `versionCode`. Версия сервера берётся из параметров сборки.
2. При необходимости добавьте заметки в `docs/releases/v<versionName>.md`, внесите изменения в `main` и отправьте тег `v<versionName>` на GitHub.
3. Workflow собирает APK, проверяет пакет и подпись, считает SHA‑256 и размер. Релиз сначала создаётся черновиком с APK и манифестом и становится последним стабильным после загрузки обоих файлов.

Канал обновлений — `https://github.com/<owner>/<repo>/releases/latest/download/manifest.json`. Манифест схемы 1 содержит `server.package`, `versionCode`, `versionName`, `url`, `size`, `sha256` и `certificateSha256`. Поле `notes` можно задать при генерации манифеста. В `url` используется точный тег версии, поэтому следующий выпуск не меняет адрес уже скачиваемого APK.

Для проверки подписанного APK без публикации выполните `python scripts/make_release.py --help`. Скрипт использует `aapt` и `apksigner` из Android Build Tools. При обновлении установите новую версию в Android и проверьте запуск, `/health` и сохранение данных.
