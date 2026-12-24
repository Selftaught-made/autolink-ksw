# AutoLink (KSW Edition) — Setup, Architecture & Customization Playbook

This guide explains **everything that makes AutoLink (KSW Edition) different from stock Open Headunit**, plus the exact step-by-step procedure to configure a Qualcomm KSW Android head unit to reach the same verified, zero-flicker daily-driver state.

Built as a modified **AGPL-3.0** fork of [andreknieriem/open-headunit](https://github.com/andreknieriem/open-headunit) (originally based on Michael A. Reid's [HeadUnit](https://github.com/mikereidis/headunit)).

---

## 1. Stock Open Headunit vs. AutoLink (KSW Edition)

### What Was Added & Hardened
1. **Native Wireless CarPlay + Android Auto Coexistence on KSW Hardware**
   - Shared `/dev/socket/zj_bt_socket` ownership and clean arbitration between Native Android Auto (`WPP`/`GAL`) and Native Wireless CarPlay (`AirPlay`/MFi `0x11`).
   - Shared 5 GHz Wi-Fi Direct P2P group (`WifiDirectManager`) with proper Android 10 `RECEIVER_EXPORTED` flags for system Wi-Fi/P2P broadcasts (eliminating `BroadcastQueue: Permission Denial` drops).
   - Cross-protocol admission fencing (`ExecutiveLauncherPolicy` + `KswCallBack`): background Android Auto auto-restart callbacks never tear down or hijack an active CarPlay bring-up, reservation, or live session.
   - Clean off-Main CarPlay exit teardown and duplicate-`finish()` guards (eliminating 500 ms `Activity pause timeout` stalls).
   - Bounded, call-safe single re-dial recovery when switching CarPlay → Android Auto encounters a Bluetooth `Page Timeout`.

2. **Executive Multi-Driver Launcher (Reversible Feature Gate)**
   - Supports up to **8 enrolled drivers** (mixing Android Auto and Apple CarPlay freely) with custom circular avatars, per-driver Bluetooth anchoring, enlarged 12-hour clock (`h:mm a`), and authentic Android Auto / CarPlay badges.
   - **5 Connection Modes:** `Last connected`, `Preferred driver`, `Preferred with fallback`, `First available`, and `Manual selection`.
   - Full **BMW iDrive rotary knob navigation** & focus rings (`ExecutiveRotaryFocusPolicy`).
   - **100% Reversible:** Turning *Executive multi-driver launcher* OFF restores the classic Open Headunit `HomeFragment` with zero regressions.

3. **Fail-Closed Bluetooth Call Safety**
   - Dual-agreement call-state latch (`KswStatus` + `KswCallRelease`): is built so that no Bluetooth dial or release commands are sent (`AT#CC`, `AT#CD`, `AT#DA`, `AT#SE`, `STOP_CONTACTS`) when a call is active, unknown, or stale.
   - Respects vendor Bluetooth daemon restarts with strict start/quiet/gap windows and single restart-retry caps, waits 1 s after any disconnect before dialing, sends no follow-up after the unit's 20 s connect timeout, and reads `Settings.System.btSwitch` (read-only) to hold calls with `"Unit Bluetooth is off"` when the unit's Bluetooth switch is off (`0`).
   - Verified across **11 independent audit rounds plus car-test remediation rounds**, **870 unit test suites (8,249 tests)**, and randomized timeline fuzzers.

4. **Option 1 vs. Option 2 Factory OEM Bluetooth Audio & Calls**
   - Guards `BluetoothAddressSeedPolicy`, `NativeAaHandshakeManager`, and `ServiceDiscoveryResponse` so a driver's phone MAC (e.g., `persist.zj.BTmac`) is **never** saved or announced as the head unit's `carAddress`.
   - **Option 1 (Default when `Audio Sink = OFF` & `Keep Calls on Phone = ON`):** Omits the head-unit Bluetooth service announcement (never auto-seeds the AVIN's own BT MAC), preventing Android Auto from fighting `KswCallRelease` or stealing SBC media from your factory car Bluetooth.
   - **Option 2 (Factory Car OEM Bluetooth MAC Configured):** Enter your vehicle's factory OEM Bluetooth MAC into `bt-address`. Android Auto announces your real car's Bluetooth identity (`bt-announce=real`), giving you **live in-car AA call cards and clean call↔music resume** while all call & media audio stays natively on your factory car Bluetooth!

5. **KSW Reverse-Camera Protection & Boot Optimization**
   - `KswReverse` + `ReverseCameraHold` keeps the factory reverse camera unobstructed on boot and during active projection.
   - Keeps OEM `com.wits.ksw` intact as the operational Android HOME launcher so MCU, CAN, OEM-screen switching, and reverse triggers remain 100% reliable.
   - `BootCompleteReceiver` handles Android 10 Direct Boot (`LOCKED_BOOT_COMPLETED` + dynamic one-shot `ACTION_USER_UNLOCKED` receiver) so boot start fires the instant User 0 unlocks instead of waiting 15 s for `BOOT_COMPLETED`.
   - Duplicate boot-raise suppression prevents `BOOT_COMPLETED` from tripping `ProjectionRaiseGate` after `replayAfterReverse`.
   - Lazy `AppComponent` initialization + off-Main USB enumeration trimmed cold-start skipped frames by ~65%.

---

## 2. Step-by-Step Setup Playbook (Fresh KSW Unit → Daily-Driver Ready)

### Prerequisites
- Qualcomm Snapdragon KSW Android head unit (live-verified on **Snapdragon 625 `msm8953`**, `Ksw-Q-Userdebug_OS_v4.3.3`, Android 10, `1920×720`).
- ADB access (USB or Wi-Fi ADB over your local network) and root (`su 0`) for AOT compile and optional boot polish steps.
- JDK 17 + Android SDK if building from source.

---

### Step 1 — Verify KSW Factory Settings
Open KSW **Factory Settings** (and/or inspect `/mnt/vendor/persist/OEM/FACTORY_SETTINGS`):
1. **Bluetooth Selection:** Set to **OEM Bluetooth** (if routing calls & music through your factory BMW / car Bluetooth).
2. **Amplifier Selection:** **OEM Amplifier** (for factory HK / HiFi / Bose systems).
3. **CAN Protocol / `canBusType`:** Keep your vehicle's correct stock setting (for example, `"canBusType": 0` on BMW F15 NBT — **do not** enable `"Collect CAN Bus Data"` or mismatch `canBusType`, as that can break reverse-camera exit detection!).
4. **Reverse Camera Exit Timing:** `"Reverse_time": "1-2"` (if applicable for your OEM backup camera).
5. **Default Android HOME Launcher:** **Keep `com.wits.ksw` as the default HOME launcher.** Do *not* disable `com.wits.ksw` or replace it as the system HOME app; AutoLink launches cleanly on top of it at boot while preserving KSW's MCU/CAN/OEM-screen hooks.

---

### Step 2 — Download or Build & Install AutoLink In-Place (Keep Existing Data!)

**Prebuilt Pre-Release APK:** Download [`AutoLink-KSW-v4.2.1-r2-debug.apk`](https://github.com/Selftaught-made/autolink-ksw/releases/download/v4.2.1-autolink-ksw-r2/AutoLink-KSW-v4.2.1-r2-debug.apk) from the [Releases page](https://github.com/Selftaught-made/autolink-ksw/releases/tag/v4.2.1-autolink-ksw-r2), **or** build from source:

```powershell
# Optional: build from source (JDK 17 + Android SDK)
.\gradlew.bat :app:testGithubDebugUnitTest
.\gradlew.bat :app:assembleGithubDebug
```
Connect ADB and install **in-place** (`-r` preserves all existing profiles, avatars, and settings — never uninstall r1 first):
```powershell
adb connect <HEAD_UNIT_IP>:5555
adb install -r AutoLink-KSW-v4.2.1-r2-debug.apk

# AOT-compile for fastest cold-boot UI launch on Snapdragon 625
adb shell "su 0 cmd package compile -m speed -f com.andrerinas.headunitrevived"
```
> **Important Android 10 Boot Gotcha:** If you ever run `am force-stop com.andrerinas.headunitrevived` over ADB, Android marks the package `stopped="true"` in `/data/system/users/0/package-restrictions.xml` (which prevents `LOCKED_BOOT_COMPLETED` from firing on the next reboot!). Always launch the app once (`am start -n com.andrerinas.headunitrevived/com.andrerinas.openheadunit.main.MainActivity`), wait ~12 seconds for Android to flush `package-restrictions.xml`, verify `stopped="true"` is gone, and run `su 0 sync` before rebooting.

---

### Step 3 — Configure AutoLink & Enroll Drivers
1. Open **AutoLink**, grant requested runtime permissions + **Display over other apps** (`SYSTEM_ALERT_WINDOW`, required for Android 10 boot launch).
2. Open **OpenHU Settings** and enable:
   - **Executive multi-driver launcher:** `ON`
   - **Auto-start on boot:** `ON`
   - **Auto-start on boot in background:** `OFF` (so the Executive Driver Screen raises automatically on boot)
   - **App Theme:** **`Extreme Dark`** *(critical for zero-flash fade-in — sets the Activity window background to `#000000` black instead of the default blue radial gradient!)*
   - **Audio Sink:** `OFF` *(if using your factory car Bluetooth for music & calls)*
   - **Keep Calls on Phone:** `ON` *(if using your factory car Bluetooth for calls)*
3. Pair each driver's phone via Bluetooth as needed, then tap **+ Add device** on the Executive Driver Screen to create profiles (e.g., `Driver A` → Android Auto, `Driver B` → CarPlay), optionally pick custom circular avatars, and select your preferred connection mode in **Connection settings** (e.g., `Last connected` or `Preferred with fallback`).

---

### Step 4 — Choose Audio & Call Routing (Option 1 vs. Option 2)
When using your car's factory OEM Bluetooth (`Audio Sink = OFF`, `Keep Calls on Phone = ON`):
- **Option 1 (Zero Config / Safe Default):** Leave `bt-address` blank. AutoLink omits the head unit's Bluetooth service announcement so Android Auto never tries to pull your phone onto the head unit's HFP/A2DP link. Calls and media stay cleanly on your factory car Bluetooth.
- **Option 2 (Recommended for Full AA Call Card + Music Handoff):** Find your **factory car's Bluetooth MAC address** (on your phone under *Bluetooth → Paired devices → your car, e.g. `BMW xxxxx` → Device MAC address*) and enter that MAC as `bt-address` in AutoLink Settings.
  - Android Auto announces your factory car's MAC (`bt-announce=real`), displaying the AA side call card and resuming music cleanly after calls while `KswCallRelease` keeps the head unit's own Bluetooth out of the way.
  - AutoLink's built-in guard ensures a phone's MAC is never mistakenly saved into `bt-address`.

---

### Step 5 — Optional Advanced Boot Polish (Zero-Grid, Zero-Flicker Cold Boot)

> **Hardware Safety Warning:** Steps 5A–5C below modify boot media and optional RRO overlays on your head unit. They are **completely optional** — AutoLink works 100% without them. Always take and verify full backups first, and proceed at your own risk.

#### 5A. Custom Static Boot Logo (`0:00–0:11` Qualcomm `SPLASH!!` RLE24)
- **Back up the entire original splash partition first:**
  ```sh
  su 0 dd if=/dev/block/mmcblk0p18 of=/sdcard/splash_orig_backup.img bs=4096
  ```
  Pull `splash_orig_backup.img` to your PC and verify its SHA-256 before touching anything.
- **Never overwrite `0x0000..0x0FFF`** (the KSW partition header table).
- Render your `1920×720` static logo on **pure `#000000` pitch black**, encode to Qualcomm `SPLASH!!` **RLE24 BGR24** (`type = 1`) fitting cleanly within the active image slot (`0x1000..0xa2fff`), verify a **0-byte-diff round-trip decode** across all `1,382,400` pixels, write with `seek=1` (`bs=4096`), and read back to verify SHA-256.

#### 5B. Custom 3-Part Uncompressed `bootanimation.zip`
- Render native `1920×720 @ 25 fps` frames (native KSW rate for smooth Snapdragon 625 playback):
  - `part0`: Frame `0001.jpg` pixel-identical to your static splash logo (zero blink at handoff), blooming into your animation.
  - `part1`: Seamless `2π` loop while Android finishes early init.
  - `part2`: Settles cleanly and **fades all the way down to 100% pure `#000000` pitch black** on its final frame.
- Use exact Unix LF (`\n`) `desc.txt`:
  ```text
  1920 720 25
  c 1 0 part0
  c 0 0 part1
  c 1 0 part2
  ```
- Package with **100% true ZIP Method 0 (`STORE`, uncompressed)** and forward-slash paths.
- Push to **both** `/cache/bootanimation.zip` and `/mnt/vendor/persist/bootanimation.zip` (`chmod 644`), because KSW's `/init.rc` syncs `/cache/bootanimation.zip` on boot.

#### 5C. Reversible Pure-Black RRO Overlays (Eliminates the OEM Perspective Grid)
To replace KSW's `audi_dashboard_bg` perspective grid and Android's `FallbackHome` backdrop with pure `#000000` black **without ever modifying `/system/app/KswPLauncher`**:
- Build signed RRO overlay APKs targeting `com.wits.ksw` (covering **`drawable-mdpi-v4`**, **`drawable-hdpi-v4`**, and **`drawable-nodpi-v4`** for `audi_dashboard_bg`, since `KswPLauncher.apk` ships `drawable-hdpi-v4` which overrides `nodpi`-only overlays!) and `com.android.settings` (`FallbackHome`).
- **Critical Android 10 requirement:** Pack `resources.arsc` using **true ZIP Method 0 (`STORE`)** — note that .NET/PowerShell `CompressionLevel.NoCompression` writes DEFLATE stored blocks (method 8) which Android 10 rejects with `resources.arsc in APK ... is compressed`! Use a true Method 0 packer, 4-byte align with `zipalign -p -f 4`, sign with `apksigner`, install via `adb install -r`, and enable via `su 0 cmd overlay enable <pkg>`.

---

## 3. Customizing Vehicle Header Text, Colors & Local Launcher Icon

### Vehicle Header (`BMW X5` Showcase Default → Your Vehicle or `OPEN HU`)
1. Open [`app/src/main/res/values/strings_executive.xml`](../app/src/main/res/values/strings_executive.xml):
   ```xml
   <!-- Bold white primary text -->
   <string name="executive_brand_open">OPEN</string>
   <!-- Light accent-blue secondary text -->
   <string name="executive_brand_hu">HU</string>
   ```
   *(Examples: `BMW` / `X5`, `BMW` / `F30`, `AUDI` / `Q7`, `MB` / `AMG`, `OPEN` / `HU`.)*
2. Update the two matching assertions in [`app/src/test/java/com/andrerinas/openheadunit/executive/ExecutiveOptionAAndStartupTest.kt`](../app/src/test/java/com/andrerinas/openheadunit/executive/ExecutiveOptionAAndStartupTest.kt).
3. To tune the Obsidian / Coded Light-Blue / Warm-Tan palette, edit [`app/src/main/res/values/colors_executive.xml`](../app/src/main/res/values/colors_executive.xml).

### App Display Name & Android 10 Adaptive Launcher Icon
- **App Display Name:** Displays as **`AutoLink`** across all 26 locales (`app_name` and `title` in `app/src/main/res/values*/strings.xml`) while keeping package ID `com.andrerinas.headunitrevived` untouched so in-place upgrades never wipe settings.
- **Adaptive Launcher Icon:** Ships with the trademark-free **Precision Dial** (`PUB-4`) adaptive icon (`mipmap-anydpi-v26/ic_launcher.xml` + `#06080D` in `values/ic_launcher_background.xml` + lossless WebP icons across `mdpi`–`xxxhdpi`). If you want a personal vehicle marque icon on your own local build, replace `ic_launcher_foreground.webp`, `ic_launcher.webp`, `ic_launcher_round.webp`, and `ic_launcher_background.xml` locally (keep trademarked logos out of public forks).

---

## 4. Verification, Known Limits & License

- **Tests:** 870 test suites, **8,249 unit tests** (`0` failures, `0` errors, `2` skipped), 11 independent audit rounds plus car-test remediation rounds.
- **Confirmed in the Car (r2):** Qualcomm Snapdragon 625 (`msm8953`), AVIN KSW Android 10 (`v4.3.3`), `1920×720` — cold-boot auto-connect and 3/3 clean Android Auto reconnects (~2.8 s tap-to-connected, ~3.5 s to projecting), zero `gocsdk` restarts / connect timeouts / `written:-1` / crashes when `btSwitch` is on, clean `KswCallRelease` hands-free release during Android Auto, and zero GPS coordinates in `OPENHU` logs. Previously verified on r1: Option 2 factory OEM BT call card & music handoff, reverse-camera hold/return, and BMW iDrive rotary control.
- **Not Yet Confirmed in the Car on r2:** Live wireless CarPlay sessions and CarPlay ↔ Android Auto switching with an iPhone parked in the car, voice calls on both sides during an extended drive, unreachable-phone 20 s timeout handling, `"Unit Bluetooth is off"` tile message, ignition off/on short-stop and deep-sleep cycles, live CarPlay night mode, separate CarPlay FPS setting, return to live CarPlay from driver tiles, and iDrive highlight auto-hide.
- **Known Limits:**
  - **Do not use "Check for updates" in the app.** It still checks the original Open Headunit project, and that APK cannot be installed over AutoLink. Get updates from this repository's Releases page only.
  - **"Report an issue" in the app** also opens the original project's page. Please do not report AutoLink problems there.
  - On units with a ZBT Bluetooth module, a tap may do nothing after a session while the phone is still connected to the module. Reconnect the phone's Bluetooth.
  - With the SurfaceView screen setting, the picture may need a few seconds to come back after reversing or a call. The default setting is not affected.
  - Android 10's system lockstep (`WindowManager` waits for `BootAnimation` exit before running `unlockUserKey: 0`) leaves an unavoidable ~4–6 s cold-boot unlock window on Snapdragon 625 between animation fade-out and the Executive Driver Screen; this is a hardware/OS floor when preserving `com.wits.ksw` as the OEM launcher.
  - Newer KSW units (Snapdragon 662 / 680, Android 11–13) are untested.
- **License:** **GNU Affero General Public License v3.0 (AGPL-3.0)** — see [`LICENSE`](../LICENSE) and [`COPYRIGHT_MICHAEL_REID_GPLv3AFFERO.txt`](../COPYRIGHT_MICHAEL_REID_GPLv3AFFERO.txt). Upstream attribution: André Rinas ([andreknieriem/open-headunit](https://github.com/andreknieriem/open-headunit)) and Michael A. Reid.
