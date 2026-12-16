#!/usr/bin/env bash
# ==============================================================================
# Module helpers, metamodule delegation, notifications, CGI & static tests
# ==============================================================================
# Runs without a device, JDK, or ROM fixtures. Covers:
#   - archive_aot_cache shift-2 regression (stale .tmp cleanup & root fsync)
#   - is_fingerprint_match (composite, legacy, CRLF, mismatch)
#   - detect_rom_profile / rom_profile_supported / mountify_maps_cleanly / target_to_module_rel
#   - active_metamodule_dir / metamodule_will_mount (mountify, NoMount, Hybrid Mount, meta-overlayfs)
#   - framework_jar_conflicts
#   - notif_scan / notif_set / notif_is_turkish / notif_update_description
#   - verify_patched_jars (pass, reject, missing jar fail-closed, missing dex2oat)
#   - WebUI cgi-bin/exec mock endpoints (status, save_config, set_alert_fix, notif_*, repatch_status, sound)
#   - i18n JSON key parity across all 8 languages, shell syntax (bash -n), LF endings, JS check
# ==============================================================================
set -u

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$WORK/bin" "$WORK/data" "$WORK/mod" "$WORK/dalvik-cache/arm64"
export TMPDIR="$WORK/data"
export DALVIK_CACHE_ROOT="$WORK/dalvik-cache"
export TEST_LOCALE="en-US"
export TEST_SDK="36"
export TEST_INC="OS3.0.307.0.WOKCNXM"
export TEST_REGION="cn"
export TEST_BUILD_REGION=""
export TEST_PK_GMS_VAL="true"
export TEST_GREEZER_DUMP=""
export TEST_DEX2OAT_RC="0"
export TEST_PM_LOG="$WORK/pm.log"
export TEST_AM_LOG="$WORK/am.log"
export TEST_FSYNC_LOG="$WORK/fsync.log"
export TEST_CONTENT_LOG="$WORK/content.log"
export TEST_SETTINGS_DB="$WORK/settings.db"
: > "$TEST_PM_LOG"
: > "$TEST_AM_LOG"
: > "$TEST_FSYNC_LOG"
: > "$TEST_CONTENT_LOG"
: > "$TEST_SETTINGS_DB"

# ── Stubs ─────────────────────────────────────────────────────────────────────
cat > "$WORK/bin/getprop" <<'STUB'
#!/usr/bin/env bash
case "${1:-}" in
  persist.sys.locale) echo "${TEST_LOCALE:-en-US}" ;;
  ro.product.locale) echo "en-US" ;;
  ro.bionic.arch) echo "arm64" ;;
  ro.build.version.sdk) echo "${TEST_SDK:-36}" ;;
  ro.build.version.incremental) echo "${TEST_INC:-OS3.0.307.0.WOKCNXM}" ;;
  ro.miui.build.region) echo "${TEST_BUILD_REGION:-}" ;;
  ro.vendor.miui.region) echo "" ;;
  ro.miui.region) echo "${TEST_REGION:-cn}" ;;
  ro.product.mod_device) echo "" ;;
  ro.build.fingerprint) echo "Xiaomi/zorn/zorn:16/AQ3A/OS3.0.307.0.WOKCNXM:user/release-keys" ;;
  *) echo "" ;;
esac
STUB

cat > "$WORK/bin/fsync" <<'STUB'
#!/usr/bin/env bash
for p in "$@"; do
  printf '%s\n' "$p" >> "$TEST_FSYNC_LOG"
done
exit 0
STUB

cat > "$WORK/bin/dex2oat64" <<'STUB'
#!/usr/bin/env bash
if [ "${TEST_DEX2OAT_RC:-0}" != "0" ]; then
  echo "Verification failed on class com.example.Broken" >&2
  exit 1
fi
exit 0
STUB

cat > "$WORK/bin/pm" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$TEST_PM_LOG"
case "${1:-}" in
  list)
    if [ "${2:-}" = "users" ]; then
      echo "Users:"
      echo "	UserInfo{0:Owner:c13} running"
      echo "	UserInfo{999:XSpace:800010} running"
    elif printf '%s' "$*" | grep -Fq -- " -U "; then
      echo "package:com.example.chat uid:10123"
      echo "package:com.google.android.gms uid:${TEST_GMS_UIDS:-10099}"
    elif printf '%s' "$*" | grep -Fq -- "--user 999"; then
      echo "package:com.example.chat"
    else
      echo "package:com.example.chat"
      echo "package:com.example.silent"
      echo "package:com.example.noperm"
      [ "${TEST_HYPHEN_PKG:-0}" = "1" ] && echo "package:com.my-app.chat"
    fi
    ;;
  grant|revoke|set-permission-flags|clear-permission-flags)
    exit 0
    ;;
esac
exit 0
STUB

cat > "$WORK/bin/dumpsys" <<'STUB'
#!/usr/bin/env bash
if [ "${1:-}" = "package" ]; then
  cat <<'EOF'
Packages:
  Package [com.example.chat] (12345):
    User 0: ceDataInode=1 installed=true stopped=false
      runtime permissions:
        android.permission.POST_NOTIFICATIONS: granted=true, flags=[ USER_SET ]
    User 999: ceDataInode=2 installed=true
      runtime permissions:
        android.permission.POST_NOTIFICATIONS: granted=false, flags=[ ]
  Package [com.example.silent] (23456):
    User 0: ceDataInode=3 installed=true stopped=true
      runtime permissions:
        android.permission.POST_NOTIFICATIONS: granted=false, flags=[ ]
  Package [com.example.noperm] (34567):
    User 0: ceDataInode=4 installed=true stopped=false
      runtime permissions:
        android.permission.CAMERA: granted=true
  Package [com.android.systemui] (99999):
    User 0: ceDataInode=5 installed=true stopped=false
      runtime permissions:
        android.permission.POST_NOTIFICATIONS: granted=false
EOF
  if [ "${TEST_HYPHEN_PKG:-0}" = "1" ]; then
    cat <<'EOF'
  Package [com.my-app.chat] (45678):
    User 0: ceDataInode=6 installed=true stopped=true
      runtime permissions:
        android.permission.POST_NOTIFICATIONS: granted=false, flags=[ ]
EOF
  fi
elif [ "${1:-}" = "activity" ] && [ "${2:-}" = "service" ]; then
  cat <<'EOF'
  Connected: true (mcs.android.com:5228)
  Event log:
    12-13 10:00:00 Disconnected (network switch)
EOF
elif [ "${1:-}" = "notification" ]; then
  cat <<'EOF'
  AppSettings: com.example.chat (10001)
    NotificationChannel{mId='msg_default', mImportance=4}
EOF
elif [ "${1:-}" = "greezer" ] && [ -n "${TEST_GREEZER_DUMP:-}" ]; then
  printf '%s\n' "$TEST_GREEZER_DUMP"
fi
exit 0
STUB

cat > "$WORK/bin/settings" <<'STUB'
#!/usr/bin/env bash
act="${1:-}"; ns="${2:-}"; key="${3:-}"; val="${4:-}"
case "$act" in
  list)
    grep "^${ns}:" "$TEST_SETTINGS_DB" 2>/dev/null | sed "s/^${ns}://"
    ;;
  get)
    v=$(grep "^${ns}:${key}=" "$TEST_SETTINGS_DB" 2>/dev/null | tail -n1 | cut -d= -f2-)
    [ -n "$v" ] && echo "$v" || echo "null"
    ;;
  put)
    grep -v "^${ns}:${key}=" "$TEST_SETTINGS_DB" > "$TEST_SETTINGS_DB.tmp" 2>/dev/null || :
    mv -f "$TEST_SETTINGS_DB.tmp" "$TEST_SETTINGS_DB"
    echo "${ns}:${key}=${val}" >> "$TEST_SETTINGS_DB"
    ;;
  delete)
    grep -v "^${ns}:${key}=" "$TEST_SETTINGS_DB" > "$TEST_SETTINGS_DB.tmp" 2>/dev/null || :
    mv -f "$TEST_SETTINGS_DB.tmp" "$TEST_SETTINGS_DB"
    ;;
esac
exit 0
STUB

cat > "$WORK/bin/content" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$TEST_CONTENT_LOG"
if [ "${1:-}" = "query" ]; then
  case "$*" in
    *gms_control*) echo "Row: 0 name=gms_control, value=${TEST_PK_GMS_VAL:-true}" ;;
    *userTable*) echo "No result found." ;;
  esac
fi
exit 0
STUB

cat > "$WORK/bin/am" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$TEST_AM_LOG"
echo "Broadcast completed: result=0"
exit 0
STUB

cat > "$WORK/bin/ps" <<'STUB'
#!/usr/bin/env bash
if [ -n "${TEST_PS_OUTPUT:-}" ]; then
  printf '%s\n' "$TEST_PS_OUTPUT"
  exit 0
fi
exit 0
STUB

cat > "$WORK/bin/pidof" <<'STUB'
#!/usr/bin/env bash
if [ -n "${TEST_PIDOF_OUTPUT:-}" ]; then
  printf '%s\n' "$TEST_PIDOF_OUTPUT"
  exit 0
fi
exit 1
STUB

cat > "$WORK/bin/cmd" <<'STUB'
#!/usr/bin/env bash
if [ "${1:-}" = "deviceidle" ] && [ "${2:-}" = "whitelist" ]; then
  echo "user,com.google.android.gms,10123"
fi
exit 0
STUB

cat > "$WORK/bin/iptables" <<'STUB'
#!/usr/bin/env bash
if [ "${1:-}" = "-S" ] && [ "${2:-}" = "gms_wall" ]; then
  echo "-N gms_wall"
fi
exit 0
STUB

for t in chcon chown restorecon ip6tables; do
  printf '#!/usr/bin/env bash\nexit 0\n' > "$WORK/bin/$t"
done
chmod 0755 "$WORK/bin"/*
PATH="$WORK/bin:$PATH"
export PATH

# shellcheck source=/dev/null
. "$DIR/module/common.sh"

FAILURES=0
check() {
    local what="$1" expected="$2" actual="$3"
    if [ "$expected" = "$actual" ]; then
        printf '  [PASS] %s\n' "$what"
    else
        printf '  [FAIL] %s\n         expected: %s\n         got:      %s\n' "$what" "$expected" "$actual"
        FAILURES=$((FAILURES + 1))
    fi
}

echo "== Module Helpers, Metamodule, Notifications, CGI & Static Checks =="

# ── 1. archive_aot_cache shift-2 regression ──────────────────────────────────
AOT_CACHE="$WORK/aot_cache"
mkdir -p "$AOT_CACHE/arm64.tmp.stale"
printf 'oat\n' > "$DALVIK_CACHE_ROOT/arm64/a@classes.dex"
printf 'vdex\n' > "$DALVIK_CACHE_ROOT/arm64/a@classes.vdex"
: > "$TEST_FSYNC_LOG"
archive_aot_cache "$AOT_CACHE" arm64 \
    "$DALVIK_CACHE_ROOT/arm64/a@classes.dex" \
    "$DALVIK_CACHE_ROOT/arm64/a@classes.vdex"
check "archive_aot_cache succeeds" 0 "$?"
check "archive_aot_cache removes stale .tmp.* dir" 0 "$([ -d "$AOT_CACHE/arm64.tmp.stale" ] && echo 1 || echo 0)"
check "archive_aot_cache fsyncs cache root dir (not shifted \$1)" 1 "$(grep -Fqx "$AOT_CACHE" "$TEST_FSYNC_LOG" && echo 1 || echo 0)"

# ── 2. is_fingerprint_match ──────────────────────────────────────────────────
FP_A="fp1|sys1|ext1|OS3.0.307.0.WOKCNXM|C11"
FP_B="fp1|sys1|ext2|OS3.0.308.0.WOKCNXM|C11"
check "exact composite match" 0 "$(is_fingerprint_match "$FP_A" "$FP_A"; echo $?)"
check "mismatched composite rejected" 1 "$(is_fingerprint_match "$FP_A" "$FP_B"; echo $?)"
check "legacy single-string matches composite" 0 "$(is_fingerprint_match "OS3.0.307.0.WOKCNXM" "$FP_A"; echo $?)"
check "composite stored matches single-string current" 0 "$(is_fingerprint_match "$FP_A" "OS3.0.307.0.WOKCNXM"; echo $?)"
check "empty stored rejected" 1 "$(is_fingerprint_match "" "$FP_A"; echo $?)"
check "CRLF stripped before match" 0 "$(is_fingerprint_match "$(printf '%s\r\n' "$FP_A")" "$FP_A"; echo $?)"

# ── 3. ROM profile & mountify path mapping helpers ───────────────────────────
TEST_SDK=36; TEST_INC="OS3.0.307.0.WOKCNXM"; TEST_REGION="cn"
detect_rom_profile
check "detect_rom_profile HyperOS CN OS" "hyperos" "$ROM_OS"
check "detect_rom_profile HyperOS CN region" "cn" "$ROM_REGION"
check "HyperOS CN supported" 0 "$(rom_profile_supported >/dev/null; echo $?)"

TEST_SDK=36; TEST_INC="OS3.0.1.0.WOKMIXM"; TEST_REGION="global"
detect_rom_profile
check "HyperOS Global rejected" 1 "$(rom_profile_supported >/dev/null; echo $?)"

# Explicit Global *MIXM* build must stay global even if user set Settings->Region=CN
TEST_SDK=36; TEST_INC="OS3.0.1.0.WOKMIXM"; TEST_REGION="CN"; TEST_BUILD_REGION=""
detect_rom_profile
check "explicit Global *MIXM* with ro.miui.region=CN stays global" "global" "$ROM_REGION"
TEST_REGION="cn"

# acquire_file_lock atomic stale dead-PID lock reclamation
STALE_LOCK="$WORK/data/test_stale.lock"
mkdir -p "$STALE_LOCK"
echo "999999" > "$STALE_LOCK/pid"
acquire_file_lock "$STALE_LOCK" 5
check "acquire_file_lock reclaims dead-PID stale lock" 0 "$?"
check "acquire_file_lock leaves no .stale.* residue" 0 "$(ls -d "$WORK/data"/test_stale.lock.stale.* 2>/dev/null | wc -l)"
release_file_lock "$STALE_LOCK"
check "release_file_lock removes lock dir" 0 "$([ -d "$STALE_LOCK" ] && echo 1 || echo 0)"

TEST_SDK=33; TEST_INC="V14.0.7.0.TKUMIXM"; TEST_REGION="global"
detect_rom_profile
check "MIUI 14 Global supported" 0 "$(rom_profile_supported >/dev/null; echo $?)"

check "mountify_maps_cleanly /system_ext" 0 "$(mountify_maps_cleanly /system/framework/services.jar /system_ext/framework/miui-services.jar; echo $?)"
check "mountify_maps_cleanly rejects /system/system_ext" 1 "$(mountify_maps_cleanly /system/framework/services.jar /system/system_ext/framework/miui-services.jar; echo $?)"
check "target_to_module_rel /system/framework" "framework/services.jar" "$(target_to_module_rel /system/framework/services.jar)"
check "target_to_module_rel /system_ext/framework" "system_ext/framework/miui-services.jar" "$(target_to_module_rel /system_ext/framework/miui-services.jar)"

# ── 4. Metamodule detection & conflict detection (isolated fake /data/adb) ───
ADB="$WORK/adb"
mkdir -p "$ADB/modules"
sed "s|/data/adb|$ADB|g" "$DIR/module/common.sh" > "$WORK/common_adb.sh"

run_adb_check() {
    ( . "$WORK/common_adb.sh"; eval "$1" )
}

# 4a. Hybrid Mount enabled, then ignored via config.toml
mkdir -p "$ADB/modules/hybrid_mount" "$ADB/hybrid-mount"
printf 'metamodule=1\n' > "$ADB/modules/hybrid_mount/module.prop"
: > "$ADB/modules/hybrid_mount/metamount.sh"
ln -sfn "$ADB/modules/hybrid_mount" "$ADB/metamodule"
check "Hybrid Mount detected & will mount" "0:hybrid_mount" "$(run_adb_check 'metamodule_will_mount; echo "$?:$METAMODULE_ID"')"

cat > "$ADB/hybrid-mount/config.toml" <<'TOML'
[rules.fcm_notification_fix]
default_mode = "ignore"
TOML
check "Hybrid Mount respects ignore rule" 1 "$(run_adb_check 'metamodule_will_mount; echo $?')"
rm -rf "$ADB/hybrid-mount" "$ADB/modules/hybrid_mount" "$ADB/metamodule"

# 4b. NoMount active vs safe mode (/data/adb/nomount/disable)
mkdir -p "$ADB/modules/nomount" "$ADB/nomount"
printf 'metamodule=true\n' > "$ADB/modules/nomount/module.prop"
: > "$ADB/modules/nomount/metamount.sh"
check "NoMount detected via module.prop fallback (no symlink)" "0:nomount" "$(run_adb_check 'metamodule_will_mount; echo "$?:$METAMODULE_ID"')"
: > "$ADB/nomount/disable"
check "NoMount safe mode disables delegation" 1 "$(run_adb_check 'metamodule_will_mount; echo $?')"
rm -rf "$ADB/nomount" "$ADB/modules/nomount"

# 4c. mountify auto (2), manual (1) with/without modules.txt, disabled (0)
mkdir -p "$ADB/modules/mountify" "$ADB/mountify"
printf 'metamodule=1\n' > "$ADB/modules/mountify/module.prop"
: > "$ADB/modules/mountify/metamount.sh"
printf 'mountify_mounts=2\n' > "$ADB/mountify/config.sh"
check "mountify mode=2 auto delegates" "0:mountify" "$(run_adb_check 'metamodule_will_mount; echo "$?:$METAMODULE_ID"')"
printf 'mountify_mounts=1\n' > "$ADB/mountify/config.sh"
: > "$ADB/mountify/modules.txt"
check "mountify mode=1 without entry refuses" 1 "$(run_adb_check 'metamodule_will_mount; echo $?')"
printf 'fcm_notification_fix\n' > "$ADB/mountify/modules.txt"
check "mountify mode=1 with entry delegates" 0 "$(run_adb_check 'metamodule_will_mount; echo $?')"
printf 'mountify_mounts=0\n' > "$ADB/mountify/config.sh"
check "mountify mode=0 refuses" 1 "$(run_adb_check 'metamodule_will_mount; echo $?')"
rm -rf "$ADB/mountify" "$ADB/modules/mountify"

# 4d. meta-overlayfs (KernelSU v2 default)
mkdir -p "$ADB/modules/meta-overlayfs"
printf 'metamodule=1\n' > "$ADB/modules/meta-overlayfs/module.prop"
: > "$ADB/modules/meta-overlayfs/metamount.sh"
ln -sfn "$ADB/modules/meta-overlayfs" "$ADB/metamodule"
check "meta-overlayfs delegates" "0:meta-overlayfs" "$(run_adb_check 'metamodule_will_mount; echo "$?:$METAMODULE_ID"')"
rm -rf "$ADB/modules/meta-overlayfs" "$ADB/metamodule"

# 4e. framework_jar_conflicts
mkdir -p "$ADB/modules/fcm_notification_fix/system/framework"
: > "$ADB/modules/fcm_notification_fix/system/framework/services.jar"
mkdir -p "$ADB/modules/disable_apk_verify/system/framework"
: > "$ADB/modules/disable_apk_verify/system/framework/services.jar"
mkdir -p "$ADB/modules/disabled_conflict/system/framework"
: > "$ADB/modules/disabled_conflict/system/framework/services.jar"
: > "$ADB/modules/disabled_conflict/disable"
check "framework_jar_conflicts finds enabled conflict & ignores self/disabled" "disable_apk_verify" "$(run_adb_check 'framework_jar_conflicts')"

# ── 5. notif_scan / notif_set / notif_update_description ─────────────────────
SCAN_OUT="$(notif_scan)"
check "notif_scan reports only third-party User 0 apps with POST_NOTIFICATIONS" \
    "$(printf 'com.example.chat on\ncom.example.silent off')" "$SCAN_OUT"
check "notif_scan single-package mode" "com.example.silent off" "$(notif_scan com.example.silent)"

: > "$TEST_PM_LOG"
check "notif_set on succeeds" 0 "$(notif_set com.example.silent on; echo $?)"
check "notif_set invokes pm grant" 1 "$(grep -Fq 'grant --user 0 com.example.silent android.permission.POST_NOTIFICATIONS' "$TEST_PM_LOG" && echo 1 || echo 0)"
check "notif_set off succeeds" 0 "$(notif_set com.example.chat off; echo $?)"
check "notif_set rejects invalid state" 1 "$(notif_set com.example.chat invalid; echo $?)"
check "notif_set rejects empty state" 1 "$(notif_set com.example.chat ""; echo $?)"

cat > "$WORK/mod/module.prop" <<'PROP'
id=fcm_notification_fix
name=XNotifyFix
description=Base desc with \backslash & symbol
PROP
TEST_LOCALE="en-US"
printf '%s\n' "$SCAN_OUT" | notif_update_description "$WORK/mod"
check "notif_update_description EN initial prefix + backslash preserved" \
    'description=🔔 1 on · 🔕 1 off — Base desc with \backslash & symbol' \
    "$(grep '^description=' "$WORK/mod/module.prop")"

TEST_LOCALE="tr-TR"
printf 'com.example.chat on\ncom.example.silent on\n' | notif_update_description "$WORK/mod"
check "notif_update_description TR replaces previous prefix cleanly" \
    'description=🔔 2 açık · 🔕 0 kapalı — Base desc with \backslash & symbol' \
    "$(grep '^description=' "$WORK/mod/module.prop")"

printf '' | notif_update_description "$WORK/mod"
check "notif_update_description ignores empty scan" \
    'description=🔔 2 açık · 🔕 0 kapalı — Base desc with \backslash & symbol' \
    "$(grep '^description=' "$WORK/mod/module.prop")"

# ── 5b. Phase 3: Dual Apps (list_active_users, notif_scan_all, notif_set uid) ─
check "list_active_users returns 0 and 999" "$(printf '0\n999')" "$(list_active_users)"
SCAN_ALL_OUT="$(notif_scan_all)"
check "notif_scan_all includes User 0 and Dual Apps 999:pkg" \
    "$(printf '999:com.example.chat off\ncom.example.chat on\ncom.example.silent off')" "$SCAN_ALL_OUT"

: > "$TEST_PM_LOG"
check "notif_set accepts 999:pkg syntax" 0 "$(notif_set 999:com.example.chat on; echo $?)"
check "notif_set 999:pkg invoked pm grant --user 999" 1 \
    "$(grep -Fq 'grant --user 999 com.example.chat android.permission.POST_NOTIFICATIONS' "$TEST_PM_LOG" && echo 1 || echo 0)"
check "notif_set accepts explicit user arg" 0 "$(notif_set com.example.chat off 999; echo $?)"
check "notif_set explicit user invoked pm revoke --user 999" 1 \
    "$(grep -Fq 'revoke --user 999 com.example.chat android.permission.POST_NOTIFICATIONS' "$TEST_PM_LOG" && echo 1 || echo 0)"
check "notif_set rejects non-numeric user arg" 1 "$(notif_set com.example.chat on baduser; echo $?)"

# ── 5c. Phase 3: collect_diagnostics ─────────────────────────────────────────
cat > "$WORK/ss.maps" <<'MAPS'
70000000-70100000 r-xp 00000000 00:00 1 /data/dalvik-cache/arm64/system@framework@services.jar@classes.odex
70200000-70300000 r-xp 00000000 00:00 2 /data/dalvik-cache/arm64/system_ext@framework@miui-services.jar@classes.odex
MAPS
DIAG_OUT="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "collect_diagnostics detects AOT status" "aot" "$(printf '%s\n' "$DIAG_OUT" | grep '^aot_status=' | cut -d= -f2)"
check "collect_diagnostics counts 2 mapped odex files" "2" "$(printf '%s\n' "$DIAG_OUT" | grep '^aot_odex_count=' | cut -d= -f2)"
check "collect_diagnostics detects connected GMS MCS" "connected" "$(printf '%s\n' "$DIAG_OUT" | grep '^gms_mcs=' | cut -d= -f2)"
check "collect_diagnostics detects GMS Doze whitelist" "whitelisted" "$(printf '%s\n' "$DIAG_OUT" | grep '^gms_doze=' | cut -d= -f2)"
check "collect_diagnostics detects dual_users=999" "999" "$(printf '%s\n' "$DIAG_OUT" | grep '^dual_users=' | cut -d= -f2)"
check "collect_diagnostics reports gms_wall_rules=0" "0" "$(printf '%s\n' "$DIAG_OUT" | grep '^gms_wall_rules=' | cut -d= -f2)"

# HyperOS 4 dumpsys greezer global feature flag must NOT cause false "monitored" warning
TEST_GREEZER_DUMP="$(printf 'GreezerService:\n  IM mGmsLimitEnabled : true\n  Frozen Uids:\n    uid=10555 com.some.other\n')"
DIAG_GZ="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "collect_diagnostics ignores HyperOS 4 mGmsLimitEnabled false positive" "unknown" "$(printf '%s\n' "$DIAG_GZ" | grep '^gms_greezer=' | cut -d= -f2)"

# HyperOS 4 live GMS block: frozen=0s + NO_RESTRICT_APP / block:whiteapp -> exempt (even with frozen neighbor)
export TEST_GMS_UIDS="10259,99910259"
TEST_GREEZER_DUMP="$(printf 'GreezerService:\n  [com.google.android.gms] uid=10259\n    frozen=0s  bg=449s  live=512s  rate=0,00\n    latestNoControl: duration=167s reason=NO_RESTRICT_APP\n    noControl=[{"reason":"block:whiteapp+NO_RESTRICT_APP|end:visible"}]\n  [com.other.app] uid=10888\n    frozen=300s  bg=500s\n')"
DIAG_GZ_EX="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "collect_diagnostics HyperOS 4 GMS frozen=0s + NO_RESTRICT_APP/whiteapp -> exempt" "exempt" "$(printf '%s\n' "$DIAG_GZ_EX" | grep '^gms_greezer=' | cut -d= -f2)"

# HyperOS 4 live GMS block: frozen=142s -> monitored
TEST_GREEZER_DUMP="$(printf 'GreezerService:\n  [com.google.android.gms] uid=10259\n    frozen=142s  bg=449s  live=512s\n')"
DIAG_GZ_MON="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "collect_diagnostics HyperOS 4 GMS frozen=142s -> monitored" "monitored" "$(printf '%s\n' "$DIAG_GZ_MON" | grep '^gms_greezer=' | cut -d= -f2)"

# Comma-separated uid:10259,99910259 must inspect BOTH UIDs (Dual Apps uid=99910259 frozen=45s -> monitored)
TEST_GREEZER_DUMP="$(printf 'GreezerService:\n  [com.google.android.gms] uid=10259\n    frozen=0s  reason=NO_RESTRICT_APP\n  [com.google.android.gms.dual] uid=99910259\n    frozen=45s  bg=200s\n')"
DIAG_GZ_DUAL="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "collect_diagnostics parses comma-separated uid:10259,99910259 (Dual Apps frozen -> monitored)" "monitored" "$(printf '%s\n' "$DIAG_GZ_DUAL" | grep '^gms_greezer=' | cut -d= -f2)"
PARSED_UIDS="$(pm list packages -U com.google.android.gms | grep -E '^package:com\.google\.android\.gms ' | grep -o 'uid:[0-9,]*' | cut -d: -f2 | tr ',' '\n' | tr '\n' ' ' | sed 's/[[:space:]]*$//')"
check "comma-separated pm -U extracts both 10259 and 99910259" "10259 99910259" "$PARSED_UIDS"

# Red-Team gms_greezer negative & positive cases (#155)
# (a) Greezer History THAW line must NEVER be treated as exempt -> unknown
TEST_GREEZER_DUMP="$(printf 'Greezer History:\n  02:10:00 THAW uid=10259 com.google.android.gms reason=binder\n')"
DIAG_GZ_HIST="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "gms_greezer ignores Greezer History THAW (returns unknown, not exempt)" "unknown" "$(printf '%s\n' "$DIAG_GZ_HIST" | grep '^gms_greezer=' | cut -d= -f2)"

# (b) Frozen processes line listing live GMS PID -> monitored
export TEST_PS_OUTPUT="$(printf 'PID NAME\n4242 com.google.android.gms:persistent\n')"
TEST_GREEZER_DUMP="$(printf 'Frozen processes: [4242, 5555]\n')"
DIAG_GZ_FPID="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
unset TEST_PS_OUTPUT
check "gms_greezer detects live GMS PID in Frozen processes -> monitored" "monitored" "$(printf '%s\n' "$DIAG_GZ_FPID" | grep '^gms_greezer=' | cut -d= -f2)"

# (c) User 0 exempt but User 999 Dual Apps GMS block unprotected -> unknown
TEST_GREEZER_DUMP="$(printf 'GreezerService:\n  [com.google.android.gms] uid=10259\n    frozen=0s  latestNoControl: reason=NO_RESTRICT_APP\n  [com.google.android.gms] uid=99910259\n    frozen=0s  bg=100s\n')"
DIAG_GZ_U999="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "gms_greezer returns unknown when User 999 GMS lacks exemption" "unknown" "$(printf '%s\n' "$DIAG_GZ_U999" | grep '^gms_greezer=' | cut -d= -f2)"

# (d) Historical |end: in noControl without active latestNoControl -> unknown
TEST_GREEZER_DUMP="$(printf 'GreezerService:\n  [com.google.android.gms] uid=10259\n    frozen=0s  bg=100s\n    noControl=[{"reason":"block:whiteapp|end:visible"}]\n')"
DIAG_GZ_END="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "gms_greezer ignores historical |end: noControl without active exemption -> unknown" "unknown" "$(printf '%s\n' "$DIAG_GZ_END" | grep '^gms_greezer=' | cut -d= -f2)"

# (e) brightwhite_app + NO_RESTRICT_APP -> exempt
export TEST_GMS_UIDS="10259"
TEST_GREEZER_DUMP="$(printf 'GreezerService:\n  [com.google.android.gms] uid=10259\n    frozen=0s  latestNoControl: reason=NO_RESTRICT_APP\n    noControl=[{"reason":"brightwhite_app+NO_RESTRICT_APP"}]\n')"
DIAG_GZ_BW="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "gms_greezer accepts brightwhite_app + NO_RESTRICT_APP -> exempt" "exempt" "$(printf '%s\n' "$DIAG_GZ_BW" | grep '^gms_greezer=' | cut -d= -f2)"
unset TEST_GMS_UIDS
TEST_GREEZER_DUMP=""

# Red-Team strict aot_status / aot_odex_count tests (#155)
cat > "$WORK/ss_jit.maps" <<'MAPS'
70000000-70100000 r--p 00000000 00:00 1 /data/dalvik-cache/arm64/system@framework@services.jar@classes.odex
70200000-70300000 r-xp 00000000 00:00 2 /data/dalvik-cache/arm64/apex@com.android.adservices@javalib@service-adservices.jar@classes.odex
MAPS
DIAG_JIT="$(DIAG_SS_MAPS="$WORK/ss_jit.maps" collect_diagnostics "$WORK/mod")"
check "collect_diagnostics r--p + service-adservices.jar -> aot_status=jit" "jit" "$(printf '%s\n' "$DIAG_JIT" | grep '^aot_status=' | cut -d= -f2)"
check "collect_diagnostics r--p + service-adservices.jar -> aot_odex_count=0" "0" "$(printf '%s\n' "$DIAG_JIT" | grep '^aot_odex_count=' | cut -d= -f2)"

cat > "$WORK/ss_partial.maps" <<'MAPS'
70000000-70100000 r-xp 00000000 00:00 1 /data/dalvik-cache/arm64/system@framework@services.jar@classes.odex (deleted)
MAPS
DIAG_PART="$(DIAG_SS_MAPS="$WORK/ss_partial.maps" collect_diagnostics "$WORK/mod")"
check "collect_diagnostics single r-xp (deleted) -> aot_status=partial" "partial" "$(printf '%s\n' "$DIAG_PART" | grep '^aot_status=' | cut -d= -f2)"
check "collect_diagnostics single r-xp (deleted) -> aot_odex_count=1" "1" "$(printf '%s\n' "$DIAG_PART" | grep '^aot_odex_count=' | cut -d= -f2)"

# Role-based deduplication (#169/#170): two services.jar r-xp mappings without miui-services MUST stay partial/1
cat > "$WORK/ss_dup_svc.maps" <<'MAPS'
70000000-70100000 r-xp 00000000 00:00 1 /system/framework/oat/arm64/services.odex
70200000-70300000 r-xp 00000000 00:00 2 /data/dalvik-cache/arm64/system@framework@services.jar@classes.odex
MAPS
DIAG_DUP="$(DIAG_SS_MAPS="$WORK/ss_dup_svc.maps" collect_diagnostics "$WORK/mod")"
check "collect_diagnostics deduplicates duplicate services r-xp -> aot_status=partial" "partial" "$(printf '%s\n' "$DIAG_DUP" | grep '^aot_status=' | cut -d= -f2)"
check "collect_diagnostics deduplicates duplicate services r-xp -> aot_odex_count=1" "1" "$(printf '%s\n' "$DIAG_DUP" | grep '^aot_odex_count=' | cut -d= -f2)"

# System-trusted /system/.../services.odex + /system_ext/.../miui-services.odex -> aot/2
cat > "$WORK/ss_sys_oat.maps" <<'MAPS'
70000000-70100000 r-xp 00000000 00:00 1 /system/framework/oat/arm64/services.odex
70200000-70300000 r-xp 00000000 00:00 2 /system_ext/framework/oat/arm64/miui-services.odex
MAPS
DIAG_SYSOAT="$(DIAG_SS_MAPS="$WORK/ss_sys_oat.maps" collect_diagnostics "$WORK/mod")"
check "collect_diagnostics system-trusted services.odex + miui-services.odex -> aot_status=aot" "aot" "$(printf '%s\n' "$DIAG_SYSOAT" | grep '^aot_status=' | cut -d= -f2)"
check "collect_diagnostics system-trusted services.odex + miui-services.odex -> aot_odex_count=2" "2" "$(printf '%s\n' "$DIAG_SYSOAT" | grep '^aot_odex_count=' | cut -d= -f2)"

# Red-Team F2FS NUL (\0) byte repair in stock_settings.conf (#155)
NUL_CONF="$WORK/data/nul_stock_settings.conf"
printf 'custom_key=keep_me\0\0\nanother_key=ok\n' > "$NUL_CONF"
check "ensure_powerkeeper_backup succeeds on NUL-corrupted stock_settings.conf" 0 "$(ensure_powerkeeper_backup "$NUL_CONF"; echo $?)"
check "stock_settings.conf has zero NUL bytes after repair" 0 "$(python3 -c 'import sys; d=open(sys.argv[1],"rb").read(); print(d.count(b"\x00"))' "$NUL_CONF")"
check "stock_settings.conf preserved existing keys after NUL repair" 1 "$(grep -Fqx 'custom_key=keep_me' "$NUL_CONF" && grep -Fqx 'another_key=ok' "$NUL_CONF" && grep -q '^powerkeeper_gms_control=' "$NUL_CONF" && echo 1 || echo 0)"

# post-fs-data.sh rollback_mounts (HONEST test: rom.fingerprint matches, >1MB jars, services.jar mounts, miui fails -> rollback_mounts!)
PFD_MOD="$WORK/pfd_mod"
PFD_SYS="$WORK/pfd_sys"
PFD_DC="$WORK/pfd_dc"
PFD_DEV="$WORK/pfd_dev"
PFD_MOUNT_LOG="$WORK/pfd_mount.log"
PFD_UMOUNT_LOG="$WORK/pfd_umount.log"
mkdir -p "$PFD_MOD/framework" "$PFD_SYS/system/framework" "$PFD_SYS/system_ext/framework" "$PFD_DC/arm64" "$PFD_DEV" "$WORK/pfd_bin"
: > "$PFD_MOUNT_LOG"
: > "$PFD_UMOUNT_LOG"
sed -e "s|/system_ext/framework/miui-services.jar|$PFD_SYS/system_ext/framework/miui-services.jar|g" \
    -e "s|/data/adb|$WORK/pfd_adb|g" \
    "$DIR/module/common.sh" > "$PFD_MOD/common.sh"
python3 - "$PFD_MOD/framework/services.jar" "$PFD_MOD/framework/miui-services.jar" <<'PY'
import sys
for p in sys.argv[1:]:
    with open(p, "wb") as f:
        f.write(b"X" * 1050000)
PY
printf 'stock-svc' > "$PFD_SYS/system/framework/services.jar"
printf 'stock-miui' > "$PFD_SYS/system_ext/framework/miui-services.jar"
printf 'stale-oat' > "$PFD_DC/arm64/system@framework@services.jar@classes.odex"
printf 'stale-vdex' > "$PFD_DC/arm64/system@framework@services.jar@classes.vdex"
get_rom_fingerprint > "$PFD_MOD/rom.fingerprint"
sed -e "s|/data/dalvik-cache|$PFD_DC|g" \
    -e "s|/system/framework/services.jar|$PFD_SYS/system/framework/services.jar|g" \
    -e "s|/system_ext/framework/miui-services.jar|$PFD_SYS/system_ext/framework/miui-services.jar|g" \
    -e "s|/dev/\.fcm_stage_|$PFD_DEV/.fcm_stage_|g" \
    -e "s|/data/adb|$WORK/pfd_adb|g" \
    "$DIR/module/post-fs-data.sh" > "$PFD_MOD/post-fs-data.sh"
cat > "$WORK/pfd_bin/mount" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$PFD_MOUNT_LOG"
case "$*" in
  *miui-services.jar*) exit 1 ;;
  *) exit 0 ;;
esac
STUB
cat > "$WORK/pfd_bin/umount" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$PFD_UMOUNT_LOG"
exit 0
STUB
chmod 0755 "$WORK/pfd_bin/mount" "$WORK/pfd_bin/umount" "$PFD_MOD/post-fs-data.sh"
(
    PATH="$WORK/pfd_bin:$PATH"
    DALVIK_CACHE_ROOT="$PFD_DC"
    export PATH DALVIK_CACHE_ROOT PFD_MOUNT_LOG PFD_UMOUNT_LOG
    sh "$PFD_MOD/post-fs-data.sh" >/dev/null 2>&1
)
check "post-fs-data actually entered mount_stealth_jar for services.jar and miui-services.jar" 1 "$(grep -Fq 'services.jar' "$PFD_MOUNT_LOG" && grep -Fq 'miui-services.jar' "$PFD_MOUNT_LOG" && echo 1 || echo 0)"
check "post-fs-data rollback_mounts unmounted previously mounted services.jar" 1 "$(grep -Fq "$PFD_SYS/system/framework/services.jar" "$PFD_UMOUNT_LOG" && echo 1 || echo 0)"
check "post-fs-data logged rolling back on miui-services.jar failure" 1 "$(grep -Fq 'rolling back' "$PFD_MOD/repatch.log" 2>/dev/null && echo 1 || echo 0)"
check "post-fs-data rollback_mounts cleans AOT leftovers on mount failure" 0 "$(ls "$PFD_DC/arm64" 2>/dev/null | wc -l)"
check "post-fs-data does not increment boot_attempts on mount failure" 0 "$([ -f "$PFD_MOD/boot_attempts" ] && cat "$PFD_MOD/boot_attempts" || echo 0)"

# ── 6. verify_patched_jars ───────────────────────────────────────────────────
printf 'fakejar' > "$WORK/mod/s.jar"
printf 'fakejar' > "$WORK/mod/m.jar"
TEST_DEX2OAT_RC=0
verify_patched_jars "$WORK/mod/s.jar" "/system/framework/services.jar" "$WORK/mod/m.jar" "/system_ext/framework/miui-services.jar"
check "verify_patched_jars returns 0 on pass" 0 "$?"

TEST_DEX2OAT_RC=1
verify_patched_jars "$WORK/mod/s.jar" "/system/framework/services.jar" "$WORK/mod/m.jar" "/system_ext/framework/miui-services.jar"
check "verify_patched_jars returns 1 on verifier reject" 1 "$?"
check "verify_patched_jars sets VERIFY_FAILED_JAR" "/system/framework/services.jar" "$VERIFY_FAILED_JAR"

TEST_DEX2OAT_RC=0
verify_patched_jars "$WORK/mod/missing.jar" "/system/framework/services.jar" "$WORK/mod/m.jar" "/system_ext/framework/miui-services.jar"
check "verify_patched_jars fails closed (rc=1) when staged jar missing" 1 "$?"

# ── 7. WebUI cgi-bin/exec mock tests ─────────────────────────────────────────
EXEC_MOD="$WORK/exec_mod"
mkdir -p "$EXEC_MOD/webroot/cgi-bin"
cp "$DIR/module/common.sh" "$EXEC_MOD/common.sh"
cp "$DIR/module/webroot/cgi-bin/exec" "$EXEC_MOD/webroot/cgi-bin/exec"
cp "$WORK/mod/module.prop" "$EXEC_MOD/module.prop"
chmod 0755 "$EXEC_MOD/webroot/cgi-bin/exec"
cat > "$EXEC_MOD/repatch.sh" <<'EOF'
#!/usr/bin/env bash
echo "state=ok"
echo "current=OS3.0.307.0"
echo "stored=OS3.0.307.0"
echo "active=yes"
echo "conflicts="
echo 'last=log with "quotes" and C:\path'
EOF
chmod 0755 "$EXEC_MOD/repatch.sh"

# Test status JSON validity
STATUS_JSON="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "exec status emits valid JSON" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok"' "$STATUS_JSON" 2>/dev/null; echo $?)"

# Test save_config + preservation of FSI_PKG when omitted
SAVE1="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" save_config '{"mode":"WHITELIST","packages":["com.example.chat"],"fsi_packages":["com.example.voip"],"keep_mode":"SELECTED","keep_packages":["com.example.chat"]}')"
check "exec save_config returns ok" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$SAVE1" 2>/dev/null; echo $?)"
check "save_config persisted MODE=WHITELIST" 1 "$(grep -Fqx 'MODE=WHITELIST' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "save_config persisted KEEP_NOTIF=SELECTED" 1 "$(grep -Fqx 'KEEP_NOTIF=SELECTED' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "save_config persisted KEEP_PKG=com.example.chat" 1 "$(grep -Fqx 'KEEP_PKG=com.example.chat' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "save_config persisted FSI_PKG=com.example.voip" 1 "$(grep -Fqx 'FSI_PKG=com.example.voip' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"

# Older payload omitting fsi_packages must keep existing FSI_PKG
bash "$EXEC_MOD/webroot/cgi-bin/exec" save_config '{"mode":"WHITELIST","packages":["com.example.chat"]}' >/dev/null
check "save_config preserves FSI_PKG when key omitted" 1 "$(grep -Fqx 'FSI_PKG=com.example.voip' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"

# Test set_alert_fix
ALERT_JSON="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" set_alert_fix '{"group_alert_fix":true,"anti_mute_update":false,"unthrottle_alert":true}')"
check "exec set_alert_fix emits valid JSON with expected flags" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["group_alert_fix"] is True and d["anti_mute_update"] is False and d["unthrottle_alert"] is True' "$ALERT_JSON" 2>/dev/null; echo $?)"

# Test notif_status & notif_set (including Dual Apps 999:pkg)
NSTAT_JSON="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" notif_status)"
check "exec notif_status emits valid on/off arrays with Dual Apps" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["on"]==["com.example.chat"] and "com.example.silent" in d["off"] and "999:com.example.chat" in d["off"]' "$NSTAT_JSON" 2>/dev/null; echo $?)"
check "exec notif_status updates module.prop card with User 0 counts only" 1 "$( { grep -Fq '🔔 1 on · 🔕 1 off' "$EXEC_MOD/module.prop" || grep -Fq '🔔 1 açık · 🔕 1 kapalı' "$EXEC_MOD/module.prop"; } && echo 1 || echo 0)"
NSET_JSON="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" notif_set '{"state":"on","packages":["com.example.silent","999:com.example.chat"]}')"
check "exec notif_set user 0 + Dual Apps returns changed=2" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["changed"]==2 and d["failed"]==0' "$NSET_JSON" 2>/dev/null; echo $?)"

# Test repatch_status JSON escaping
RSTAT_JSON="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" repatch_status)"
check "exec repatch_status escapes quotes & backslashes into valid JSON" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and "\"quotes\"" in d["last"]' "$RSTAT_JSON" 2>/dev/null; echo $?)"

# Test set_pk_gms uses miuiAuto for com.android.vending (v1.5 regression guard)
: > "$TEST_CONTENT_LOG"
bash "$EXEC_MOD/webroot/cgi-bin/exec" set_pk_gms false >/dev/null
check "exec set_pk_gms sets com.android.vending to miuiAuto" \
    1 "$(grep -F 'com.android.vending' "$TEST_CONTENT_LOG" | grep -Fq 'miuiAuto' && echo 1 || echo 0)"
check "no com.android.vending noRestrict in PowerKeeper calls" \
    0 "$(grep -F 'com.android.vending' "$TEST_CONTENT_LOG" | grep -Fc 'noRestrict')"

# ── 7b. Phase 3 CGI endpoints (wake_grace, unfold, diagnose, export/import, force sync) ─
SAVE_P3="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" save_config '{"mode":"WHITELIST","packages":["com.example.chat"],"wake_grace":false,"unfold_mode":"SELECTED","unfold_packages":["com.example.chat"]}')"
check "exec save_config with wake_grace & unfold returns ok" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$SAVE_P3" 2>/dev/null; echo $?)"
check "save_config persisted WAKE_GRACE=0" 1 "$(grep -Fqx 'WAKE_GRACE=0' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "save_config persisted UNFOLD_NOTIF=SELECTED" 1 "$(grep -Fqx 'UNFOLD_NOTIF=SELECTED' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "save_config persisted UNFOLD_PKG=com.example.chat" 1 "$(grep -Fqx 'UNFOLD_PKG=com.example.chat' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"

STATUS_P3="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "exec status exposes wake_grace, unfold_mode, unfold_packages, dual_users" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["wake_grace"] is False and d["unfold_mode"]=="SELECTED" and d["unfold_packages"]==["com.example.chat"] and "999" in [str(u) for u in d["dual_users"]]' "$STATUS_P3" 2>/dev/null; echo $?)"

WG_JSON="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" set_wake_grace '{"wake_grace":true}')"
check "exec set_wake_grace updates WAKE_GRACE=1" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["wake_grace"] is True' "$WG_JSON" 2>/dev/null; echo $?)"
check "set_wake_grace persisted WAKE_GRACE=1" 1 "$(grep -Fqx 'WAKE_GRACE=1' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"

printf '{"strategy":"HyperOS3","sdk":36,"os":"hyperos","region":"cn","vectors":{"v1":{"status":"pass","note":"ok"}}}\n' > "$EXEC_MOD/patch_report.json"
printf '[2026-12-08] line with "quotes" and C:\\path\n' > "$EXEC_MOD/repatch.log"
DIAG_JSON="$(DIAG_SS_MAPS="$WORK/ss.maps" bash "$EXEC_MOD/webroot/cgi-bin/exec" diagnose)"
check "exec diagnose emits valid JSON with diag, patch_report and escaped logs" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["diag"]["aot_status"]=="aot" and d["patch_report"]["strategy"]=="HyperOS3" and len(d["logs"])==1 and "\"quotes\"" in d["logs"][0]' "$DIAG_JSON" 2>/dev/null; echo $?)"

EXP_JSON="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" export_profile)"
check "exec export_profile returns version 1 profile JSON" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); p=d.get("profile", d); assert d["status"]=="ok" and p["version"]==1 and p["mode"]=="WHITELIST" and p["wake_grace"] is True and p["unfold_mode"]=="SELECTED"' "$EXP_JSON" 2>/dev/null; echo $?)"

IMP_JSON="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" import_profile '{"version":1,"mode":"BLACKLIST","packages":["com.spam.app"],"fsi_packages":[],"keep_mode":"ALL","keep_packages":[],"wake_grace":false,"unfold_mode":"ALL","unfold_packages":[],"alert_fix":{"group_alert_fix":false,"anti_mute_update":true,"unthrottle_alert":false},"channel_sync":{"auto_sync_boot":false,"sync_sound":true,"sync_vibration":true,"sync_lockscreen":true,"sync_float":false},"pk_boot":false}')"
check "exec import_profile succeeds" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$IMP_JSON" 2>/dev/null; echo $?)"
check "import_profile applied MODE=BLACKLIST" 1 "$(grep -Fqx 'MODE=BLACKLIST' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "import_profile applied UNFOLD_NOTIF=ALL" 1 "$(grep -Fqx 'UNFOLD_NOTIF=ALL' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "import_profile applied WAKE_GRACE=0" 1 "$(grep -Fqx 'WAKE_GRACE=0' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "import_profile applied pk_boot=false" "false" "$(cat "$WORK/data/fcm_pk_boot.conf" 2>/dev/null | tr -d ' \r\n')"
check "import_profile restored channel_sync (POSIX ERE)" 1 "$(grep -Fq '"auto_sync_boot":false' "$WORK/data/fcm_channel_sync.json" && echo 1 || echo 0)"

# Partial profile import omitting mode & packages must preserve existing MODE & packages
IMP_PARTIAL="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" import_profile '{"version":1,"channel_sync":{"auto_sync_boot":true,"sync_sound":true,"sync_vibration":false,"sync_lockscreen":true,"sync_float":true}}')"
check "partial import_profile succeeds" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$IMP_PARTIAL" 2>/dev/null; echo $?)"
check "partial import_profile preserved MODE=BLACKLIST" 1 "$(grep -Fqx 'MODE=BLACKLIST' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "partial import_profile preserved wake packages" 1 "$(grep -Fqx 'com.spam.app' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "partial import_profile updated sync_vibration=false" 1 "$(grep -Fq '"sync_vibration":false' "$WORK/data/fcm_channel_sync.json" && echo 1 || echo 0)"

# Corrupt patch_report.json must degrade to null (never break diagnose JSON)
printf '{corrupt-not-json}\n' > "$EXEC_MOD/patch_report.json"
DIAG_BAD="$(DIAG_SS_MAPS="$WORK/ss.maps" bash "$EXEC_MOD/webroot/cgi-bin/exec" diagnose)"
check "exec diagnose falls back to null on corrupt patch_report.json" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["patch_report"] is None' "$DIAG_BAD" 2>/dev/null; echo $?)"

printf 'com.example.chat:msg_default\n' > "$WORK/data/fcm_synced_channels.txt"
SYNC_JSON="$(bash "$EXEC_MOD/webroot/cgi-bin/exec" run_channel_sync '{"force":true}')"
check "exec run_channel_sync force=true returns valid ok JSON" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok"' "$SYNC_JSON" 2>/dev/null; echo $?)"

# ── 7c. Stability regressions (#116): stdin 250+ pkgs, PK uppercase, hyphenated pkg, test_push U0, setFold restore ─
BIG_PAYLOAD="$(python3 -c 'import json; pkgs=[f"com.bulk.app{i}" for i in range(255)]; print(json.dumps({"mode": "WHITELIST", "packages": pkgs, "unfold_mode": "SELECTED", "unfold_packages": ["com.unfold.one", "com.unfold.two"]}))')"
BIG_RES="$(printf '%s' "$BIG_PAYLOAD" | sh "$EXEC_MOD/webroot/cgi-bin/exec" save_config)"
check "exec save_config handles 255 packages via stdin with spaced JSON" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$BIG_RES" 2>/dev/null; echo $?)"
check "exec save_config persisted all 255 bulk packages" 255 "$(grep -Ec '^com\.bulk\.app[0-9]+$' "$WORK/data/fcm_wake.conf")"

# Removing com.unfold.two from unfold_packages must call setFold canFold:b:true for it
: > "$TEST_CONTENT_LOG"
UNFOLD_REM="$(printf '%s' '{"mode":"WHITELIST","packages":["com.bulk.app0"],"unfold_mode":"SELECTED","unfold_packages":["com.unfold.one"]}' | sh "$EXEC_MOD/webroot/cgi-bin/exec" save_config)"
check "exec save_config removing unfold pkg returns ok" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$UNFOLD_REM" 2>/dev/null; echo $?)"
check "exec save_config restores setFold canFold:b:true for removed pkg" 1 "$(grep -F 'setFold' "$TEST_CONTENT_LOG" | grep -F 'com.unfold.two' | grep -Fq 'canFold:b:true' && echo 1 || echo 0)"

# Uppercase PowerKeeper value=FALSE must be normalized to lowercase "false"
TEST_PK_GMS_VAL="FALSE"
PK_UP_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "exec status normalizes uppercase PowerKeeper value=FALSE" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["gms_parity"]["powerkeeper_gms_control"]=="false"' "$PK_UP_JSON" 2>/dev/null; echo $?)"
TEST_PK_GMS_VAL="TRUE"
PK_UP_JSON2="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "exec status normalizes uppercase PowerKeeper value=TRUE" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["gms_parity"]["powerkeeper_gms_control"]=="true"' "$PK_UP_JSON2" 2>/dev/null; echo $?)"
TEST_PK_GMS_VAL="true"

# Hyphenated package name accepted by notif_set
: > "$TEST_PM_LOG"
export TEST_HYPHEN_PKG=1
HYPH_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" notif_set '{"state":"on","packages":["com.my-app.chat"]}')"
unset TEST_HYPHEN_PKG
check "exec notif_set accepts hyphenated package name" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["changed"]==1' "$HYPH_JSON" 2>/dev/null; echo $?)"
check "exec notif_set invoked pm grant for hyphenated package" 1 "$(grep -Fq 'grant --user 0 com.my-app.chat android.permission.POST_NOTIFICATIONS' "$TEST_PM_LOG" && echo 1 || echo 0)"

# test_push isolates User 0 (User 999 Dual App running must NOT cause false woke_from_stopped=true)
: > "$TEST_AM_LOG"
export TEST_PS_OUTPUT="$(printf 'UID NAME\n99910123 com.example.chat\n')"
TP_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" test_push '{"package":"com.example.chat"}')"
unset TEST_PS_OUTPUT
check "exec test_push ignores User 999 process (woke_from_stopped=false)" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["woke_from_stopped"] is False' "$TP_JSON" 2>/dev/null; echo $?)"
check "exec test_push uses am force-stop --user 0" 1 "$(grep -Fq 'force-stop --user 0 com.example.chat' "$TEST_AM_LOG" && echo 1 || echo 0)"
check "exec test_push uses am broadcast --user 0" 1 "$(grep -Fq 'broadcast --user 0 -a com.google.android.c2dm.intent.RECEIVE -p com.example.chat' "$TEST_AM_LOG" && echo 1 || echo 0)"

# Live device regression (#131): diagnose must preserve hyphens (-) while stripping control chars (\r, \x01)
printf '{"strategy":"hyperos-cn","sdk":37,"os":"hyperos","region":"cn","vectors":{"v2":{"status":"pass","note":"Screen-OFF miui-services.jar"},"v3":{"status":"pass","note":"return-void\001"}}}\r\n' > "$EXEC_MOD/patch_report.json"
printf '[2026-12-16 01:55:00] patched miui-services.jar (Screen-OFF return-void)\001\r\n' > "$EXEC_MOD/repatch.log"
DIAG_HYPH="$(DIAG_SS_MAPS="$WORK/ss.maps" sh "$EXEC_MOD/webroot/cgi-bin/exec" diagnose)"
check "exec diagnose preserves hyphens (-) and strips \\r/\\x01 in patch_report & logs" 0 "$(python3 -c '
import json, sys
d = json.loads(sys.argv[1])
assert d["status"] == "ok"
pr = d["patch_report"]
assert pr["strategy"] == "hyperos-cn"
assert "Screen-OFF" in pr["vectors"]["v2"]["note"] and "miui-services.jar" in pr["vectors"]["v2"]["note"]
assert pr["vectors"]["v3"]["note"] == "return-void"
assert len(d["logs"]) == 1
line = d["logs"][0]
for tok in ("2026-12-16", "miui-services.jar", "Screen-OFF", "return-void"):
    assert tok in line, f"missing {tok} in {line!r}"
assert "\r" not in line and "\x01" not in line
' "$DIAG_HYPH" 2>/dev/null; echo $?)"

# Red-Team v21_active honesty (patch_report.json skip -> false, pass -> true, fallback >=2) (#154)
EXEC_V21="$WORK/exec_v21"
FAKE_MIUI_JAR="$WORK/fake_miui_services.jar"
mkdir -p "$EXEC_V21/webroot/cgi-bin"
sed "s|/system_ext/framework/miui-services.jar|$FAKE_MIUI_JAR|g" "$DIR/module/common.sh" > "$EXEC_V21/common.sh"
cp "$DIR/module/webroot/cgi-bin/exec" "$EXEC_V21/webroot/cgi-bin/exec"
chmod 0755 "$EXEC_V21/webroot/cgi-bin/exec"
# Simulate patched jar that defines FcmWakeFilter.shouldPreventFold once (no hook call site)
printf 'FcmWakeFilter shouldBypassFullScreenIntent shouldKeepNotificationsOnClean shouldPreventFold\n' > "$FAKE_MIUI_JAR"
printf '{"strategy":"HyperOS4","sdk":37,"vectors":{"v18":{"status":"pass","note":"ok"},"v20":{"status":"pass","note":"ok"},"v21":{"status":"skip","note":"N/A in framework"}}}\n' > "$EXEC_V21/patch_report.json"
V21_SKIP_JSON="$(sh "$EXEC_V21/webroot/cgi-bin/exec" status)"
check "exec status reports v21_active=false when patch_report v21 is skip" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["v21_active"] is False and d["v20_active"] is True and d["gms_parity"]["v18_active"] is True' "$V21_SKIP_JSON" 2>/dev/null; echo $?)"

printf '{"strategy":"HyperOS3","sdk":36,"vectors":{"v18":{"status":"pass","note":"ok"},"v20":{"status":"pass","note":"ok"},"v21":{"status":"pass","note":"ok"}}}\n' > "$EXEC_V21/patch_report.json"
V21_PASS_JSON="$(sh "$EXEC_V21/webroot/cgi-bin/exec" status)"
check "exec status reports v21_active=true when patch_report v21 is pass" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["v21_active"] is True' "$V21_PASS_JSON" 2>/dev/null; echo $?)"

# Fallback without patch_report.json: 1 occurrence (definition only) -> false; 2 occurrences -> true
rm -f "$EXEC_V21/patch_report.json"
V21_FB1_JSON="$(sh "$EXEC_V21/webroot/cgi-bin/exec" status)"
check "exec status fallback reports v21_active=false on single FcmWakeFilter definition" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["v21_active"] is False' "$V21_FB1_JSON" 2>/dev/null; echo $?)"
printf 'FcmWakeFilter shouldPreventFold shouldPreventFold\n' > "$FAKE_MIUI_JAR"
V21_FB2_JSON="$(sh "$EXEC_V21/webroot/cgi-bin/exec" status)"
check "exec status fallback reports v21_active=true when symbol called (>=2)" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["v21_active"] is True' "$V21_FB2_JSON" 2>/dev/null; echo $?)"

# Red-Team repatch_status fail-closed when repatch.sh is missing -> state=unknown (never ok) (#154)
EXEC_NOREPATCH="$WORK/exec_norepatch"
mkdir -p "$EXEC_NOREPATCH/webroot/cgi-bin"
cp "$DIR/module/common.sh" "$EXEC_NOREPATCH/common.sh"
cp "$DIR/module/webroot/cgi-bin/exec" "$EXEC_NOREPATCH/webroot/cgi-bin/exec"
chmod 0755 "$EXEC_NOREPATCH/webroot/cgi-bin/exec"
NOREPATCH_JSON="$(sh "$EXEC_NOREPATCH/webroot/cgi-bin/exec" repatch_status)"
check "exec repatch_status returns state=unknown (never ok) when repatch.sh missing" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["state"]=="unknown"' "$NOREPATCH_JSON" 2>/dev/null; echo $?)"

# Verify tests never leaked stock_settings.conf or temp files into repo module/
check "no test artifact leaked into repo module/stock_settings.conf" 0 "$([ -e "$DIR/module/stock_settings.conf" ] && echo 1 || echo 0)"

# ── 8. Static checks: i18n parity, shell syntax, LF endings, JS check ────────
I18N_ERR="$(python3 - "$DIR/module/webroot/lang" <<'PY'
import glob, json, os, sys
lang_dir = sys.argv[1]
en_path = os.path.join(lang_dir, "en.json")
with open(en_path, encoding="utf-8") as f:
    en_keys = set(json.load(f).keys())
errs = []
for path in sorted(glob.glob(os.path.join(lang_dir, "*.json"))):
    name = os.path.basename(path)
    if name in ("en.json", "index.json"):
        continue
    try:
        with open(path, encoding="utf-8") as f:
            keys = set(json.load(f).keys())
    except Exception as e:
        errs.append(f"{name}: invalid JSON ({e})")
        continue
    missing = sorted(en_keys - keys)
    extra = sorted(keys - en_keys)
    if missing:
        errs.append(f"{name} missing {len(missing)}: {missing[:5]}")
    if extra:
        errs.append(f"{name} extra {len(extra)}: {extra[:5]}")
if errs:
    print("; ".join(errs))
PY
)"
check "all 8 WebUI lang/*.json have 100% key parity with en.json" "" "$I18N_ERR"

SYNTAX_ERR=""
for shf in "$DIR"/module/*.sh "$DIR"/module/webroot/cgi-bin/exec "$DIR"/module/tools/patcher "$DIR"/build.sh "$DIR"/tests/*.sh; do
    [ -f "$shf" ] || continue
    if ! bash -n "$shf" 2>/dev/null; then
        SYNTAX_ERR="$SYNTAX_ERR $(basename "$shf")"
    fi
done
check "all shell scripts pass bash -n syntax check" "" "${SYNTAX_ERR# }"

POSIX_SYNTAX_ERR=""
for shf in "$DIR"/module/*.sh "$DIR"/module/webroot/cgi-bin/exec "$DIR"/module/tools/patcher; do
    [ -f "$shf" ] || continue
    if ! sh -n "$shf" 2>/dev/null; then
        POSIX_SYNTAX_ERR="$POSIX_SYNTAX_ERR sh:$(basename "$shf")"
    fi
    if command -v dash >/dev/null 2>&1; then
        if ! dash -n "$shf" 2>/dev/null; then
            POSIX_SYNTAX_ERR="$POSIX_SYNTAX_ERR dash:$(basename "$shf")"
        fi
    fi
done
check "all device scripts pass POSIX sh -n / dash -n syntax check" "" "${POSIX_SYNTAX_ERR# }"

CRLF_ERR="$(python3 - "$DIR" <<'PY'
import glob, os, sys
root = sys.argv[1]
files = (
    glob.glob(os.path.join(root, "module", "*.sh"))
    + [os.path.join(root, "module", "webroot", "cgi-bin", "exec"),
       os.path.join(root, "module", "tools", "patcher"),
       os.path.join(root, "build.sh")]
    + glob.glob(os.path.join(root, "tests", "*.sh"))
)
bad = []
for p in sorted(files):
    if os.path.isfile(p) and b"\r\n" in open(p, "rb").read():
        bad.append(os.path.relpath(p, root))
if bad:
    print(", ".join(bad))
PY
)"
check "all shell scripts use LF line endings (no CRLF)" "" "$CRLF_ERR"

if command -v node >/dev/null 2>&1; then
    check "module/webroot/app.js passes node --check" 0 "$(node --check "$DIR/module/webroot/app.js" 2>/dev/null; echo $?)"
else
    echo "  [SKIP] node not installed; skipping app.js syntax check"
fi

echo
if [ "$FAILURES" -eq 0 ]; then
    echo "Module helpers & static tests PASSED"
    exit 0
fi
echo "Module helpers & static tests FAILED ($FAILURES)"
exit 1
