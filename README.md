<p align="center">
  <img src="design/icons/final-icon.png" width="140" alt="TG WS Proxy">
</p>

<h1 align="center">TG WS Proxy для Android</h1>

<p align="center">
  <a href="README.md"><b>Русский</b></a> | <a href="README.en.md">English</a>
</p>

<p align="center">Android-форк <a href="https://github.com/Flowseal/tg-ws-proxy">Flowseal/tg-ws-proxy</a></p>

---

Прокси для Telegram прямо на телефоне: трафик идёт через WebSocket, шифрование MTProto не меняется. Запустил, открыл Telegram, пользуешься.

Лицензия: GPL-3.0, см. [LICENSE](LICENSE) и [NOTICE](NOTICE).

## Скриншоты

| Главный экран | Настройки |
| :---: | :---: |
| <img src="design/screenshots/main-dark.png" width="270" alt="Главный экран"> | <img src="design/screenshots/settings-dark.png" width="270" alt="Настройки"> |

## Возможности

| Раздел | Что умеет |
| --- | --- |
| Протокол | MTProto: obfuscated2 handshake, транспорты abridged / intermediate / padded intermediate |
| Маршруты | Прямой WS-пул с SNI fronting, Cloudflare Proxy/Worker, HTTP/2 для медиа и TCP fallback |
| Выбор маршрута | Авто или ручной режим с выбором WS, CF, H2, Worker и TCP |
| Маскировка | Fake TLS (`ee`), маскировка домена, защита от повторов |
| Фон | Foreground-сервис с уведомлением и остановкой, плитка в быстрых настройках, автозапуск |
| Интерфейс | Тёмная тема, Material You на Android 12+, свайпы вкладок, RU/EN, счётчики и журнал |
| Обновления | Проверка версий и установка APK из GitHub Releases |

## Сборка и установка

Нужны JDK 17 и Android SDK с платформой 37. Путь к SDK в `local.properties`: Linux `/home/<user>/Android/Sdk`, macOS `/Users/<user>/Library/Android/sdk`, Windows `C:/Users/<user>/AppData/Local/Android/Sdk`. Android Studio создаёт файл сама.

Linux / macOS:

```bash
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

Windows (PowerShell):

```powershell
.\gradlew.bat :app:assembleRelease
adb install -r app\build\outputs\apk\release\app-release.apk
```

Тесты: `./gradlew :app:testDebugUnitTest` (Linux/macOS) или `.\gradlew.bat :app:testDebugUnitTest` (Windows). Теги и APK также публикуются в [GitHub Releases](https://github.com/Sho1don/tg-ws-proxy-android/releases).

## Использование

1. Запустите прокси в приложении.
2. Нажмите «Открыть в Telegram» и подтвердите прокси.
3. Если что-то не грузится, проверьте CF/Worker в «О приложении» или журнал.

## Авторы

Оригинальный проект: Flowseal/tg-ws-proxy (MIT). Android-форк: Sho1don (GPL-3.0).
