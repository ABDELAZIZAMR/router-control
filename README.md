# Router Control

Android app that reads and controls a **Zyxel VMG3625-T50B** router over the local network.

It logs in to the router with its own RSA + AES login protocol, reads the connected-device
list and the line / Wi-Fi / router status, and can block internet access for a single device,
apply a rate limit and apply a monthly GB quota. Router writes are never invented: blocking,
QoS and usage counters can only replay a request that was recorded once in Learn Mode on the
router itself and explicitly approved in the app.

- Package: `com.zizo.zyxel`
- Version: `1.0.8-ui8` (versionCode 13)
- Min Android: 7.0 (API 24), target API 34
- Language / UI: Kotlin, plain Android Views, Arabic and English
- Runtime dependencies: none (no analytics, no ads, no third-party SDKs)

## What it does

- Login to the router with saved credentials (encrypted, see Privacy).
- Connected devices: name, IP, MAC, signal, RSSI/SNR, link rate, lease time, blocked state.
- Line / Wi-Fi / router status screens.
- Learn Mode: a WebView session that records the requests the router's own web UI makes,
  with passwords, tokens and session values redacted before anything is stored.
- Blocking / QoS / quota actions that replay only an approved recorded request, then re-read
  the router to confirm the change actually took effect.
- Local history, CSV / PDF export, home-screen widget, local aliases, favourites, schedules.
- Local backup / restore of settings only (secrets are excluded by construction).

## Build requirements

| Tool | Version |
| --- | --- |
| JDK | 17 (tested with Temurin 17.0.21) |
| Android SDK platform | `android-34` |
| Android build-tools | `34.0.0` |
| Android Gradle Plugin | 8.5.2 (downloaded by Gradle) |
| Gradle | 8.7 (use the included `./gradlew` wrapper) |

Install the SDK pieces once:

```bash
sdkmanager "platform-tools" "platforms;android-34" "build-tools;34.0.0"
```

Point the build at your SDK with a `local.properties` file at the repository root
(git-ignored, so it is not in this repository):

```properties
sdk.dir=/path/to/Android/Sdk
```

## Build a debug APK

```bash
./gradlew assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk`

Install it on a phone connected over USB:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Run the tests

```bash
./gradlew testDebugUnitTest
```

87 JVM unit tests cover the protocol, redaction, blocking template validation, CSV/PDF
export, device list logic, usage counters and local backup rules. They need no device and
no router. HTML report: `app/build/reports/tests/testDebugUnitTest/index.html`.

## Build a signed release APK

1. Create a keystore once (keep it outside the repository, and never commit it):

   ```bash
   keytool -genkeypair -v -keystore release-key.jks -alias routercontrol \
     -keyalg RSA -keysize 2048 -validity 10000
   ```

2. Copy `keystore.properties.example` to `keystore.properties` at the repository root and
   fill in the path to the keystore and the two passwords. Both files are git-ignored.

3. Build:

   ```bash
   ./gradlew assembleRelease
   ```

   Output: `app/build/outputs/apk/release/app-release.apk`

Without `keystore.properties` the release build still runs and produces an unsigned APK
(`app-release-unsigned.apk`); it just cannot be installed or published as-is.

## Project layout

```
app/src/main/java/com/zizo/zyxel/   Kotlin sources
  MainActivity.kt                   screens, navigation, WebView Learn Mode
  ZyxelClient.kt                    router HTTP + login protocol
  Crypto.kt                         RSA / AES / Base64 primitives
  Storage.kt                        encrypted credentials, device cache, local stores
  LearnMode.kt                      request recording + secret redaction
  Blocking.kt / UsageLearn.kt       approved-request templates and replay validation
  Controls.kt                       schedules, QoS and quota logic
  LocalFeatures.kt                  search, aliases, backup/restore
  Export.kt                         CSV / PDF text
app/src/test/java/com/zizo/zyxel/   unit tests
.github/workflows/android.yml       CI: tests + debug APK on every push
```

## Privacy

See [PRIVACY-REVIEW.md](PRIVACY-REVIEW.md). Short version: no telemetry, no third-party
servers, no logging of credentials; the router password is stored encrypted with a key held
in the Android Keystore; recorded Learn Mode requests are redacted before they are saved.
The app talks only to the router address you type in.

## Disclaimer

Not affiliated with Zyxel. Tested against a VMG3625-T50B on a local network; the write
actions depend on a Learn Mode recording made on your own router.
