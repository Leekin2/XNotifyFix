# Changelog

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
