# Family Appifier

*A 2-hour vibe-coded weekend project to scratch my own itch.*

This project provides a secure, lightweight, and restricted Android WebView wrapper template (specifically designed to complement Google Family Link). It is designed to expose specific local or whitelisted websites (such as a self-signed home server or online school platforms) on children's devices without granting them unrestricted web browsing or consuming general Google Chrome app time limits.

## Features
* **Zero-Code Sub-Apps**: All client application modules are thin shells that inherit functionality from the core library, specifying configurations entirely inside their `AndroidManifest.xml` meta-data.
* **Domain Whitelisting**: Strict, wildcard-supported whitelist enforcement. The whitelist decides what the app itself renders - it never turns into a general purpose browser.
* **Self-Signed SSL Support**: Seamlessly trust custom CA/server certificates on a *per-domain basis* via Android’s **Network Security Configuration**, avoiding system-wide certificate installations and keeping global traffic secure.
* **Session Persistence**: Persistent cookie caching and DOM/Database storage configuration ensures login states are retained across app restarts.
* **Downloads**: Files the site offers for download - including files a page generates itself as `blob:` or `data:` URLs, e.g. zip archives or exports, also when it opens them in a new window, and files a page posts a form for - are saved to the device's Downloads folder by the app itself, with the session cookies, and can be opened right away. Android's `DownloadManager` is not used: it downloads in a system process that neither trusts the app's custom certificates nor sees the page's `blob:` URLs.
* **Sharing**: A page's share button works, although Android's WebView has no Web Share API: the app provides `navigator.share` and `navigator.canShare` itself and passes what they are given - text, links and files alike - to the system share sheet. Which apps that sheet then offers is again up to the device's own rules.
* **Writing into a folder**: A page can let the user pick a folder and write files into it (`showDirectoryPicker`), although the WebView's own folder picker opens nothing. The app shows Android's document picker instead and writes through the Storage Access Framework, so the folder may be on an SD card or in another app's space. Only what an export needs is provided - folders and files are looked up and created, and a file is written from its start to its end; a page that asks for more is told so instead of being left waiting.
* **External Intent Routing**: Anything that leaves the app is handed to the system: links to non-whitelisted sites (including `target="_blank"` ones) go to the browser, `tel:`, `mailto:` and custom intents to their respective apps. The device's own rules - Family Link policies, app time limits - then decide what actually happens, instead of the wrapper silently swallowing the link.
* **Favicon Sync Script**: Automatically downloads your target site's favicon and converts/resizes it for all Android screen densities.

---

## Project Structure

* **`library/`**: The core Android Library module containing `WebViewActivity`, `WebViewClientImpl`, `Downloads`, `WebShare`, `FileSystem`, default themes, layout, and logic.
* **`app-immich/`**: An example shell module configuring a wrapper for the Immich home photo/video server.

---

## Quick Start & Setup (for `app-immich`)

### 1. Configure the Start URL and Whitelist
Open [app-immich's Manifest](app-immich/src/main/AndroidManifest.xml) and adjust the metadata properties inside the `<activity>` element:

```xml
<!-- Launch URL -->
<meta-data
    android:name="de.kalass.familyappifier.START_URL"
    android:value="https://immich.home.kalass.de" />

<!-- Comma-separated list of approved domains (supports leading wildcards) -->
<meta-data
    android:name="de.kalass.familyappifier.DOMAIN_WHITELIST"
    android:value="immich.home.kalass.de,*.immich.home.kalass.de" />
```

### 2. Configure Your Custom Self-Signed Certificate
If your site uses a self-signed or local private SSL/TLS certificate:
1. Export your Root CA or server certificate in **PEM format** (e.g., `my_cert.crt` starting with `-----BEGIN CERTIFICATE-----`).
2. Copy it into the app's raw resources:
   ```bash
   cp my_cert.crt app-immich/src/main/res/raw/immich_ca.crt
   ```
3. The XML profile in `app-immich/src/main/res/xml/network_security_config.xml` is pre-configured to trust `@raw/immich_ca` for requests hitting `immich.home.kalass.de`. If your domain changes, update the domain rules in that file.

### 3. Generate App Launcher Icons (Adaptive & Legacy)
Make sure your target site is running, then execute the helper script using `uv` to automatically fetch/generate adaptive and legacy launcher icons:
```bash
# Process all app modules (except app-vogelchat)
uv run update_icon.py

# Or target a specific module
uv run update_icon.py app-immich
```
This script:
1. Auto-discovers app modules and parses their configured `START_URL` from their manifest.
2. Fetches the page favicon/Apple touch icon.
3. Automatically detects if the icon has transparency or a solid brand background.
4. Automatically generates modern **Android Adaptive Icons** (`mipmap-anydpi-v26/ic_launcher.xml`, background colors/gradients, and transparent foreground layers scaled to the safe zone) as well as legacy PNG fallbacks across all density folders.

### 4. Build the App
Compile and assemble the project debug APK:
```bash
./gradlew assembleDebug
```
The resulting APK will be generated at:
`app-immich/build/outputs/apk/debug/app-immich-0.3.0-debug.apk`

#### Versioning
All apps share one version, set in [`gradle.properties`](gradle.properties):
```properties
appVersionName=0.3.0
appVersionCode=4
```
They are thin shells over the same library, so a change to it changes all of them. Bump both for every build that gets installed on a device: the version names the APK file and is what Android's app info shows, so it is the only way to tell which build a device has.

#### Release builds
Release builds are minified and signed with your own key. Describe the key in a `keystore.properties` file in the project root - it is ignored by git, as it holds the passwords:
```properties
storeFile=../family-appify-keystore.jks
keyAlias=immich
storePassword=...
keyPassword=...
```
Then build all apps with `./gradlew assembleRelease`; the APKs end up in `app-*/build/outputs/apk/release/` as `<module>-<version>-release.apk`. Without `keystore.properties`, release builds stay unsigned and cannot be installed.

Android only installs an update signed with the same key as the installed app. Switching an app between debug and release builds therefore means uninstalling it first, which also clears its login - and so would losing the key, so keep a backup of it.

This applies to the whole device: an app exists only once, with one signature, across all user profiles. Uninstalling it in a child profile leaves the copies in other profiles - e.g. one installed via `adb` in the parent's profile - and as long as any of them has a different signature, the install fails with nothing but a generic "App not installed". Remove it from every profile first (in the main profile: *Settings → Apps → the app → ⋮ → Uninstall for all users*, or `adb uninstall <package>`).

### 5. Install on a Device
For a regular, unsupervised user, connect the device via USB (with USB debugging enabled) and install directly:
```bash
adb install app-immich/build/outputs/apk/debug/app-immich-0.3.0-debug.apk
```

#### Installing on a Family Link child account
Child profiles supervised by Family Link have `com.google.android.gms.supervision` as their profile owner, which enforces the `no_install_unknown_sources` and `no_debugging_features` restrictions (inspect them with `adb shell dumpsys user`). As a result `adb install` silently skips those users, and even `adb shell pm install-existing --user <id> <package>` fails with `SecurityException: Shell does not have permission to access user <id>`. The APK has to reach the child profile through the device itself:

1. In the **Family Link** app, allow installation from unknown/third-party sources for the child.
2. Share the **APK** (not an app bundle) with the child's account, e.g. via Google Drive.
3. On the device, open the file in Drive or Files, allow unknown sources for that app when prompted, and install.
4. Revoke the unknown-sources permission on the device again.
5. Revoke it in Family Link again.

Annoying, but no Play Store account is required - a self-signed release build or even a plain debug build is enough.

---

## How to Add a New Sub-App Module

To wrap another website (e.g., a school portal `https://school.portal.de`):

1. **Create Directory**: Copy the `app-immich` folder to a new directory, e.g., `app-school`.
2. **Include in Settings**: Open [settings.gradle.kts](settings.gradle.kts) and add:
   ```kotlin
   include(":app-school")
   ```
3. **Change Application ID**: Open `app-school/build.gradle.kts` and change:
   - `namespace = "de.kalass.schoolwrapper"`
   - `applicationId = "de.kalass.schoolwrapper"`
4. **Update Manifest**: Open `app-school/src/main/AndroidManifest.xml` and change:
   - The launcher metadata URLs and whitelists.
   - The `@string/app_name` or resources references.
5. **Adjust SSL Config** (Optional): If the site uses standard public HTTPS, you can delete `app-school/src/main/res/xml/network_security_config.xml` and remove `android:networkSecurityConfig` from the manifest. If it uses a custom SSL cert, place it in `app-school/src/main/res/raw/school_ca.crt` and update `network_security_config.xml` accordingly.
6. **Generate Icon**: Run `uv run update_icon.py app-school` to automatically download the favicon and generate adaptive icons for the new module.

---

## License

This project is licensed under the MIT License - see the [LICENSE](LICENSE) file for details.

