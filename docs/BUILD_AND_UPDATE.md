# Building WaEnhancer (fork) and shipping updates

## 0. Why a signing key matters
Android only installs an APK **over** an installed app if both are signed with the **same key**.
GitHub's temporary debug key changes on every build, so those APKs can't update each other.
Create your own key once, use it for every build (PC and GitHub), and updates install without uninstalling.
**Back the key file up. If you lose it, you must uninstall and start over.**

## 1. One-time setup on your PC (Windows)
1. Install **Git**, **JDK 21** (Temurin) and **Android Studio** (it installs the Android SDK).
   In Android Studio: Settings > Languages & Frameworks > Android SDK > SDK Tools, tick
   *NDK (Side by side)* version **28.2.13676358** and *CMake*, then Apply.
2. Make your key (PowerShell, replace the passwords):
   ```
   mkdir C:\keys
   keytool -genkeypair -v -keystore C:\keys\waenhancer.jks -alias waenhancer -keyalg RSA -keysize 2048 -validity 36500
   ```
3. Tell Gradle about it. Create/edit `C:\Users\<you>\.gradle\gradle.properties`:
   ```
   androidStoreFile=C:/keys/waenhancer.jks
   androidStorePassword=YOUR_STORE_PASSWORD
   androidKeyAlias=waenhancer
   androidKeyPassword=YOUR_KEY_PASSWORD
   ```
4. Get the code:
   ```
   git clone --recurse-submodules https://github.com/akeeshaabhi/WaEnhancer
   cd WaEnhancer
   ```

## 2. Build on your PC
```
gradlew.bat assembleWhatsappRelease
```
APK: `app\build\outputs\apk\whatsapp\release\WaEnhancer-*.apk`
Copy it to your phone and install. (Quick test build: `gradlew.bat assembleWhatsappDebug`.)

## 3. Build/publish on GitHub (also for your phone-only days)
1. Make the key usable by GitHub. In PowerShell:
   ```
   [Convert]::ToBase64String([IO.File]::ReadAllBytes("C:\keys\waenhancer.jks")) | Set-Clipboard
   ```
2. On github.com open your fork > Settings > Secrets and variables > Actions > New repository secret. Add:
   - `KEY_STORE` = (paste the clipboard text)
   - `KEY_STORE_PASSWORD`, `ALIAS` (= waenhancer), `KEY_PASSWORD`
3. Actions > **Release (fork)** > Run workflow. After ~10 minutes a release appears under
   Releases with the signed APK.

## 4. How updates reach you
- Every build gets a higher version number automatically (based on the commit count).
- When you publish a new release, the app notices it (in the WaEnhancer home screen and in a
  pop-up inside WhatsApp). Tap **Update Now**, download the APK from the release page and install.
  It installs over the old one, with your settings kept. No uninstall.
- Release flow for a change: edit code > commit > push to `master` > run **Release (fork)**.

## 5. Staying current with the original project (optional)
```
git remote add upstream https://github.com/Waenhancer-Dev/WaEnhancer
git fetch upstream
git merge upstream/master
```
Fix any conflicts (mostly in the files this fork changed), push, then run **Release (fork)**.

## 6. The first switch needs one uninstall
Your current phone build is signed with a temporary debug key. Uninstall it once, install the
first build signed with your own key, then updates work in place from then on.
