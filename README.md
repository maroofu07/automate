# LocationReply - Android SMS Location Auto-Responder

An automated Android application (Android 7 through Android 15+) that continuously monitors for incoming SMS triggers (e.g. `#LOCATE`) and automatically replies on the matching SIM with current high-precision GPS coordinates, a direct Google Maps link, and device battery statistics. Works 100% offline using direct hardware GPS satellites + persistent coordinate caching even if mobile data and Bluetooth are turned off.

---

## 🔐 Persistent Release Signing Setup (Required Once for `assembleRelease`)

Android verifies that every app update is signed with the **exact same release certificate** as the version already installed on your phone. Generating a new keystore on every build changes the signing fingerprint and forces you to uninstall the app (losing settings) on every upgrade.

Therefore, this project **never generates throwaway keys in CI** and **never hardcodes passwords in source code**. Debug builds (`./gradlew assembleDebug`) work independently without release secrets; release builds (`./gradlew assembleRelease`) fail clearly if signing credentials are missing.

### Step 1: Generate ONE Persistent Release Keystore (Run Locally Once)
```bash
keytool -genkeypair -v \
  -keystore locationreply-release.jks \
  -alias locationreply \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=LocationReply, OU=Mobile, O=app.locationreply.mobile, C=IN"
```
> **Keep `locationreply-release.jks` and its passwords backed up offline** (e.g., encrypted password manager or offline USB). **Never commit `.jks`, `.keystore`, or `keystore.properties` to Git** (they are already listed in `.gitignore`). Reuse this exact same keystore for all future updates of `app.locationreply.mobile`.

### Step 2A: Configure GitHub Actions Secrets (for Automated Cloud Release Builds)
1. Base64-encode your keystore file:
   - **macOS / Linux:** `base64 -w 0 locationreply-release.jks` (on macOS: `base64 -i locationreply-release.jks | tr -d '\n'`)
   - **Windows PowerShell:** `[Convert]::ToBase64String([IO.File]::ReadAllBytes("locationreply-release.jks"))`
2. In your GitHub repository, go to **Settings → Secrets and variables → Actions → New repository secret** and add these 4 secrets:
   - `RELEASE_KEYSTORE_BASE64` — Base64 output from above
   - `RELEASE_KEYSTORE_PASSWORD` — Your keystore password
   - `RELEASE_KEY_ALIAS` — Your key alias (e.g. `locationreply`)
   - `RELEASE_KEY_PASSWORD` — Your key password
3. Push to `main` or run **Actions → Build Android APK → Run workflow**. Download **`location-reply-release-apk`** (or **`location-reply-debug-apk`** for debug testing).

### Step 2B: Configure Local Release Builds (Android Studio / CLI / Termux)
Create a gitignored file named `keystore.properties` in the project root (next to `settings.gradle.kts`):
```properties
storeFile=/absolute/path/to/locationreply-release.jks
storePassword=YOUR_KEYSTORE_PASSWORD
keyAlias=locationreply
keyPassword=YOUR_KEY_PASSWORD
```
Then build:
```bash
chmod +x ./gradlew
./gradlew assembleRelease
```
(On Windows: `gradlew.bat assembleRelease`.) Output APK: `app/build/outputs/apk/release/app-release.apk`.

For a quick local debug build (no release keystore needed):
```bash
./gradlew assembleDebug
```

---

## ⚠️ Important Installation Guide (Play Protect & Android 11–15+)

### 1. Uninstall any previous Debug APK first
If you previously installed `app-debug.apk` or an older build signed with a different key, **uninstall it first** before installing your consistently signed `app-release.apk`. All subsequent updates signed with your persistent keystore will install cleanly as normal upgrades.

### 2. Google Play Protect & "Restricted Settings" on Sideloaded APKs
- Apps signed with your own self-signed certificate and installed directly outside Google Play will show an "Unknown developer / Unrecognized app" prompt during sideloading because `RECEIVE_SMS`, `SEND_SMS`, and `ACCESS_BACKGROUND_LOCATION` are high-privilege permissions.
- This release build removes unused `READ_SMS`, removes suspicious `priority="999"` receiver flags, disables `isDebuggable`, and uses your dedicated persistent release keystore.
- **To install:** Tap **"More details"** -> Tap **"Install anyway"**.

### 3. Android 13, 14 & 15+ "Restricted Settings" + Background GPS
On Android 13–15+, sideloaded APKs require two quick one-time approvals so they work when the screen is off:
1. Open phone **Settings > Apps > LocationReply**.
2. Tap the **3 DOTS (⋮)** in the top right corner -> Tap **"Allow restricted settings"** and verify with your fingerprint/PIN.
3. Open **LocationReply** and grant:
   - **SMS (Receive & Send)**
   - **Location (GPS & Satellites)**
   - **Background GPS -> Select "Allow all the time"** *(required on Android 10–15+ so background location foreground services can obtain live GPS when the screen is locked)*
   - **Foreground Notification** & **Battery -> Unrestricted**

### 4. Samsung One UI / Xiaomi / Poco / Vivo / Oppo / Realme Fix
- **Samsung:** Settings > Battery > Background usage limits > **Never sleeping apps** > Add **LocationReply** + App Info > Battery > **Unrestricted**.
- **Xiaomi / Redmi / Poco:** App Info > Enable **Autostart** > Battery saver: **No restrictions**.
- **Dual-SIM Phones:** The app automatically replies using the exact SIM card that received the incoming trigger SMS.

---

## 🛠️ Gradle Wrapper & Compatibility Matrix
- **Gradle Version**: 8.9 (distribution: `gradle-8.9-bin.zip`)
- **Android Gradle Plugin (AGP)**: 8.7.2
- **Kotlin**: 2.0.21 (Compose Compiler 2.0.21)
- **JDK Compatibility**: Java 17 (Temurin recommended)
- **Wrapper Files Included**: `gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.jar` (genuine binary, SHA-256: `498495120a03b9a6ab5d155f5de3c8f0d986a449153702fb80fc80e134484f17`), and `gradle-wrapper.properties`.

---

## 🔒 Configuration Summary
- **Application ID**: `app.locationreply.mobile`
- **Trigger Keywords**: `#LOCATE` (supports comma-separated keywords, matches with or without '#' prefix)
- **Require Keyword at Start**: Disabled (configurable in app settings)
- **Whitelist Security**: Disabled (responds to any valid numeric sender with the secret keyword; rejects alphanumeric sender IDs)
- **Template**: `Current location: {maps_url}`
