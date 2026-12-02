# Fork Setup & Upstream Sync Guide (`danielnzlz01/openzeekr`)

This fork adds modular automations isolated under `app/src/main/java/com/openzeekr/app/`:
- **ParkGate & Manual Valet Mode (`parkgate/`)** + **Bluetooth-Disconnect Auto-Sentry (`btautosentry/`)**.
- **Auto Sunshade (`autosunshade/`)** with offline `zeekr-shortcut-car` sync, Cloudy Daylight Open + Parked Sunny Watch, and per-zone Covered Parking.
- **Two-Stage Cabin Overheat Protection (`overheat/`)** with Open-Meteo + MET Norway Rain Guard & Sunset Window Seal.
- **Passive Parked Drain Tracker (`parkeddrain/`)**, **Smart Climate Hold (`smartclimate/`)**, **Sentry ntfy Bridge + `DCIM/Sentry` Export (`sentryntfy/`)**, **Command Execution Confirmation Tracker**, **Grouped Samsung Lock Screen Widgets + QS Tiles + Pocket Guard (`widget/`)**, and **Per-App Language Override (`applang/`)**.
- **In-app Auto-Updater** pointed at `danielnzlz01/openzeekr` releases (`UpdateChecker.kt`).
- **Automated Signed APK CI/CD** in `.github/workflows/build-fork-apk.yml` and daily upstream sync in `.github/workflows/sync-upstream.yml`.

---

## 1. Configure GitHub Actions Secrets (One-Time Setup)

Open **GitHub → `danielnzlz01/openzeekr` → Settings → Secrets and variables → Actions → New repository secret** and add the secrets below.

> **Important:** Always sign with the **same release keystore** across builds so Android lets you install updates directly on top of your existing app without uninstalling or losing your login/settings.

### Generate a Release Keystore (if you don't already have one)

```bash
keytool -genkeypair -v \
  -keystore openzeekr-release.jks \
  -storetype PKCS12 \
  -keyalg RSA -keysize 4096 -validity 10000 \
  -alias openzeekr
```

### Base64-Encode Your Files for GitHub Secrets

#### Linux
```bash
# 1. SECRETS_PROPERTIES_B64 (from your local populated secrets.properties)
base64 -w 0 secrets.properties && echo

# 2. KEYSTORE_B64 (from your release .jks / .keystore / .p12 file)
base64 -w 0 openzeekr-release.jks && echo

# 3. Optional: SECRETS_FIREBASE_XML_B64 (only if you use FCM screen-off push)
base64 -w 0 core/src/main/res/values/secrets_firebase.xml && echo
```

#### macOS
```bash
base64 -i secrets.properties | tr -d '\n' | pbcopy
base64 -i openzeekr-release.jks | tr -d '\n' | pbcopy
```

#### Windows (PowerShell)
```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("secrets.properties")) | Set-Clipboard
[Convert]::ToBase64String([IO.File]::ReadAllBytes("openzeekr-release.jks")) | Set-Clipboard
```

### Required Repository Secrets Summary

| Secret Name | Value |
| :--- | :--- |
| `SECRETS_PROPERTIES_B64` | Base64 output of your `secrets.properties` |
| `KEYSTORE_B64` | Base64 output of `openzeekr-release.jks` |
| `KEYSTORE_PASSWORD` | Keystore password (`storePassword`) |
| `KEY_ALIAS` | Key alias (e.g. `openzeekr`) |
| `KEY_PASSWORD` | Key password (`keyPassword`, usually same as `KEYSTORE_PASSWORD` for PKCS12) |
| `KEYSTORE_TYPE` | *(Optional)* Keystore type override (e.g. `PKCS12` for `.p12`) |
| `SECRETS_FIREBASE_XML_B64` | *(Optional)* Base64 output of `secrets_firebase.xml` for FCM push |

*(If the `KEYSTORE_*` secrets are omitted, the workflow logs a warning and falls back to building a debug-signed APK.)*

---

## 2. Publishing Updates to Your Phone

The in-app updater checks `https://api.github.com/repos/danielnzlz01/openzeekr/releases/latest`.

- **Trigger a release via tag:**
  ```bash
  git tag -a v0.3.0.17 -m "OpenZeekr v0.3.0.17"
  git push origin v0.3.0.17
  ```
  *(Use a 4th numeric segment like `v0.3.0.17` for fork updates between upstream `v0.3.0` and `v0.3.1` — the workflow automatically stamps `versionName=0.3.0.17` and a strictly monotonic `versionCode = baseCode * 1000 + subPatch` (`22017`), so Android and the in-app updater upgrade cleanly while upstream `v0.3.1` (`23000`) still supersedes it cleanly.)*
- **Or trigger manually in GitHub UI:**
  Go to **Actions → Build & Publish Fork APK → Run workflow** (leave `release_tag` blank to auto-increment the highest existing `v{base}.*` tag).

---

## 3. Syncing Future Upstream Releases (Automated + Manual Merge Fallback)

`.github/workflows/sync-upstream.yml` checks `borconi/openzeekr` once daily:
1. When a newer stable release tag (e.g. `v0.3.1`) is published upstream, it merges `refs/tags/v0.3.1` into `master` locally.
2. It runs `./gradlew verifyTest :app:lintDebug` **before** pushing anything.
3. Only if verification succeeds does it push `master`, tag `v0.3.1.1`, and invoke `build-fork-apk.yml` to publish the signed APK.
4. If merge conflicts or test/lint failures occur, `master` is left untouched and a tracking GitHub issue is opened.

To resolve a conflict manually:
```bash
git fetch upstream --tags
git checkout master && git pull origin master
git checkout -b sync/upstream-v0.3.1
git merge refs/tags/v0.3.1
# Resolve conflicts, run ./gradlew verifyTest :app:lintDebug, open PR, merge to master, then:
git tag -a v0.3.1.1 -m "Sync upstream v0.3.1" && git push origin v0.3.1.1
```

Once **Build & Publish Fork APK** finishes (~5 min), open **OpenZeekr → Settings** on your phone to download and install the signed update.
