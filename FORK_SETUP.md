# Fork Setup & Upstream Sync Guide (`danielnzlz01/openzeekr`)

This fork adds:
- **Standalone Bluetooth-Disconnect Auto-Sentry (No DK)** isolated in `app/src/main/java/com/openzeekr/app/btautosentry/` (and `app/src/main/res/values/strings_btautosentry.xml`).
- **In-app Auto-Updater** pointed at `danielnzlz01/openzeekr` releases (`UpdateChecker.kt`).
- **Automated Signed APK CI/CD** in `.github/workflows/build-fork-apk.yml`.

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
# Copies each base64 string straight to your clipboard:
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
| `SECRETS_FIREBASE_XML_B64` | *(Optional)* Base64 output of `secrets_firebase.xml` for FCM push |

*(If the `KEYSTORE_*` secrets are omitted, the workflow logs a warning and falls back to building a debug-signed APK.)*

---

## 2. Publishing Updates to Your Phone

The in-app updater checks `https://api.github.com/repos/danielnzlz01/openzeekr/releases/latest`.

- **Trigger a release via tag:**
  ```bash
  git tag v0.3.0.1
  git push origin v0.3.0.1
  ```
  *(Use a 4th numeric segment like `v0.3.0.1`, `v0.3.0.2` for fork-only updates between upstream `v0.3.0` and `v0.3.1` — the workflow automatically stamps `versionName=0.3.0.1` and `versionCode=2201` so the in-app updater detects it and upgrades cleanly, while upstream `v0.3.1` (`versionCode` 23 → `2300`) still supersedes it cleanly.)*
- **Or trigger manually in GitHub UI:**
  Go to **Actions → Build & Publish Fork APK → Run workflow** (leave `publish_release` checked).

---

## 3. Syncing Future Upstream Releases (3-Step `git rebase`)

Add the upstream remote once if you haven't already:
```bash
git remote add upstream https://github.com/borconi/openzeekr.git
```

Whenever `borconi/openzeekr` publishes a new release (e.g., `v0.3.1`):

```bash
# Step 1: Fetch latest upstream commits & tags
git fetch upstream --tags

# Step 2: Rebase your fork's commits cleanly onto upstream/master
git checkout master && git rebase upstream/master

# Step 3: Push your rebased branch + new release tag to build & publish your APK
git push --force-with-lease origin master && git tag v0.3.1 && git push origin v0.3.1
```

Once the **Build & Publish Fork APK** GitHub Action finishes (~5 min), open **OpenZeekr → Settings** on your phone to download and install the signed update.
