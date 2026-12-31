# Changelog

## v1.3.H9 — Redesigned Kenwood + Pioneer Hardware Update Icon (2026-12-29)
- **Authentic Kenwood eXcelon + Pioneer DMH Update Icon (`1.3.H9-CarStereo` & `1.3.H9-Standard`, `versionCode 39`, tag `v1.3.H9`):**
  - Replaced the generic glossy blue rounded-square Update icon with a pure floating machined **brushed-aluminum dual-sweep ring** featuring CNC tangent-aligned arrowheads (matching the exact brushed-silver mass and finish of the Pioneer Settings gear) and a solid **Kenwood/Pioneer instrument-blue** firmware download arrow & load tray in the center (zero per-frame heap allocations, zero glow spam).
  - Removed the orange corner dot from the icon itself so the single crisp solid amber-orange indicator appears **only beside the `Update ●` label**.

## vHL8 — Move Video-Only Live Wallpaper Controls to `Settings → Display` (2026-12-29)
- **Moved `// Live Wallpaper (Video)` to `Settings → Display` (`HL8-CarStereo` & `HL8-Standard`, `versionCode 38`, tag `vHL8`):**
  - Relocated all Live Wallpaper controls out of `Settings → General` into `Settings → Display` directly beneath `Custom Gallery Wallpaper` and above `Display & System` — keeping `General` clean and spacious with zero scroll across all car screens (`1024x600` to `2400x1080`).
- **Removed `Source` Selector (Video-Only Mode):**
  - Removed the `Source` (`Shader` / `Video`) button so Live Wallpaper exclusively uses user-selected Video (`360p`–`4K` & `Original` Fast-Path via `SurfaceView`).
  - Tapping the **`Live Wallpaper`** switch when no video has been chosen yet immediately opens the Video File Picker; once optimized/remuxed, playback starts automatically.

## vHL7 — Flexible 360p–4K & Original Fast-Path Live Wallpaper + MediaCodecList Hardware Capability Guard (2026-12-29)
- **Version Update (`HL7-CarStereo` & `HL7-Standard`, `versionCode 37`, tag `vHL7`):**
  - Updated versionName to `HL7` across build scripts, OTA manifest, About screen, and Rust/Java defaults (`minSdk 25` / Android 7.1+ through Android 16).
- **Hardware Video Decoder Detection (`WallpaperProfileManager` + `MediaCodecList`):**
  - Queries real hardware H.264 (`video/avc`) & H.265 (`video/hevc`) decoders via `MediaCodecList(REGULAR_CODECS)` + `VideoCapabilities.isSizeSupported()` (API 29+ `isHardwareAccelerated()`; API 25–28 software-codec filter).
  - Auto-selects optimal recommended video resolution: `360p` on Low-RAM (`<= 1200MB`), `720p` on Standard (`2–3GB`), and `1080p` on `4GB+` devices (capped by hardware decode limit), displaying live Hardware Status (`RAM Profile | Max HW Decode`) in General Settings.
- **Flexible Video Wallpaper (`360p` – `4K 2160p` + `Original` Lossless Fast-Path):**
  - Added 7 selectable Video Resolution presets in **Settings → General**: **`Auto`**, **`Original`**, **`360p`**, **`480p`**, **`720p`**, **`1080p`**, **`4K (2160p)`** (persisted in `car_launcher.cfg` + `SharedPreferences`).
  - **Strict No-Upscaling:** Never upscales videos above their native source dimensions.
  - **Instant Fast-Path for `Original` (or target == source):** Strips audio via `MediaExtractor → MediaMuxer` with ZERO video re-encoding on compatible H.264/HEVC streams, preserving 100% original quality.
  - **Hardware Safety Warning Dialog:** Warns before processing high-res (`1080p`/`4K`/high-res `Original`) videos exceeding hardware decode capability or Low-RAM limits, offering one-tap **Auto-Downscale** to max safe resolution or **Proceed Anyway**.
  - **Adaptive H.264 Profile/Level:** Uses Baseline L3.1 (`<= 720p`), Main L4.0 (`1080p`), and High L5.1 (`4K`) with automatic vendor OMX fallback.

## vHL6 — Ultra-Lightweight In-App Live Wallpaper (OpenGL ES 2.0 Shader + Hardware MediaCodec Video) (2026-12-29)
- **Version Update (`HL6-CarStereo` & `HL6-Standard`, `versionCode 36`, tag `vHL6`):**
  - Updated versionName to `HL6` across build scripts, OTA manifest, About screen, and Rust/Java defaults (`minSdk 25` / Android 7.1+ through Android 16).
- **Zero-Waste In-App Background Layer (`LiveWallpaperHost` inside `MainActivity`, zero `WallpaperService`):**
  - Bottom-most hardware background layer behind a transparent `LauncherView`, completely detached when OFF (0% CPU/GPU, 0 VRAM).
  - Strict lifecycle management: pauses rendering immediately in `onPause()`, Display Blackout, and ACC OFF / Screen OFF; destroys GL context and releases `MediaPlayer` in `onStop()` on Low-RAM (`<= 1200MB`) head units and restores cleanly in `onResume()`.
  - Low-memory failsafe (`onTrimMemory(TRIM_MEMORY_RUNNING_CRITICAL)`): immediately stops Live Wallpaper and falls back to the cached static first-frame JPEG / static launcher wallpaper to prevent LMK crashes.
- **Auto-Detect Hardware RAM Profile (`WallpaperProfileManager`):**
  - **Low-RAM (`<= 1200MB` or `isLowRamDevice()`):** defaults to `30 FPS`, `0.25x` GL resolution scale, `RGB_565` (`5-6-5-0`), `640x360` (360p) @ `24fps` `~900kbps` H.264 Baseline Profile, aggressive `onStop()` teardown.
  - **Standard (`> 1200MB`):** defaults to `60 FPS`, `0.50x` GL resolution scale, `RGB_888` (`8-8-8-0`), `1280x720` (720p) @ `30fps` `~2.5Mbps` H.264.
- **Two Live Wallpaper Modes + Smooth 30/60 FPS Controller:**
  - **Mode A (`ProceduralShaderWallpaperView` + `ChoreographerFpsController`):** Zero-allocation OpenGL ES 2.0 dark Pioneer automotive speed-wave fragment shader with `SurfaceHolder.setFixedSize()` scaling and `RENDERMODE_WHEN_DIRTY` paced strictly by `Choreographer.FrameCallback` (`30` / `60 FPS`).
  - **Mode B (`VideoWallpaperOptimizer` + `VideoWallpaperView`):** Zero-FFmpeg hardware `MediaCodec` + `MediaExtractor` + `MediaMuxer` + EGL14 Surface-to-Surface transcoder (strips audio 100%, scales 360p/720p H.264, auto-trims >30s with warning, extracts & caches first-frame JPEG thumbnail behind a hardware `SurfaceView` — never `TextureView` — with seamless muted looping and zero black-screen flicker).
- **General Settings (`Settings → General`) Live Wallpaper Section:**
  - Added Master `Live Wallpaper` ON/OFF switch, `Source` selector (`Shader` / `Video`), `Video` file picker + live optimization progress dialog, `FPS` selector (`30 FPS` / `60 FPS`), and right-aligned Auto-Optimize RAM Profile badge (`Low-RAM · 360p` / `Standard · 720p`).

## v1.3.5 H5 — Auto Check Update Toggle (General Settings) & Zero-Body 60s HEAD OTA Probe (2026-12-29)
- **User-Controllable `Auto Check Update` Switch in `Settings → General` (BOTH Editions — `1.3.5 H5-CarStereo` & `1.3.5 H5-Standard`, `versionCode 35`):**
  - Added a dedicated **`Auto Check Update`** ON/OFF toggle card right in `Settings → General` (`Automation & Apps` row alongside `Auto-Open DSP` and `Auto-Open Map`), persisted atomically in `car_launcher.cfg` (`auto_check_ota=1|0`, default ON) and restored on Factory Reset.
  - Turning OFF immediately cancels all periodic OTA timers (0 network bytes, 0% CPU); turning ON triggers an instant zero-body check.
- **Lowest-Resource Automatic Update Detection (Zero-Body `HEAD` Redirect Probe Every 60 Seconds):**
  - Replaced periodic full JSON downloads with a single no-redirect HTTPS **`HEAD`** probe against `.../releases/latest/download/ota.json` with `Cache-Control: no-cache, no-store, max-age=0` + `Pragma: no-cache`.
  - GitHub returns `302 Found` with `Location: .../releases/download/<tag>/ota.json` (~350 bytes total, ZERO response body, ZERO JSON download/parsing, `< 0.01%` CPU, ~21 KB/hour while foregrounded).
  - Whenever a new release tag is published, it downloads `ota.json` directly from the resolved `Location` URL within `≤ 60s` (or `+1.5s` on launch/resume/network/ACC wake), immediately flips the Home Dock `Settings` icon to **`Update ●`** (glossy blue Update icon + orange circle) with a Home toast, and **stops polling completely (`0 bytes / 0% CPU`)** once detected or whenever paused, screen OFF, display blackout, or ACC OFF.

## v1.3.5 H4 — Cleaner EQ Header: Tap Selected EQ App Logo Directly (2026-12-29)
- **Removed `Open DSP / EQ` Button on Page 2 (BOTH Editions — `1.3.5 H4-CarStereo` & `1.3.5 H4-Standard`, `versionCode 34`):**
  - Replaced the right-hand `Open DSP / EQ` text button with a crisp smoked-glass tappable **DSP/EQ App Logo** on the left side of the Page 2 EQ header (`eq_launch_btn`), leaving only **`EQ: ON / OFF`** and **`Select App`** on the right for a cleaner, more spacious header.

## v1.3.5 H3 — Truly Automatic Home Dock `Update ●` Auto-Detection (2026-12-29)
- **Instant & Periodic Automatic OTA Detection (BOTH Editions — `1.3.5 H3-CarStereo` & `1.3.5 H3-Standard`, `versionCode 33`):**
  - Fixed `GitHubOtaUpdater` so the Settings dock icon automatically transforms into **`Update ●`** without requiring a manual "Check Update" tap: forces an unthrottled live check (`+2s`) on cold start / post-upgrade / Wi-Fi connect / screen wake, re-polls silently every **3 minutes** while foregrounded (0% background/sleep CPU), disables HTTP response caching (`setUseCaches(false)` + `Cache-Control: no-cache`), uses modern `NetworkCapabilities` internet detection, and persists pending `AVAILABLE` update state across restarts.
  - Fixed `LauncherView.syncFromRust()` to kick the toast fade animation (`fState[5] > 0`) when background OTA notifies of a new release on an idle Home screen.

## v1.3.5 H2 — 0 dB Headroom & Peak Limiter + 40ms Audio Frame Buffer Tuning (2026-12-29)
- **Full-Loudness Bass Boost (0.0 dB Headroom + 0.0 dB Peak Limiter, BOTH Editions — `1.3.5 H2-CarStereo` & `1.3.5 H2-Standard`, `versionCode 32`):**
  - Removed the aggressive negative preamp attenuation cut in `Api28EqHelper` (and API 25–27 legacy `Equalizer`) so increasing **Bass Boost** (now up to `+6.0 dB` smooth low-shelf across `50Hz–200Hz`) or EQ bands NEVER lowers overall song/vocal loudness.
  - Tuned the stereo-linked `DynamicsProcessing.Limiter` to **`threshold = 0.0 dB`**, `ratio = 20:1`, `attack = 5.0 ms`, `release = 160 ms`, `postGain = 0.0 dB` — preserving 100% loudness below `0 dBFS` while smoothly clamping only float32 peaks crossing `0 dBFS`.
- **40ms Audio Buffer / STFT Frame Delay (`setPreferredFrameDuration(40.0f)`, fallback `20.0f` -> default):**
  - Expanded the `DynamicsProcessing` STFT audio buffer window 4× (from AOSP's default `10ms` / ~86–100 Hz coarse bins to `40ms` / ~25 Hz fine bins), eliminating hollow, phase-smeared, blurry timbre ("เสียงพร่าๆ โปร่งๆ") and delivering tighter, punchier low-end and focused vocals on both Car Stereo and Standard Android devices.

## v1.3.5 H1 — Display & System Reorganization + Home Dock Update Notification Icon (2026-12-29)
- **Moved `// Display & System` to `Settings → Display` (BOTH Editions — `1.3.5 H1-CarStereo` & `1.3.5 H1-Standard`, `versionCode 31`):**
  - Relocated all 8 `Display & System` tiles (`Edit Home Dock`, `Refresh Weather`, `Clock`, `Temp`, `Set Default Home`, `Media Access`, `Android Settings`, `Reset Home Dock`) out of the `General` overview tab into `Settings → Display` right beneath `Appearance & Wallpaper` and `Custom Gallery Wallpaper`, leaving `General` cleaner with taller touch targets.
- **Dynamic Home Dock Update Notification (`Update ●`):**
  - Whenever a GitHub OTA update is available (`AVAILABLE`, `DOWNLOADING`, or `READY_TO_INSTALL`), the Home Dock `Settings` slot automatically transforms its icon from the silver gear into a glossy blue Pioneer **Update** icon (with circular OTA update arrows, download glyph & orange notification badge) and changes its label from `Settings` to **`Update` followed by a glowing orange circle (`●`)** — plus an orange dot on the `System` Settings tab.
  - Shortened silent OTA auto-check interval from 24 hours to 30 minutes and triggered automatic check on network connect (`+4s`) and startup/resume (`+6s`).

## v1.3.5 — Clip-Safe Audio Engine, EQ ON/OFF Toggle, Universal DSP Detection & Persistent Car Stereo Phone Status (2026-12-29)
- **Zero-Touch DSP Protection & Explicit EQ ON/OFF Toggle (BOTH Editions — `1.3.5-CarStereo` & `1.3.5-Standard`, `versionCode 30`):**
  - Built-in 13-band Equalizer now defaults to **OFF** (`eq_enabled = false`, `bass_boost = 0`, `virtualizer = 0`) and NEVER instantiates or attaches global session-0 AudioEffects (`DynamicsProcessing`, `Equalizer`, `BassBoost`, `Virtualizer`, or `LoudnessEnhancer` at `0..100%` volume) while OFF — eliminating DSP frequency-curve drop and double-EQ over-sound on launch across all hardware & software DSPs.
  - Added prominent **EQ: ON / EQ: OFF** toggle controls both on **Page 2 (13-Band EQ header)** (with clear bypass visual indicator) and inside **Settings → Audio (`Built-in Equalizer`)**. Toggling OFF immediately disables and releases all session-0 AudioEffects for 100% bit-transparent native DSP passthrough.
- **Anti-Distortion Clip-Safe EQ for Q11, TQ9 & All Android Car Head Units (Car Stereo + API 28+ / API 25-27):**
  - Fixed stereo `channelCount = 2` (was mono `1`) in `Api28EqHelper`, added **automatic dynamic negative preamp headroom compensation** (`-maxPositiveDb - 2.5 dB` Car Stereo / `-1.0 dB` Standard), folded Bass Boost cleanly into low-frequency Post-EQ bands (`50Hz–200Hz`) to eliminate buggy Android HAL `BassBoost(0, 0)` crackling on Q11/TQ9/Allwinner/Unisoc/MTK head units, tuned the soft mastering limiter (`-2.0 dB` Car Stereo, `8:1`), lazily attaches/caps `Virtualizer` only when `> 0`, and added **subtractive anti-clipping normalization** (`maxBand <= 0 dB`) for Android 7.1–8.1 legacy `Equalizer`.
- **Universal Hardware & Software DSP Auto-Detector (`DspDetector`, BOTH Editions):**
  - Automatically detects Car Head-Unit Hardware/MCU DSP chips & OEM platforms (Q11, TQ9, AKM AK7604/AK7738, ROHM BD37xxx/BU32107, ST TDA7719/TDA7419, FYT/SYU, Topway TS10/TS18, NWD, XYAuto, Microntek/HCT, QF, Jancar, KSW), Android vendor `AudioEffect` DSPs (Dolby Atmos, DTS:X, Dirac, Samsung SoundAlive, HONOR/Huawei Histen, Xiaomi Mi Sound, OReality, Sony DSEE, ASUS AudioWizard, Harman/Kardon, B&O, Waves, Arkamys), and dedicated DSP apps (Wavelet, ViPER4Android, JamesDSP, Poweramp EQ) while ignoring generic stock AOSP effects/MusicFX.
  - Strictly conditional UI: displays the detected DSP card in **Settings → Audio** (with `Active · Bypass` / `Active · Dual EQ` status + tap-to-open) and **`Audio DSP:`** row in **Settings → About** ONLY when a DSP is detected; hides completely when no DSP is present.
- **Persistent Connected Phone Status Across Bluetooth Audio & Streaming Apps (Car Stereo Edition ONLY):**
  - Fixed `CarStereoBridge` & `SystemBridge` so switching playback from Bluetooth Audio to local head-unit streaming apps (Spotify, YouTube Music, JOOX, etc.) never clears connected phone name, battery %, or cellular signal: stopped `*.bt.music` `state=0`, `ACTION_A2DP_RELEASE`, `ACTION_A2DP_SINK_CONN` disconnect, and `BluetoothA2dp` disconnect from wiping HFP/Phone-Bridge phone state, kept live `PhoneBridgeReceiver` telemetry active across media switches (`120s` TTL), and added a low-power `15s` active-foreground BT keepalive refresh.

## v1.3.4.h8 — Car Stereo Only: Live BT Diagnostics in Settings → Bluetooth (2026-12-28)
- **Live Head-Unit BT Probe (`1.3.4.h8-CarStereo`, `versionCode 29` only):** Added a zero-allocation smoked-glass **BT Diagnostics** panel inside Settings → `Bluetooth` (Car Stereo edition only) displaying live raw responses from `com.bt.bc03` (`TX #38 getConnectDevice`, `TX #16 getRemoteDeviceName`, `TX #31` paired cache, `TX #10/#20` local BT info), `Settings.System`/`Global` BT keys, `getprop` BT/NWD properties, Android `BluetoothAdapter` bonded/sink devices, `AudioManager` BT routes, `CarNotificationListener` BT notifications, and installed BT packages so head-unit quirks (such as LEXIA K2401 returning `Nobody`/MAC) can be diagnosed in one screenshot.
- **Standard Android (`1.3.4.h6-Standard`, `versionCode 27`) & Phone Bridge (`1.3.0-CarStereo`, `versionCode 16`) unchanged.**

## v1.3.4.h7 — Car Stereo Only Hotfix: Direct Head-Unit Bluetooth Device Name (2026-12-28)
- **Zero-Companion Direct Head-Unit BT Name (`1.3.4.h7-CarStereo`, `versionCode 28` only):** Reads the connected phone's real name directly from the car stereo's built-in Bluetooth app/service without needing the separate Phone Bridge companion app:
  - Added wire-compatible `com.bt.BTDevice` Parcelable (`6/7/8`-field BC03 firmware safe) + `<queries>` for `com.bt.bc03` / `com.nwd.android.phone` / `com.nwd.bt.music`.
  - Hardened `CarStereoBridge.bindNwdBtService()` with explicit `com.bt.bc03/.BTService` + package-scoped fallback and automatic retry; added `TX_BT_GET_LOCAL_NAME` (`#10`) guard (never shows head unit's own BT name) and `TX_BT_GET_PAIR_RECORDS` (`#31`) + `ACTION_GET_PAIR_DEVICE_RECORD` / `ACTION_BT_DEVICE_FOUND` / `ACTION_BT_CONNECTING` / `ACTION_SET_BT_DEVICE` MAC→name resolution.
  - Added colon-free 12-hex MAC (`AABBCCDDEEFF`) lookup for `BTFeature.getRemoteDeviceName` (`#16`), NUL-byte sanitization, non-destructive name preservation while connected, delayed post-connect retries (`+500ms/+1800ms/+4000ms`), and `onLauncherResume()` refresh.
  - Added `AudioManager.getDevices(OUTPUTS|INPUTS)`, `BluetoothDevice.getAlias()`, `LE_AUDIO`/`GATT` & `ACL_CONNECTED` name resolution to Car Stereo `SystemBridge`, expanded OEM `Settings` (`System`/`Global`/`Secure`) + `SystemProperties` + read-only OEM BT `ContentProvider` probing, and multi-package smart OEM BT notification parsing in `CarNotificationListener`.
- **Standard Android (`1.3.4.h6-Standard`, `versionCode 27`) & Phone Bridge (`1.3.0-CarStereo`, `versionCode 16`) unchanged:** Only Android Car Stereo installs receive this OTA update.

## v1.3.4.h6 — Hotfix: Larger Tap-Friendly Gallery Wallpaper Buttons (2026-12-28)
- **Bigger `+ Gallery` Pill on `General` Tab (~3.5x Touch Area):** Doubled the height (`33px` on `600p`, `40px` on `720p`, `62px` on `1080p`, `70px` on `1200p`) and widened the `+ Gallery` button to `~25%` of pane width with larger photo icon, bold auto-fitted text, brighter cyan-glass rim, and optically centered `Appearance & Wallpaper` header — zero scroll and zero overlap across all resolutions.
- **Taller `Custom Gallery Wallpaper` Card on `Display` Tab:** Increased the full-width Gallery card height (`row_h * 1.42`) for effortless single-thumb tapping (`1.3.4.h6-CarStereo` & `1.3.4.h6-Standard`, `versionCode 27`).

## v1.3.4.h5 — Hotfix: Fix Reset All Dialog UI & Add Author Credits in About (2026-12-27)
- **Fixed Factory-Reset Dialog Button Misalignment (`rTmp4` Clobber Bug):** Resolved the UI bug in `LauncherView.drawResetConfirmDialog` where `drawRefreshCircleIcon` overwrote the shared `rTmp4` scratch rectangle before computing `btnY`, causing the `Cancel` and `Reset` buttons to render overlapping the top warning icon instead of aligning with the lower action band and Rust touch hitboxes.
- **Proportional Modal Scaling & Background-Scroll Lock:** Updated `reset_dialog_rect()` / `reset_dialog_buttons()` (Rust + Java 1:1 mirror) to scale proportionally across all resolutions (`1024x600` to `2400x1080`) with auto-fitted description text, smooth anti-aliased scrim, background scroll blocking while the modal is open, and automatic state cleanup when leaving Settings.
- **Author & Source Code Credits in `About`:** Added a clean smoked-glass credits section inside Settings → `About` displaying **`Created & Maintained by aos2458`** and **`Source Code: github.com/aos2458/launcher-driver-os`** (`1.3.4.h5-CarStereo` & `1.3.4.h5-Standard`, `versionCode 26`).

## v1.3.4.h4 — Hotfix: Settings `Close` Button & Factory-Reset Confirmation Dialog (2026-12-27)
- **Header `Close` Pill:** Replaced the top-right `Reset All` button inside the Settings header with a **`Close`** button (`✕ Close`) that closes Settings cleanly.
- **`Reset All` Moved to `System` Tab:** Relocated `Reset All Settings (Factory Reset)` into Settings → `System` as a full-width danger row.
- **Factory-Reset Confirmation Modal:** Tapping `Reset All` now opens a clear confirmation dialog (`Reset All Settings?`) explaining what will be restored to factory defaults, with explicit **`Cancel`** and **`Reset`** buttons. Pressing Back, tapping `Cancel`, or tapping outside closes the dialog without making changes (`1.3.4.h4-CarStereo` & `1.3.4.h4-Standard`, `versionCode 25`).

## v1.3.4.h3 — Hotfix: Gallery Wallpaper Auto-Fit & Quick `+ Gallery` Button (2026-12-27)
- **Quick `+ Gallery` Pill on General Tab:** Added a compact smoked-glass **`+ Gallery`** button right on the `Appearance & Wallpaper` header in Settings → `General` (glows cyan as `Gallery ✓` when active), alongside the full `Custom Gallery Wallpaper` card in `Display`.
- **Auto EXIF Rotation + Distortion-Free `CENTER_CROP`:** Enhanced `SystemBridge.importWallpaperUri` to preserve exact screen aspect ratio (no longer squishing `2400x1080` or `2000x1200` down to `16:9`), apply `ExifInterface` orientation rotation/flip, crop with bilinear `FILTER_BITMAP_FLAG`, save atomically (`custom_bg.jpg.tmp` -> `custom_bg.jpg`), and render `bgBitmap` via zero-allocation `CENTER_CROP` inside `LauncherView.onDraw` so custom wallpapers always fit any screen cleanly.
- **OEM Head Unit Picker Fallbacks:** Added `FLAG_GRANT_READ_URI_PERMISSION` + `ACTION_PICK` fallback for head units without DocumentsUI (`1.3.4.h3-CarStereo` & `1.3.4.h3-Standard`, `versionCode 24`).

## v1.3.4.h2 — Hotfix: Home Widget-Matched Settings Border (2026-12-27)
- **Exact Home Widget Outer Frame:** Replaced Settings shell outer aura, top cyan lens flare, blue left-rim accents, and corner blue glows with the exact `drawSmokedGlass(canvas, rTmp, sh * 0.036f, heroFullGlassGrad, 0x34FFFFFF)` border and corner radius used by the Home launcher widgets (`1.3.4.h2-CarStereo` & `1.3.4.h2-Standard`, `versionCode 23`).

## v1.3.4.h — Hotfix: Transparent Smoked-Glass Settings UI (2026-12-27)
- **Widget-Matched Transparency:** Converted the redesigned v1.3.4 Settings shell, category rail, cards, theme frames, amber highlight card, danger card, dividers, and OTA bar from opaque dark navy fills to true translucent Pioneer smoked glass (`0x22FFFFFF` -> `0x12070B12` shell, `0x1EFFFFFF` -> `0x16070B12` tiles, `0x32FFFFFF` / `0x38FFFFFF` glass rims) so the active wallpaper shines clearly right through Settings just like the Home widgets.
- **Unified Hotfix OTA (`versionCode 22`):** Updated both `1.3.4.h-CarStereo` and `1.3.4.h-Standard` together.

## v1.3.4 — Redesigned Sapphire Glass Settings UI (All Editions: Car Stereo + Standard Android) (2026-12-27)

### Redesigned Settings Cockpit (`LauncherView` + `rust-core`)
- **Sapphire Smoked-Glass Cockpit Shell:** Settings now opens cleanly inside the main cockpit viewport while keeping the top header (`Wi-Fi`, `Driver-os`, Date/Clock), left hardware rail, and bottom pagination bar (`1/3`) visible and interactive, complete with an unclipped top-center cyan optical lens flare and luminous glass borders.
- **7 Working Category Tabs:** Added the left category sidebar (`General`, `Display`, `Audio`, `Bluetooth`, `Car`, `System`, `About`) with custom crisp vector icons; `General` displays the complete redesigned overview without scrolling across every car screen (`1024x600` to `2400x1080`), while each secondary tab offers focused controls (including Custom Gallery Wallpaper inside `Display` and live Edition/Version info inside `About`).
- **6 Procedural Wallpapers + New `Galaxy` Theme:** Added native Rust procedural `BgMode::Galaxy` violet-magenta cosmic aurora wallpaper (both `RGBA_8888` and `RGB_565`) alongside pre-baked silky aurora & fine 2x2 carbon preview thumbnails (`Pure Black`, `Pioneer Glass`, `Carbon`, `Crimson`, `Emerald`, `Galaxy`) with glowing cyan selection border + checkmark badges and 6 matching tint swatch pills (`OLED Black`, `Midnight`, `Gunmetal`, `Burgundy`, `Forest`, `Indigo`).
- **Automation, Quick Launch & Highlight Cards:** Added speedometer/map-pin icons with luminous blue ON/OFF switches, 5-card app bar (`DSP / EQ`, `Wavelet` quick launch, 4-color `Map App`, green `Phone App`, and warm-amber highlight card for `Over Vol` on Standard Edition / `13-Band EQ` on Car Stereo Edition), full iconized `Display & System` 4x2 grid with crimson `Reset Home Dock`, safe 2-tap `Reset All` confirmation button, and redesigned glowing `Software Update (GitHub OTA)` bar.
- **Unified OTA Update (v1.3.4, code 21):** Updated BOTH **Car Stereo Edition (`1.3.4-CarStereo`)** and **Standard Android Edition (`1.3.4-Standard`)** together so all existing v1.3.x installations receive the redesign via GitHub OTA automatically.

## v1.2-car-stereo — Android Car Stereo Edition (2026-12-27)

### Android Car Stereo Hardware Bridge (`CarStereoBridge`)
- **Universal MCU + AudioManager Volume Engine (NWD K2401/K4811 + All Head Units):** Fixed unresponsive Volume `+`/`-` when Android `STREAM_MUSIC` is locked at max (such as NWD K2401/K4811) by binding `com.nwd.setting.service.SettingService` (`AUDIO_VOLUME=14`) via zero-dependency Binder IPC, observing `Settings.System` `"mcu_system_volume"` / `"mcu_max_volume"`, sending stock 9-byte NWD MCU key frames (`com.nwd.action.EMU_RECEIVER_MCU_PROTOCAL`), removing the `MainActivity.onKeyDown` volume key hijack, and adding `isVolumeFixed()` + `dispatchMediaKeyEvent` + OEM MCU broadcast support across FYT/SYU, Topway TS, XYAuto, Microntek/HCT, QF, and KSW.
- **Native Car Stereo Bluetooth Audio in Media Player:** Bound `com.bt.ACTION_START_SERVICE` (`com.bt.BTFeature` + `BTPIMCallback`) and listened to `com.bt.ACTION_A2DP_*` / `ACTION_BT_MUSIC_*` / `ACTION_AVRCP_MUSIC_ID3` + AOSP Car `A2DP_SINK`/`AVRCP_CONTROLLER` so DriveOS's Media Player directly displays live Bluetooth Audio track/artist/progress, claims the MCU Bluetooth audio source (`APP_ID_BT_MUSIC=15`) + unmutes + controls Play/Pause/Prev/Next natively, and opens the head unit's Bluetooth Audio app (`com.nwd.bt.music`, `com.syu.btmusic`, etc.) cleanly on tap.
- **Live Newly-Installed App Discovery in App Grid:** Registered `LauncherApps.Callback` + `ACTION_PACKAGE_CHANGED` with delayed re-scan, refreshed installed apps on launcher resume and when opening App Drawer / App Picker, and queried `LauncherApps.getActivityList`, `CATEGORY_LAUNCHER (MATCH_ALL)`, and `CATEGORY_LEANBACK_LAUNCHER` so newly installed apps appear immediately in the launcher grid.
- **Car Stereo Location & Weather Sync:** Fixed 50-minute lockout after offline cold boot (`lastWeatherFetchMs` now updates only after HTTP 200 success, with a 12s retry guard and instant auto-sync via `ConnectivityManager.NetworkCallback` when Wi-Fi/4G connects); added IP-Geolocation fallback (`get.geojs.io` -> `ip-api.com`) for indoors/non-GMS units, HTTP reverse-geocode fallback (`api.bigdatacloud.net`) when `Geocoder` is missing, and transparent HTTPS->HTTP TLS fallback (`usesCleartextTraffic="true"`) for Android 7.1-9 CA stores.
- **Native Car Stereo Bluetooth Phone, Telemetry, Call Log & BT Music:** Auto-detects 26+ OEM head-unit BT Phone & BT Music apps (`com.syu.bt`, `com.ts.bt`, `com.tw.bt`, `com.xyauto.bt`, `com.autochips.bluetooth`, `com.microntek.bluetooth`, `com.goodocom.gocsdk`, `com.hct.bt`, etc.) and adds a **Car BT** selector in **Settings -> Automation & Apps**. Queries Car Head-Unit Sink profiles (`HEADSET_CLIENT=16` with reflective `getCurrentAgEvents` phone battery & cellular signal bars, `A2DP_SINK=11`, `AVRCP_CONTROLLER=12`), OEM BT/Music broadcasts, `Settings.System/Global`, `SystemProperties`, OEM BT notifications, and OEM call-log ContentProviders; routes BT card, Quick Dial, and Phone dock taps directly to the head unit's native Car BT Phone app.

### UI & Polish (Included since initial v1.2)
- **Live Top-Left Wi-Fi Signal Indicator:** Real-time head-unit Wi-Fi signal icon in the top-left corner that opens Wi-Fi Settings on tap.
- **Classic 2010-2018 Weather Widget:** Redesigned with static zero-CPU dimensional glossy 3D weather icons on 100% transparent smoked glass and full auto-fit typography so long weather descriptions and city names never clip.
- **Media & EQ Polish:** Auto-fit media title/artist/album text, unified single **Save** button for `Custom 1`/`Custom 2` EQ presets, redesigned Settings overlay matching the current smoked-glass UI, and moved **Change Map App** off Page 3 into Settings so **Launch Map** spans full width.
- **Tests & CI:** Expanded Rust core unit test suite to `21/21` passing tests; CI builds signed 4-ABI 16 KB page-aligned `DriveOS-Launcher-CarStereo-v1.2-android7.1+.apk` (`versionName 1.2-CarStereo`).

## v1.2 (2026-12-26)

### UI & Layout
- **Brand Identity:** Replaced the header wordmark with the custom metallic silver-and-blue **Driver-os** emblem (`drawable-nodpi/brand_logo.png`) aligned flush-left above the media deck without colliding with the centered Volume OSD or clock.
- **Decluttered Cockpit Proportions:** Aligned card ratios, smoked-glass borders, and 7-slot dock icons; removed redundant top-left exit icon, top-right 6-dot menu, duplicate right-column clock card, and Bluetooth card phone button; moved header clock flush far-right and expanded the Weather widget upward.
- **Full-Height Page 3 Navigation Widget:** Removed the bottom dock on Page 3 and expanded the GPS Speedometer, compass heading, coordinates, and Map controls to fill the viewport cleanly.
- **Proportional App Drawer & App Picker Grid:** Replaced fixed raw-pixel row caps with resolution-independent math (`~3.15` visible rows, auto `4-7` balanced smoked-glass columns) so app tiles stay comfortable to tap across every car display (`1024x600` to `2400x1080`).
- **Moved Auto Toggles to Settings:** Removed `Auto: ON/OFF` buttons from Page 2 (EQ/DSP) and Page 3 (Map) so auto-launch behavior is managed cleanly inside Settings.

### Media Player
- **Universal Multi-App Now Playing:** Tracks active song title, artist, album, live progress, and cover art across all Android media apps (`MediaSessionManager` + `CarNotificationListener` artwork fallback + OEM media broadcasts).
- **Interactive Seek / Replay Bar & Timestamps:** Tap or drag the progress bar to seek or replay to `0:00` via `TransportControls.seekTo`, with zero-allocation elapsed (left) and total duration (right) timestamps.
- **Smart Idle State:** Automatically hides the seek bar and timestamps and disables seek touch capture when no seekable track is active, allowing smooth horizontal page swipes over the card.
- **Album-Art-Only App Launch:** Restricted opening the active music app strictly to tapping the album cover area so taps on song text or near transport buttons never jump out of the launcher.

### Audio & 13-Band Graphic EQ
- **13-Band Graphic EQ (`50Hz` - `16kHz`):** Upgraded from 5 bands to 13 exact automotive frequencies (`50Hz`, `80Hz`, `125Hz`, `200Hz`, `315Hz`, `630Hz`, `1kHz`, `1.6kHz`, `2.5kHz`, `4kHz`, `6.3kHz`, `10kHz`, `16kHz`) with single-finger curve drawing.
- **2 Saveable Custom Presets:** Added `Custom 1` and `Custom 2` preset pills alongside `Save C1` / `Save C2` buttons (plus long-press save on preset pills), persisting all 13 bands, Bass Boost, and Surround atomically in `car_launcher.cfg`.
- **True 13-Band Android DSP:** Added `Api28EqHelper` (`DynamicsProcessing` 13-band Post-EQ + soft anti-clipping limiter for Android 9-16) with automatic log-frequency `Equalizer` interpolation fallback for Android 7.1-8.1.

### Hardware & Automotive Controls
- **Screen Off (Display Blackout):** Replaced the top left-rail mic icon with a Power/Screen Off button (`⏻`) that blacks out the screen cleanly and wakes on tap without triggering underlying widgets.
- **Recent Apps Button:** Repurposed the second left-rail icon (overlapping cards) to trigger Android's native Recent Apps switcher via zero-overhead `CarAccessibilityService` (`GLOBAL_ACTION_RECENTS`).
- **ACC / Screen-Aware Weather Sync:** Syncs weather automatically on startup/ACC ON/Screen ON and every 50 minutes, and halts sync immediately on ACC OFF, Screen OFF, Shutdown, or Display Blackout.

### Build & CI
- Added GitHub Actions CI (`.github/workflows/build-apk.yml`) running Rust unit tests (`15/15`) and building signed 4-ABI (`armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`), 16 KB page-aligned APKs (`versionCode 12`, `versionName 1.2`).
