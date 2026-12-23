# Open Headunit — KSW Native CarPlay & Executive Multi-Driver Edition

This branch builds on [andreknieriem/open-headunit](https://github.com/andreknieriem/open-headunit) (AGPL-3.0, originally based on Michael A. Reid's HeadUnit for Android Auto) with full native wireless Apple CarPlay support on Qualcomm Snapdragon KSW Android head units, a multi-driver Executive Launcher, OEM Bluetooth call-safety & audio handoff, reverse-camera protection, and zero-flicker boot optimization.

---

## Key Capabilities in This Baseline

- **Native Wireless CarPlay + Android Auto on KSW Head Units**
  - Shared `/dev/socket/zj_bt_socket` ownership and Wi-Fi Direct P2P group sharing (5 GHz single-channel coexistence).
  - Native AirPlay / CarPlay audio & video pipeline with MFi authentication (`0x11`), hardware H.264 decode, and clean exit teardown.
  - Strict cross-protocol isolation so background Android Auto callbacks (`KswCallBack`) never tear down or hijack an active CarPlay launch or session.
- **Executive Multi-Driver Launcher (Feature-Gated)**
  - Supports up to 8 driver profiles (Android Auto or CarPlay), custom avatars, per-driver Bluetooth anchoring, and 5 connection modes (`Last Connected`, `Preferred with Fallback`, `Preferred Only`, `Ask on Boot`, `Manual`).
  - Full BMW iDrive rotary knob navigation & focus rings, enlarged 12-hour clock (`h:mm a`), and authentic Android Auto / CarPlay badges.
  - Reversible feature gate: turning **Executive Multi-Driver Launcher** OFF restores the classic Open Headunit `HomeFragment` 100%.
- **Fail-Closed Native Bluetooth Call Safety & OEM Bluetooth Handoff**
  - Fail-closed call-state gating via `wits_pms` + vendor Bluetooth status: **zero** UART dial/release commands (`AT#CC` / `AT#CD` / `AT#DA` / `AT#SE`) are ever written when a call is active, unknown, or stale.
  - Supports both **Option 1** (keep calls on phone / omit head-unit BT announcement when `Audio Sink = OFF` and `Keep Calls on Phone = ON`, guarding against ever saving or announcing a phone's MAC) and **Option 2** (configure your vehicle's factory OEM Bluetooth MAC in `bt-address` so Android Auto displays in-car call controls while routing calls & media cleanly through your factory vehicle Bluetooth).
- **KSW Hardware Safety & Boot Polish**
  - Reverse-camera hold (`KswReverse` / `ReverseCameraHold`) protects the OEM backup camera view during boot and active projection.
  - Keeps `com.wits.ksw` intact as the operational OEM HOME launcher.
  - Direct-Boot-aware `BootCompleteReceiver` (`LOCKED_BOOT_COMPLETED` + dynamic `ACTION_USER_UNLOCKED` handoff) with boot-loop protection and duplicate-raise suppression.
  - Lazy cold-start initialization, off-Main USB enumeration, pitch-black `splash_background.xml`, and clean fade-in (pair with **Extreme Dark** app theme for zero-flash transitions).

---

## Customizing the Executive Launcher Header (BMW X5 Showcase Default)

This baseline ships with **`BMW` `X5`** in the top-left header of the Executive Driver Screen as a ready-to-see showcase example. If you drive a different vehicle (or want a generic header like **`OPEN` `HU`**), you can customize it in under 30 seconds:

1. Open [`app/src/main/res/values/strings_executive.xml`](../app/src/main/res/values/strings_executive.xml) and edit the two brand strings:
   ```xml
   <!-- Bold white primary text -->
   <string name="executive_brand_open">OPEN</string>
   <!-- Light accent-blue secondary text -->
   <string name="executive_brand_hu">HU</string>
   ```
   *(Examples: `BMW` / `X5`, `BMW` / `F30`, `AUDI` / `Q7`, `OPEN` / `HU`.)*
2. Update the two corresponding string assertions in [`app/src/test/java/com/andrerinas/openheadunit/executive/ExecutiveOptionAAndStartupTest.kt`](../app/src/test/java/com/andrerinas/openheadunit/executive/ExecutiveOptionAAndStartupTest.kt) (`assertEquals("BMW", primary.text.toString())` and `assertEquals("X5", accent.text.toString())`) to match your chosen strings.
3. Rebuild and verify:
   ```powershell
   .\gradlew.bat :app:testGithubDebugUnitTest
   .\gradlew.bat :app:assembleGithubDebug
   ```

To customize the Executive color palette (Obsidian dark background, coded light-blue accent, warm-tan active borders), edit [`app/src/main/res/values/colors_executive.xml`](../app/src/main/res/values/colors_executive.xml).

### Customizing the App Display Name & Launcher Icon

- **App Display Name:** This edition displays as **`AutoLink`** in the Android app drawer while keeping the upstream package ID (`com.andrerinas.headunitrevived`) unchanged so existing installs update cleanly in place via `adb install -r` without losing settings or driver profiles. To change the display label, edit `app_name` and `title` in `app/src/main/res/values*/strings.xml`.
- **Android 10 Adaptive Launcher Icon:** The public repository ships with a trademark-free dark-obsidian Precision Dial adaptive icon (`mipmap-anydpi-v26/ic_launcher.xml` + `#06080D` background in `values/ic_launcher_background.xml` + lossless WebP assets across `mipmap-mdpi` through `mipmap-xxxhdpi`). If you want to use your own vehicle's marque icon on a personal local build, replace `ic_launcher_foreground.webp`, `ic_launcher.webp`, `ic_launcher_round.webp`, and `ic_launcher_background.xml` locally without pushing trademarked artwork to a public fork.

---

## Optional: Zero-Flicker Custom Boot Sequence on KSW (Qualcomm MSM8953 / Snapdragon 625)

If you want to pair this APK with your own custom vehicle boot logo and animation on a `1920x720` KSW unit (without modifying `/system/app/KswPLauncher` or replacing the OEM launcher):

1. **App Settings:**
   - Enable **Executive Multi-Driver Launcher** and **Auto-start on boot**.
   - Set **App Theme** to **Extreme Dark** (`app-theme = 3`) so the Activity window background behind the Executive fade-in is pure `#000000` black (eliminating any background gradient flash).
2. **Custom Boot Logo (`splash` partition, e.g., `mmcblk0p18`):**
   - Always back up the full original partition image first (`dd if=/dev/block/mmcblk0p18 of=...`) and never touch the KSW partition header table (`0x0000..0x0FFF`).
   - Encode a `1920x720` image on pure `#000000` black in Qualcomm `SPLASH!!` RLE24 BGR24 format (`type=1`) sized within the active image slot, and verify a 0-byte-diff round-trip decode before writing.
3. **Custom `bootanimation.zip`:**
   - Render `1920x720 @ 25 fps` frames with `part0` Frame 1 pixel-identical to your static splash logo, `part1` as a seamless loop, and `part2` fading cleanly down to pure `#000000` black:
     ```text
     1920 720 25
     c 1 0 part0
     c 0 0 part1
     c 1 0 part2
     ```
   - Package as **100% uncompressed ZIP Method 0 (`STORE`)** with Unix LF line endings in `desc.txt` and forward-slash paths.
   - Install to **both** `/cache/bootanimation.zip` and `/mnt/vendor/persist/bootanimation.zip` (`chmod 644`) so `init.rc` keeps them in sync across reboots.
4. **Reversible Pure-Black RRO Overlays (Optional, Eliminates OEM Boot Grid):**
   - To replace KSW's default `audi_dashboard_bg` and Android's `FallbackHome` background with pure `#000000` black without touching `/system`, build signed RRO overlay APKs covering `drawable-mdpi-v4`, `drawable-hdpi-v4`, and `drawable-nodpi-v4`.
   - **Important for Android 10:** Pack `resources.arsc` using true **ZIP Method 0 (`STORE`)** (uncompressed) and 4-byte align with `zipalign -p -f 4` before signing with `apksigner`.

---

## Building & Testing

Requires JDK 17 and Android SDK (`JAVA_HOME` and `ANDROID_HOME` configured):

```powershell
# Run full unit test suite
.\gradlew.bat :app:testGithubDebugUnitTest

# Build debug APK
.\gradlew.bat :app:assembleGithubDebug
```

Built APK output:
`app/build/outputs/apk/github/debug/com.andrerinas.headunitrevived_4.2.1_debug.apk`

---

## License & Upstream Attribution

This project is licensed under the **GNU Affero General Public License v3.0 (AGPL-3.0)** — see [`LICENSE`](../LICENSE) and [`COPYRIGHT_MICHAEL_REID_GPLv3AFFERO.txt`](../COPYRIGHT_MICHAEL_REID_GPLv3AFFERO.txt). All credit for Open Headunit belongs to André Rinas ([andreknieriem/open-headunit](https://github.com/andreknieriem/open-headunit)) and original HeadUnit author Michael A. Reid.
