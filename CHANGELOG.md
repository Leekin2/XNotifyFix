# Changelog

## v1.6.9 (versionCode: 25)
### Changes
- Apps go back to sleep about 15 seconds after a notification instead of staying awake
- Fixed a ringtone that could keep playing after the app silenced it
- Notification permissions you turned off are no longer turned back on
- Lighter startup, more reliable after system updates
- Saving in the WebUI and uninstalling are more reliable

Flash over your current version and reboot.

### Türkçe
- Uygulamalar bildirimden sonra uyanık kalmıyor, yaklaşık 15 saniyede tekrar uyuyor
- Uygulama sustursa da çalmaya devam edebilen zil sesi düzeltildi
- Kapattığınız bildirim izinleri artık kendiliğinden açılmıyor
- Açılış hafifledi, sistem güncellemelerinden sonra daha sağlam
- WebUI'da kaydetme ve modülü kaldırma daha sağlam

Mevcut sürümün üzerine kurup telefonu yeniden başlatın.

## v1.6.8 (versionCode: 24)
### Fixed
- Empty app list in the WebUI
- Pressing Save in v1.6.7 could erase your selected apps
- A stuck background command that could cause heating and battery drain

Flash over your current version and reboot. If your selected apps are gone, select them again and press Save.

### Türkçe
- WebUI'da uygulama listesinin boş görünmesi düzeltildi
- v1.6.7'de Kaydet'e basınca seçili uygulamaların silinebilmesi düzeltildi
- Isınmaya ve hızlı pil tüketimine yol açabilen, arka planda takılı kalan bir komut düzeltildi

Mevcut sürümün üzerine kurup telefonu yeniden başlatın. Seçtiğiniz uygulamalar silinmişse yeniden seçip Kaydet'e basın.

## v1.6.7 (versionCode: 23)
### Highlights
- **Clean HyperOS 4.0 China PowerKeeper Auto-Disarm**: On fresh China ROMs (such as HyperOS 4.0 `OS4.0.5.0.XOACNXM.D02`) where PowerKeeper has not created a `gms_control` row yet (`No result found.`), XNotifyFix now recognizes the active China default, backs it up safely, disarms it automatically on boot (`gms_control=false`), and keeps WebUI switches unlocked instead of getting stuck on `Unknown`.
- **Android 15–17 & HyperOS 4.0 / 4.1 Patcher Hardening**: Capped DEX writing at safe `dex\n040\0` (API 34) for API 35+ system JARs, fixed 4-byte DEX alignment on devices booting with pre-1980 (`1970`) RTC clocks, replaced full-method register checks with exact backward-CFG reachability (`DexUtils.isRegisterUnmodifiedBefore`) so VoIP FullScreenIntent (Vector 18) and Running Compatibility (Vector 17) patch cleanly alongside D8 post-site register reuse, and hardened MIUI 14 try-block and multi-DEX patching.
- **Metamodule & Bootloop Protection**: Fixed `meta-overlayfs` staging so `/system_ext` and `/product` never shadow system-as-root symlinks, strengthened NoMount (`disabled` flag + case-insensitive v2.4 detection), Mountify, and Hybrid Mount detection, and added F2FS atomic `fsync` barriers and `>1 MB` JAR integrity checks before mounting.

### Fixed
- **Direct Boot Battery & Dual Apps**: Removed repeated `content` binder calls while the screen is still locked during Direct Boot, and added Dual Apps (`User 999`) backup and restore for GMS AppOps and PowerKeeper settings.
- **Sound Backup, Channel Sync & Clean Uninstall**: Prevented failed `settings` queries or empty backup files from wiping stock sound settings, fixed notification channel sync corrupting channel IDs containing `:`, fixed Android Toybox `tr` stripping literal hyphens from `patch_report.json` / `fcm_stats.json`, and hardened `uninstall.sh` / `restore-on-boot.sh` against Direct Boot and third-party AOT mounts.
- **GMS Whitelist & Honest Diagnostics**: Ensured GMS/GSF are never blocked in Whitelist mode, fixed `FileObserver` config reload and 1-arg `XNF_DUMP_STATS` fail-closed guards, and fixed diagnostics checking cgroup/Greezer state before querying GMS (including `ip6tables` firewall checks).
- **WebUI, 8-Language i18n & CI/Tests**: Fixed cold-start translation fallback, status cache poisoning, rapid toggle race conditions, clipboard copy fallback, narrow-screen layout and hidden toast overlap, keyboard focus accessibility, 8-language translation consistency, `test-user-jars.yml` `curl` argument order + SSRF protection, `build.sh` Windows/space-path compatibility, and replaced tautological Java/shell tests with real assertions.

## v1.6.6 (versionCode: 22)
### Highlights
- **NoMount v2.4.0 Compatibility & 2-Stage Metamodule Fallback**: Proactively switches XNotifyFix to in-memory stealth mount (with full `r-xp` system-trusted AOT) on NoMount v2.4.0 (`versionCode=875`) while keeping `skip_mount` intact so NoMount continues serving all other modules without bootloops. If any future metamodule update fails on Boot 1, Boot 2 automatically falls back to stealth mount using a version-scoped bypass (preserving AOT cache and never disabling XNotifyFix) and automatically re-enables delegation once the metamodule is updated or rolled back.
- **HyperOS 4.0 & 4.1 (Android 17) Verification & Stronger Push Delivery**: Expanded `FcmWakeFilter` and `AlarmManager` (Vector 19) coverage for GMS/GSF heartbeats, MCS reconnects, and C2DM delivery/registration flows; verified on both HyperOS 4.0.6 and HyperOS 4.1 (`OS4.0.100.1.XEOCNXM`).

### Fixed
- **Verified SELinux Labeling Before Delegation**: Enforces `0755/0644`, `0:0`, and `u:object_r:system_file:s0` via `/system/bin/chcon` (avoiding BusyBox `ASH_STANDALONE=1` quirks) and fails closed to stealth mount if `ls -dZ` verification does not confirm `system_file`.
- **Anti-Mute on Update (Vector 7) & Unimportant Notifications**: Made Vector 7 `FLAG_INSISTENT`-aware and wired Unimportant Notifications protection directly to MiuiSystemUI's `NotificationProvider` (`setFoldImportance` / `user_fold`) with atomic stock backup and clean restoration.
- **Uninstall, Restore & OTA Re-Patch Hardening**: Hardened `restore-on-boot.sh`, `uninstall.sh`, `repatch.sh`, and `service.sh` against Android `content` exit-0 errors, uppercase `NULL` settings, missing trailing newlines, mid-refresh stock-stash failures, partial AOT rollbacks, and `meta-overlayfs` dual-directory / symlink layouts.
- **WebUI & CGI Polish**: Improved filter chips (`Selected` / `Unselected` / `Unfolded`, Notification `Off`/`On`), accurate status badges, accessibility labels, safer error/timeout handling, and full 8-language i18n parity.

## v1.6.5 (versionCode: 21)
### Highlights
- **True Native AOT (`r-xp`) for `system_server` (Android 13–17)**: Compiled `services.odex`, `miui-services.odex`, downstream system-server components, and matching `.art` app images are now delivered through system-trusted `/system/.../oat/<isa>/` paths (via metamodule overlay or RAM-budgeted stealth bind-mount fallback) instead of `/data/dalvik-cache`, enabling real executable native code (`r-xp`), surviving ART cleanups, eliminating `(deleted)` cache loss, and saving ~115 MB of `/data` storage.

### Fixed
- **HyperOS 4 / Android 17 Anti-Mute on Update (Vector 7)**: Hooked directly at the `clearSoundLocked` / `clearVibrateLocked` gates so updates no longer mute alerts and `anti_mute_saved` counts accurately.
- **15s Freeze Grace & Runtime Efficiency**: Fixed `:persistent` process matching for GMS, added a fast-path timestamp check to eliminate idle lock/CPU overhead, streamlined `FileObserver` events (`MOVED_FROM`, `IN_Q_OVERFLOW`), enforced real `callingUid` validation on `XNF_DUMP_STATS`, and guarded all injected hooks cleanly.
- **Dual Apps (`User 999`) & Greezer Handling**: Fixed comma-separated multi-user UID parsing across boot/service/restore scripts, corrected `cmd greezer thuid` arguments, and verified live per-UID cgroup/Greezer state for both User 0 and User 999.
- **Honest Diagnostics & WebUI Stability**: Removed all false-positive green states (role-deduplicated `r-xp` AOT check, real `patch_report.json` vector states including honest `SKIP` for V21 on HyperOS 4, strict `repatch_status`, stopped-app status, and `gms_wall` checks), fixed Toybox `tr` stripping hyphens from logs, added dynamic WebUI action timeouts, and fixed Turkish locale (`LC_ALL=C` + dotted `İ`) issues.
- **Boot, F2FS & OTA Safety**: Added `fsync` + atomic writes and NUL-byte self-healing for `stock_settings.conf`, moved boot-attempt counting and AOT deployment after JAR validation, tightened rollback/uninstall cleanup, capped `dex2oat` threads (`-j4` + `nice -n 10`), and reduced patcher memory usage during linkage verification.

## v1.6.4 (versionCode: 20)
### Added
- **HyperOS / Miuix WebUI Redesign**: Clean, emoji-free HyperOS-inspired interface with monochrome icons, an instant **Light / OLED Dark** theme toggle, and a collapsible **Installed Apps** panel.
- **Diagnostics & Logs Modal + Push Wake Tester**: On-demand health check (live framework status, ART AOT vs JIT odex check, metamodule & conflicts, GMS MCS socket, PowerKeeper firewall, Doze/Greezer, Dual Apps), `patch_report.json` hook vector checklist, zero-overhead live hook counters (`/data/system/fcm_stats.json` via `XNF_DUMP_STATS`), interactive per-app **Push Wake Tester**, scrollable `repatch.log` viewer, and 1-tap diagnostic report copy.
- **15s Post-Wake Freeze Grace (`WAKE_GRACE`)**: Zero-timer, zero-wakelock 15-second shield right after an allowed C2DM push (Vector 9 `AurogonFilterManager.filter` → `FcmWakeFilter.shouldShieldFromFreeze`) so apps finish displaying notifications before Greezer re-freezes them, with 0 idle battery drain.
- **Unimportant Notifications Protection (Vector 21, `UNFOLD_NOTIF` / `UNFOLD_PKG`)**: Optional `Off` / `Selected Apps` / `All Apps` policy and per-app button to keep apps out of China ROM's silent "Unimportant notifications" folder (`FcmWakeFilter.shouldPreventFold` + best-effort `setFold`).
- **FCM Token Renewal Support (`c2dm.intent.REGISTRATION`)**: V1 and V2 now allow `com.google.android.c2dm.intent.REGISTRATION` alongside `RECEIVE` under the active wake mode so stopped apps never miss token renewals.
- **Dual Apps (`User 999`) Support**: `list_active_users`, `notif_scan_all`, `notif_set` (`999:<pkg>`), WebUI App Notifications card (`Dual` badge), and `action.sh` now inspect and manage cloned Dual Apps alongside User 0.
- **Full Profile Backup & Restore + UI Controls**: Single-JSON **Backup All** / **Restore All** (`export_profile` / `import_profile`), **Discard** button on the floating Save Bar, `Kept` and `FSI` app filter chips, and **Force Re-Sync** on the Channel Sync card.
- **KernelSU v2 `meta-overlayfs` Support & `patch_report.json`**: Added `meta-overlayfs` metamodule delegation and per-vector `patch_report.json` output on install and OTA re-patch.

### Changed
- **Zero-Allocation `FcmWakeFilter` Snapshot & Backoff**: Consolidated config state into an immutable `ConfigSnapshot` with `Locale.ROOT` case normalization, `FileObserver` `ATTRIB`/`IN_IGNORED` handling, and exponential retry backoff on read errors.
- **Unified PowerKeeper Disarm**: Consolidated `disarm_powerkeeper_gms` into `module/common.sh` (`com.google.android.gms` → `noRestrict`, `com.android.vending` → `miuiAuto`) and removed duplicate disarm calls from `boot_sync` / `run_channel_sync`.
- **8-Language i18n Parity**: Completed all translations across EN, TR, RU, ZH, PT, JA, HI, and BN (100% key, placeholder, and HTML tag parity, emoji-free).

### Fixed
- **AOT Cache SELinux Poisoning (Critical)**: `archive_aot_cache` now copies instead of hardlinking `/data/dalvik-cache` inodes into `$MODDIR/cache` (preventing KernelSU's `adb_data_file` relabel from poisoning live dalvik-cache artifacts and forcing `system_server` into JIT), and `restore_aot_cache` always enforces `0644` / `0:0` / `dalvikcache_data_file` even on existing files. Also fixed `archive_aot_cache` `shift 2` bug and `compile_aot_cache` `IFS=:` breaking downstream/standalone `dex2oat` arguments.
- **Bytecode Patcher & Liveness Safety**: Fixed `op.name` → `op.name()` in `Hyperos3A16CnServicesPatcher` register liveness analysis (`isRegisterDeadAt` / `isWideOpReg`), TryBlock handler seeding, Vector 5 `resReg != pkgReg` guard, Vector 7 `INVOKE_STATIC_RANGE` post-move hook, Vector 14 `getSbn()` null check, MIUI 14 `ownLocals` & register resolution, source DEX `Opcodes` preservation, 64K spill across all patchers, and `LinkageVerifier` wide-register / frame-underflow / 64K proto checks.
- **WebUI Security, Concurrency & State**: Fixed XSS vectors via `escapeHtml()` and event delegation (removed inline `onclick`/`onchange`), scoped `setMode()` slider selector, added atomic `acquire_file_lock` around `fcm_wake.conf` writes, fixed `import_profile` GNU BRE `\|` regex and partial-profile preservation, enforced UID guard (`0`/`1000`/`2000`) on `XNF_DUMP_STATS`, fixed `gms_mcs` live-state parsing, aligned module card notification counts to User 0, and silenced mutating `content`/`settings` stdout to prevent JSON corruption.
- **OTA Re-Patch, Boot-Loop Guard & Uninstall**: Required `is_fingerprint_match` before stock-stash fallback in `repatch.sh`, atomic `mkdir` locking, `boot_attempts` increment only after fingerprint/jar checks, bounded `restore-on-boot.sh` retries (max 3 boots) with full sound backup restoration and `/data/system/fcm_*` cleanup.
- **CI & Release Pipeline Hardening**: Fixed shell expression injection in `test-user-jars.yml`, added `unit-tests` gate, tag/version match check, `permissions: contents: read`, `concurrency` groups, `.sha256` release asset generation before `update.json` commit, and region/branch filtering in `fetch_rom_jars.py`.

### Tests
- Added `PatcherUnitTest.java` (covering `FcmWakeFilter`, `REGISTRATION`, 15s `WAKE_GRACE`, `UNFOLD_NOTIF`, live counters/stats dump, `LinkageVerifier`, and `AlignedJarRepacker`) and `module_helpers_test.sh` (covering shell helpers, Dual Apps, metamodule detection, diagnostics, CGI endpoints, 8-language i18n parity, `bash -n`, LF endings, and `node --check`).
- Expanded `PatcherIntegrationTest.java` with full `version.json` parsing, stock-aware `LinkageVerifier`, `patch_report.json` validation, and semantic checks for V5, V7, V8 non-regression, V9, V14, V20, V21, and `isGmsApp`.

## v1.6.3 (versionCode: 19)
### Added
- **App notifications card** (WebUI): many China ROM installs leave the notification permission (`POST_NOTIFICATIONS`) off for sideloaded apps, so FCM messages arrive but nothing is shown. The card shows how many third-party apps have notifications on and off, turns them all on in one tap, or one by one from a folded list. It makes the same change as the app's own settings switch. System apps are never touched, and nothing is applied on its own at boot.
- **Action button**: lists the apps with notifications off.
- **Module card counts**: the module description starts with "🔔 N on · 🔕 N off" (Turkish on Turkish systems), refreshed after boot, on the action button and after every change.
## v1.6.2 (versionCode: 18)
### Added
- **Hybrid Mount support**: Hybrid Mount overlays whole `/system/framework` and `/system_ext/framework` directories for other modules, which buried the module's own single-file bind mount, so the patch never reached system_server (WebUI "Live framework: stock"). The framework is now handed to Hybrid Mount through `system/`, like mountify and NoMount, unless its `config.toml` sets this module to `ignore`.
- **Metamodule detection**: the active metamodule is read from `/data/adb/metamodule` or, when that link is missing, from an enabled module whose `module.prop` has `metamodule=1/true`.
- **Conflict warning**: other enabled modules that also ship `services.jar` / `miui-services.jar` (e.g. DisableApkVerification) are listed at install, in `repatch.log` and on the WebUI ROM card; only one copy can be on top.
- **Logs**: every successful delegation or self-mount is logged with file sizes, and after boot `service.sh` records whether the live jars are really patched.

### Fixed
- **OTA re-patch skipped the ART verifier**: the installer verifies the patched jars with dex2oat before they can boot, but the automatic re-patch after a firmware update did not, although that is exactly when a changed signature can break a hook. It now runs the same check and stays on stock framework when ART rejects the jars.
- **Uninstall deleted unrelated compiled files**: the dalvik-cache cleanup matched any name containing "services" (e.g. GoogleServicesFramework); it now removes only the framework artifacts this module compiles.
- **WebUI "Patch active"** compared only the firmware fingerprint. The ROM card now reports **NOT APPLIED** when the firmware matches but the live framework is stock (or only partly patched), and "Live framework" checks both jars.

## v1.6.1 (versionCode: 17, not released)
### Added
- **NoMount support**: when [NoMount](https://github.com/maxsteeel/nomount) is the active metamodule, the patched `services.jar` / `miui-services.jar` are staged under the module's `system/` tree and NoMount redirects them in the VFS (no bind mount, no overlay), the same delegation path already used for mountify. The firmware (OTA) guard still runs first; NoMount's safe mode falls back to the in-memory mount. The installer reports when NoMount is detected.

## v1.6 (versionCode: 16) - XNotifyFix
First release as **XNotifyFix**, continuing biplobsd/fcm_notification_fix (same module id, installs as an update).

### Added
- **Keep notifications on clear (Vector 20)**: hooks `ProcessManagerService.isForceStopEnable`. China ROMs force-stop every app without auto-start when it is cleared from Recents (OneKeyClean, SwipeUpClean) and always on AutoIdleKill, and a force-stop deletes all of the app's notifications. Kept apps are only killed instead, as on Global ROMs. WebUI card with Off / Selected Apps / All Apps and a per-app bell button (`KEEP_NOTIF=`, `KEEP_PKG=`).
- **Automatic boot-loop guard**: `post-fs-data.sh` counts boots that never reach `sys.boot_completed`; after two, the next boot is stock and the module disables itself.

### Fixed
- **Ported ROM installs** (upstream #25, #28): the linkage check rejected duplicate class definitions that already exist in the stock jars. Only duplicates created by the patch are rejected now. A C2DM auto-start gate the ROM already forced open counts as Vector 4 passed.
- **Vector 1 false PASS**: reported success even when `broadcastIntentLockedTraced` was not hooked.
- **Unthrottle alerts** (`UNTHROTTLE_ALERT`): the old preamble returned "not muted" before every check, so allowed apps also broke through Do Not Disturb, only-alert-once updates and silent posts. Now only the `isAlertRateLimited` verdict is filtered.
- **Grouped alerts switch** had no hook behind it since v1.4. It now wraps `suppressAlertingDueToGrouping`, under a new key `GROUP_ALERT_BYPASS` that is off by default, so upgrading changes nothing until it is switched on.
- **Register safety**: `playSound` and `GreezeManagerService.isAllowBroadcast` hooks resolve their registers and check parameter types from the signature, and skip a changed signature instead of risking an ART VerifyError at boot.
- **Recommended preset**: no longer matches unrelated packages through short fragments (`im`, `line`, `sip`, `.gm`).

## v1.5 (versionCode: 6)
### Added
- **Conditional FSI button**: WebUI conditionally displays the VoIP / lockscreen button only for apps requesting `USE_FULL_SCREEN_INTENT`. (#27)

### Changed
- **Dumpsys optimization**: Combined package stopped state and FSI capability checks into a single `dumpsys package` pass. (#27)
- **FSI AppOps scope**: Dropped `10008 OP_AUTO_START` from FSI grants and removed boot-time re-granting. (#23)
- **WebUI FSI info**: Explicitly displays granted and restored permissions in FSI tooltips and toasts across 8 languages. (#23)
- **PowerKeeper policy**: Set Google Play Store (`com.android.vending`) to `miuiAuto` to eliminate background network loops. (#24)
- **CI Android SDK**: Switched workflow to request `platform-tools` instead of the retired `tools` package. (#26)

### Fixed
- **AOT cache survival**: Archive compiled artifacts under `$MODDIR/cache` and restore on boot to survive ART nightly cleanup. (#26)
- **FSI AppOps restoration**: Save prior AppOps modes on grant and restore them on removal instead of forcing `ignore`, with UID fallback. (#23)
- **CPU & refresh rate**: Reverted Vector 8 to preserve native China ROM CPU throttling and 120Hz dynamic refresh rate scaling. (#24)
- **Lock-free config monitoring**: Converted `FcmWakeFilter` to zero-I/O in-memory cache with `FileObserver` inotify events, eliminating lock contention. (#24)
- **Native AOT compilation**: Passed `--boot-image` and `-Xbootclasspath` to `dex2oat` in `common.sh` to prevent JIT fallbacks. (#24)
- **Bytecode patcher stability**: Fixed Vector 9 continue reason for GMS and prevented register clobbering in Vector 14 `playSound`. (#24)
- **Config parser**: Fixed empty-list guard operator precedence in `format_fsi_packages_json`. (#23)

### Tests
- Added automated unit tests for AOT cache survival (`aot_cache_survival_test.sh`) and FSI AppOps state machine (`fsi_appops_test.sh`). (#23, #26)

## v1.4 (versionCode: 5)
### Added
- **Per-App VoIP Full-Screen Intent (FSI) Lockscreen Control**:
  - Granular `FSI_PKG=` allowlist in `FcmWakeFilter` — FSI bypass is now strict opt-in per package instead of following the global wake filter.
  - WebUI phone-call button per app with glowing active state, draft tracking, and toasts; `exec` grants/revokes `USE_FULL_SCREEN_INTENT` + MIUI AppOps `10008`/`10020`/`10021`.
  - `service.sh` re-applies FSI AppOps on boot; `uninstall.sh` + `restore-on-boot.sh` revoke/reset them to stock (`default`/`ignore`).
  - i18n for FSI hints/toasts across all 8 languages (EN, RU, PT, HI, TR, JA, ZH, BN).
- **PowerKeeper GMS Firewall Persist Toggle**:
  - New WebUI "Apply on Boot" switch persisted in `/data/system/fcm_pk_boot.conf`.
  - Boot disarm retries at 0/5/15s with CN-region gating, backup ensure, and resilient iptables flush; cleaned up on uninstall.

### Fixed
- **v1.3 Bootloop — SELinux Relabel**: Removed `restorecon -F` that stripped `system_file` from patched jars (broke OverlayFS/metamodule mounts with `ClassLoaderContext classpath size mismatch` → `ClassNotFoundException: SystemServer`).
- **v1.3 Boot Stall — AOT Cache Scope**: Dalvik-cache purge/commit scoped to `/data/dalvik-cache` only; never touches `/data/misc/apexdata/com.android.art/dalvik-cache` (avoids forced odrefresh full rebuild + mountify anti-bootloop disable). Same scoping in `post-fs-data.sh` and `uninstall.sh`.
- **Signature-Safe Patcher Vectors 17/18**: Derive parameter registers via `DexUtils.paramRegister()` / `lastParamIndex()` / `paramTypeIs()` instead of hardcoded `registerCount - N`; skip-with-warning on unexpected signatures. Fixes wide-param (`long`/`double`) mis-patch that passed linkage checks but ART rejects at boot.
- **Fail-Closed Install Verifier**: New `verify_patched_jars()` runs `dex2oat --compiler-filter=verify --abort-on-hard-verifier-error` over patched jars during install and aborts leaving stock untouched on failure. Returns `2` when dex2oat is absent (plain notice, no false pass). Fixed `errexit` swallowing of test/verifier status in `customize.sh` and `run_ci_tests.sh`.
- **FSI Safety**: Fixed-string membership (`grep -Fqx`) for package checks; `sFsiPackageSet` cleared on missing-config and `Throwable` fallback paths.

### Improved & Testing
- Shared `resolve_dex2oat()` / `resolve_isa()` helpers for AOT + verifier paths.
- CI: direct OTA URL support + HyperOS 4 matrix entry (Xiaomi Pad 8 Pro `piano`, `OS4.0.0.37.XPYCNXM`, SDK 37); new `DexUtilsRegisterTest` (wide-param arithmetic) and extended `PatcherIntegrationTest`; artifact retention reduced to 3 days.

## v1.3 (versionCode: 4)
- **Anonymous Stealth Mount**: Switched to in-memory tmpfs mounts to bypass root detection (Duck Detector), with Mountify metamodule delegation.
- **Notification Sound Anti-Mute**: Patched `NotificationAttentionHelper` to prevent suppression of rapid and group alerts, with granular channel controls.
- **PowerKeeper Firewall Disarm**: Disarmed PowerKeeper GMS firewall by default to prevent silent background push drops.
- **Full Classpath AOT Compilation**: Native `dex2oat` compilation for full `system_server` classpath with generation-based cache invalidation.
- **64K Spill Guard & Linkage Verifier**: Dynamic DEX carrier synthesis and bytecode linkage checks to prevent method limit overflow.
- **Composite Firmware Fingerprint**: Multi-partition OTA guard and subversion tracking to safely boot stock framework on updates.
- **WebUI & Extended Languages**: Added Sound Anti-Mute controls, faster `window.ksu` bridge, and translations for PT, HI, TR, JA, ZH, and BN.
- **Safe Uninstallation**: Added `uninstall.sh` to restore stock system configurations and cleanly unmount stealth layers.

## v1.2 (versionCode: 3)
### Added
- **Pluggable Modular Patcher Strategy Architecture**:
  - Refactored core patcher into a modular, extensible strategy architecture (`PatcherStrategy`, `PatchResult`, `DexUtils`).
  - Added support for **MIUI 14 Global (Android 13 / SDK 33)** with dedicated bytecode injection vectors (`Miui14A13GlobalServicesPatcher`, `Miui14A13GlobalMiuiServicesPatcher`).
  - Dynamic ROM profile and strategy auto-resolution based on system properties (`--sdk`, `--os`, `--region`) and bytecode heuristics.
- **OTA Firmware Guard & Automatic Background Re-Patching**:
  - **Firmware Fingerprint Guard**: `post-fs-data.sh` compares `rom.fingerprint` against `ro.build.version.incremental` on boot. Automatically sets `skip_mount` on mismatch to prevent bootloops and boot safely on stock framework.
  - **Automatic Post-OTA Re-patch Engine**: Autonomous background service (`repatch.sh` & `common.sh`) detects post-OTA transitions, re-patches unmounted stock framework jars, updates stock backups & fingerprints, purges dalvik-cache, and posts a user notification to reboot.
  - Retains patch engine inside installed module (`tools/patcher`) for zero-PC self-healing after OTA system updates.
  - Robust interrupted-run handling with stale lock cleanup and safe fallback.
- **Native Ahead-Of-Time (AOT) Compilation (`dex2oat`)**:
  - Pre-compiles patched `system_server` jars during installation / re-patch using native `dex2oat` with `speed` compiler filter.
  - Eliminates first-boot JIT compilation latency, prevents dalvik-cache inconsistencies, and falls back gracefully to single-boot cache purge if dex2oat is unavailable.
- **Multi-Language WebUI (i18n)**:
  - Bilingual English and Russian interface with on-demand runtime loading from external JSON dictionaries (`webroot/lang/*.json`).
  - Dropdown language selector `<select>` with automatic system language detection (`navigator.language`) and `localStorage` persistence.
- **WebUI Patch State & OTA Management Card**:
  - Real-time status display for live framework state (Patched / Stock) via direct bytecode inspection (OverlayFS metamodule compatible).
  - Displays current ROM build vs patched fingerprint and module mount status.
  - Manual **"Re-patch now"** trigger and instant reboot button upon re-patch completion.
- **Centralized Patcher Execution Runtime**:
  - Unified patcher runner (`module/tools/patcher`) supporting standalone execution with transparent fallback to Android `app_process`.
  - Dynamic multi-path staging and discovery for `miui-services.jar` supporting `/system/framework`, `/system_ext/framework`, and `/system/system_ext/framework`.
- **CI Integration & Automated Multi-ROM Testing**:
  - Multi-ROM automated test matrix in GitHub Actions with real payload-extracted stock jar fixtures and transactional validation (`PatcherIntegrationTest.java`).
  - Dynamic ROM fetching & partition extraction toolchain (`tests/fetch_rom_jars.py`, `tests/run_ci_tests.sh`, `tests/rom_matrix.json`).

### Improved & Fixed
- **Lock-Free High-Performance `FcmWakeFilter`**:
  - Switched filter sets to immutable collections (`Collections.unmodifiableSet`) with atomic reference swaps, eliminating `synchronized` lock contention in high-frequency broadcast dispatch paths (`isPackageInFilterSet`).
  - Added timestamp-throttled configuration polling cache (`CONFIG_CHECK_INTERVAL_MS`).
- **Enhanced GMS Freezer Thawing**:
  - Extended GMS cgroup freezer node thawing across both cgroup v1 and cgroup v2 hierarchies (`/sys/fs/cgroup/apps`, `/sys/fs/cgroup/uid_*`, and `/dev/freezer/...`).
- **Flexible Greeze Method Signature Matching**:
  - Fixed Greeze Vector 3 on HyperOS 3 / Android 16 (e.g. Xiaomi MIX Fold 4) by dynamically matching `triggerGMSLimitAction` regardless of parameter list and deriving register frame sizing via `DexUtils.paramRegCount()`.
- **Accurate OverlayFS Mount Detection**:
  - Replaced `/proc/mounts` parsing with direct bytecode signature probing (`FcmWakeFilter` presence), ensuring accurate status reporting under OverlayFS metamodules (KernelSU / APatch).

## v1.1 (versionCode: 2)
### Added
- **Interactive KernelSU / APatch WebUI Controller**:
  - Full-featured mobile WebUI embedded directly into the KernelSU / APatch module card.
  - **Dynamic 3-Way Mode Controller** (`Allow All`, `Whitelist`, `Blacklist`) applying settings instantly without rebooting.
  - **1-Tap Recommended Preset**: Automatically identifies and checks essential apps (Banking, Messaging, 2FA Authenticators, Email).
  - **Live Android App State Tracking**: Real-time indicators for `ACTIVE` (in RAM) and `STOPPED` (`stopped=true`) packages.
  - **5-Way Filter Tabs** (`All`, `Enabled`, `Disabled`, `Active`, `Stopped`) with package counters.
  - **Package Management Utilities**: 1-tap clipboard copying and preset Import/Export (comma and newline delimited).
- **Dynamic FcmWakeFilter Bytecode Architecture**:
  - Replaced static broadcast bypass flags with dynamic on-device `FcmWakeFilter` bytecode hook in `services.jar` and `miui-services.jar`.
  - Reads configuration rules on-the-fly from `/data/system/fcm_wake.conf`.
- **Vector 4 CN Autostart Bypasser**:
  - Patched `BroadcastQueueModernStubImpl.checkApplicationAutoStart` for C2DM intent flows to bypass China ROM background restrictions.
- **Module Banner**: Added official banner asset support for module managers.

### Improved & Fixed
- Optimized notification channel sync and configuration permissions in `service.sh`.
- Enhanced transactional safety and DEX alignment during on-device patching.

## v1.0 (versionCode: 1)
- Initial Release: Zero-PC On-Device bytecode patcher for HyperOS CN.
- Fixes FCM wake-on-push for force-stopped / background-restricted apps.
- Patches Greeze frozen state (screen-off instant defrost on GMS FCM broadcast).
- GMS Doze keepalive heartbeat optimization.
- 100% Native on-device DexLib2 bytecode surgery with 0 background daemons.
