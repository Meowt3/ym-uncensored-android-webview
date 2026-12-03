# YM UnCensored Web (Android)

[![Release](https://img.shields.io/github/v/release/Meowt3/ym-uncensored-android-webview?color=fed42b&label=Release)](https://github.com/Meowt3/ym-uncensored-android-webview/releases/latest)
[![Platform](https://img.shields.io/badge/Platform-Android%208.0%2B-3DDC84?logo=android&logoColor=white)](https://github.com/Meowt3/ym-uncensored-android-webview/releases)
[![Extension](https://img.shields.io/badge/Extension-v0.4.7-blueviolet)](https://github.com/Iakovyt/Yandex-Music-UnCensored)

Android-обертка на базе WebView для веб-версии **Яндекс Музыки** со встроенным расширением **Yandex-Music-UnCensored v0.4.7**, поддержкой кастомной базы треков, фоновым воспроизведением и синхронизированными текстами песен (LRCLIB) для замененных треков.

> **Автор оригинального расширения:** [Iakovyt](https://github.com/Iakovyt)  
> **Репозиторий автора:** [github.com/Iakovyt/Yandex-Music-UnCensored](https://github.com/Iakovyt/Yandex-Music-UnCensored)

## Возможности

- **Подмена цензурированных и удаленных треков** — автоматическая замена аудиопотока на полные версии из баз расширения и пользовательского репозитория.
- **Синхронизированные тексты песен (LRCLIB)** — автоматический и ручной fallback текстов для замененных треков (включая заблокированную или скрытую кнопку текста, мультитаймкоды LRC, очистку тегов и автообновление при смене трека).
- **Фоновое воспроизведение и шторка Android** — интеграция `MediaSession` с `WebPlaybackService` (обложка, переключение, перемотка, лайк/дизлайк).
- **Оптимизация мобильного WebView** — скрытие баннеров «Слушать в приложении», защита от зависаний аудио на `00:00`, корректная обработка системной кнопки «Назад».
- **Поддержка кастомной базы треков** — настройка собственного GitHub-репозитория в меню настроек приложения.

## Установка и выбор архитектуры

Скачайте подходящий **Release APK** в разделе [Releases](https://github.com/Meowt3/ym-uncensored-android-webview/releases/latest):

| Файл | Архитектура | Для каких устройств |
| :--- | :--- | :--- |
| `YM-UnCensored-Web-0.4.7-arm64-v8a.apk` | ARM 64-bit | Большинство современных смартфонов Android (рекомендуется) |
| `YM-UnCensored-Web-0.4.7-armeabi-v7a.apk` | ARM 32-bit | Старые и бюджетные 32-битные устройства Android |
| `YM-UnCensored-Web-0.4.7-x86_64.apk` | x86 64-bit | Эмуляторы (Android Studio, WSA), планшеты/ПК на x86_64 |
| `YM-UnCensored-Web-0.4.7-x86.apk` | x86 32-bit | Старые 32-битные эмуляторы и устройства на Intel x86 |
| `YM-UnCensored-Web-0.4.7-universal.apk` | Все ABI | Универсальный APK, если не уверены в архитектуре устройства |

> Если ранее была установлена Debug-сборка или версия с другой подписью — удалите ее перед установкой.

## Сборка из исходников

Требуется JDK 17 и Android SDK (API 35):

```bash
./gradlew :app:assembleRelease
```

Готовый APK будет находиться в `app/build/outputs/apk/release/`.

## Благодарности

- **[Iakovyt](https://github.com/Iakovyt)** ([Yandex-Music-UnCensored](https://github.com/Iakovyt/Yandex-Music-UnCensored)) — автор оригинального расширения **Yandex-Music-UnCensored** и ядра подмены треков.
- **[LRCLIB](https://lrclib.net)** — открытая база синхронизированных текстов песен.
