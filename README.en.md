<p align="center">
  <img src="design/icons/final-icon.png" width="140" alt="TG WS Proxy">
</p>

<h1 align="center">TG WS Proxy for Android</h1>

<p align="center">
  <a href="README.md">Русский</a> | <a href="README.en.md"><b>English</b></a>
</p>

<p align="center">Android fork of <a href="https://github.com/Flowseal/tg-ws-proxy">Flowseal/tg-ws-proxy</a></p>

---

A Telegram proxy right on your phone: traffic goes over WebSocket while MTProto encryption stays unchanged. Start it, open Telegram, and you are ready.

License: GPL-3.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE).

## Screenshots

| Main screen | Settings |
| :---: | :---: |
| <img src="design/screenshots/main-dark.png" width="270" alt="Main screen"> | <img src="design/screenshots/settings-dark.png" width="270" alt="Settings"> |

## Features

| Area | What it does |
| --- | --- |
| Protocol | MTProto: obfuscated2 handshake, abridged / intermediate / padded intermediate transports |
| Routes | Direct WS pool with SNI fronting, Cloudflare Proxy/Worker, HTTP/2 for media and TCP fallback |
| Route choice | Auto mode or manual selection of WS, CF, H2, Worker and TCP |
| Masking | Fake TLS (`ee`), domain masking, replay protection |
| Background | Foreground service with notification and stop button, Quick Settings tile, autostart |
| Interface | Dark theme, Material You on Android 12+, swipeable tabs, RU/EN, counters and log |
| Updates | Version check and APK installation from GitHub Releases |

## Build and install

Requirements: JDK 17 and Android SDK platform 37. SDK path in `local.properties`: Linux `/home/<user>/Android/Sdk`, macOS `/Users/<user>/Library/Android/sdk`, Windows `C:/Users/<user>/AppData/Local/Android/Sdk`. Android Studio creates the file automatically.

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

Tests: `./gradlew :app:testDebugUnitTest` (Linux/macOS) or `.\gradlew.bat :app:testDebugUnitTest` (Windows). Tags and APKs are also published in [GitHub Releases](https://github.com/Sho1don/tg-ws-proxy-android/releases).

## Usage

1. Start the proxy from the app.
2. Tap "Open in Telegram" and confirm the proxy.
3. If something does not load, check CF/Worker in "About" or the log.

## Credits

Original project: Flowseal/tg-ws-proxy (MIT). Android fork: Sho1don (GPL-3.0).
