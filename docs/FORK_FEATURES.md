# OpenZeekr (Modified Fork) — Feature & Architecture Guide

This document tracks every custom feature built on top of upstream [`borconi/openzeekr`](https://github.com/borconi/openzeekr) in `danielnzlz01/openzeekr`, where each feature lives in the app UI, and how it integrates with the companion head-unit app [`danielnzlz01/zeekr-shortcut-car`](https://github.com/danielnzlz01/zeekr-shortcut-car).

All fork features are isolated in dedicated packages (`carbridge`, `autosunshade`, `overheat`, `parkgate`, `btautosentry`, `parkeddrain`, `smartclimate`, `sentryntfy`, `updater`, `applang`, `resilience`) with minimal 1–2 line hooks in upstream files so upstream releases merge cleanly.

---

## 1. Navigation Tabs

| Tab | What lives here |
|---|---|
| **Vehicle** | Compact **`Telemetry →`** shortcut pill, **Close & secure all**, **Find (flash)**, 3D animated hero, Lock/Climate/Charging/Windows/Trunk/Frunk, Smart Heat/Cool Hold |
| **Telemetry** | Dedicated on-demand direct ECARX car dashboard over `ntfy` (Central Lock, Sentry tier, Valet, Charge Port, all 6 doors/trunk/frunk, 4 side windows + Sunroof Shade %, Cabin/Outside/HV Battery temps + HVAC setpoints, SoC/Range/Odometer/Gear/Drive Mode/Ignition, 5-seat occupancy + driver belt, exterior lights, screen/dashcam/USB free space/GPS/app version) with persisted last snapshot & 5 s refresh cooldown |
| **Automations** | **Car Bridge Manual Sync** banner (exact SHA-256 diff: red `Outdated since ...` vs green `Last synced at ...`, zero `ntfy` calls while moving sliders), **Smart Ready-to-Drive**, **Auto Sunshade**, **Cabin Overheat Protection**, **Valet Mode & Offline Valet Guard** |
| **Security** | **Sentry Camera Alerts (ntfy)** + on-demand 4-cam/single-cam snapshots + 15-min enhance + USB event recovery + DCIM gallery, **Exterior Speaker Deterrence & Remote Warn** (presets + custom phone TTS voice), **BT Auto-Sentry**, Private Locker |
| **Trackers** | **Passive Parked Drain Tracker** (session history, %/hr & kWh drain per parked session) |
| **Schedule / Location / Key / Updates / Settings** | Upstream features + **App Language Override** (System / EN / ES) + **On-Device 3D Car Asset Pack** + **Modular In-App APK Auto-Updater** (SHA-256 verified) |

---

## 2. Two-Way Car Bridge (`com.openzeekr.app.carbridge`)

OpenZeekr on the phone is the **single source of truth** for all synced car-side settings.

- **Exact-Diff Manual Settings Sync (`CarBridgeSyncWorker` + `CarBridgeStore`):**
  - Moving sliders or toggles makes **zero** `ntfy` calls. OpenZeekr computes a deterministic SHA-256 fingerprint across all 4 synced groups (**Auto Sunshade**, **Smart Ready-to-Drive**, **Sentry Auto-Deterrence**, **Offline Valet Guard**):
    - If any setting differs from the car's last confirmed snapshot → **red `Outdated since HH:mm`** banner naming the changed group(s) until you tap **`Sync now`**.
    - If you move a slider back to its synced value → immediately reverts to **green `✓ Confirmed on car at HH:mm`** with zero network traffic.
  - Deliberate live session actions (**Start/Stop Valet Mode**, **Smart Cool/Heat Handoff**) continue to push immediately.
  - Uses a **single streaming NDJSON GET** (`awaitReplyStreaming`) instead of multi-request polling loops (cutting `ntfy` HTTP calls by ~80% — just 1 POST + 1 GET per sync or Telemetry refresh).
  - If you tap **`Sync now`** while the car is asleep/underground, BT/wake catch-up flushes automatically once the car wakes.
- **One-Tap Remote Car Actions (`CarRemoteActions`):**
  - **Close & secure all:** Closes windows, doors, and trunk + central lock (via local car `secure_all` with cloud fallback + verification notification).
  - **Find (flash):** Flashes lights/rear fog via local car `find_lights` with cloud fallback.

---

## 3. Security, Sentry Camera & Exterior Speaker Deterrence

- **Sentry Camera Alerts & On-Demand Snapshots (`sentryntfy`):**
  - QR-code pairing with `zeekr-shortcut-car` over `ntfy`.
  - Distinguishes **Alarm** (tier 4, loud break-in/tamper) vs **Alert** (tier 3, wind/foliage).
  - Request live **All 4 / Front / Rear / Left / Right** snapshots in **Quick / Standard / High** quality, 15-minute **Enhance** re-encoding, and **USB event** photo recovery.
  - Saves received photos to `DCIM/OpenZeekr` with an inline thumbnail viewer & full-screen gallery.
- **Exterior Speaker Deterrence & Remote Warn (`SentryDeterrenceSection` + `PhoneTtsWavSynthesizer`):**
  - Configure autonomous offline car-side Tier-4 deterrence (Spanish default + English toggle, voice / exterior chime / light flash).
  - Trigger instant remote warnings via presets (`Step back`, `Owner watching`, `Sentry active`) OR type any custom message — synthesized to 48 kHz WAV on the phone via Android TTS and played through the car's exterior speaker.
- **BT Auto-Sentry & ParkGate (`btautosentry` + `parkgate`):**
  - Automatically arms Sentry Mode when disconnecting from car Bluetooth (outside safe zones) without requiring the BLE Digital Key service.

---

## 4. Automations & Climate

- **Auto Sunshade (`autosunshade`):**
  - Sunrise/sunset solar automation with `-120` to `+120 min` offsets, synced directly to `zeekr-shortcut-car` for 100% offline execution (including in Drive `D`).
  - **Cloudy Watch:** Optional daytime shade opening when sky cover exceeds threshold (with on-demand Open-Meteo cloud cover calibration).
  - **Covered Zones:** Skip weather/solar actions when parked inside defined covered/garage zones.
- **Two-Stage Cabin Overheat Protection (`overheat`):**
  - Protects the cabin in safe zones using sunshade/vent/AC stages while guarding against rain via **MET Norway** weather checks.
- **Smart Climate Hold & Drive Handoff (`smartclimate`):**
  - One-tap **Smart Cool** / **Smart Heat** pre-conditioning with target temperature hold.
  - Arms `climate_handoff` on `zeekr-shortcut-car` so getting into the car preserves your target cabin temperature throughout your drive instead of cutting off when the pre-conditioning timer ends.
- **Valet Mode + Offline Valet Guard (`parkgate`):**
  - Phone-side Valet session + synced offline car-side **Valet Guard** (30 km/h speed alert, configurable **Valet Geofence** — default 300 m, Off/150m/300m/500m/1km — enforced both offline via head-unit GPS with underground accuracy/age filtering and remotely via Zeekr Cloud GPS, trunk/frunk/extra-seat cabin voice warnings, Comfort mode lock, 5-min underground auto-close/lock/Sentry, and queued `car,valet` ntfy alerts when LTE returns).
- **Hybrid Close & Secure All (`carbridge/CarRemoteActions`):**
  - Closes all 4 windows, powered doors & tailgate via ECARX, follows up with a Zeekr Cloud/BLE exterior lock so side mirrors fold & flush handles retract, and automatically arms Sentry Mode whenever outside configured Trusted Areas (fail-closed when location is unavailable).

---

## 5. Trackers, Widgets, Localization & Resilience

- **Passive Parked Drain Tracker (`parkeddrain`):** Logs battery % and kWh delta between park start (BT disconnect) and return (BT reconnect) under the **Trackers** tab.
- **Samsung Lock Screen / AOD Widgets & Quick Settings Tiles (`widget`, `smartclimate`, `parkgate`):**
  - Individual & grouped 2×1 / 4-action widgets (Smart Cool, Smart Heat, Sentry, Valet, Climate Group, Security Group, All-in-One) with **Pocket Guard** double-tap confirmation.
  - Android Quick Settings tiles for Smart Cool, Smart Heat, Sentry Check, and Valet Mode.
- **Network Resilience & Command Confirmation Tracker (`resilience`):** Automatic cloud retries, self-updating status notifications, and verified command execution tracking.
- **App Language Override (`applang`):** Switch between System / English / Spanish in **Settings → Appearance** independently of Android OS language.
- **On-Device Animated 3D Car Renders (`updater/CarAssetPack`):** Keeps fork APKs lightweight (~35 MB) while letting you tap **Download 3D pack** (or **Import APK/ZIP**) once in **Settings → Appearance** to extract `assets/cars/` (`hero3d/7x`, `7gt`, static renders) into `filesDir/cars/`, surviving all future app updates.

---

## 6. Modular In-App Auto-Updater & CI Guardrails

- **In-App APK Auto-Updater (`com.openzeekr.app.updater`):**
  - [`InAppUpdater`](../app/src/main/java/com/openzeekr/app/updater/InAppUpdater.kt) + [`InAppUpdateHost`](../app/src/main/java/com/openzeekr/app/updater/InAppUpdateHost.kt) download the release `.apk` directly from `danielnzlz01/openzeekr` GitHub Releases into `cacheDir/updates/`, show live MB/% progress, verify exact byte length + ZIP `PK\x03\x04` magic + `.sha256` sidecar checksum, handle Android's one-time `REQUEST_INSTALL_PACKAGES` redirect (auto-resuming on return), and launch Android's package installer via `FileProvider`.
- **4-Part Fork Versioning (`vX.Y.Z.N`) & Upstream Sync CI (`.github/workflows/sync-upstream.yml` & `build-fork-apk.yml`):**
  - Base `versionCode` / `versionName` in `app/build.gradle.kts` stay untouched so upstream rebases/merges never conflict; CI injects `-PforkVersionName=X.Y.Z.N` and `-PforkVersionCode=base*1000+N` at build time.
  - Daily upstream sync fetches `borconi/openzeekr` tags into an isolated `refs/tags/upstream/v*` namespace, detects unmerged stable releases via **`git merge-base --is-ancestor`**, verifies `./gradlew verifyTest :app:lintDebug` before pushing, and opens a tracking issue instead of pushing if conflicts or test failures occur.
