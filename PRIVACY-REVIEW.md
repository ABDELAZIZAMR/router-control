# Privacy and security review

Scope: the full source in `app/src/main` (Kotlin, manifest, resources, Gradle files) as
uploaded on 2026-12-29. Review is static: every source file was read, the app was compiled,
and 87 unit tests were run. No dynamic traffic capture against a live router was performed.

## Findings

### 1. Cleartext traffic allowed for every host - MEDIUM

`app/src/main/AndroidManifest.xml:14` sets `android:usesCleartextTraffic="true"`.

The router API is plain HTTP on the LAN, so cleartext to the router is required. The flag
as written also permits plain HTTP to any internet host, so a future change that sends data
off-LAN would silently go unencrypted.

Recommendation: add `res/xml/network_security_config.xml` that permits cleartext only for
private addresses / the router host, and point `android:networkSecurityConfig` at it instead
of the global flag.

### 2. Export provider is readable by any app on the device - MEDIUM

`app/src/main/AndroidManifest.xml:44-49` declares `ExportProvider` with
`android:exported="true"` and no `android:readPermission`.
`ExportProvider.kt:27-39` serves any plain file name from `cacheDir/exports`.

Path traversal is guarded (`ExportProvider.kt:28-32` rejects `/` and `..`), but the provider
is world-readable: any other app that guesses `content://com.zizo.zyxel.exports/export_<ts>.csv`
can read the file. Exports contain device names, IP and MAC addresses and line status of the
home network.

Recommendation: set `android:exported="false"` and keep `grantUriPermissions="true"`; the
existing share intents already pass `FLAG_GRANT_READ_URI_PERMISSION`
(`MainActivity.kt:2435`, `MainActivity.kt:2841`), so sharing keeps working while other apps
lose direct access.

### 3. Boot receiver exported - LOW

`app/src/main/AndroidManifest.xml:34-40` sets `exported="true"` on `BootReceiver`, which only
handles the protected `BOOT_COMPLETED` broadcast. `exported="false"` still receives it.

### 4. WebView JavaScript bridge - LOW

`MainActivity.kt:3384-3393` enables JavaScript and DOM storage in the Learn Mode WebView, and
`MainActivity.kt:3407-3418` exposes a `@JavascriptInterface` (`record`, `recordResponse`).
Any page loaded in that WebView can push entries into the recording store. In normal use the
WebView only loads the router's own UI, and navigation is already restricted in
`shouldOverrideUrlLoading`; a hostile page would still be able to add junk recordings (it
cannot read credentials through this bridge).

Recommendation: keep the WebView pinned to the router origin, and set
`settings.allowFileAccess = false` explicitly.

### 5. Password encoding in the login payload - INFO

`ZyxelClient.kt:56-74` sends `Input_Passwd` base64-encoded inside an AES-CBC payload whose
key is RSA-wrapped. Base64 is encoding, not protection; the RSA wrap is what protects it.
This is the router's own protocol and cannot be changed client-side. No plaintext password
is sent and nothing is logged.

## What was checked and is clean

- **No telemetry, analytics, crash reporting, ads or third-party SDKs.** The only dependencies
  are `junit` and `org.json`, both test-scope (`app/build.gradle`).
- **No logging of secrets.** No `Log.*`, `println` or `printStackTrace` call exists anywhere in
  `app/src/main`.
- **Only one network destination.** The single outbound call is `HttpURLConnection` in
  `ZyxelClient.kt:256`, to the base URL derived from the address the user types
  (`ZyxelClient.kt:315-322`). No hardcoded remote server, no upload path.
- **No hardcoded credentials, keys, serials or device identifiers.** No router password,
  MAC address, serial number, API key, certificate or private key in the source or resources.
- **Credential storage is encrypted.** `Storage.kt:23-89` stores host + username + password as
  AES-GCM-256 ciphertext with a key generated in the Android Keystore and marked non-exportable.
  `android:allowBackup="false"` (`AndroidManifest.xml:11`) keeps it out of cloud backup.
  Plain `SharedPreferences` (`zyxel_ui`) holds only language, filter and sort choices.
- **Learn Mode redacts before storing.** `LearnMode.kt:35-40` matches secret-looking keys
  (password, token, session, auth, cookie, api key, private, iv, content, key) and replaces
  them with `[محجوب]` in JSON bodies, form bodies and URL query strings
  (`LearnMode.kt:70-121`).
- **Local backup cannot carry secrets.** `LocalFeatures.kt:280-344` refuses any import whose
  keys look like secrets, and the export contains only aliases, favourites, schedules and quotas.
- **Permissions are minimal and used:** `INTERNET` (router), `RECEIVE_BOOT_COMPLETED`
  (reschedule local alarms), `POST_NOTIFICATIONS` (local new-device alert). No storage,
  location, contacts, camera or SMS permission.
- **Identifiers that are visible in this public repository:** package `com.zizo.zyxel`, app
  label "Zyxel Controller", the word "Zizo" in two comments (`CardPage.kt:40`) and one input
  hint (`MainActivity.kt:1073`). No personal email, phone number, address or account name.

## Not verified here

- Behaviour against a real router (blocking, QoS, quota replay) was not exercised; the unit
  tests cover the pure logic only.
- No emulator or device run in this environment.
