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
export TEST_PK_GMS_STATE="$WORK/pk_gms.state"
export TEST_GREEZER_DUMP=""
export TEST_DEX2OAT_RC="0"
export TEST_PM_LOG="$WORK/pm.log"
export TEST_AM_LOG="$WORK/am.log"
export TEST_FSYNC_LOG="$WORK/fsync.log"
export TEST_CONTENT_LOG="$WORK/content.log"
export TEST_SETTINGS_DB="$WORK/settings.db"
export TEST_SETTINGS_LOG="$WORK/settings.log"
export TEST_CMD_LOG="$WORK/cmd.log"
export TEST_PERM_DB="$WORK/perm.db"
: > "$TEST_PM_LOG"
: > "$TEST_AM_LOG"
: > "$TEST_FSYNC_LOG"
: > "$TEST_CONTENT_LOG"
: > "$TEST_SETTINGS_DB"
: > "$TEST_SETTINGS_LOG"
: > "$TEST_CMD_LOG"
: > "$TEST_PERM_DB"

# ── Stubs ─────────────────────────────────────────────────────────────────────
cat > "$WORK/bin/getprop" <<'STUB'
#!/usr/bin/env bash
case "${1:-}" in
  sys.boot_completed) echo "${TEST_BOOT_COMPLETED:-1}" ;;
  sys.user.0.ce_available) echo "${TEST_CE_AVAILABLE:-true}" ;;
  persist.sys.locale) echo "${TEST_LOCALE:-en-US}" ;;
  ro.product.locale) echo "en-US" ;;
  ro.bionic.arch) echo "arm64" ;;
  ro.build.version.sdk) echo "${TEST_SDK:-36}" ;;
  ro.build.version.incremental) echo "${TEST_INC:-OS3.0.307.0.WOKCNXM}" ;;
  ro.miui.build.region) echo "${TEST_BUILD_REGION:-}" ;;
  ro.vendor.miui.region) echo "" ;;
  ro.miui.region) echo "${TEST_REGION:-cn}" ;;
  ro.product.mod_device) echo "" ;;
  persist.sys.miui.prestart) cat "${TEST_PRESTART_STATE:-/dev/null}" 2>/dev/null ;;
  ro.build.fingerprint) echo "Xiaomi/zorn/zorn:16/AQ3A/OS3.0.307.0.WOKCNXM:user/release-keys" ;;
  *) echo "" ;;
esac
STUB

cat > "$WORK/bin/setprop" <<'STUB'
#!/usr/bin/env bash
[ "${1:-}" = persist.sys.miui.prestart ] && [ -n "${TEST_PRESTART_STATE:-}" ] || exit 1
printf '%s\n' "${2:-}" > "$TEST_PRESTART_STATE"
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
  path)
    _pm_pkg="${2:-}"
    if [ -n "${TEST_PM_MISSING_PKG:-}" ]; then
      for _mp in $TEST_PM_MISSING_PKG; do
        [ "$_pm_pkg" = "$_mp" ] && exit 1
      done
    fi
    if [ -n "${TEST_PM_INSTALLED_ONLY:-}" ] && [ "$_pm_pkg" != "android" ]; then
      _pm_found=0
      for _ip in $TEST_PM_INSTALLED_ONLY; do
        [ "$_pm_pkg" = "$_ip" ] && { _pm_found=1; break; }
      done
      [ "$_pm_found" -eq 1 ] || exit 1
    fi
    echo "package:/system/framework/framework-res.apk"
    exit 0
    ;;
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
  grant|revoke)
    act="$1"; shift
    u="0"
    if [ "${1:-}" = "--user" ]; then
      u="${2:-0}"; shift 2
    fi
    pkg="${1:-}"; perm="${2:-}"
    if [ -n "${TEST_PERM_DB:-}" ] && [ -n "$pkg" ] && [ "$perm" = "android.permission.POST_NOTIFICATIONS" ]; then
      val="true"
      [ "$act" = "revoke" ] && val="false"
      awk -F= -v k="${u}:${pkg}" '$1 != k { print }' "$TEST_PERM_DB" > "${TEST_PERM_DB}.tmp" 2>/dev/null || :
      mv -f "${TEST_PERM_DB}.tmp" "$TEST_PERM_DB"
      echo "${u}:${pkg}=${val}" >> "$TEST_PERM_DB"
    fi
    exit 0
    ;;
  set-permission-flags|clear-permission-flags)
    exit 0
    ;;
esac
exit 0
STUB

cat > "$WORK/bin/dumpsys" <<'STUB'
#!/usr/bin/env bash
_perm_val() {
  local u="$1" p="$2" def="$3" v=""
  if [ -n "${TEST_PERM_DB:-}" ] && [ -f "$TEST_PERM_DB" ]; then
    v=$(awk -F= -v k="${u}:${p}" '$1 == k { print $2; exit }' "$TEST_PERM_DB" 2>/dev/null)
  fi
  [ -n "$v" ] && echo "$v" || echo "$def"
}
if [ "${1:-}" = "package" ]; then
  cat <<EOF
Packages:
  Package [com.example.chat] (12345):
    User 0: ceDataInode=1 installed=true stopped=false
      runtime permissions:
        android.permission.POST_NOTIFICATIONS: granted=$(_perm_val 0 com.example.chat true), flags=[ USER_SET ]
    User 999: ceDataInode=2 installed=true
      runtime permissions:
        android.permission.POST_NOTIFICATIONS: granted=$(_perm_val 999 com.example.chat false), flags=[ ]
  Package [com.example.silent] (23456):
    User 0: ceDataInode=3 installed=true stopped=true
      runtime permissions:
        android.permission.POST_NOTIFICATIONS: granted=$(_perm_val 0 com.example.silent false), flags=[ ]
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
    cat <<EOF
  Package [com.my-app.chat] (45678):
    User 0: ceDataInode=6 installed=true stopped=true
      runtime permissions:
        android.permission.POST_NOTIFICATIONS: granted=$(_perm_val 0 com.my-app.chat false), flags=[ ]
EOF
  fi
  # What dumpsys itself appends (exit code 0) when the service needs longer than 10s
  [ "${TEST_DUMP_TIMEOUT:-0}" = "1" ] && printf "\n*** SERVICE 'package' DUMP TIMEOUT (10000ms) EXPIRED ***\n\n"
  exit 0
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
[ -n "${TEST_SETTINGS_LOG:-}" ] && printf '%s\n' "$*" >> "$TEST_SETTINGS_LOG"
act="${1:-}"; ns="${2:-}"; key="${3:-}"; val="${4:-}"
# The command hands its stdin to system_server, which may not read files below /data/adb
if [ -n "${RESTORE_CONF:-}" ] && [ /dev/stdin -ef "$RESTORE_CONF" ]; then
  echo "cmd: Failure calling service settings: Failed transaction (2147483646)" >&2
  exit 2
fi
if [ "$act" = "get" ] && [ "${TEST_SETTINGS_FAIL_GET:-0}" = "1" ]; then
  if [ "$key" != "device_provisioned" ]; then
    exit 1
  fi
fi
if { [ "$act" = "put" ] || [ "$act" = "delete" ]; } && [ "${TEST_SETTINGS_FAIL_PUT:-0}" = "1" ]; then
  exit 1
fi
case "$act" in
  list)
    awk -v pfx="${ns}:" 'index($0, pfx) == 1 { print substr($0, length(pfx) + 1) }' "$TEST_SETTINGS_DB" 2>/dev/null
    ;;
  get)
    v=$(awk -v pfx="${ns}:${key}=" 'index($0, pfx) == 1 { val = substr($0, length(pfx) + 1) } END { print val }' "$TEST_SETTINGS_DB" 2>/dev/null)
    [ -n "$v" ] && echo "$v" || echo "null"
    ;;
  put)
    awk -v pfx="${ns}:${key}=" 'index($0, pfx) != 1 { print }' "$TEST_SETTINGS_DB" > "$TEST_SETTINGS_DB.tmp" 2>/dev/null || :
    mv -f "$TEST_SETTINGS_DB.tmp" "$TEST_SETTINGS_DB"
    printf '%s:%s=%s\n' "$ns" "$key" "$val" >> "$TEST_SETTINGS_DB"
    ;;
  delete)
    awk -v pfx="${ns}:${key}=" 'index($0, pfx) != 1 { print }' "$TEST_SETTINGS_DB" > "$TEST_SETTINGS_DB.tmp" 2>/dev/null || :
    mv -f "$TEST_SETTINGS_DB.tmp" "$TEST_SETTINGS_DB"
    ;;
esac
exit 0
STUB

cat > "$WORK/bin/content" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$TEST_CONTENT_LOG"
[ -n "${TEST_MARK_LOG:-}" ] && [ -e "$TMPDIR/fcm_unfold.retry" ] && echo marked >> "$TEST_MARK_LOG"
if [ "${TEST_CONTENT_EXIT0_ERR:-0}" = "1" ]; then
  echo "Error while accessing provider:java.lang.IllegalStateException: Could not find provider" >&2
  exit 0
fi
if [ "${TEST_CONTENT_FAIL_UNFOLD:-0}" = "1" ]; then
  case "$*" in
    *statusbar.notification*)
      echo "java.lang.IllegalStateException: Could not find provider: statusbar.notification" >&2
      exit 0
      ;;
  esac
fi
if [ "${TEST_CONTENT_FAIL_PK:-0}" = "1" ]; then
  case "$*" in
    *powerkeeper*)
      echo "java.lang.IllegalStateException: Could not find provider: com.miui.powerkeeper.configure" >&2
      exit 0
      ;;
  esac
fi
if [ "${1:-}" = "query" ]; then
  case "$*" in
    *gms_control*)
      if [ -n "${TEST_PK_GMS_RAW:-}" ]; then
        printf '%s\n' "$TEST_PK_GMS_RAW"
      elif [ -n "${TEST_PK_GMS_STATE:-}" ] && [ -s "$TEST_PK_GMS_STATE" ]; then
        echo "Row: 0 name=gms_control, value=$(cat "$TEST_PK_GMS_STATE")"
      elif [ -n "${TEST_PK_GMS_EMPTY_RAW:-}" ]; then
        printf '%s\n' "$TEST_PK_GMS_EMPTY_RAW"
      else
        echo "Row: 0 name=gms_control, value=${TEST_PK_GMS_VAL:-true}"
      fi
      ;;
    *userTable*)
      if [ -n "${TEST_PK_USER_ROW:-}" ]; then
        printf '%s\n' "$TEST_PK_USER_ROW"
      else
        echo "No result found."
      fi
      ;;
  esac
elif [ "${1:-}" = "call" ]; then
  case "$*" in
    *getFoldImportance*)
      case "${TEST_UNFOLD_PROVIDER:-0}" in
        1)
          echo "Result: Bundle[{foldImportance=${TEST_FOLD_IMPORTANCE:-0}}]"
          exit 0
          ;;
        fail)
          exit 1
          ;;
        *)
          exit 0
          ;;
      esac
      ;;
    *PUT_misc*)
      _pk_arg=""
      _pk_val=""
      while [ $# -gt 0 ]; do
        case "$1" in
          --arg) _pk_arg="${2:-}"; shift 2 ;;
          --extra)
            case "${2:-}" in
              value:s:*) _pk_val="${2#value:s:}" ;;
            esac
            shift 2
            ;;
          *) shift ;;
        esac
      done
      if [ "$_pk_arg" = "gms_control" ] && [ -n "$_pk_val" ] && [ -n "${TEST_PK_GMS_STATE:-}" ]; then
        printf '%s\n' "$_pk_val" > "$TEST_PK_GMS_STATE"
      fi
      echo "Result: Bundle[{}]"
      exit 0
      ;;
    *setFoldImportance*|*setSound*|*setVibrate*|*setShowOnKeyguard*|*setFloat*)
      echo "Result: Bundle[{}]"
      exit 0
      ;;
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
case "${TEST_PS_MODE:-}" in
  busybox_fail)
    for a in "$@"; do
      case "$a" in
        -A|PID,*|*,NAME)
          echo "ps: bad -o argument 'PID'" >&2
          exit 1
          ;;
      esac
    done
    exit 1
    ;;
  busybox_ok)
    for a in "$@"; do
      case "$a" in
        -A|PID,*|*,NAME)
          echo "ps: bad -o argument 'PID'" >&2
          exit 1
          ;;
      esac
    done
    [ -n "${TEST_PS_OUTPUT:-}" ] && printf '%s\n' "$TEST_PS_OUTPUT"
    exit 0
    ;;
esac
if [ -n "${TEST_PS_USER_OUTPUT:-}" ]; then
  for a in "$@"; do
    case "$a" in
      USER,*|*,USER)
        printf '%s\n' "$TEST_PS_USER_OUTPUT"
        exit 0
        ;;
    esac
  done
fi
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
[ -n "${TEST_CMD_LOG:-}" ] && printf '%s\n' "$*" >> "$TEST_CMD_LOG"
if [ "${1:-}" = "deviceidle" ] && [ "${2:-}" = "whitelist" ]; then
  if [ "${TEST_DEVICEIDLE_FAIL:-0}" = "1" ] && [ $# -gt 2 ]; then
    exit 1
  fi
  if [ $# -eq 2 ]; then
    echo "${TEST_DEVICEIDLE_WHITELIST:-user,com.google.android.gms,10123}"
  fi
  exit 0
fi
if [ "${1:-}" = "appops" ] && [ "${2:-}" = "set" ] && [ "${TEST_APPOPS_FAIL:-0}" = "1" ]; then
  exit 1
fi
if [ "${1:-}" = "appops" ] && [ "${2:-}" = "get" ]; then
  _op="${@: -1}"
  echo "  ${_op}: ${TEST_APPOPS_MODE:-ignore}"
  exit 0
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

mount_log_has_bind_ro() {
    local log="$1" pat="$2"
    grep -F -- '-o bind' "$log" | grep -Fq -- "$pat" && \
    grep -F -- 'remount,ro,bind' "$log" | grep -Fq -- "$pat"
}

reset_cgi_state() {
    rm -rf "$WORK"/data/fcm_* "${EXEC_MOD:-$WORK/nonexistent}/stock_settings.conf" "$TEST_PK_GMS_STATE"
    : > "$TEST_SETTINGS_DB"
    : > "$TEST_SETTINGS_LOG"
    : > "$TEST_CONTENT_LOG"
    : > "$TEST_PM_LOG"
    : > "$TEST_AM_LOG"
    : > "$TEST_PERM_DB"
    : > "$TEST_CMD_LOG"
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

# acquire_file_lock atomic stale dead-PID lock reclamation (PID > pid_max)
_pid_max="$(cat /proc/sys/kernel/pid_max 2>/dev/null | tr -cd '0-9')"
[ -n "$_pid_max" ] && [ "$_pid_max" -gt 0 ] 2>/dev/null || _pid_max=4194304
DEAD_PID="$((_pid_max + 9999))"
STALE_LOCK="$WORK/data/test_stale.lock"
mkdir -p "$STALE_LOCK"
echo "$DEAD_PID" > "$STALE_LOCK/pid"
check "computed dead PID above pid_max is not alive" 1 "$(kill -0 "$DEAD_PID" 2>/dev/null; echo $?)"
acquire_file_lock "$STALE_LOCK" 5
check "acquire_file_lock reclaims dead-PID stale lock" 0 "$?"
check "acquire_file_lock leaves no .stale.* residue" 0 "$(ls -d "$WORK/data"/test_stale.lock.stale.* 2>/dev/null | wc -l)"
release_file_lock "$STALE_LOCK"
check "release_file_lock removes lock dir" 0 "$([ -d "$STALE_LOCK" ] && echo 1 || echo 0)"

# release_file_lock must refuse to drop a lock owned by a different PID
FOREIGN_LOCK="$WORK/data/test_foreign.lock"
mkdir -p "$FOREIGN_LOCK"
_resolve_self_pid
echo "$((_SELF_PID + 1))" > "$FOREIGN_LOCK/pid"
release_file_lock "$FOREIGN_LOCK"
check "release_file_lock refuses to remove lock owned by another PID" 1 "$([ -d "$FOREIGN_LOCK" ] && echo 1 || echo 0)"
rm -rf "$FOREIGN_LOCK"

# acquire_file_lock reclaims empty-PID lock older than 60s
OLD_EMPTY_LOCK="$WORK/data/test_empty_old.lock"
mkdir -p "$OLD_EMPTY_LOCK"
if touch -d '2 minutes ago' "$OLD_EMPTY_LOCK" 2>/dev/null; then
    acquire_file_lock "$OLD_EMPTY_LOCK" 5
    check "acquire_file_lock reclaims >60s empty-PID stale lock" 0 "$?"
    release_file_lock "$OLD_EMPTY_LOCK"
fi
rm -rf "$OLD_EMPTY_LOCK"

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

# 4d. meta-overlayfs (KernelSU v2/v3: single-dir delegates, dual-dir rejects -> stealth fallback)
mkdir -p "$ADB/modules/meta-overlayfs"
printf 'metamodule=1\n' > "$ADB/modules/meta-overlayfs/module.prop"
: > "$ADB/modules/meta-overlayfs/metamount.sh"
ln -sfn "$ADB/modules/meta-overlayfs" "$ADB/metamodule"
check "meta-overlayfs single-dir delegates" "0:meta-overlayfs" "$(run_adb_check 'metamodule_will_mount; echo "$?:$METAMODULE_ID"')"
: > "$ADB/modules/meta-overlayfs/modules.img"
check "meta-overlayfs with modules.img rejects delegation (stealth fallback)" 1 "$(run_adb_check 'metamodule_will_mount; echo $?')"
rm -f "$ADB/modules/meta-overlayfs/modules.img"
check "meta-overlayfs without modules.img delegates again" 0 "$(run_adb_check 'metamodule_will_mount; echo $?')"
printf 'export MODULE_CONTENT_DIR="/data/adb/meta-overlayfs/mnt"\n' > "$ADB/modules/meta-overlayfs/metamount.sh"
check "meta-overlayfs with MODULE_CONTENT_DIR in metamount.sh rejects delegation" 1 "$(run_adb_check 'metamodule_will_mount; echo $?')"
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
: > "$TEST_PERM_DB"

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
check "a dump cut short by dumpsys is an error, not a shorter app list" "1 1" \
    "$(export TEST_DUMP_TIMEOUT=1; notif_scan_all; printf '%s ' "$?"; notif_scan; printf '%s' "$?")"

: > "$TEST_PM_LOG"
check "notif_set accepts 999:pkg syntax" 0 "$(notif_set 999:com.example.chat on; echo $?)"
check "notif_set 999:pkg invoked pm grant --user 999" 1 \
    "$(grep -Fq 'grant --user 999 com.example.chat android.permission.POST_NOTIFICATIONS' "$TEST_PM_LOG" && echo 1 || echo 0)"
check "notif_set accepts explicit user arg" 0 "$(notif_set com.example.chat off 999; echo $?)"
check "notif_set explicit user invoked pm revoke --user 999" 1 \
    "$(grep -Fq 'revoke --user 999 com.example.chat android.permission.POST_NOTIFICATIONS' "$TEST_PM_LOG" && echo 1 || echo 0)"
check "notif_set rejects non-numeric user arg" 1 "$(notif_set com.example.chat on baduser; echo $?)"
: > "$TEST_PERM_DB"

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
TEST_GREEZER_DUMP="$(printf 'GreezerService:\n  [com.google.android.gms] uid=10259\n    frozen=0s  latestNoControl: reason=NO_RESTRICT_APP\n  [com.google.android.gms.dual] uid=99910259\n    frozen=0s  latestNoControl: reason=NO_RESTRICT_APP\n')"
DIAG_GZ_DUAL_EX="$(DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "collect_diagnostics reports exempt when both 10259 and 99910259 have active exemption" "exempt" "$(printf '%s\n' "$DIAG_GZ_DUAL_EX" | grep '^gms_greezer=' | cut -d= -f2)"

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

# MIUI 14 Global safety: backup_powerkeeper_state returns 1 and writes NOTHING on exit-0 "No result found."
PK_GLOBAL_CONF="$WORK/data/miui14_global_missing.conf"
PK_GLOBAL_EXIST="$WORK/data/miui14_global_existing.conf"
rm -f "$PK_GLOBAL_CONF" "$PK_GLOBAL_EXIST"
printf 'keep_existing=1\n' > "$PK_GLOBAL_EXIST"
export TEST_SDK=33 TEST_INC="V14.0.7.0.TKUMIXM" TEST_REGION="global"
ROM_REGION=""
export TEST_PK_GMS_RAW="No result found."
backup_powerkeeper_state "$PK_GLOBAL_CONF"
PK_GLOBAL_RC1=$?
backup_powerkeeper_state "$PK_GLOBAL_EXIST"
PK_GLOBAL_RC2=$?
unset TEST_PK_GMS_RAW
check "backup_powerkeeper_state returns 1 on Global ROM when content query exits 0 with 'No result found.'" 1 "$PK_GLOBAL_RC1"
check "backup_powerkeeper_state creates/writes nothing on Global ROM 'No result found.'" 0 "$([ -e "$PK_GLOBAL_CONF" ] && echo 1 || echo 0)"
check "backup_powerkeeper_state returns 1 on Global ROM existing conf when query has no value=" 1 "$PK_GLOBAL_RC2"
check "backup_powerkeeper_state leaves Global ROM existing conf untouched on 'No result found.'" "keep_existing=1" "$(cat "$PK_GLOBAL_EXIST")"

# Clean HyperOS 4.0 CN ROM (e.g. OS4.0.5.0.XOACNXM.D02): live PowerKeeper provider returns
# "No result found." until gms_control is first written; CN in-memory default is true (active),
# so backup and diagnostics must treat it as true and disarmable (never unknown).
export TEST_SDK=37 TEST_INC="OS4.0.5.0.XOACNXM.D02" TEST_REGION="cn"
ROM_REGION=""
PK_CN_NOROW_CONF="$WORK/data/cn_norow_stock.conf"
rm -f "$PK_CN_NOROW_CONF" "$TEST_PK_GMS_STATE"
export TEST_PK_GMS_RAW="No result found."
backup_powerkeeper_state "$PK_CN_NOROW_CONF"
PK_CN_RC=$?
check "backup_powerkeeper_state succeeds on clean CN ROM with 'No result found.'" 0 "$PK_CN_RC"
check "backup_powerkeeper_state records powerkeeper_gms_control=true on clean CN ROM 'No result found.'" 1 \
    "$(grep -Fqx 'powerkeeper_gms_control=true' "$PK_CN_NOROW_CONF" && echo 1 || echo 0)"
CN_NOROW_DIAG=$(collect_diagnostics "$WORK/nonexistent_mod")
check "collect_diagnostics reports pk_gms_control=true on clean CN ROM with 'No result found.'" "true" \
    "$(printf '%s\n' "$CN_NOROW_DIAG" | awk -F= '$1=="pk_gms_control"{print $2}')"
export TEST_SDK=33 TEST_INC="V14.0.7.0.TKUMIXM" TEST_REGION="global"
GLOB_NOROW_DIAG=$(collect_diagnostics "$WORK/nonexistent_mod")
check "collect_diagnostics reports pk_gms_control=global_na on Global ROM with 'No result found.'" "global_na" \
    "$(printf '%s\n' "$GLOB_NOROW_DIAG" | awk -F= '$1=="pk_gms_control"{print $2}')"
unset TEST_PK_GMS_RAW
export TEST_SDK=36 TEST_INC="OS3.0.307.0.WOKCNXM" TEST_REGION="cn"
ROM_REGION=""

# ── 5d. probe_unfold_provider & apply_unfold_policy state transitions ────────
UNFOLD_CONF="$WORK/data/unfold_stock.conf"
rm -f "$UNFOLD_CONF"

export TEST_UNFOLD_PROVIDER=1
export TEST_FOLD_IMPORTANCE=0
check "probe_unfold_provider returns 0 when getFoldImportance returns foldImportance=0" 0 "$(probe_unfold_provider; echo $?)"
export TEST_UNFOLD_PROVIDER=0
check "probe_unfold_provider returns 1 when getFoldImportance returns empty" 1 "$(probe_unfold_provider; echo $?)"
export TEST_UNFOLD_PROVIDER=fail
check "probe_unfold_provider returns 1 when content call fails" 1 "$(probe_unfold_provider; echo $?)"

export TEST_UNFOLD_PROVIDER=1
export TEST_FOLD_IMPORTANCE=0

# OFF -> OFF (no-op): ZERO content/settings calls and no backup created
: > "$TEST_CONTENT_LOG"
: > "$TEST_SETTINGS_LOG"
apply_unfold_policy "$UNFOLD_CONF" "OFF" "OFF" "" ""
check "apply_unfold_policy OFF->OFF returns 0" 0 "$?"
check "apply_unfold_policy OFF->OFF makes zero content calls" 0 "$(wc -l < "$TEST_CONTENT_LOG" | tr -cd '0-9')"
check "apply_unfold_policy OFF->OFF makes zero settings calls" 0 "$(wc -l < "$TEST_SETTINGS_LOG" | tr -cd '0-9')"
check "apply_unfold_policy OFF->OFF creates no backup file" 0 "$([ -e "$UNFOLD_CONF" ] && echo 1 || echo 0)"

# OFF -> SELECTED: setFoldImportance foldImportance:i:1 and backs up unfold_imp:<pkg>=0
: > "$TEST_CONTENT_LOG"
: > "$TEST_SETTINGS_LOG"
apply_unfold_policy "$UNFOLD_CONF" "OFF" "SELECTED" "" "$(printf 'com.example.chat\ncom.example.mail')"
check "apply_unfold_policy OFF->SELECTED returns 0" 0 "$?"
check "apply_unfold_policy OFF->SELECTED sets foldImportance:i:1 for chat" 1 \
    "$(grep -F 'setFoldImportance' "$TEST_CONTENT_LOG" | grep -F 'package:s:com.example.chat' | grep -Fq 'foldImportance:i:1' && echo 1 || echo 0)"
check "apply_unfold_policy OFF->SELECTED sets foldImportance:i:1 for mail" 1 \
    "$(grep -F 'setFoldImportance' "$TEST_CONTENT_LOG" | grep -F 'package:s:com.example.mail' | grep -Fq 'foldImportance:i:1' && echo 1 || echo 0)"
check "apply_unfold_policy OFF->SELECTED backs up unfold_imp:com.example.chat=0" 1 \
    "$(grep -Fqx 'unfold_imp:com.example.chat=0' "$UNFOLD_CONF" && echo 1 || echo 0)"
check "apply_unfold_policy OFF->SELECTED backs up unfold_imp:com.example.mail=0" 1 \
    "$(grep -Fqx 'unfold_imp:com.example.mail=0' "$UNFOLD_CONF" && echo 1 || echo 0)"
check "apply_unfold_policy OFF->SELECTED does not touch settings" 0 "$(wc -l < "$TEST_SETTINGS_LOG" | tr -cd '0-9')"

# SELECTED -> OFF: restores foldImportance:i:0 and removes backup entries
: > "$TEST_CONTENT_LOG"
: > "$TEST_SETTINGS_LOG"
apply_unfold_policy "$UNFOLD_CONF" "SELECTED" "OFF" "$(printf 'com.example.chat\ncom.example.mail')" ""
check "apply_unfold_policy SELECTED->OFF returns 0" 0 "$?"
check "apply_unfold_policy SELECTED->OFF restores foldImportance:i:0 for chat" 1 \
    "$(grep -F 'setFoldImportance' "$TEST_CONTENT_LOG" | grep -F 'package:s:com.example.chat' | grep -Fq 'foldImportance:i:0' && echo 1 || echo 0)"
check "apply_unfold_policy SELECTED->OFF restores foldImportance:i:0 for mail" 1 \
    "$(grep -F 'setFoldImportance' "$TEST_CONTENT_LOG" | grep -F 'package:s:com.example.mail' | grep -Fq 'foldImportance:i:0' && echo 1 || echo 0)"
check "apply_unfold_policy SELECTED->OFF removes all unfold_imp backups" 0 "$(grep -c '^unfold_imp:' "$UNFOLD_CONF" 2>/dev/null || true)"

# OFF -> ALL: backs up unfold_user_fold=1 and sets user_fold=0
settings put global user_fold 1
: > "$TEST_CONTENT_LOG"
: > "$TEST_SETTINGS_LOG"
apply_unfold_policy "$UNFOLD_CONF" "OFF" "ALL" "" ""
check "apply_unfold_policy OFF->ALL returns 0" 0 "$?"
check "apply_unfold_policy OFF->ALL backs up unfold_user_fold=1" 1 \
    "$(grep -Fqx 'unfold_user_fold=1' "$UNFOLD_CONF" && echo 1 || echo 0)"
check "apply_unfold_policy OFF->ALL sets global user_fold=0" "0" "$(settings get global user_fold)"

# ALL -> OFF: restores user_fold=1 and removes unfold_user_fold backup
: > "$TEST_CONTENT_LOG"
: > "$TEST_SETTINGS_LOG"
apply_unfold_policy "$UNFOLD_CONF" "ALL" "OFF" "" ""
check "apply_unfold_policy ALL->OFF returns 0" 0 "$?"
check "apply_unfold_policy ALL->OFF restores global user_fold=1" "1" "$(settings get global user_fold)"
check "apply_unfold_policy ALL->OFF removes unfold_user_fold backup" 0 "$(grep -c '^unfold_user_fold=' "$UNFOLD_CONF" 2>/dev/null || true)"

# ALL -> SELECTED: restores user_fold=1, removes user_fold backup, AND sets foldImportance:i:1 for selected apps
apply_unfold_policy "$UNFOLD_CONF" "OFF" "ALL" "" ""
check "setup ALL state has user_fold=0" "0" "$(settings get global user_fold)"
: > "$TEST_CONTENT_LOG"
: > "$TEST_SETTINGS_LOG"
apply_unfold_policy "$UNFOLD_CONF" "ALL" "SELECTED" "" "$(printf 'com.example.chat\ncom.example.mail')"
check "apply_unfold_policy ALL->SELECTED returns 0" 0 "$?"
check "apply_unfold_policy ALL->SELECTED restores global user_fold=1" "1" "$(settings get global user_fold)"
check "apply_unfold_policy ALL->SELECTED removes unfold_user_fold backup" 0 "$(grep -c '^unfold_user_fold=' "$UNFOLD_CONF" 2>/dev/null || true)"
check "apply_unfold_policy ALL->SELECTED sets foldImportance:i:1 for chat" 1 \
    "$(grep -F 'setFoldImportance' "$TEST_CONTENT_LOG" | grep -F 'package:s:com.example.chat' | grep -Fq 'foldImportance:i:1' && echo 1 || echo 0)"
check "apply_unfold_policy ALL->SELECTED sets foldImportance:i:1 for mail" 1 \
    "$(grep -F 'setFoldImportance' "$TEST_CONTENT_LOG" | grep -F 'package:s:com.example.mail' | grep -Fq 'foldImportance:i:1' && echo 1 || echo 0)"
check "apply_unfold_policy ALL->SELECTED backs up unfold_imp:com.example.chat=0" 1 \
    "$(grep -Fqx 'unfold_imp:com.example.chat=0' "$UNFOLD_CONF" && echo 1 || echo 0)"
check "apply_unfold_policy ALL->SELECTED backs up unfold_imp:com.example.mail=0" 1 \
    "$(grep -Fqx 'unfold_imp:com.example.mail=0' "$UNFOLD_CONF" && echo 1 || echo 0)"

unset TEST_UNFOLD_PROVIDER TEST_FOLD_IMPORTANCE
settings delete global user_fold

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
  *-o\ bind*miui-services.jar*) exit 1 ;;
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
check "post-fs-data bind+remount,ro mounted services.jar and attempted bind on miui-services.jar" 1 \
    "$(mount_log_has_bind_ro "$PFD_MOUNT_LOG" "$PFD_SYS/system/framework/services.jar" && grep -F -- '-o bind' "$PFD_MOUNT_LOG" | grep -Fq -- "$PFD_SYS/system_ext/framework/miui-services.jar" && echo 1 || echo 0)"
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

VERIFY_NODEX_RC="$( ( resolve_dex2oat() { :; }; verify_patched_jars "$WORK/mod/s.jar" "/system/framework/services.jar" "$WORK/mod/m.jar" "/system_ext/framework/miui-services.jar"; echo $? ) )"
check "verify_patched_jars returns 2 when dex2oat binary is missing" 2 "$VERIFY_NODEX_RC"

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

# Test status JSON validity (isolated clean CGI state; invoke with POSIX sh)
reset_cgi_state
STATUS_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "exec status emits valid JSON" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok"' "$STATUS_JSON" 2>/dev/null; echo $?)"

# Test save_config + preservation of FSI_PKG when omitted
SAVE1="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" save_config '{"mode":"WHITELIST","packages":["com.example.chat"],"fsi_packages":["com.example.voip"],"keep_mode":"SELECTED","keep_packages":["com.example.chat"]}')"
check "exec save_config returns ok" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$SAVE1" 2>/dev/null; echo $?)"
check "save_config persisted MODE=WHITELIST" 1 "$(grep -Fqx 'MODE=WHITELIST' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "save_config persisted KEEP_NOTIF=SELECTED" 1 "$(grep -Fqx 'KEEP_NOTIF=SELECTED' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "save_config persisted KEEP_PKG=com.example.chat" 1 "$(grep -Fqx 'KEEP_PKG=com.example.chat' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "save_config persisted FSI_PKG=com.example.voip" 1 "$(grep -Fqx 'FSI_PKG=com.example.voip' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"

# Older payload omitting fsi_packages must keep existing FSI_PKG
sh "$EXEC_MOD/webroot/cgi-bin/exec" save_config '{"mode":"WHITELIST","packages":["com.example.chat"]}' >/dev/null
check "save_config preserves FSI_PKG when key omitted" 1 "$(grep -Fqx 'FSI_PKG=com.example.voip' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"

# Test set_alert_fix
ALERT_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" set_alert_fix '{"group_alert_fix":true,"anti_mute_update":false,"unthrottle_alert":true}')"
check "exec set_alert_fix emits valid JSON with expected flags" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["group_alert_fix"] is True and d["anti_mute_update"] is False and d["unthrottle_alert"] is True' "$ALERT_JSON" 2>/dev/null; echo $?)"

# Test notif_status & notif_set (including Dual Apps 999:pkg)
NSTAT_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" notif_status)"
check "exec notif_status emits valid on/off arrays with Dual Apps" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["on"]==["com.example.chat"] and "com.example.silent" in d["off"] and "999:com.example.chat" in d["off"]' "$NSTAT_JSON" 2>/dev/null; echo $?)"
check "exec notif_status updates module.prop card with User 0 counts only" 1 "$( { grep -Fq '🔔 1 on · 🔕 1 off' "$EXEC_MOD/module.prop" || grep -Fq '🔔 1 açık · 🔕 1 kapalı' "$EXEC_MOD/module.prop"; } && echo 1 || echo 0)"
NSET_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" notif_set '{"state":"on","packages":["com.example.silent","999:com.example.chat"]}')"
check "exec notif_set user 0 + Dual Apps returns changed=2" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["changed"]==2 and d["failed"]==0' "$NSET_JSON" 2>/dev/null; echo $?)"

# Test repatch_status JSON escaping
RSTAT_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" repatch_status)"
check "exec repatch_status escapes quotes & backslashes into valid JSON" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and "\"quotes\"" in d["last"]' "$RSTAT_JSON" 2>/dev/null; echo $?)"

# Regression: Toybox tr octal range bug (\000-\010) must NOT strip literal '-' hyphens from patch_report.json
printf '{"strategy":"HyperOS 4.0","vectors":{"v2":{"status":"pass","note":"Screen-OFF C2DM Thaw"},"v3":{"status":"pass","note":"-> return-void\000\001"}}}\n' > "$EXEC_MOD/patch_report.json"
PR_HYPHEN_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "read_json_file_or_null preserves literal '-' hyphens while stripping NUL/0x01 control bytes" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); v=d["patch_report"]["vectors"]; assert v["v2"]["note"]=="Screen-OFF C2DM Thaw" and v["v3"]["note"]=="-> return-void"' "$PR_HYPHEN_JSON" 2>/dev/null; echo $?)"
rm -f "$EXEC_MOD/patch_report.json"

# Test clean HyperOS 4.0 CN ROM with "No result found." -> status=true -> set_pk_gms false -> false
reset_cgi_state
export TEST_SDK=37 TEST_INC="OS4.0.5.0.XOACNXM.D02" TEST_REGION="cn"
export TEST_PK_GMS_EMPTY_RAW="No result found."
CN_NOROW_STATUS="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "exec status reports powerkeeper_gms_control=true on clean CN ROM 'No result found.'" "true" \
    "$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["gms_parity"]["powerkeeper_gms_control"])' "$CN_NOROW_STATUS" 2>/dev/null)"
CN_NOROW_DISARM="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" set_pk_gms false)"
CN_NOROW_DISARM_RC=$?
check "exec set_pk_gms false succeeds from CN ROM 'No result found.' state" 0 "$CN_NOROW_DISARM_RC"
check "exec set_pk_gms false transitions CN ROM 'No result found.' to false" "false" \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok"; print(d["powerkeeper_gms_control"])' "$CN_NOROW_DISARM" 2>/dev/null)"
unset TEST_PK_GMS_EMPTY_RAW
# Numeric 0/1 normalization + fail-closed provider error on Global ROM
export TEST_PK_GMS_RAW="Row: 0 name=gms_control, value=0"
CN_NUM0_STATUS="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "exec status normalizes numeric gms_control value=0 to false" "false" \
    "$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["gms_parity"]["powerkeeper_gms_control"])' "$CN_NUM0_STATUS" 2>/dev/null)"
export TEST_PK_GMS_RAW="Row: 0 name=gms_control, value=1"
CN_NUM1_STATUS="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "exec status normalizes numeric gms_control value=1 to true" "true" \
    "$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["gms_parity"]["powerkeeper_gms_control"])' "$CN_NUM1_STATUS" 2>/dev/null)"
unset TEST_PK_GMS_RAW
export TEST_SDK=33 TEST_INC="V14.0.7.0.TKUMIXM" TEST_REGION="global"
export TEST_CONTENT_FAIL_PK=1
GLOB_ERR_STATUS="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "exec status reports unknown (not global_na) when PowerKeeper provider fails" "unknown" \
    "$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["gms_parity"]["powerkeeper_gms_control"])' "$GLOB_ERR_STATUS" 2>/dev/null)"
unset TEST_CONTENT_FAIL_PK
export TEST_SDK=36 TEST_INC="OS3.0.307.0.WOKCNXM" TEST_REGION="cn"

# Test set_pk_gms false / true / toggle with stateful content stub (real rc + JSON)
reset_cgi_state
TEST_PK_GMS_VAL="true"
PK_DISARM_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" set_pk_gms false)"
PK_DISARM_RC=$?
check "exec set_pk_gms false exits 0" 0 "$PK_DISARM_RC"
check "exec set_pk_gms false returns ok JSON with powerkeeper_gms_control=false" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["powerkeeper_gms_control"]=="false"' "$PK_DISARM_JSON" 2>/dev/null; echo $?)"
check "exec set_pk_gms sets com.google.android.gms to noRestrict" \
    1 "$(grep -F 'com.google.android.gms' "$TEST_CONTENT_LOG" | grep -Fq 'noRestrict' && echo 1 || echo 0)"
check "exec set_pk_gms sets com.android.vending to miuiAuto" \
    1 "$(grep -F 'com.android.vending' "$TEST_CONTENT_LOG" | grep -Fq 'miuiAuto' && echo 1 || echo 0)"
check "no com.android.vending noRestrict in PowerKeeper calls" \
    0 "$(grep -F 'com.android.vending' "$TEST_CONTENT_LOG" | grep -Fc 'noRestrict')"

PK_REARM_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" set_pk_gms true)"
PK_REARM_RC=$?
check "exec set_pk_gms true exits 0" 0 "$PK_REARM_RC"
check "exec set_pk_gms true returns ok JSON with powerkeeper_gms_control=true" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["powerkeeper_gms_control"]=="true"' "$PK_REARM_JSON" 2>/dev/null; echo $?)"

PK_TOG_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" set_pk_gms toggle)"
PK_TOG_RC=$?
check "exec set_pk_gms toggle exits 0" 0 "$PK_TOG_RC"
check "exec set_pk_gms toggle flips true -> false" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["powerkeeper_gms_control"]=="false"' "$PK_TOG_JSON" 2>/dev/null; echo $?)"

# ── 7b. Phase 3 CGI endpoints (wake_grace, unfold, diagnose, export/import, force sync) ─
reset_cgi_state
SAVE_P3="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" save_config '{"mode":"WHITELIST","packages":["com.example.chat"],"wake_grace":false,"unfold_mode":"SELECTED","unfold_packages":["com.example.chat"]}')"
check "exec save_config with wake_grace & unfold returns ok" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$SAVE_P3" 2>/dev/null; echo $?)"
check "save_config persisted WAKE_GRACE=0" 1 "$(grep -Fqx 'WAKE_GRACE=0' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "save_config persisted UNFOLD_NOTIF=SELECTED" 1 "$(grep -Fqx 'UNFOLD_NOTIF=SELECTED' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "save_config persisted UNFOLD_PKG=com.example.chat" 1 "$(grep -Fqx 'UNFOLD_PKG=com.example.chat' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"

STATUS_P3="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" status)"
check "exec status exposes wake_grace, unfold_mode, unfold_packages, dual_users" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["wake_grace"] is False and d["unfold_mode"]=="SELECTED" and d["unfold_packages"]==["com.example.chat"] and "999" in [str(u) for u in d["dual_users"]]' "$STATUS_P3" 2>/dev/null; echo $?)"

check "exec status returns the saved filter packages and the installed app list" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["packages"]==["com.example.chat"] and "com.example.chat" in d["installed"]' "$STATUS_P3" 2>/dev/null; echo $?)"

WG_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" set_wake_grace '{"wake_grace":true}')"
check "exec set_wake_grace updates WAKE_GRACE=1" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["wake_grace"] is True' "$WG_JSON" 2>/dev/null; echo $?)"
check "set_wake_grace persisted WAKE_GRACE=1" 1 "$(grep -Fqx 'WAKE_GRACE=1' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"

printf '{"strategy":"HyperOS3","sdk":36,"os":"hyperos","region":"cn","vectors":{"v1":{"status":"pass","note":"ok"}}}\n' > "$EXEC_MOD/patch_report.json"
printf '[2026-12-08] line with "quotes" and C:\\path\n' > "$EXEC_MOD/repatch.log"
DIAG_JSON="$(DIAG_SS_MAPS="$WORK/ss.maps" sh "$EXEC_MOD/webroot/cgi-bin/exec" diagnose)"
check "exec diagnose emits valid JSON with diag, patch_report and escaped logs" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["diag"]["aot_status"]=="aot" and d["patch_report"]["strategy"]=="HyperOS3" and len(d["logs"])==1 and "\"quotes\"" in d["logs"][0]' "$DIAG_JSON" 2>/dev/null; echo $?)"

EXP_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" export_profile)"
check "exec export_profile returns version 1 profile JSON" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); p=d.get("profile", d); assert d["status"]=="ok" and p["version"]==1 and p["mode"]=="WHITELIST" and p["wake_grace"] is True and p["unfold_mode"]=="SELECTED"' "$EXP_JSON" 2>/dev/null; echo $?)"

check "exec export_profile keeps the saved filter packages" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["profile"]["packages"]==["com.example.chat"]' "$EXP_JSON" 2>/dev/null; echo $?)"

IMP_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" import_profile '{"version":1,"mode":"BLACKLIST","packages":["com.spam.app"],"fsi_packages":[],"keep_mode":"ALL","keep_packages":[],"wake_grace":false,"unfold_mode":"ALL","unfold_packages":[],"alert_fix":{"group_alert_fix":false,"anti_mute_update":true,"unthrottle_alert":false},"channel_sync":{"auto_sync_boot":false,"sync_sound":true,"sync_vibration":true,"sync_lockscreen":true,"sync_float":false},"pk_boot":false}')"
check "exec import_profile succeeds" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$IMP_JSON" 2>/dev/null; echo $?)"
check "import_profile applied MODE=BLACKLIST" 1 "$(grep -Fqx 'MODE=BLACKLIST' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "import_profile applied UNFOLD_NOTIF=ALL" 1 "$(grep -Fqx 'UNFOLD_NOTIF=ALL' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "import_profile applied WAKE_GRACE=0" 1 "$(grep -Fqx 'WAKE_GRACE=0' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "import_profile applied pk_boot=false" "false" "$(cat "$WORK/data/fcm_pk_boot.conf" 2>/dev/null | tr -d ' \r\n')"
check "import_profile restored channel_sync (POSIX ERE)" 1 "$(grep -Fq '"auto_sync_boot":false' "$WORK/data/fcm_channel_sync.json" && echo 1 || echo 0)"

# Partial profile import omitting mode & packages must preserve existing MODE & packages
IMP_PARTIAL="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" import_profile '{"version":1,"channel_sync":{"auto_sync_boot":true,"sync_sound":true,"sync_vibration":false,"sync_lockscreen":true,"sync_float":true}}')"
check "partial import_profile succeeds" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$IMP_PARTIAL" 2>/dev/null; echo $?)"
check "partial import_profile preserved MODE=BLACKLIST" 1 "$(grep -Fqx 'MODE=BLACKLIST' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "partial import_profile preserved wake packages" 1 "$(grep -Fqx 'com.spam.app' "$WORK/data/fcm_wake.conf" && echo 1 || echo 0)"
check "partial import_profile updated sync_vibration=false" 1 "$(grep -Fq '"sync_vibration":false' "$WORK/data/fcm_channel_sync.json" && echo 1 || echo 0)"

# Corrupt patch_report.json must degrade to null (never break diagnose JSON)
printf '{corrupt-not-json}\n' > "$EXEC_MOD/patch_report.json"
DIAG_BAD="$(DIAG_SS_MAPS="$WORK/ss.maps" sh "$EXEC_MOD/webroot/cgi-bin/exec" diagnose)"
check "exec diagnose falls back to null on corrupt patch_report.json" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["patch_report"] is None' "$DIAG_BAD" 2>/dev/null; echo $?)"

# run_channel_sync force=true: must really sync >0 items (app + channel) and record fcm_synced_channels.txt
reset_cgi_state
printf 'MODE=WHITELIST\ncom.example.chat\n' > "$WORK/data/fcm_wake.conf"
printf 'stale.entry:old\n' > "$WORK/data/fcm_synced_channels.txt"
SYNC_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" run_channel_sync '{"force":true}')"
SYNC_RC=$?
check "exec run_channel_sync force=true exits 0" 0 "$SYNC_RC"
check "exec run_channel_sync force=true syncs total=2, synced=2 (synced>0)" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["total"]==2 and d["synced"]==2' "$SYNC_JSON" 2>/dev/null; echo $?)"
check "run_channel_sync recorded app entry in fcm_synced_channels.txt" 1 \
    "$(grep -Fqx 'com.example.chat' "$WORK/data/fcm_synced_channels.txt" && echo 1 || echo 0)"
check "run_channel_sync recorded channel entry in fcm_synced_channels.txt" 1 \
    "$(grep -Fqx 'com.example.chat:msg_default' "$WORK/data/fcm_synced_channels.txt" && echo 1 || echo 0)"
check "run_channel_sync invoked setSound, setVibrate, setShowOnKeyguard, setFloat" 1 \
    "$(grep -Fq 'setSound' "$TEST_CONTENT_LOG" && grep -Fq 'setVibrate' "$TEST_CONTENT_LOG" && grep -Fq 'setShowOnKeyguard' "$TEST_CONTENT_LOG" && grep -Fq 'setFloat' "$TEST_CONTENT_LOG" && echo 1 || echo 0)"
SYNC_CACHED_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" run_channel_sync '{"force":false}')"
check "exec run_channel_sync force=false skips already-cached channels (synced=0)" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["total"]==2 and d["synced"]==0' "$SYNC_CACHED_JSON" 2>/dev/null; echo $?)"

# run_channel_sync batch path: single app_process invocation via ContentBatch protocol
mkdir -p "$WORK/batch_bin" "$WORK/spec_bin" "$EXEC_MOD/tools"
cat > "$WORK/batch_bin/app_process" <<'STUB'
#!/usr/bin/env bash
printf '1\n' >> "$TEST_APP_PROCESS_LOG"
_tab=$(printf '\t')
_oifs="$IFS"
_fail=0
while IFS= read -r _line || [ -n "$_line" ]; do
  [ -n "$_line" ] || continue
  set -f
  IFS="$_tab"
  set -- $_line
  IFS="$_oifs"
  set +f
  _out=$(content "$@" 2>&1)
  _rc=$?
  if [ "$_rc" -eq 0 ] && printf '%s\n' "$_out" | grep -Fq 'Result:' && ! printf '%s\n' "$_out" | grep -Eqi 'Exception|Error while accessing provider'; then
    _fail=0
    printf '1\n'
  else
    _fail=$((_fail + 1))
    printf '0\n'
    [ "$_fail" -ge 6 ] && break
  fi
done
STUB
chmod 0755 "$WORK/batch_bin/app_process"
printf 'fake-content-jar\n' > "$WORK/fake_content.jar"
printf 'fake-patcher-jar\n' > "$EXEC_MOD/tools/patcher.jar"
TEST_APP_PROCESS_LOG="$WORK/app_process.log"

reset_cgi_state
: > "$TEST_APP_PROCESS_LOG"
printf 'MODE=WHITELIST\ncom.example.chat\n' > "$WORK/data/fcm_wake.conf"
SYNC_BATCH_JSON="$(PATH="$WORK/batch_bin:$PATH" CONTENT_JAR="$WORK/fake_content.jar" TEST_APP_PROCESS_LOG="$TEST_APP_PROCESS_LOG" sh "$EXEC_MOD/webroot/cgi-bin/exec" run_channel_sync '{"force":true}')"
SYNC_BATCH_RC=$?
check "exec run_channel_sync batch path exits 0" 0 "$SYNC_BATCH_RC"
check "exec run_channel_sync batch path syncs total=2, synced=2" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["total"]==2 and d["synced"]==2' "$SYNC_BATCH_JSON" 2>/dev/null; echo $?)"
check "exec run_channel_sync batch path starts app_process once" 1 \
    "$(wc -l < "$TEST_APP_PROCESS_LOG" | tr -cd '0-9')"
check "exec run_channel_sync batch path recorded app entry in cache" 1 \
    "$(grep -Fqx 'com.example.chat' "$WORK/data/fcm_synced_channels.txt" && echo 1 || echo 0)"
check "exec run_channel_sync batch path recorded channel entry in cache" 1 \
    "$(grep -Fqx 'com.example.chat:msg_default' "$WORK/data/fcm_synced_channels.txt" && echo 1 || echo 0)"

# run_channel_sync special channel ID (space, single quote, *, $HOME, \, :) on both paths
cat > "$WORK/spec_bin/dumpsys" <<'STUB'
#!/usr/bin/env bash
if [ "${1:-}" = "notification" ]; then
  cat <<'EOF'
  AppSettings: com.example.chat (10001)
    NotificationChannel{mId='sp 'q' * $HOME \ a:b', mName=Test, mImportance=4}
EOF
  exit 0
fi
exit 0
STUB
chmod 0755 "$WORK/spec_bin/dumpsys"
SPECIAL_CH_ARG='channel_id:s:sp '\''q'\'' * $HOME \ a:b'

reset_cgi_state
printf 'MODE=WHITELIST\ncom.example.chat\n' > "$WORK/data/fcm_wake.conf"
SYNC_SPEC_FB="$(PATH="$WORK/spec_bin:$PATH" CONTENT_JAR="$WORK/no_such.jar" sh "$EXEC_MOD/webroot/cgi-bin/exec" run_channel_sync '{"force":true}')"
check "run_channel_sync fallback preserves special channel ID in content args" 1 \
    "$(grep -Fq -- "$SPECIAL_CH_ARG" "$TEST_CONTENT_LOG" && echo 1 || echo 0)"
check "run_channel_sync fallback caches special channel ID verbatim" 1 \
    "$(grep -Fqx -- 'com.example.chat:sp '\''q'\'' * $HOME \ a:b' "$WORK/data/fcm_synced_channels.txt" && echo 1 || echo 0)"

reset_cgi_state
: > "$TEST_APP_PROCESS_LOG"
printf 'MODE=WHITELIST\ncom.example.chat\n' > "$WORK/data/fcm_wake.conf"
SYNC_SPEC_BT="$(PATH="$WORK/batch_bin:$WORK/spec_bin:$PATH" CONTENT_JAR="$WORK/fake_content.jar" TEST_APP_PROCESS_LOG="$TEST_APP_PROCESS_LOG" sh "$EXEC_MOD/webroot/cgi-bin/exec" run_channel_sync '{"force":true}')"
check "run_channel_sync batch path preserves special channel ID in content args" 1 \
    "$(grep -Fq -- "$SPECIAL_CH_ARG" "$TEST_CONTENT_LOG" && echo 1 || echo 0)"
check "run_channel_sync batch path caches special channel ID verbatim" 1 \
    "$(grep -Fqx -- 'com.example.chat:sp '\''q'\'' * $HOME \ a:b' "$WORK/data/fcm_synced_channels.txt" && echo 1 || echo 0)"

# run_channel_sync dead provider (all calls fail): status=error, empty cache, <=6 calls
reset_cgi_state
printf 'MODE=WHITELIST\ncom.example.chat\n' > "$WORK/data/fcm_wake.conf"
SYNC_DEAD_JSON="$(TEST_CONTENT_EXIT0_ERR=1 CONTENT_JAR="$WORK/no_such.jar" sh "$EXEC_MOD/webroot/cgi-bin/exec" run_channel_sync '{"force":true}')"
SYNC_DEAD_RC=$?
SYNC_DEAD_CALLS="$(wc -l < "$TEST_CONTENT_LOG" | tr -cd '0-9')"
check "run_channel_sync dead provider exits non-zero" 1 "$SYNC_DEAD_RC"
check "run_channel_sync dead provider returns status=error" 0 \
    "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="error"' "$SYNC_DEAD_JSON" 2>/dev/null; echo $?)"
check "run_channel_sync dead provider writes nothing to cache" 0 \
    "$([ -s "$WORK/data/fcm_synced_channels.txt" ] && echo 1 || echo 0)"
check "run_channel_sync dead provider stops within 6 calls" 1 \
    "$([ "${SYNC_DEAD_CALLS:-99}" -gt 0 ] && [ "${SYNC_DEAD_CALLS:-99}" -le 6 ] && echo 1 || echo 0)"

# run_channel_sync with every permission switched off is a skip, not an unreadable channel list
reset_cgi_state
printf '{"auto_sync_boot":true,"sync_sound":false,"sync_vibration":false,"sync_lockscreen":false,"sync_float":false}\n' > "$WORK/data/fcm_channel_sync.json"
SYNC_OFF_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" run_channel_sync '{"force":false}')"
check "run_channel_sync with all permissions off reports skipped" "0 0" \
    "$? $(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["skipped"] is True' "$SYNC_OFF_JSON" 2>/dev/null; echo $?)"

rm -f "$EXEC_MOD/tools/patcher.jar"
rmdir "$EXEC_MOD/tools" 2>/dev/null || true

# set_prestart records the value from before the first change, and only that one
reset_cgi_state
export TEST_PRESTART_STATE="$WORK/prestart.prop"
printf 'true\n' > "$TEST_PRESTART_STATE"
sh "$EXEC_MOD/webroot/cgi-bin/exec" set_prestart '{"prestart":false}' >/dev/null
sh "$EXEC_MOD/webroot/cgi-bin/exec" set_prestart '{"prestart":true}' >/dev/null
sh "$EXEC_MOD/webroot/cgi-bin/exec" set_prestart '{"prestart":false}' >/dev/null
check "set_prestart backs up the original value exactly once" "false prop:persist.sys.miui.prestart=true" \
    "$(cat "$TEST_PRESTART_STATE") $(grep '^prop:' "$EXEC_MOD/stock_settings.conf")"

# ── 7c. Stability regressions (#116): stdin 250+ pkgs, PK uppercase, hyphenated pkg, test_push U0, setFold restore ─
reset_cgi_state
BIG_PAYLOAD="$(python3 -c 'import json; pkgs=[f"com.bulk.app{i}" for i in range(255)]; print(json.dumps({"mode": "WHITELIST", "packages": pkgs, "unfold_mode": "SELECTED", "unfold_packages": ["com.unfold.one", "com.unfold.two"]}))')"
BIG_RES="$(printf '%s' "$BIG_PAYLOAD" | sh "$EXEC_MOD/webroot/cgi-bin/exec" save_config)"
check "exec save_config handles 255 packages via stdin with spaced JSON" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$BIG_RES" 2>/dev/null; echo $?)"
check "exec save_config persisted all 255 bulk packages" 255 "$(grep -Ec '^com\.bulk\.app[0-9]+$' "$WORK/data/fcm_wake.conf")"

# Removing com.unfold.two from unfold_packages must call setFoldImportance foldImportance:i:0 for it
: > "$TEST_CONTENT_LOG"
UNFOLD_REM="$(printf '%s' '{"mode":"WHITELIST","packages":["com.bulk.app0"],"unfold_mode":"SELECTED","unfold_packages":["com.unfold.one"]}' | sh "$EXEC_MOD/webroot/cgi-bin/exec" save_config)"
check "exec save_config removing unfold pkg returns ok" 0 "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$UNFOLD_REM" 2>/dev/null; echo $?)"
check "exec save_config restores setFoldImportance foldImportance:i:0 for removed pkg" 1 "$(grep -F 'setFoldImportance' "$TEST_CONTENT_LOG" | grep -F 'com.unfold.two' | grep -Fq 'foldImportance:i:0' && echo 1 || echo 0)"

# The retry marker is up from the first change until all are made, so a save that is cut
# short (reboot, power loss) is completed by the next save of the same list.
_same_list() {
    printf '%s' '{"mode":"WHITELIST","packages":["com.bulk.app0"],"unfold_mode":"SELECTED","unfold_packages":["com.unfold.one"]}' | \
        TEST_UNFOLD_PROVIDER=1 TEST_FOLD_IMPORTANCE=0 sh "$EXEC_MOD/webroot/cgi-bin/exec" save_config >/dev/null 2>&1
    printf '%s %s' "$(grep -Fc 'setFoldImportance' "$TEST_CONTENT_LOG")" "$([ -e "$WORK/data/fcm_unfold.retry" ] && echo marked || echo clean)"
}
: > "$TEST_CONTENT_LOG"
check "the next save completes one that failed while SystemUI did not answer" "1 clean" "$(_same_list)"
: > "$TEST_CONTENT_LOG"
check "saving an unchanged unfold list touches nothing" "0 clean" "$(_same_list)"
: > "$WORK/data/fcm_unfold.retry"
: > "$WORK/mark.log"
check "saving it again after an unfinished save completes it" "1 clean" "$(TEST_MARK_LOG="$WORK/mark.log"; export TEST_MARK_LOG; _same_list)"
check "the marker is up while the packages are being changed" marked "$(sort -u "$WORK/mark.log")"

# Uninstalled unfold_packages entry is filtered out via pm path & reported in warning
UNFOLD_MISS="$(TEST_PM_MISSING_PKG="com.uninstalled.app" sh "$EXEC_MOD/webroot/cgi-bin/exec" save_config '{"mode":"WHITELIST","packages":["com.example.chat"],"unfold_mode":"SELECTED","unfold_packages":["com.example.chat","com.uninstalled.app"]}')"
check "exec save_config skips uninstalled unfold_packages and emits warning" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and "com.uninstalled.app" in d.get("warning","")' "$UNFOLD_MISS" 2>/dev/null; echo $?)"
check "exec save_config does not persist uninstalled unfold pkg" 0 \
    "$(grep -Fxc 'UNFOLD_PKG=com.uninstalled.app' "$WORK/data/fcm_wake.conf")"

# Uppercase PowerKeeper value=FALSE must be normalized to lowercase "false"
rm -f "$TEST_PK_GMS_STATE"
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

# test_push isolates User 0 (User 999 Dual App -> false; User 0 UID 10123 / u0_a123 -> true; prefix collision -> false)
: > "$TEST_AM_LOG"
export TEST_PS_OUTPUT="$(printf 'UID NAME\n99910123 com.example.chat\n')"
TP_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" test_push '{"package":"com.example.chat"}')"
unset TEST_PS_OUTPUT
check "exec test_push ignores User 999 process (woke_from_stopped=false)" 0 "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["woke_from_stopped"] is False and d["running"] is False' "$TP_JSON" 2>/dev/null; echo $?)"
check "exec test_push uses am force-stop --user 0" 1 "$(grep -Fq 'force-stop --user 0 com.example.chat' "$TEST_AM_LOG" && echo 1 || echo 0)"
check "exec test_push uses am broadcast --user 0" 1 "$(grep -Fq 'broadcast --user 0 -a com.google.android.c2dm.intent.RECEIVE -p com.example.chat' "$TEST_AM_LOG" && echo 1 || echo 0)"

export TEST_PS_OUTPUT="$(printf 'UID NAME\n10123 com.example.chat\n')"
TP_POS_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" test_push '{"package":"com.example.chat"}')"
unset TEST_PS_OUTPUT
check "exec test_push detects woken User 0 numeric UID 10123 (woke_from_stopped=true)" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["woke_from_stopped"] is True and d["running"] is True' "$TP_POS_JSON" 2>/dev/null; echo $?)"

export TEST_PS_OUTPUT="$(printf 'UID NAME\n')"
export TEST_PS_USER_OUTPUT="$(printf 'USER NAME\nu0_a123 com.example.chat:push\n')"
TP_USER_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" test_push '{"package":"com.example.chat"}')"
unset TEST_PS_OUTPUT TEST_PS_USER_OUTPUT
check "exec test_push detects woken User 0 via u0_a123 USER fallback + subprocess (woke_from_stopped=true)" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["woke_from_stopped"] is True and d["running"] is True' "$TP_USER_JSON" 2>/dev/null; echo $?)"

export TEST_PS_OUTPUT="$(printf 'UID NAME\n10123 com.example.chat2\n')"
TP_PFX_JSON="$(sh "$EXEC_MOD/webroot/cgi-bin/exec" test_push '{"package":"com.example.chat"}')"
unset TEST_PS_OUTPUT
check "exec test_push rejects package prefix collision com.example.chat2 (woke_from_stopped=false)" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["woke_from_stopped"] is False' "$TP_PFX_JSON" 2>/dev/null; echo $?)"
reset_cgi_state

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

# ── 7d. CGI unfold_backend, json_escape & LC_ALL=tr_TR.UTF-8 locale checks ───
EXEC_TR="$WORK/exec_tr"
EXEC_TR_DATA="$WORK/exec_tr_data"
mkdir -p "$EXEC_TR/webroot/cgi-bin" "$EXEC_TR_DATA"
sed "s|/system_ext/framework/miui-services.jar|$WORK/nonexistent_tr_miui.jar|g" "$DIR/module/common.sh" > "$EXEC_TR/common.sh"
cp "$DIR/module/webroot/cgi-bin/exec" "$EXEC_TR/webroot/cgi-bin/exec"
chmod 0755 "$EXEC_TR/webroot/cgi-bin/exec"
printf '{"strategy":"HyperOS4","sdk":37,"vectors":{"v21":{"status":"skip","note":"SystemUI provider"}}}\n' > "$EXEC_TR/patch_report.json"
cat > "$EXEC_TR/repatch.sh" <<'EOF'
#!/usr/bin/env bash
echo "state=ok"
echo "current=OS4.0.1.0"
echo "stored=OS4.0.1.0"
echo "active=yes"
echo "conflicts="
printf 'last=C:\\new\\path "quotes" end\\\n'
EOF
chmod 0755 "$EXEC_TR/repatch.sh"

# Always test locale-independent unfold_backend & json_escape under LC_ALL=C
C_ST_SYSUI="$(LC_ALL=C TMPDIR="$EXEC_TR_DATA" TEST_UNFOLD_PROVIDER=1 TEST_FOLD_IMPORTANCE=0 sh "$EXEC_TR/webroot/cgi-bin/exec" status)"
check "exec status reports unfold_backend=systemui & v21_active=true when provider works" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["unfold_backend"]=="systemui" and d["v21_active"] is True' "$C_ST_SYSUI" 2>/dev/null; echo $?)"

C_ST_FAIL="$(LC_ALL=C TMPDIR="$EXEC_TR_DATA" TEST_UNFOLD_PROVIDER=fail sh "$EXEC_TR/webroot/cgi-bin/exec" status)"
check "exec status reports unfold_backend=none & v21_active=false when content fails" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["unfold_backend"]=="none" and d["v21_active"] is False' "$C_ST_FAIL" 2>/dev/null; echo $?)"

C_ST_EMPTY="$(LC_ALL=C TMPDIR="$EXEC_TR_DATA" TEST_UNFOLD_PROVIDER=0 sh "$EXEC_TR/webroot/cgi-bin/exec" status)"
check "exec status reports unfold_backend=none & v21_active=false when content returns empty" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["unfold_backend"]=="none" and d["v21_active"] is False' "$C_ST_EMPTY" 2>/dev/null; echo $?)"

JE_C_RAW="$(LC_ALL=C sh -c 'eval "$(sed -n "/^json_escape()/,/^}/p" "$1")"; json_escape "$2"' _ "$EXEC_TR/webroot/cgi-bin/exec" 'a\b\"c\')"
check "json_escape escapes backslashes to \\\\ and quotes to \\\"" 'a\\b\\\"c\\' "$JE_C_RAW"
check "json_escape output parses as valid JSON and round-trips exact backslashes" 0 \
    "$(python3 -c 'import json,sys; assert json.loads("\"" + sys.argv[1] + "\"") == "a\\b\\\"c\\"' "$JE_C_RAW" 2>/dev/null; echo $?)"

C_RSTAT="$(LC_ALL=C TMPDIR="$EXEC_TR_DATA" sh "$EXEC_TR/webroot/cgi-bin/exec" repatch_status)"
check "exec repatch_status escapes literal backslashes & trailing backslash into valid JSON" 0 \
    "$(python3 -c '
import json, sys
raw = sys.argv[1]
assert "C:\\\\new\\\\path" in raw and "end\\\\\"" in raw, repr(raw)
d = json.loads(raw)
assert d["status"] == "ok"
assert d["last"] == "C:\\new\\path \"quotes\" end\\", repr(d["last"])
' "$C_RSTAT" 2>/dev/null; echo $?)"

# Turkish locale regression checks: require an installed tr_TR.UTF-8 locale via `locale -a`
# (never silently fall back to C and report a fake PASS).
TR_LOCALE="$(locale -a 2>/dev/null | grep -Ei '^tr_TR\.utf-?8$' | head -n1)"
if [ -n "$TR_LOCALE" ]; then
    TR_DATA="$WORK/exec_tr_locale_data"
    mkdir -p "$TR_DATA"
    TR_ST_SYSUI="$(LC_ALL="$TR_LOCALE" TMPDIR="$TR_DATA" TEST_UNFOLD_PROVIDER=1 TEST_FOLD_IMPORTANCE=0 sh "$EXEC_TR/webroot/cgi-bin/exec" status)"
    check "exec status under $TR_LOCALE reports unfold_backend=systemui & v21_active=true" 0 \
        "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["unfold_backend"]=="systemui" and d["v21_active"] is True' "$TR_ST_SYSUI" 2>/dev/null; echo $?)"

    # save_config: lowercase "whitelist" / "blacklist" under tr_TR.UTF-8 never turns i -> İ (WHİTELİST -> ALL)
    TR_SAVE_WL="$(LC_ALL="$TR_LOCALE" TMPDIR="$TR_DATA" sh "$EXEC_TR/webroot/cgi-bin/exec" save_config '{"mode":"whitelist","packages":["com.example.chat"],"keep_mode":"selected","unfold_mode":"off"}')"
    check "exec save_config lowercase whitelist under $TR_LOCALE returns ok" 0 \
        "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$TR_SAVE_WL" 2>/dev/null; echo $?)"
    check "exec save_config under $TR_LOCALE persists MODE=WHITELIST (not WHİTELİST->ALL)" 1 \
        "$(grep -Fqx 'MODE=WHITELIST' "$TR_DATA/fcm_wake.conf" && echo 1 || echo 0)"
    TR_ST_WL="$(LC_ALL="$TR_LOCALE" TMPDIR="$TR_DATA" sh "$EXEC_TR/webroot/cgi-bin/exec" status)"
    check "exec status under $TR_LOCALE reads back mode=WHITELIST" 0 \
        "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["mode"]=="WHITELIST"' "$TR_ST_WL" 2>/dev/null; echo $?)"

    TR_SAVE_BL="$(LC_ALL="$TR_LOCALE" TMPDIR="$TR_DATA" sh "$EXEC_TR/webroot/cgi-bin/exec" save_config '{"mode":"blacklist","packages":["com.spam.app"]}')"
    check "exec save_config lowercase blacklist under $TR_LOCALE returns ok" 0 \
        "$(python3 -c 'import json,sys; assert json.loads(sys.argv[1])["status"]=="ok"' "$TR_SAVE_BL" 2>/dev/null; echo $?)"
    check "exec save_config under $TR_LOCALE persists MODE=BLACKLIST" 1 \
        "$(grep -Fqx 'MODE=BLACKLIST' "$TR_DATA/fcm_wake.conf" && echo 1 || echo 0)"

    JE_RAW="$(LC_ALL="$TR_LOCALE" sh -c 'eval "$(sed -n "/^json_escape()/,/^}/p" "$1")"; json_escape "$2"' _ "$EXEC_TR/webroot/cgi-bin/exec" 'a\b\"c\')"
    check "json_escape under $TR_LOCALE escapes backslashes & quotes" 'a\\b\\\"c\\' "$JE_RAW"

    TR_RSTAT="$(LC_ALL="$TR_LOCALE" TMPDIR="$TR_DATA" sh "$EXEC_TR/webroot/cgi-bin/exec" repatch_status)"
    check "exec repatch_status under $TR_LOCALE produces valid JSON with backslashes" 0 \
        "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d["last"]=="C:\\new\\path \"quotes\" end\\"' "$TR_RSTAT" 2>/dev/null; echo $?)"
else
    echo "  [SKIP] tr_TR.UTF-8 locale not available (locale -a); skipping Turkish locale regression checks"
fi

# ── 7e. Red-Team #184 Shell/Boot/Mount/OTA/Uninstall Regressions ─────────────

# (1) KRİTİK #1: content_op_ok & Android `content` exit-0 Java exception detection
check "content_op_ok rejects exit-0 IllegalStateException" 1 "$(content_op_ok 0 "java.lang.IllegalStateException: Could not find provider"; echo $?)"
check "content_op_ok rejects exit-0 SecurityException" 1 "$(content_op_ok 0 "java.lang.SecurityException: Permission Denial"; echo $?)"
check "content_op_ok rejects exit-0 Error while accessing provider" 1 "$(content_op_ok 0 "Error while accessing provider:statusbar.notification"; echo $?)"
check "content_op_ok rejects exit-0 Unknown method" 1 "$(content_op_ok 0 "Unknown method: setFoldImportance"; echo $?)"
check "content_op_ok rejects empty output when Result: required" 1 "$(content_op_ok 0 "" 'Result:'; echo $?)"
check "content_op_ok accepts valid Result: Bundle[{}]" 0 "$(content_op_ok 0 "Result: Bundle[{}]" 'Result:'; echo $?)"

PK_ERR_CONF="$WORK/data/pk_exit0_err.conf"
printf 'powerkeeper_gms_control=true\npowerkeeper_user:com.google.android.gms:exists=0\npowerkeeper_user:com.android.vending:exists=0\n' > "$PK_ERR_CONF"
ROM_REGION=cn TEST_CONTENT_EXIT0_ERR=1 disarm_powerkeeper_gms "$PK_ERR_CONF" require-backup
check "disarm_powerkeeper_gms returns 1 on exit-0 provider exception (CN ROM)" 1 "$?"
# Boot passes write only what differs (each content command is a Java process of its own)
pk_writes() { grep -Ec '^(update|insert|call) ' "$TEST_CONTENT_LOG"; }
PK_ROWS_OK='Row: 0 _id=1, userId=0, pkgName=com.android.vending, lastConfigured=1, bgControl=miuiAuto, bgLocation=NULL
Row: 1 _id=2, userId=0, pkgName=com.google.android.gms, lastConfigured=1, bgControl=noRestrict, bgLocation=NULL'
printf 'false' > "$TEST_PK_GMS_STATE"
: > "$TEST_CONTENT_LOG"
ROM_REGION=cn TEST_PK_USER_ROW="$PK_ROWS_OK" disarm_powerkeeper_gms "$PK_ERR_CONF"
check "disarm_powerkeeper_gms leaves an already disarmed PowerKeeper alone" "0 0" "$? $(pk_writes)"
: > "$TEST_CONTENT_LOG"
ROM_REGION=cn TEST_PK_USER_ROW="$(printf '%s\n' "$PK_ROWS_OK" | sed 's/noRestrict/miuiAuto/')" disarm_powerkeeper_gms "$PK_ERR_CONF"
check "disarm_powerkeeper_gms rewrites only the row that was changed back" "0 1 1" \
    "$? $(pk_writes) $(grep -c "^update .*bgControl:s:noRestrict.*pkgName='com.google.android.gms' AND userId=0" "$TEST_CONTENT_LOG")"
printf 'true' > "$TEST_PK_GMS_STATE"
: > "$TEST_CONTENT_LOG"
ROM_REGION=cn disarm_powerkeeper_gms "$PK_ERR_CONF"
check "disarm_powerkeeper_gms sets gms_control and inserts both missing rows" "0 3 2 false" \
    "$? $(pk_writes) $(grep -c '^insert ' "$TEST_CONTENT_LOG") $(cat "$TEST_PK_GMS_STATE")"
rm -f "$TEST_PK_GMS_STATE"
TEST_CONTENT_EXIT0_ERR=1 restore_powerkeeper_state "$PK_ERR_CONF"
check "restore_powerkeeper_state returns 1 on exit-0 provider exception" 1 "$?"
TEST_CONTENT_EXIT0_ERR=1 set_pkg_fold_importance "com.example.chat" 1
check "set_pkg_fold_importance returns 1 on exit-0 provider exception" 1 "$?"
TEST_CONTENT_EXIT0_ERR=1 read_pkg_fold_importance "com.example.chat" >/dev/null
check "read_pkg_fold_importance returns 1 on exit-0 provider exception" 1 "$?"

# (2) YÜKSEK #4: read_pkg_fold_importance never fabricates 0 on failure + restore_* keeps backup on failure
UNFOLD_ERR_CONF="$WORK/data/unfold_err.conf"
rm -f "$UNFOLD_ERR_CONF"
RPI_OUT="$(TEST_UNFOLD_PROVIDER=0 read_pkg_fold_importance com.example.chat)"
RPI_RC=$?
check "read_pkg_fold_importance returns 1 when provider returns empty" 1 "$RPI_RC"
check "read_pkg_fold_importance prints empty (not 0) on failure" "" "$RPI_OUT"
TEST_UNFOLD_PROVIDER=0 backup_unfold_pkg_importance "$UNFOLD_ERR_CONF" com.example.chat
check "backup_unfold_pkg_importance returns 1 when provider fails" 1 "$?"
check "backup_unfold_pkg_importance writes nothing on provider failure" 0 "$([ -e "$UNFOLD_ERR_CONF" ] && echo 1 || echo 0)"

# Non-zero stock foldImportance (-1) is backed up accurately and preserved when restore fails
export TEST_UNFOLD_PROVIDER=1
export TEST_FOLD_IMPORTANCE=-1
backup_unfold_pkg_importance "$UNFOLD_ERR_CONF" com.example.chat
check "backup_unfold_pkg_importance records non-zero stock value (-1)" 1 "$(grep -Fqx 'unfold_imp:com.example.chat=-1' "$UNFOLD_ERR_CONF" && echo 1 || echo 0)"
TEST_CONTENT_EXIT0_ERR=1 restore_unfold_pkg_importance "$UNFOLD_ERR_CONF" com.example.chat
check "restore_unfold_pkg_importance returns 1 when setFoldImportance fails" 1 "$?"
check "restore_unfold_pkg_importance preserves backup record on failure" 1 "$(grep -Fqx 'unfold_imp:com.example.chat=-1' "$UNFOLD_ERR_CONF" && echo 1 || echo 0)"
: > "$TEST_CONTENT_LOG"
restore_unfold_pkg_importance "$UNFOLD_ERR_CONF" com.example.chat
check "restore_unfold_pkg_importance succeeds and restores -1 when provider recovers" 0 "$?"
check "restore_unfold_pkg_importance sent foldImportance:i:-1" 1 "$(grep -F 'setFoldImportance' "$TEST_CONTENT_LOG" | grep -Fq 'foldImportance:i:-1' && echo 1 || echo 0)"
check "restore_unfold_pkg_importance removes backup only after success" 0 "$(grep -Fc 'unfold_imp:com.example.chat=' "$UNFOLD_ERR_CONF")"
unset TEST_UNFOLD_PROVIDER TEST_FOLD_IMPORTANCE

printf 'unfold_user_fold=1\n' > "$UNFOLD_ERR_CONF"
TEST_SETTINGS_FAIL_PUT=1 restore_unfold_user_fold "$UNFOLD_ERR_CONF"
check "restore_unfold_user_fold returns 1 when settings put fails" 1 "$?"
check "restore_unfold_user_fold preserves unfold_user_fold backup on failure" 1 "$(grep -Fqx 'unfold_user_fold=1' "$UNFOLD_ERR_CONF" && echo 1 || echo 0)"

# Backup edits: exact keys only, last line without LF kept, nothing lost on a write error
printf 'unfold_imp:com.a=1\nunfold_imp:com.a.b=1\nfsi_appop:com.a:10020=deny\nlast=1' > "$UNFOLD_ERR_CONF"
stock_conf_drop "$UNFOLD_ERR_CONF" unfold_imp:com.a
check "stock_conf_drop removes the exact key and keeps every other line" \
    "$(printf 'unfold_imp:com.a.b=1\nfsi_appop:com.a:10020=deny\nlast=1')" "$(cat "$UNFOLD_ERR_CONF")"
check "_filter_to_file writes the filter output" "0 last=1" \
    "$(_filter_to_file "$WORK/filter.out" grep '^last' "$UNFOLD_ERR_CONF"; printf '%s ' "$?"; cat "$WORK/filter.out")"
check "_filter_to_file reports a failing filter" 1 "$(_filter_to_file "$WORK/filter.out" awk '{ print; exit 3 }' "$UNFOLD_ERR_CONF"; echo $?)"
if [ -c /dev/full ]; then
    check "_filter_to_file reports a full disk" 1 "$(_filter_to_file /dev/full awk '{ print }' "$UNFOLD_ERR_CONF"; echo $?)"
fi

FSI_ERR_CONF="$WORK/data/fsi_err.conf"
printf 'keep=1\0\0\n' > "$FSI_ERR_CONF"
TEST_APPOPS_MODE="ignore" apply_fsi_appops "$FSI_ERR_CONF" "com.example.voip" 999
check "apply_fsi_appops 3-arg Dual Apps records 999:pkg key atomically" 1 "$(grep -Fqx 'fsi_appop:999:com.example.voip:10021=ignore' "$FSI_ERR_CONF" && echo 1 || echo 0)"
check "backup_fsi_appops cleans NUL bytes atomically" 0 "$(python3 -c 'import sys; print(open(sys.argv[1],"rb").read().count(b"\x00"))' "$FSI_ERR_CONF")"
TEST_APPOPS_FAIL=1 restore_fsi_appops "$FSI_ERR_CONF" "com.example.voip" "" 999
check "restore_fsi_appops returns 1 when cmd appops set fails" 1 "$?"
check "restore_fsi_appops preserves backup entries on failure" 3 "$(grep -Fc 'fsi_appop:999:com.example.voip:' "$FSI_ERR_CONF")"
restore_fsi_appops "$FSI_ERR_CONF" "com.example.voip" "" 999
check "restore_fsi_appops succeeds and cleans 999:pkg entries on recovery" 0 "$?"
check "restore_fsi_appops dropped 999:pkg entries after success" 0 "$(grep -Fc 'fsi_appop:999:com.example.voip:' "$FSI_ERR_CONF")"

# (3) YÜKSEK #5: BusyBox ASH_STANDALONE=1 ps failure falls back to /proc cmdline & ps -o pid,args
FAKE_PROC="$WORK/fake_proc"
mkdir -p "$FAKE_PROC/4242" "$FAKE_PROC/9999"
printf 'com.google.android.gms:persistent\0' > "$FAKE_PROC/4242/cmdline"
printf 'com.google.android.gmsfake\0' > "$FAKE_PROC/9999/cmdline"
TEST_GREEZER_DUMP="$(printf 'Frozen processes: [4242]\n')"
DIAG_BB_PROC="$(TEST_PS_MODE=busybox_fail DIAG_PROC_ROOT="$FAKE_PROC" DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "BusyBox ps failure falls back to /proc/[pid]/cmdline and detects frozen GMS PID" "monitored" "$(printf '%s\n' "$DIAG_BB_PROC" | grep '^gms_greezer=' | cut -d= -f2)"
TEST_GREEZER_DUMP="$(printf 'Frozen processes: [9999]\n')"
DIAG_BB_NOFP="$(TEST_PS_MODE=busybox_fail DIAG_PROC_ROOT="$FAKE_PROC" DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "/proc cmdline fallback rejects com.google.android.gmsfake false positive" "unknown" "$(printf '%s\n' "$DIAG_BB_NOFP" | grep '^gms_greezer=' | cut -d= -f2)"
TEST_GREEZER_DUMP="$(printf 'Frozen processes: [4242]\n')"
DIAG_BB_PS="$(TEST_PS_MODE=busybox_ok TEST_PS_OUTPUT="$(printf 'PID ARGS\n4242 com.google.android.gms:persistent\n')" DIAG_SS_MAPS="$WORK/ss.maps" collect_diagnostics "$WORK/mod")"
check "BusyBox ps -o pid,args fallback detects frozen GMS PID" "monitored" "$(printf '%s\n' "$DIAG_BB_PS" | grep '^gms_greezer=' | cut -d= -f2)"
TEST_GREEZER_DUMP=""

# (4) YÜKSEK #6: Background subshell lock PID is real subshell PID (not dead parent $$)
SUB_LOCK="$WORK/data/subshell_real_pid.lock"
rm -rf "$SUB_LOCK"
for _lock_sh in sh dash bash; do
    command -v "$_lock_sh" >/dev/null 2>&1 || continue
    rm -rf "$SUB_LOCK"
    _PARENT_PID="$("$_lock_sh" -c '
        . "$1"
        echo "$$"
        (
            acquire_file_lock "$2" 5 || exit 1
            sleep 2
            release_file_lock "$2"
        ) </dev/null >/dev/null 2>&1 &
    ' _ "$DIR/module/common.sh" "$SUB_LOCK")"
    _lw=0
    while [ ! -f "$SUB_LOCK/pid" ] && [ "$_lw" -lt 20 ]; do
        sleep 0.1
        _lw=$((_lw + 1))
    done
    _LOCK_HOLDER_PID="$(cat "$SUB_LOCK/pid" 2>/dev/null | tr -cd '0-9')"
    check "acquire_file_lock in $_lock_sh background subshell records real PID (not dead parent $$)" 1 \
        "$([ -n "$_LOCK_HOLDER_PID" ] && [ "$_LOCK_HOLDER_PID" != "$_PARENT_PID" ] && kill -0 "$_LOCK_HOLDER_PID" 2>/dev/null && echo 1 || echo 0)"
    acquire_file_lock "$SUB_LOCK" 2
    check "concurrent acquire_file_lock cannot steal active $_lock_sh subshell lock" 1 "$?"
    _lw=0
    while [ -d "$SUB_LOCK" ] && [ "$_lw" -lt 40 ]; do
        sleep 0.1
        _lw=$((_lw + 1))
    done
    check "active $_lock_sh subshell releases its own lock cleanly" 0 "$([ -d "$SUB_LOCK" ] && echo 1 || echo 0)"
done

# (5) KRİTİK #2 + YÜKSEK #7: service.sh refuses defaults on backup failure & does not block Direct Boot
SVC_MOD="$WORK/svc_mod"
mkdir -p "$SVC_MOD"
cp "$DIR/module/common.sh" "$SVC_MOD/common.sh"
sed -e "s|/data/system/fcm_wake.conf|$WORK/svc_wake.conf|g" \
    -e "s|/data/system/fcm_pk_boot.conf|$WORK/svc_pk_boot.conf|g" \
    -e "s|/data/adb|$WORK/svc_adb|g" \
    "$DIR/module/service.sh" > "$SVC_MOD/service.sh"
printf '\nwait\n' >> "$SVC_MOD/service.sh"
chmod 0755 "$SVC_MOD/service.sh"
: > "$TEST_SETTINGS_DB"
: > "$TEST_SETTINGS_LOG"
settings put secure notification_animation_style stock_custom
: > "$TEST_SETTINGS_LOG"
(
    export TEST_SETTINGS_FAIL_GET=1
    export TEST_CE_AVAILABLE="false"
    export XNF_PK_FAST_TRIES=1 XNF_PK_FAST_SLEEP=0 XNF_PK_SLOW_TRIES=0 XNF_PK_SLOW_SLEEP=0 XNF_PK_PASS_DELAYS=0
    export XNF_SYNC_INIT_SLEEP=0 XNF_SYNC_FAST_TRIES=1 XNF_SYNC_FAST_SLEEP=0 XNF_SYNC_SLOW_TRIES=0 XNF_SYNC_SLOW_SLEEP=0
    export XNF_CARD_SLEEP=0
    sh "$SVC_MOD/service.sh" >/dev/null 2>&1
)
check "service.sh does not create .defaults_applied when stock backup fails" 0 "$([ -e "$SVC_MOD/.defaults_applied" ] && echo 1 || echo 0)"
check "service.sh does not overwrite 9 settings when stock backup fails" 0 "$(grep -Ec '^put ' "$TEST_SETTINGS_LOG" || true)"
check "service.sh preserves stock setting value when backup fails" "stock_custom" "$(settings get secure notification_animation_style)"
: > "$TEST_SETTINGS_DB"
: > "$TEST_SETTINGS_LOG"

# (6) KRİTİK #1 + KRİTİK #2 + YÜKSEK #3 + YÜKSEK #7: restore-on-boot.sh end-to-end
ROB_DIR="$WORK/rob_test"
mkdir -p "$ROB_DIR"
# 6a. PowerKeeper-only backup (uninstalled before first boot): NEVER delete 9 stock settings or touch GMS
: > "$TEST_SETTINGS_DB"
: > "$TEST_SETTINGS_LOG"
: > "$TEST_CMD_LOG"
settings put secure notification_animation_style user_stock_anim
settings put system wake_up_for_notification 1
: > "$TEST_SETTINGS_LOG"
ROB_CONF="$ROB_DIR/restore.conf"
ROB_ATT="$ROB_DIR/restore.attempts"
ROB_SCR="$ROB_DIR/restore.sh"
ROB_SND="$ROB_DIR/sound.json"
printf 'powerkeeper_gms_control=true\npowerkeeper_user:com.google.android.gms:exists=0\npowerkeeper_user:com.android.vending:exists=0\n' > "$ROB_CONF"
: > "$ROB_SCR"
(
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0 XNF_RETRY_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh succeeds on PowerKeeper-only backup" 0 "$?"
check "restore-on-boot.sh does NOT delete stock 9 settings when no settings backup exists" "user_stock_anim" "$(settings get secure notification_animation_style)"
check "restore-on-boot.sh does NOT strip GMS Doze whitelist without gms_user_whitelisted=0" 0 "$(grep -Fc 'deviceidle whitelist -com.google.android.gms' "$TEST_CMD_LOG")"
check "restore-on-boot.sh does NOT reset GMS AppOps without gms_appop:* backup" 0 "$(grep -Fc 'appops set com.google.android.gms' "$TEST_CMD_LOG")"

# 6b. Sound backup *_sys / *_glob namespace separation + legacy fallback
: > "$TEST_SETTINGS_DB"
: > "$TEST_SETTINGS_LOG"
settings put global obtain_mute_when_off_body 0
settings put system obtain_mute_when_off_body 0
settings put system notification_cooldown_enabled 0
settings put global notification_cooldown_enabled 0
: > "$ROB_CONF"
: > "$ROB_SCR"
printf '{"rnm_mute":"5000","rnm_seq_time":"null","rnm_seq_num":"null","cooldown_en":"1","cooldown_en_sys":"1","cooldown_en_glob":"null","cooldown_all":"null","cooldown_all_sys":"null","cooldown_all_glob":"null","cooldown_vib":"null","cooldown_vib_sys":"null","cooldown_vib_glob":"null","mute_off_body":"1","mute_off_body_sys":"null","mute_off_body_glob":"1"}\n' > "$ROB_SND"
(
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0 XNF_RETRY_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh restores global obtain_mute_when_off_body=1" "1" "$(settings get global obtain_mute_when_off_body)"
check "restore-on-boot.sh does NOT leak obtain_mute_when_off_body=1 into system namespace" "null" "$(settings get system obtain_mute_when_off_body)"
check "restore-on-boot.sh restores system notification_cooldown_enabled=1" "1" "$(settings get system notification_cooldown_enabled)"
check "restore-on-boot.sh does NOT leak notification_cooldown_enabled=1 into global namespace" "null" "$(settings get global notification_cooldown_enabled)"

# Legacy single-key sound backup compatibility
: > "$TEST_SETTINGS_DB"
: > "$ROB_CONF"
: > "$ROB_SCR"
printf '{"rnm_mute":"3000","rnm_seq_time":"null","rnm_seq_num":"null","cooldown_en":"1","cooldown_all":"null","cooldown_vib":"null","mute_off_body":"1"}\n' > "$ROB_SND"
(
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0 XNF_RETRY_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh legacy single-key sound backup restores global mute_off_body=1" "1" "$(settings get global obtain_mute_when_off_body)"
check "restore-on-boot.sh legacy single-key sound backup does NOT leak mute_off_body=1 into system" "null" "$(settings get system obtain_mute_when_off_body)"

# 6c. Exit-0 provider exception on PowerKeeper / Unfold triggers RESTORE_FAILED=1 & preserves restore artifacts
rm -f "$ROB_ATT" "$ROB_SND"
printf 'unfold_imp:com.example.chat=-1\npowerkeeper_gms_control=true\npowerkeeper_user:com.google.android.gms:exists=0\n' > "$ROB_CONF"
: > "$ROB_SCR"
(
    export TEST_CONTENT_EXIT0_ERR=1
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0
    export XNF_PK_RETRIES=2 XNF_UNFOLD_RETRIES=2 XNF_RETRY_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh exits 1 on exit-0 provider exception (Unfold + PowerKeeper)" 1 "$?"
check "restore-on-boot.sh records attempt=1 in RESTORE_ATTEMPTS" "1" "$(cat "$ROB_ATT" 2>/dev/null | tr -cd '0-9')"
check "restore-on-boot.sh keeps RESTORE_CONF & RESTORE_SCRIPT for next boot retry" 1 "$([ -f "$ROB_CONF" ] && [ -f "$ROB_SCR" ] && echo 1 || echo 0)"

# Unfold-only failure must NOT be masked by succeeding PowerKeeper restore
rm -f "$ROB_ATT"
printf 'unfold_imp:com.example.chat=1\npowerkeeper_gms_control=true\npowerkeeper_user:com.google.android.gms:exists=0\n' > "$ROB_CONF"
: > "$ROB_SCR"
(
    export TEST_CONTENT_FAIL_UNFOLD=1
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0
    export XNF_PK_RETRIES=1 XNF_UNFOLD_RETRIES=2 XNF_RETRY_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh preserves Unfold RESTORE_FAILED=1 even when PowerKeeper succeeds" 1 "$?"
check "restore-on-boot.sh keeps RESTORE_CONF when Unfold fails" 1 "$([ -f "$ROB_CONF" ] && echo 1 || echo 0)"

# 6c2. The 9 lock screen / AOD settings come back; rows of Dual Apps users too
rm -f "$ROB_ATT"
: > "$TEST_SETTINGS_DB"
: > "$TEST_CONTENT_LOG"
settings put secure notification_animation_style module_value
settings put system wake_up_for_notification 1
settings put secure lock_screen_allow_private_notifications 1
printf 'secure:notification_animation_style=none\nsystem:wake_up_for_notification=null\nsecure:lock_screen_allow_private_notifications=0\npowerkeeper_gms_control=true\npowerkeeper_user:com.google.android.gms:exists=1\npowerkeeper_user:com.google.android.gms:bg_control=miuiAuto\npowerkeeper_user:999:com.google.android.gms:exists=1\npowerkeeper_user:999:com.google.android.gms:bg_control=restrictBg\n' > "$ROB_CONF"
: > "$ROB_SCR"
(
    export TEST_PK_USER_ROW="Row: 0 _id=1, userId=0, pkgName=com.google.android.gms, bgControl=noRestrict"
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0 XNF_RETRY_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh restores the captured lock screen settings" "0 none null 0" \
    "$? $(settings get secure notification_animation_style) $(settings get system wake_up_for_notification) $(settings get secure lock_screen_allow_private_notifications)"
check "restore-on-boot.sh restores the PowerKeeper rows of user 0 and of Dual Apps user 999" "1 1" \
    "$(grep -c "^update .*bgControl:s:miuiAuto.*userId=0" "$TEST_CONTENT_LOG") $(grep -c "^update .*bgControl:s:restrictBg.*userId=999" "$TEST_CONTENT_LOG")"

# 6c3. The app pre-launch property comes back, an unset one as empty
for _ps_old in true ""; do
    rm -f "$ROB_ATT"
    printf 'false\n' > "$TEST_PRESTART_STATE"
    printf 'prop:persist.sys.miui.prestart=%s\n' "$_ps_old" > "$ROB_CONF"
    : > "$ROB_SCR"
    (
        export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
        export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
        export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
        export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0 XNF_RETRY_SLEEP=0
        sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
    )
    check "restore-on-boot.sh puts prestart back to '$_ps_old'" "0 $_ps_old" "$? $(cat "$TEST_PRESTART_STATE")"
done
unset TEST_PRESTART_STATE

# 6d. Direct Boot locked CE exits 0 without burning RESTORE_ATTEMPTS budget
rm -f "$ROB_ATT"
printf 'powerkeeper_gms_control=true\n' > "$ROB_CONF"
: > "$ROB_SCR"
(
    export TEST_CE_AVAILABLE="false"
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=1 XNF_CE_SLOW_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh Direct Boot locked CE exits 0 cleanly" 0 "$?"
check "restore-on-boot.sh Direct Boot locked CE does not burn RESTORE_ATTEMPTS" 0 "$([ -e "$ROB_ATT" ] && echo 1 || echo 0)"
check "restore-on-boot.sh Direct Boot locked CE preserves RESTORE_CONF" 1 "$([ -f "$ROB_CONF" ] && echo 1 || echo 0)"

# (7) ORTA #9: uninstall.sh cleans all lock/tmp residue, restores fsi_appop without fcm_wake.conf, never forces gms_control=true
UNIN_MOD="$WORK/unin_mod"
UNIN_DS="$WORK/unin_data_sys"
UNIN_ADB="$WORK/unin_adb"
mkdir -p "$UNIN_MOD" "$UNIN_DS/fcm_wake.conf.lock" "$UNIN_DS/fcm_sync.lock" "$UNIN_DS/fcm_synced_channels.txt.lock" "$UNIN_DS/fcm_sound.lock.d.stale.123" "$UNIN_ADB/service.d"
: > "$UNIN_DS/fcm_sync_ok.tmp.42"
: > "$UNIN_DS/fcm_synced_channels.txt.tmp.42"
cp "$DIR/module/common.sh" "$UNIN_MOD/common.sh"
cp "$DIR/module/restore-on-boot.sh" "$UNIN_MOD/restore-on-boot.sh"
# Deliberately NO fcm_wake.conf, stock gms_control=false, and fsi_appop backup present
cat > "$UNIN_MOD/stock_settings.conf" <<'EOF'
powerkeeper_gms_control=false
powerkeeper_user:com.google.android.gms:exists=0
fsi_appop:com.example.voip:USE_FULL_SCREEN_INTENT=default
fsi_appop:com.example.voip:10020=allow
fsi_appop:com.example.voip:10021=ignore
EOF
sed -e "s|/data/system|$UNIN_DS|g" \
    -e "s|/data/adb|$UNIN_ADB|g" \
    -e "s|/data/dalvik-cache|$WORK/unin_dc|g" \
    -e "s|/data/local/tmp|$WORK/unin_tmp|g" \
    "$DIR/module/uninstall.sh" > "$UNIN_MOD/uninstall.sh"
chmod 0755 "$UNIN_MOD/uninstall.sh"
: > "$TEST_CONTENT_LOG"
: > "$TEST_CMD_LOG"
(
    export TEST_CONTENT_EXIT0_ERR=1
    sh "$UNIN_MOD/uninstall.sh" >/dev/null 2>&1
)
check "uninstall.sh succeeds" 0 "$?"
check "uninstall.sh removes all fcm_*.lock* and fcm_sync_ok.tmp.* residue" 0 \
    "$(ls -d "$UNIN_DS"/fcm_*.lock* "$UNIN_DS"/fcm_sync_ok.tmp.* "$UNIN_DS"/fcm_synced_channels.txt.tmp.* 2>/dev/null | wc -l | tr -cd '0-9')"
check "uninstall.sh restores FSI AppOps from stock_settings.conf even without fcm_wake.conf" 1 \
    "$(grep -Fq 'appops set com.example.voip 10021 ignore' "$TEST_CMD_LOG" && echo 1 || echo 0)"
check "uninstall.sh stages fsi_pkg:com.example.voip into RESTORE_CONF without fcm_wake.conf" 1 \
    "$(grep -Fqx 'fsi_pkg:com.example.voip' "$UNIN_ADB/fcm_notification_fix_restore.conf" && echo 1 || echo 0)"
check "uninstall.sh NEVER writes hardcoded value:s:true when stock powerkeeper_gms_control=false fails" 0 \
    "$(grep -Fc 'value:s:true' "$TEST_CONTENT_LOG")"

# (8) YÜKSEK #8 + ORTA #10: hybrid_mount global ignore/blacklist, meta-overlayfs dual-dir & symlink, /system/system_ext AOT, repatch.sh safety
mkdir -p "$ADB/modules/hybrid_mount" "$ADB/hybrid-mount"
printf 'metamodule=1\n' > "$ADB/modules/hybrid_mount/module.prop"
: > "$ADB/modules/hybrid_mount/metamount.sh"
ln -sfn "$ADB/modules/hybrid_mount" "$ADB/metamodule"
printf 'default_mode = "ignore"\n' > "$ADB/hybrid-mount/config.toml"
check "Hybrid Mount top-level default_mode=ignore refuses delegation" 1 "$(run_adb_check 'metamodule_will_mount; echo $?')"
cat > "$ADB/hybrid-mount/config.toml" <<'TOML'
default_mode = "ignore"
[rules.fcm_notification_fix]
mode = "overlay"
TOML
check "Hybrid Mount per-module mode=overlay overrides global default_mode=ignore" 0 "$(run_adb_check 'metamodule_will_mount; echo $?')"
printf '# "fcm_notification_fix"\n' > "$ADB/hybrid-mount/module_blacklist.toml"
check "Hybrid Mount ignores commented entry in module_blacklist.toml" 0 "$(run_adb_check 'metamodule_will_mount; echo $?')"
printf 'blacklist = ["fcm_notification_fix"]\n' > "$ADB/hybrid-mount/module_blacklist.toml"
check "Hybrid Mount respects module_blacklist.toml" 1 "$(run_adb_check 'metamodule_will_mount; echo $?')"
rm -rf "$ADB/hybrid-mount" "$ADB/modules/hybrid_mount" "$ADB/metamodule"

mkdir -p "$ADB/modules/meta-overlayfs" "$ADB/meta-overlayfs"
printf 'metamodule=1\n' > "$ADB/modules/meta-overlayfs/module.prop"
printf '#!/system/bin/sh\nexec "$MODDIR/meta-overlayfs"\n' > "$ADB/modules/meta-overlayfs/metamount.sh"
ln -sfn "$ADB/modules/meta-overlayfs" "$ADB/metamodule"
: > "$ADB/meta-overlayfs/modules.img"
check "meta-overlayfs rejects external /data/adb/meta-overlayfs/modules.img" 1 "$(run_adb_check 'metamodule_will_mount; echo $?')"
rm -f "$ADB/meta-overlayfs/modules.img"
printf 'mount modules.img\n' > "$ADB/modules/meta-overlayfs/metainstall.sh"
check "meta-overlayfs rejects modules.img reference in metainstall.sh" 1 "$(run_adb_check 'metamodule_will_mount; echo $?')"
rm -rf "$ADB/meta-overlayfs" "$ADB/modules/meta-overlayfs" "$ADB/metamodule"

# Symlink /system/system_ext canonicalization in jar_to_system_oat_base & stage_system_aot_overlay
SYM_ROOT="$WORK/sym_oat_root"
SYM_MOD="$WORK/sym_oat_mod"
mkdir -p "$SYM_ROOT/system" "$SYM_ROOT/system_ext/framework/oat/arm64" "$SYM_MOD/cache/arm64"
ln -sfn ../system_ext "$SYM_ROOT/system/system_ext"
check "jar_to_system_oat_base canonicalizes symlinked /system/system_ext" "/system_ext/framework/oat/arm64/miui-services" \
    "$(SYSTEM_OAT_ROOT_PREFIX="$SYM_ROOT" jar_to_system_oat_base /system/system_ext/framework/miui-services.jar arm64)"
printf 'odex\n' > "$SYM_MOD/cache/arm64/miui.dex"
printf 'vdex\n' > "$SYM_MOD/cache/arm64/miui.vdex"
printf 'miui.dex\nmiui.vdex\n' > "$SYM_MOD/cache/arm64/$AOT_CACHE_MANIFEST"
printf 'miui.dex|/system/system_ext/framework/oat/arm64/miui-services.odex\nmiui.vdex|/system/system_ext/framework/oat/arm64/miui-services.vdex\n' > "$SYM_MOD/cache/arm64/$AOT_SYS_MAP"
SYM_STAGED="$(SYSTEM_OAT_ROOT_PREFIX="$SYM_ROOT" stage_system_aot_overlay "$SYM_MOD" arm64 hybrid_mount)"
check "stage_system_aot_overlay stages symlinked /system/system_ext miui-services pair" 2 "$SYM_STAGED"
check "staged symlinked miui-services.odex lands under system/system_ext/..." 1 \
    "$([ -s "$SYM_MOD/system/system_ext/framework/oat/arm64/miui-services.odex" ] && echo 1 || echo 0)"

# post-fs-data.sh meta-overlayfs real top-level system_ext/ dir (no /system/system_ext SAR shadowing) + partial AOT cleanup (core_ok=0)
MO_MOD="$WORK/mo_pfd_mod"
MO_ADB="$WORK/mo_pfd_adb"
MO_DC="$WORK/mo_pfd_dc"
mkdir -p "$MO_MOD/framework" "$MO_MOD/cache/arm64" "$MO_ADB/modules/meta-overlayfs" "$MO_DC/arm64"
printf 'metamodule=1\n' > "$MO_ADB/modules/meta-overlayfs/module.prop"
: > "$MO_ADB/modules/meta-overlayfs/metamount.sh"
ln -sfn "$MO_ADB/modules/meta-overlayfs" "$MO_ADB/metamodule"
python3 - "$MO_MOD/framework/services.jar" "$MO_MOD/framework/miui-services.jar" <<'PY'
import sys
for p in sys.argv[1:]:
    with open(p, "wb") as f:
        f.write(b"FcmWakeFilter" + b"X" * 1050000)
PY
# Only services AOT pair (missing miui-services -> core_ok=0 -> partial overlay AOT MUST be cleaned!)
printf 'srv-odex' > "$MO_MOD/cache/arm64/system@framework@services.jar@classes.dex"
printf 'srv-vdex' > "$MO_MOD/cache/arm64/system@framework@services.jar@classes.vdex"
printf 'system@framework@services.jar@classes.dex\nsystem@framework@services.jar@classes.vdex\n' > "$MO_MOD/cache/arm64/$AOT_CACHE_MANIFEST"
printf 'system@framework@services.jar@classes.dex|/system/framework/oat/arm64/services.odex\nsystem@framework@services.jar@classes.vdex|/system/framework/oat/arm64/services.vdex\n' > "$MO_MOD/cache/arm64/$AOT_SYS_MAP"
get_rom_fingerprint > "$MO_MOD/rom.fingerprint"
sed -e "s|/data/adb|$MO_ADB|g" "$DIR/module/common.sh" > "$MO_MOD/common.sh"
cat >> "$MO_MOD/common.sh" <<'EOF'
live_miui_services() { echo "/system_ext/framework/miui-services.jar"; }
EOF
sed -e "s|/data/adb|$MO_ADB|g" \
    -e "s|/data/dalvik-cache|$MO_DC|g" \
    -e 's|\[ ! -e "\$SERVICES_DST" \]|false|g' \
    -e 's|\[ ! -e "\$MIUI_DST" \]|false|g' \
    "$DIR/module/post-fs-data.sh" > "$MO_MOD/post-fs-data.sh"
chmod 0755 "$MO_MOD/post-fs-data.sh"
(
    DALVIK_CACHE_ROOT="$MO_DC"
    export DALVIK_CACHE_ROOT
    sh "$MO_MOD/post-fs-data.sh" >/dev/null 2>&1
)
check "post-fs-data.sh meta-overlayfs places miui-services.jar in real top-level system_ext/ dir" 1 \
    "$([ -d "$MO_MOD/system_ext" ] && [ ! -L "$MO_MOD/system_ext" ] && [ -s "$MO_MOD/system_ext/framework/miui-services.jar" ] && echo 1 || echo 0)"
check "post-fs-data.sh meta-overlayfs never creates system/system_ext (no SAR symlink shadowing)" 0 \
    "$([ -e "$MO_MOD/system/system_ext" ] || [ -L "$MO_MOD/system/system_ext" ] && echo 1 || echo 0)"
check "post-fs-data.sh meta-overlayfs stages services.jar under system/framework/" 1 \
    "$([ -s "$MO_MOD/system/framework/services.jar" ] && echo 1 || echo 0)"
check "post-fs-data.sh core_ok=0 purges partial overlay oat/ dir from system/" 0 \
    "$([ -e "$MO_MOD/system/framework/oat/arm64/services.odex" ] && echo 1 || echo 0)"
check "post-fs-data.sh core_ok=0 falls back to deploying dalvik-cache" 1 \
    "$([ -s "$MO_DC/arm64/system@framework@services.jar@classes.dex" ] && echo 1 || echo 0)"

# post-fs-data.sh stealth AOT partial rollback (core_ok=0) unmounts partial AOT & clears tmpfs before dalvik-cache fallback
ST_MOD="$WORK/st_aot_mod"
ST_SYS="$WORK/st_aot_sys"
ST_DC="$WORK/st_aot_dc"
ST_DEV="$WORK/st_aot_dev"
ST_UMOUNT_LOG="$WORK/st_umount.log"
mkdir -p "$ST_MOD/framework" "$ST_MOD/cache/arm64" "$ST_SYS/system/framework/oat/arm64" "$ST_SYS/system_ext/framework/oat/arm64" "$ST_DC/arm64" "$ST_DEV" "$WORK/st_bin"
: > "$ST_UMOUNT_LOG"
python3 - "$ST_MOD/framework/services.jar" "$ST_MOD/framework/miui-services.jar" <<'PY'
import sys
for p in sys.argv[1:]:
    with open(p, "wb") as f:
        f.write(b"FcmWakeFilter" + b"X" * 1050000)
PY
printf 'stock-svc' > "$ST_SYS/system/framework/services.jar"
printf 'stock-miui' > "$ST_SYS/system_ext/framework/miui-services.jar"
printf 'stock-srv-odex' > "$ST_SYS/system/framework/oat/arm64/services.odex"
printf 'stock-srv-vdex' > "$ST_SYS/system/framework/oat/arm64/services.vdex"
# Archive has ONLY services.odex/vdex (missing miui-services -> core_ok=0)
printf 'new-srv-odex' > "$ST_MOD/cache/arm64/system@framework@services.jar@classes.dex"
printf 'new-srv-vdex' > "$ST_MOD/cache/arm64/system@framework@services.jar@classes.vdex"
printf 'system@framework@services.jar@classes.dex\nsystem@framework@services.jar@classes.vdex\n' > "$ST_MOD/cache/arm64/$AOT_CACHE_MANIFEST"
printf 'system@framework@services.jar@classes.dex|%s/system/framework/oat/arm64/services.odex\nsystem@framework@services.jar@classes.vdex|%s/system/framework/oat/arm64/services.vdex\n' "$ST_SYS" "$ST_SYS" > "$ST_MOD/cache/arm64/$AOT_SYS_MAP"
get_rom_fingerprint > "$ST_MOD/rom.fingerprint"
sed -e "s|/system_ext/framework/miui-services.jar|$ST_SYS/system_ext/framework/miui-services.jar|g" \
    -e "s|/data/adb|$WORK/st_no_adb|g" \
    "$DIR/module/common.sh" > "$ST_MOD/common.sh"
sed -e "s|/data/dalvik-cache|$ST_DC|g" \
    -e "s|/system/framework/services.jar|$ST_SYS/system/framework/services.jar|g" \
    -e "s|/system_ext/framework/miui-services.jar|$ST_SYS/system_ext/framework/miui-services.jar|g" \
    -e "s|/dev/\.fcm_stage_|$ST_DEV/.fcm_stage_|g" \
    -e "s|/data/adb|$WORK/st_no_adb|g" \
    "$DIR/module/post-fs-data.sh" > "$ST_MOD/post-fs-data.sh"
# Relax target root regex in test copy to allow $ST_SYS prefix (fail loudly if pattern drifts)
python3 - "$ST_MOD/post-fs-data.sh" "$ST_SYS" <<'PY'
import sys
p, st_sys = sys.argv[1], sys.argv[2]
s = open(p, encoding="utf-8").read()
old = 'if (tgt !~ /^\\/(system|system_ext|product)\\//) next'
assert old in s, f"expected pattern not found in {p}"
esc = st_sys.replace("/", "\\/")
s = s.replace(old, f'if (tgt !~ /^({esc}|\\/(system|system_ext|product))\\//) next', 1)
open(p, "w", encoding="utf-8", newline="\n").write(s)
PY
cat > "$WORK/st_bin/mount" <<'STUB'
#!/usr/bin/env bash
exit 0
STUB
cat > "$WORK/st_bin/umount" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$ST_UMOUNT_LOG"
exit 0
STUB
chmod 0755 "$WORK/st_bin/mount" "$WORK/st_bin/umount" "$ST_MOD/post-fs-data.sh"
(
    PATH="$WORK/st_bin:$PATH"
    DALVIK_CACHE_ROOT="$ST_DC"
    export PATH DALVIK_CACHE_ROOT ST_UMOUNT_LOG
    sh "$ST_MOD/post-fs-data.sh" >/dev/null 2>&1
)
check "post-fs-data.sh stealth AOT core_ok=0 unmounts partial services.odex & services.vdex" 1 \
    "$(grep -Fq "$ST_SYS/system/framework/oat/arm64/services.odex" "$ST_UMOUNT_LOG" && grep -Fq "$ST_SYS/system/framework/oat/arm64/services.vdex" "$ST_UMOUNT_LOG" && echo 1 || echo 0)"
check "post-fs-data.sh stealth AOT core_ok=0 falls back to deploying dalvik-cache" 1 \
    "$([ -s "$ST_DC/arm64/system@framework@services.jar@classes.dex" ] && echo 1 || echo 0)"
check "post-fs-data.sh stealth AOT core_ok=0 leaves no staged tmpfs AOT files behind" 0 \
    "$(find "$ST_DEV" -type f \( -name '*.odex' -o -name '*.vdex' \) 2>/dev/null | wc -l | tr -cd '0-9')"

# repatch.sh: live system/ preservation & atomic stock/ stash (no mixed versions on partial failure)
RP_MOD="$WORK/rp_mod"
RP_LIVE="$WORK/rp_live"
mkdir -p "$RP_MOD/tools" "$RP_MOD/framework" "$RP_MOD/system/framework" "$RP_MOD/stock" "$RP_LIVE/system/framework" "$RP_LIVE/system_ext/framework" "$WORK/rp_bin"
: > "$RP_MOD/tools/patcher.jar"
printf 'live-lowerdir-jar' > "$RP_MOD/system/framework/services.jar"
python3 - "$RP_LIVE/system/framework/services.jar" "$RP_LIVE/system_ext/framework/miui-services.jar" "$RP_MOD/stock/services.jar" "$RP_MOD/stock/miui-services.jar" <<'PY'
import sys
for p in sys.argv[1:3]:
    with open(p, "wb") as f:
        f.write(b"FcmWakeFilter" + b"P" * 1050000)
for p in sys.argv[3:5]:
    with open(p, "wb") as f:
        f.write(b"STOCK" + b"S" * 1050000)
PY
get_rom_fingerprint > "$RP_MOD/stock/fingerprint"
get_rom_fingerprint > "$RP_MOD/rom.fingerprint"
cp "$DIR/module/common.sh" "$RP_MOD/common.sh"
cat >> "$RP_MOD/common.sh" <<EOF
live_miui_services() { echo "$RP_LIVE/system_ext/framework/miui-services.jar"; }
execute_patcher_engine() {
    _o=""
    while [ \$# -gt 0 ]; do
        [ "\$1" = "--out-dir" ] && { _o="\$2"; shift 2; continue; }
        shift
    done
    python3 -c 'import sys; [open(p,"wb").write(b"FcmWakeFilter"+b"N"*1050000) for p in sys.argv[1:]]' "\$_o/services.jar" "\$_o/miui-services.jar"
    return 0
}
verify_patched_jars() { return 0; }
compile_aot_cache() { return 1; }
EOF
sed -e "s|/system/framework/services.jar|$RP_LIVE/system/framework/services.jar|g" \
    -e "s|/data/local/tmp|$WORK/rp_tmp|g" \
    "$DIR/module/repatch.sh" > "$RP_MOD/repatch.sh"
chmod 0755 "$RP_MOD/repatch.sh"
RP_OUT="$(sh "$RP_MOD/repatch.sh" run 2>/dev/null)"
check "repatch.sh run succeeds on live patched system via stock stash" 1 "$(printf '%s\n' "$RP_OUT" | grep -Fqx 'RESULT=OK' && echo 1 || echo 0)"
check "repatch.sh preserves live MODDIR/system/ tree (no ESTALE/ENOENT before reboot)" 1 \
    "$([ -f "$RP_MOD/system/framework/services.jar" ] && echo 1 || echo 0)"

# Atomic stock stash rollback when miui-services.jar copy fails mid-refresh
RP2_MOD="$WORK/rp2_mod"
RP2_LIVE="$WORK/rp2_live"
mkdir -p "$RP2_MOD/tools" "$RP2_MOD/framework" "$RP2_MOD/stock" "$RP2_LIVE/system/framework" "$RP2_LIVE/system_ext/framework"
: > "$RP2_MOD/tools/patcher.jar"
printf 'OLD_SVC_STASH' > "$RP2_MOD/stock/services.jar"
printf 'OLD_MIUI_STASH' > "$RP2_MOD/stock/miui-services.jar"
printf 'OLD_FP\n' > "$RP2_MOD/stock/fingerprint"
printf 'NEW_STOCK_SVC' > "$RP2_LIVE/system/framework/services.jar"
: > "$RP2_LIVE/system_ext/framework/miui-services.jar"
cp "$DIR/module/common.sh" "$RP2_MOD/common.sh"
cat >> "$RP2_MOD/common.sh" <<EOF
live_miui_services() { echo "$RP2_LIVE/system_ext/framework/miui-services.jar"; }
execute_patcher_engine() {
    _o=""
    while [ \$# -gt 0 ]; do
        [ "\$1" = "--out-dir" ] && { _o="\$2"; shift 2; continue; }
        shift
    done
    python3 -c 'import sys; [open(p,"wb").write(b"FcmWakeFilter"+b"N"*1050000) for p in sys.argv[1:]]' "\$_o/services.jar" "\$_o/miui-services.jar"
    return 0
}
verify_patched_jars() { return 0; }
compile_aot_cache() { return 1; }
EOF
sed -e "s|/system/framework/services.jar|$RP2_LIVE/system/framework/services.jar|g" \
    -e "s|/data/local/tmp|$WORK/rp2_tmp|g" \
    "$DIR/module/repatch.sh" > "$RP2_MOD/repatch.sh"
chmod 0755 "$RP2_MOD/repatch.sh"
sh "$RP2_MOD/repatch.sh" run >/dev/null 2>&1
check "repatch.sh atomic stock stash keeps old services.jar when miui-services.jar fails" "OLD_SVC_STASH" "$(cat "$RP2_MOD/stock/services.jar")"
check "repatch.sh atomic stock stash keeps old fingerprint (no mixed-version stash)" "OLD_FP" "$(cat "$RP2_MOD/stock/fingerprint")"

# (9) DÜŞÜK #12 & #13: leading-hyphen pkg rejection, dead STAGE_AOT_CORE_OK removed, customize.sh chmod 0600
check "is_valid_pkg_name rejects leading hyphen (-bad.pkg)" 1 "$(is_valid_pkg_name '-bad.pkg'; echo $?)"
check "is_valid_pkg_name accepts internal hyphen (com.my-app.chat)" 0 "$(is_valid_pkg_name 'com.my-app.chat'; echo $?)"
check "notif_set rejects leading-hyphen package" 1 "$(notif_set '-bad.pkg' on; echo $?)"
check "set_pkg_fold_importance rejects leading-hyphen package" 1 "$(set_pkg_fold_importance '-bad.pkg' 1; echo $?)"
check "apply_fsi_appops rejects leading-hyphen package" 1 "$(apply_fsi_appops "$WORK/data/hyphen_reject.conf" '-bad.pkg'; echo $?)"
check "dead STAGE_AOT_CORE_OK removed from module/common.sh" 0 "$(grep -Fc 'STAGE_AOT_CORE_OK' "$DIR/module/common.sh")"
check "customize.sh re-enforces chmod 0600 on carried-forward stock_settings.conf" 1 \
    "$(grep -Fq 'chmod 0600 "$MODPATH/stock_settings.conf"' "$DIR/module/customize.sh" && echo 1 || echo 0)"

# (10) Red-Team #215 Regressions: apply_unfold_policy rc propagation, sound/GMS/FSI restore failure tracking, uppercase NULL, trailing-newline safety
AUP_FAIL_CONF="$WORK/data/aup_fail_rc.conf"
rm -f "$AUP_FAIL_CONF"
TEST_CONTENT_EXIT0_ERR=1 apply_unfold_policy "$AUP_FAIL_CONF" "OFF" "SELECTED" "" "com.example.chat"
check "apply_unfold_policy OFF->SELECTED returns 1 on content exit-0 provider error" 1 "$?"
TEST_SETTINGS_FAIL_PUT=1 apply_unfold_policy "$AUP_FAIL_CONF" "OFF" "ALL" "" ""
check "apply_unfold_policy OFF->ALL returns 1 when settings put fails" 1 "$?"
AUP_EXEC_DATA="$WORK/data_aup_exec"
mkdir -p "$AUP_EXEC_DATA"
rm -f "$EXEC_MOD/stock_settings.conf"
AUP_EXEC_RES="$(TMPDIR="$AUP_EXEC_DATA" TEST_CONTENT_EXIT0_ERR=1 sh "$EXEC_MOD/webroot/cgi-bin/exec" save_config '{"mode":"ALL","packages":[],"unfold_mode":"SELECTED","unfold_packages":["com.example.chat"]}')"
check "cgi-bin/exec save_config emits unfold_applied=false + warning when apply_unfold_policy fails" 0 \
    "$(python3 -c 'import json,sys; d=json.loads(sys.argv[1]); assert d["status"]=="ok" and d.get("unfold_applied") is False and d.get("warning")' "$AUP_EXEC_RES" 2>/dev/null; echo $?)"

# restore-on-boot.sh: sound restore failure keeps backup & script, and uppercase "NULL" deletes instead of writing literal "NULL"
rm -f "$ROB_ATT" "$ROB_CONF"
: > "$ROB_CONF"
: > "$ROB_SCR"
printf '{"rnm_mute":"5000","rnm_seq_time":"NULL","rnm_seq_num":"NULL","cooldown_en_sys":"1","cooldown_en_glob":"NULL","cooldown_all_sys":"NULL","cooldown_all_glob":"NULL","cooldown_vib_sys":"NULL","cooldown_vib_glob":"NULL","mute_off_body_sys":"NULL","mute_off_body_glob":"1"}\n' > "$ROB_SND"
(
    export TEST_SETTINGS_FAIL_PUT=1
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0 XNF_RETRY_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh returns 1 when sound settings restore fails" 1 "$?"
check "restore-on-boot.sh preserves sound backup & script on sound restore failure" 1 \
    "$([ -f "$ROB_SND" ] && [ -f "$ROB_SCR" ] && [ "$(cat "$ROB_ATT" 2>/dev/null | tr -cd '0-9')" = "1" ] && echo 1 || echo 0)"

: > "$TEST_SETTINGS_DB"
settings put system random_note_mode_mute_time_interval_ms 0
settings put global obtain_mute_when_off_body 0
rm -f "$ROB_ATT"
: > "$ROB_CONF"
: > "$ROB_SCR"
printf '{"rnm_mute":"NULL","rnm_seq_time":"NULL","rnm_seq_num":"NULL","cooldown_en_sys":"NULL","cooldown_en_glob":"NULL","cooldown_all_sys":"NULL","cooldown_all_glob":"NULL","cooldown_vib_sys":"NULL","cooldown_vib_glob":"NULL","mute_off_body_sys":"NULL","mute_off_body_glob":"NULL"}\n' > "$ROB_SND"
(
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0 XNF_RETRY_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh deletes setting on uppercase NULL (never writes literal NULL)" "null" "$(settings get system random_note_mode_mute_time_interval_ms)"
check "restore-on-boot.sh deletes mute_off_body on uppercase NULL" "null" "$(settings get global obtain_mute_when_off_body)"

# restore-on-boot.sh: GMS Doze/AppOps & FSI AppOps failures set RESTORE_FAILED=1; uninstalled FSI pkg is skipped cleanly
rm -f "$ROB_ATT" "$ROB_SND"
cat > "$ROB_CONF" <<'EOF'
gms_user_whitelisted=0
gms_appop:RUN_IN_BACKGROUND=default
fsi_pkg:com.example.voip
fsi_appop:com.example.voip:USE_FULL_SCREEN_INTENT=default
fsi_appop:com.example.voip:10020=allow
fsi_appop:com.example.voip:10021=ignore
EOF
: > "$ROB_SCR"
(
    export TEST_DEVICEIDLE_FAIL=1 TEST_APPOPS_FAIL=1
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0 XNF_RETRY_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh returns 1 when GMS Doze/AppOps or FSI AppOps restore fails" 1 "$?"
check "restore-on-boot.sh keeps RESTORE_CONF & RESTORE_SCRIPT on GMS/FSI failure" 1 \
    "$([ -f "$ROB_CONF" ] && [ -f "$ROB_SCR" ] && echo 1 || echo 0)"

rm -f "$ROB_ATT" "$ROB_SND"
cat > "$ROB_CONF" <<'EOF'
fsi_pkg:com.removed.voip
fsi_appop:com.removed.voip:10021=ignore
EOF
: > "$ROB_SCR"
: > "$TEST_CMD_LOG"
(
    export TEST_PM_MISSING_PKG="com.removed.voip" TEST_APPOPS_FAIL=1
    export RESTORE_CONF="$ROB_CONF" RESTORE_SOUND_BACKUP="$ROB_SND" RESTORE_ATTEMPTS="$ROB_ATT" RESTORE_SCRIPT="$ROB_SCR"
    export MODULE_DIR="$ROB_DIR/no_mod" MODULE_UPDATE_DIR="$ROB_DIR/no_mod_upd"
    export XNF_RESTORE_SETTLE_SLEEP=0 XNF_SVC_WAIT_TRIES=1 XNF_SVC_WAIT_SLEEP=0
    export XNF_CE_FAST_TRIES=1 XNF_CE_FAST_SLEEP=0 XNF_CE_SLOW_TRIES=0 XNF_CE_SLOW_SLEEP=0 XNF_RETRY_SLEEP=0
    sh "$DIR/module/restore-on-boot.sh" >/dev/null 2>&1
)
check "restore-on-boot.sh skips uninstalled FSI pkg cleanly (rc=0, no false retry)" 0 "$?"
check "restore-on-boot.sh does not invoke cmd appops set for uninstalled FSI pkg" 0 \
    "$(grep -Fc 'com.removed.voip' "$TEST_CMD_LOG")"

# ORTA #4: stock_settings.conf missing trailing newline never merges appended fsi_pkg: or backup keys
UNIN_NL_MOD="$WORK/unin_nl_mod"
UNIN_NL_DS="$WORK/unin_nl_ds"
UNIN_NL_ADB="$WORK/unin_nl_adb"
mkdir -p "$UNIN_NL_MOD" "$UNIN_NL_DS" "$UNIN_NL_ADB/service.d"
cp "$DIR/module/common.sh" "$UNIN_NL_MOD/common.sh"
cp "$DIR/module/restore-on-boot.sh" "$UNIN_NL_MOD/restore-on-boot.sh"
printf 'unfold_user_fold=-3' > "$UNIN_NL_MOD/stock_settings.conf"
printf 'MODE=ALL\nFSI_PKG=com.example.voip\n' > "$UNIN_NL_DS/fcm_wake.conf"
sed -e "s|/data/system|$UNIN_NL_DS|g" \
    -e "s|/data/adb|$UNIN_NL_ADB|g" \
    -e "s|/data/dalvik-cache|$WORK/unin_nl_dc|g" \
    -e "s|/data/local/tmp|$WORK/unin_nl_tmp|g" \
    "$DIR/module/uninstall.sh" > "$UNIN_NL_MOD/uninstall.sh"
chmod 0755 "$UNIN_NL_MOD/uninstall.sh"
sh "$UNIN_NL_MOD/uninstall.sh" >/dev/null 2>&1
check "uninstall.sh preserves separate unfold_user_fold=-3 line when stock_settings.conf lacks trailing LF" 1 \
    "$(grep -Fqx 'unfold_user_fold=-3' "$UNIN_NL_ADB/fcm_notification_fix_restore.conf" && echo 1 || echo 0)"
check "uninstall.sh appends fsi_pkg:com.example.voip on its own line (no line merge)" 1 \
    "$(grep -Fqx 'fsi_pkg:com.example.voip' "$UNIN_NL_ADB/fcm_notification_fix_restore.conf" && echo 1 || echo 0)"

# A power cut between uninstall.sh and the removal of the module makes it run again
printf '{"rnm_mute":"5000"}\n' > "$UNIN_NL_DS/fcm_sound_backup.json"
sh "$UNIN_NL_MOD/uninstall.sh" >/dev/null 2>&1
sh "$UNIN_NL_MOD/uninstall.sh" >/dev/null 2>&1
rm -f "$UNIN_NL_MOD/stock_settings.conf"
sh "$UNIN_NL_MOD/uninstall.sh" >/dev/null 2>&1
check "uninstall.sh run again keeps the staged settings and sound backups" "1 1" \
    "$(grep -Fxc 'unfold_user_fold=-3' "$UNIN_NL_ADB/fcm_notification_fix_restore.conf") $(grep -c rnm_mute "$UNIN_NL_ADB/fcm_notification_fix_sound_backup.json")"

# customize.sh over an unfinished uninstall takes its backups over; an existing backup stays
adopt_pending() (
    MODPATH="$1"
    ui_print() { :; }
    eval "$(sed -n '/^_pend=/,/^# Initialize default FCM/p' "$DIR/module/customize.sh" |
        sed -e "s|/data/system|$UNIN_NL_DS|g" -e "s|/data/adb|$UNIN_NL_ADB|g")"
)
ADOPT_MOD="$WORK/adopt_mod"
mkdir -p "$ADOPT_MOD"
printf 'secure:notification_animation_style=none\nfsi_appop:com.example.voip:10020=ignore\nfsi_pkg:com.example.voip\n' > "$UNIN_NL_ADB/fcm_notification_fix_restore.conf"
rm -f "$UNIN_NL_DS/fcm_sound_backup.json"
adopt_pending "$ADOPT_MOD"
check "customize.sh takes over the backup of an unfinished uninstall" "secure:notification_animation_style=none fsi_appop:com.example.voip:10020=ignore 1" \
    "$(tr '\n' ' ' < "$ADOPT_MOD/stock_settings.conf")$(grep -c rnm_mute "$UNIN_NL_DS/fcm_sound_backup.json")"
printf 'secure:notification_animation_style=carried\n' > "$ADOPT_MOD/stock_settings.conf"
adopt_pending "$ADOPT_MOD"
check "customize.sh keeps a backup carried over from the installed module" "secure:notification_animation_style=carried" \
    "$(cat "$ADOPT_MOD/stock_settings.conf")"
: > "$TEST_SETTINGS_DB"
: > "$TEST_SETTINGS_LOG"

NL_CONF="$WORK/data/no_trailing_nl.conf"
printf 'custom_key=keep' > "$NL_CONF"
ensure_powerkeeper_backup "$NL_CONF"
check "ensure_powerkeeper_backup preserves separate line when stock_settings.conf lacks trailing LF" 1 \
    "$(grep -Fqx 'custom_key=keep' "$NL_CONF" && grep -q '^powerkeeper_gms_control=' "$NL_CONF" && echo 1 || echo 0)"

# (11) NoMount v2.4.0 proactive guard, 2-stage metamodule->stealth boot-loop fallback,
#      verified SELinux system_file labeling, and stealth-over-NoMount diagnostics
NM_ADB="$WORK/nm24_adb"
NM_MOD="$NM_ADB/modules/fcm_notification_fix"
mkdir -p "$NM_ADB/modules/nomount" "$NM_ADB/nomount" "$NM_MOD"
: > "$NM_ADB/modules/nomount/metamount.sh"
ln -sfn "$NM_ADB/modules/nomount" "$NM_ADB/metamodule"
sed "s|/data/adb|$NM_ADB|g" "$DIR/module/common.sh" > "$WORK/common_nm24.sh"
run_nm24_check() {
    ( . "$WORK/common_nm24.sh"; eval "$1" )
}

# 11a. Version-aware NoMount delegation checks
cat > "$NM_ADB/modules/nomount/module.prop" <<'EOF'
id=nomount
metamodule=true
version=v2.3.1 (785)
versionCode=785
EOF
check "NoMount v2.3.1 (785) delegates normally" "0:nomount:nomount|785" \
    "$(run_nm24_check 'metamodule_will_mount "'"$NM_MOD"'"; echo "$?:$METAMODULE_ID:$METAMODULE_SIG"')"

cat > "$NM_ADB/modules/nomount/module.prop" <<'EOF'
id=nomount
metamodule=true
version=v2.4.0 (875)
versionCode=875
EOF
check "NoMount v2.4.0 (875) proactively refuses delegation (uses stealth mount)" "1:nomount:1" \
    "$(run_nm24_check 'metamodule_will_mount "'"$NM_MOD"'"; rc=$?; [ -n "$METAMODULE_SKIP_REASON" ] && r=1 || r=0; echo "$rc:$METAMODULE_ID:$r"')"

cat > "$NM_ADB/modules/nomount/module.prop" <<'EOF'
id=nomount
metamodule=true
version=v2.4.0
EOF
check "NoMount version=v2.4.0 (without versionCode) proactively refuses delegation" 1 \
    "$(run_nm24_check 'metamodule_will_mount "'"$NM_MOD"'"; echo $?')"

cat > "$NM_ADB/modules/nomount/module.prop" <<'EOF'
id=nomount
metamodule=true
version=custom-test
versionCode=875
EOF
check "NoMount versionCode=875 (regardless of version string) proactively refuses delegation" 1 \
    "$(run_nm24_check 'metamodule_will_mount "'"$NM_MOD"'"; echo $?')"

cat > "$NM_ADB/modules/nomount/module.prop" <<'EOF'
id=nomount
metamodule=true
version=v2.4.1 (890)
versionCode=890
EOF
check "NoMount v2.4.1 (890) delegates when not bypassed" "0:nomount|890" \
    "$(run_nm24_check 'metamodule_will_mount "'"$NM_MOD"'"; echo "$?:$METAMODULE_SIG"')"
printf 'nomount|890\n' > "$NM_MOD/.metamodule_bypass"
check "NoMount v2.4.1 (890) refuses delegation when matching .metamodule_bypass exists" 1 \
    "$(run_nm24_check 'metamodule_will_mount "'"$NM_MOD"'"; echo $?')"
printf 'nomount|875\n' > "$NM_MOD/.metamodule_bypass"
check "Stale .metamodule_bypass (875) does not block NoMount v2.4.1 (890)" 0 \
    "$(run_nm24_check 'metamodule_will_mount "'"$NM_MOD"'"; echo $?')"
rm -f "$NM_MOD/.metamodule_bypass"

# 11b. post-fs-data.sh end-to-end: proactive NoMount v2.4.0 stealth mount + 2-stage fallback
NM_PFD_ADB="$WORK/nm_pfd_adb"
NM_PFD_MOD="$NM_PFD_ADB/modules/fcm_notification_fix"
NM_PFD_SYS="$WORK/nm_pfd_sys"
NM_PFD_DC="$WORK/nm_pfd_dc"
NM_PFD_DEV="$WORK/nm_pfd_dev"
NM_PFD_BIN="$WORK/nm_pfd_bin"
NM_MOUNT_LOG="$WORK/nm_pfd_mount.log"
mkdir -p "$NM_PFD_ADB/modules/nomount" "$NM_PFD_ADB/nomount" \
         "$NM_PFD_MOD/framework" "$NM_PFD_MOD/cache/arm64" \
         "$NM_PFD_SYS/system/framework" "$NM_PFD_SYS/system_ext/framework" \
         "$NM_PFD_DC/arm64" "$NM_PFD_DEV" "$NM_PFD_BIN"
: > "$NM_PFD_ADB/modules/nomount/metamount.sh"
ln -sfn "$NM_PFD_ADB/modules/nomount" "$NM_PFD_ADB/metamodule"
python3 - "$NM_PFD_MOD/framework/services.jar" "$NM_PFD_MOD/framework/miui-services.jar" <<'PY'
import sys
for p in sys.argv[1:]:
    with open(p, "wb") as f:
        f.write(b"FcmWakeFilter" + b"M" * 1050000)
PY
printf 'stock-svc' > "$NM_PFD_SYS/system/framework/services.jar"
printf 'stock-miui' > "$NM_PFD_SYS/system_ext/framework/miui-services.jar"
printf 'aot-odex-keep' > "$NM_PFD_MOD/cache/arm64/system@framework@services.jar@classes.dex"
printf 'system@framework@services.jar@classes.dex\n' > "$NM_PFD_MOD/cache/arm64/$AOT_CACHE_MANIFEST"
get_rom_fingerprint > "$NM_PFD_MOD/rom.fingerprint"

sed "s|/data/adb|$NM_PFD_ADB|g" "$DIR/module/common.sh" > "$NM_PFD_MOD/common.sh"
cat >> "$NM_PFD_MOD/common.sh" <<EOF
live_miui_services() { echo "/system_ext/framework/miui-services.jar"; }
EOF
sed -e "s|/data/adb|$NM_PFD_ADB|g" \
    -e "s|/data/dalvik-cache|$NM_PFD_DC|g" \
    -e "s|/dev/\\.fcm_stage_|$NM_PFD_DEV/.fcm_stage_|g" \
    -e 's|\[ ! -e "\$SERVICES_DST" \]|false|g' \
    -e 's|\[ ! -e "\$MIUI_DST" \]|false|g' \
    -e 's|\[ -e "\$_dst" \]|true|g' \
    "$DIR/module/post-fs-data.sh" > "$NM_PFD_MOD/post-fs-data.sh"
cat > "$NM_PFD_BIN/mount" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "$NM_MOUNT_LOG"
exit 0
STUB
cat > "$NM_PFD_BIN/umount" <<'STUB'
#!/usr/bin/env bash
exit 0
STUB
chmod 0755 "$NM_PFD_BIN/mount" "$NM_PFD_BIN/umount" "$NM_PFD_MOD/post-fs-data.sh"

run_nm_pfd() {
    : > "$NM_MOUNT_LOG"
    (
        PATH="$NM_PFD_BIN:$PATH"
        DALVIK_CACHE_ROOT="$NM_PFD_DC"
        export PATH DALVIK_CACHE_ROOT NM_MOUNT_LOG
        sh "$NM_PFD_MOD/post-fs-data.sh" >/dev/null 2>&1
    )
}

# Proactive NoMount v2.4.0 (875): skips delegation on Boot 1, keeps skip_mount, uses stealth mount
cat > "$NM_PFD_ADB/modules/nomount/module.prop" <<'EOF'
id=nomount
metamodule=true
version=v2.4.0 (875)
versionCode=875
EOF
mkdir -p "$NM_PFD_MOD/system/framework"
: > "$NM_PFD_MOD/system/framework/stale.jar"
run_nm_pfd
check "post-fs-data + NoMount v2.4.0 keeps skip_mount intact (Boot 1)" 1 \
    "$([ -f "$NM_PFD_MOD/skip_mount" ] && echo 1 || echo 0)"
check "post-fs-data + NoMount v2.4.0 removes stale system/ staging tree" 0 \
    "$([ -d "$NM_PFD_MOD/system" ] && echo 1 || echo 0)"
check "post-fs-data + NoMount v2.4.0 stealth-mounts services.jar & miui-services.jar (bind + remount,ro)" 1 \
    "$(mount_log_has_bind_ro "$NM_MOUNT_LOG" "services.jar" && mount_log_has_bind_ro "$NM_MOUNT_LOG" "miui-services.jar" && echo 1 || echo 0)"
check "post-fs-data + NoMount v2.4.0 does NOT write .delegated_metamodule" 0 \
    "$([ -e "$NM_PFD_MOD/.delegated_metamodule" ] && echo 1 || echo 0)"
rm -f "$NM_PFD_MOD/boot_attempts" "$NM_PFD_MOD/repatch.log"

# Future broken metamodule (NoMount v2.4.1 / 890): 2-stage boot-loop auto-fallback
cat > "$NM_PFD_ADB/modules/nomount/module.prop" <<'EOF'
id=nomount
metamodule=true
version=v2.4.1 (890)
versionCode=890
EOF
# Boot 1: delegates cleanly and records boot_attempts=1 + .delegated_metamodule=nomount|890
run_nm_pfd
check "2-stage Boot 1 delegates to NoMount v2.4.1 (clears skip_mount)" 0 \
    "$([ -f "$NM_PFD_MOD/skip_mount" ] && echo 1 || echo 0)"
check "2-stage Boot 1 writes .delegated_metamodule=nomount|890" "nomount|890" \
    "$(cat "$NM_PFD_MOD/.delegated_metamodule" 2>/dev/null || true)"
check "2-stage Boot 1 records boot_attempts=1" "1" \
    "$(cat "$NM_PFD_MOD/boot_attempts" 2>/dev/null || true)"

# Boot 2 (Boot 1 crashed -> boot_attempts=1 & .delegated_metamodule still present):
# MUST auto-bypass nomount|890, preserve $MODDIR/cache, keep skip_mount, NOT disable, and stealth-mount!
run_nm_pfd
check "2-stage Boot 2 does NOT disable module" 0 \
    "$([ -f "$NM_PFD_MOD/disable" ] && echo 1 || echo 0)"
check "2-stage Boot 2 writes sticky .metamodule_bypass=nomount|890" "nomount|890" \
    "$(cat "$NM_PFD_MOD/.metamodule_bypass" 2>/dev/null || true)"
check "2-stage Boot 2 clears transient .delegated_metamodule" 0 \
    "$([ -e "$NM_PFD_MOD/.delegated_metamodule" ] && echo 1 || echo 0)"
check "2-stage Boot 2 keeps skip_mount and drops staged system/" 1 \
    "$([ -f "$NM_PFD_MOD/skip_mount" ] && [ ! -d "$NM_PFD_MOD/system" ] && echo 1 || echo 0)"
check "2-stage Boot 2 preserves AOT cache archive (MODDIR/cache/arm64)" 1 \
    "$([ -s "$NM_PFD_MOD/cache/arm64/system@framework@services.jar@classes.dex" ] && echo 1 || echo 0)"
check "2-stage Boot 2 switches to stealth mount (services + miui bind + remount,ro)" 1 \
    "$(mount_log_has_bind_ro "$NM_MOUNT_LOG" "services.jar" && mount_log_has_bind_ro "$NM_MOUNT_LOG" "miui-services.jar" && echo 1 || echo 0)"
check "2-stage Boot 2 increments boot_attempts to 2 (so hard guard still catches Boot 3)" "2" \
    "$(cat "$NM_PFD_MOD/boot_attempts" 2>/dev/null || true)"

# Simulated successful Boot 2 (service.sh clears boot_attempts, keeps .metamodule_bypass):
# Next reboot on same nomount|890 goes straight to stealth mount on Boot 1!
rm -f "$NM_PFD_MOD/boot_attempts"
run_nm_pfd
check "Subsequent boot on bypassed nomount|890 uses stealth mount immediately" 1 \
    "$([ -f "$NM_PFD_MOD/skip_mount" ] && mount_log_has_bind_ro "$NM_MOUNT_LOG" "services.jar" && mount_log_has_bind_ro "$NM_MOUNT_LOG" "miui-services.jar" && [ "$(cat "$NM_PFD_MOD/boot_attempts" 2>/dev/null)" = "1" ] && echo 1 || echo 0)"

# User updates NoMount to v2.4.2 (900): stale .metamodule_bypass expires and delegation resumes!
rm -f "$NM_PFD_MOD/boot_attempts"
cat > "$NM_PFD_ADB/modules/nomount/module.prop" <<'EOF'
id=nomount
metamodule=true
version=v2.4.2 (900)
versionCode=900
EOF
run_nm_pfd
check "Updating NoMount to v2.4.2 (900) expires stale .metamodule_bypass" 0 \
    "$([ -e "$NM_PFD_MOD/.metamodule_bypass" ] && echo 1 || echo 0)"
check "Updating NoMount to v2.4.2 (900) resumes metamodule delegation" 1 \
    "$([ ! -f "$NM_PFD_MOD/skip_mount" ] && [ "$(cat "$NM_PFD_MOD/.delegated_metamodule" 2>/dev/null)" = "nomount|900" ] && echo 1 || echo 0)"

# Hard boot-loop guard (Boot 3: stealth ALSO failed -> boot_attempts=2 -> disable & clean cache)
printf '2\n' > "$NM_PFD_MOD/boot_attempts"
printf 'nomount|900\n' > "$NM_PFD_MOD/.metamodule_bypass"
run_nm_pfd
check "Hard boot-loop guard (attempts=2) disables module and cleans bypass/delegation/cache" 1 \
    "$([ -f "$NM_PFD_MOD/disable" ] && [ ! -e "$NM_PFD_MOD/boot_attempts" ] && [ ! -e "$NM_PFD_MOD/.delegated_metamodule" ] && [ ! -e "$NM_PFD_MOD/.metamodule_bypass" ] && [ ! -d "$NM_PFD_MOD/cache/arm64" ] && echo 1 || echo 0)"

# 11c. label_staged_system_tree & post-fs-data.sh SELinux fail-closed tests
SE_ROOT="$WORK/se_sys"
mkdir -p "$SE_ROOT/framework" "$SE_ROOT/system_ext/framework"
: > "$SE_ROOT/framework/services.jar"
: > "$SE_ROOT/system_ext/framework/miui-services.jar"
SE_BIN="$WORK/se_bin"
mkdir -p "$SE_BIN"
cat > "$SE_BIN/chcon_ok" <<'STUB'
#!/usr/bin/env bash
exit 0
STUB
cat > "$SE_BIN/chcon_fail" <<'STUB'
#!/usr/bin/env bash
exit 1
STUB
cat > "$SE_BIN/ls_sysfile" <<'STUB'
#!/usr/bin/env bash
echo "u:object_r:system_file:s0 ${@: -1}"
STUB
cat > "$SE_BIN/ls_adbdata" <<'STUB'
#!/usr/bin/env bash
echo "u:object_r:adb_data_file:s0 ${@: -1}"
STUB
chmod 0755 "$SE_BIN"/chcon_* "$SE_BIN"/ls_*

check "label_staged_system_tree fails closed when chcon returns non-zero (SELinux active)" 1 \
    "$(XNF_SELINUX_ACTIVE=1 XNF_CHCON_BIN="$SE_BIN/chcon_fail" XNF_LS_BIN="$SE_BIN/ls_sysfile" label_staged_system_tree "$SE_ROOT" "framework/services.jar" "system_ext/framework/miui-services.jar"; echo $?)"
check "label_staged_system_tree fails closed when ls -dZ reports adb_data_file (SELinux active)" 1 \
    "$(XNF_SELINUX_ACTIVE=1 XNF_CHCON_BIN="$SE_BIN/chcon_ok" XNF_LS_BIN="$SE_BIN/ls_adbdata" label_staged_system_tree "$SE_ROOT" "framework/services.jar" "system_ext/framework/miui-services.jar"; echo $?)"
check "label_staged_system_tree passes when chcon succeeds and ls -dZ confirms system_file" 0 \
    "$(XNF_SELINUX_ACTIVE=1 XNF_CHCON_BIN="$SE_BIN/chcon_ok" XNF_LS_BIN="$SE_BIN/ls_sysfile" label_staged_system_tree "$SE_ROOT" "framework/services.jar" "system_ext/framework/miui-services.jar"; echo $?)"

# post-fs-data.sh with SELinux verification failure MUST refuse delegation and fall back to stealth mount
rm -f "$NM_PFD_MOD/disable" "$NM_PFD_MOD/boot_attempts" "$NM_PFD_MOD/.delegated_metamodule" "$NM_PFD_MOD/.metamodule_bypass" "$NM_PFD_MOD/repatch.log"
: > "$NM_MOUNT_LOG"
(
    PATH="$NM_PFD_BIN:$PATH"
    DALVIK_CACHE_ROOT="$NM_PFD_DC"
    XNF_SELINUX_ACTIVE=1
    XNF_CHCON_BIN="$SE_BIN/chcon_ok"
    XNF_LS_BIN="$SE_BIN/ls_adbdata"
    export PATH DALVIK_CACHE_ROOT NM_MOUNT_LOG XNF_SELINUX_ACTIVE XNF_CHCON_BIN XNF_LS_BIN
    sh "$NM_PFD_MOD/post-fs-data.sh" >/dev/null 2>&1
)
check "post-fs-data refuses delegation on SELinux label mismatch and falls back to stealth mount" 1 \
    "$([ -f "$NM_PFD_MOD/skip_mount" ] && [ ! -d "$NM_PFD_MOD/system" ] && mount_log_has_bind_ro "$NM_MOUNT_LOG" "services.jar" && mount_log_has_bind_ro "$NM_MOUNT_LOG" "miui-services.jar" && grep -Fq 'SELinux system_file' "$NM_PFD_MOD/repatch.log" && echo 1 || echo 0)"

# Legacy _src_in_system=1 layout: SELinux label failure MUST refuse delegation, preserve system/ sources, and fall back to stealth mount
LEG_ADB="$WORK/leg_adb"
LEG_MOD="$LEG_ADB/modules/fcm_notification_fix"
mkdir -p "$LEG_ADB/modules/nomount" "$LEG_ADB/nomount" "$LEG_MOD/system/framework" "$LEG_MOD/system/system_ext/framework"
: > "$LEG_ADB/modules/nomount/metamount.sh"
cat > "$LEG_ADB/modules/nomount/module.prop" <<'EOF'
id=nomount
metamodule=true
version=v2.3.1 (785)
versionCode=785
EOF
ln -sfn "$LEG_ADB/modules/nomount" "$LEG_ADB/metamodule"
python3 - "$LEG_MOD/system/framework/services.jar" "$LEG_MOD/system/system_ext/framework/miui-services.jar" <<'PY'
import sys
for p in sys.argv[1:]:
    with open(p, "wb") as f:
        f.write(b"FcmWakeFilter" + b"L" * 1050000)
PY
get_rom_fingerprint > "$LEG_MOD/rom.fingerprint"
sed "s|/data/adb|$LEG_ADB|g" "$DIR/module/common.sh" > "$LEG_MOD/common.sh"
cat >> "$LEG_MOD/common.sh" <<'EOF'
live_miui_services() { echo "/system_ext/framework/miui-services.jar"; }
EOF
sed -e "s|/data/adb|$LEG_ADB|g" \
    -e "s|/data/dalvik-cache|$NM_PFD_DC|g" \
    -e "s|/dev/\\.fcm_stage_|$NM_PFD_DEV/.fcm_stage_|g" \
    -e 's|\[ ! -e "\$SERVICES_DST" \]|false|g' \
    -e 's|\[ ! -e "\$MIUI_DST" \]|false|g' \
    -e 's|\[ -e "\$_dst" \]|true|g' \
    "$DIR/module/post-fs-data.sh" > "$LEG_MOD/post-fs-data.sh"
chmod 0755 "$LEG_MOD/post-fs-data.sh"
: > "$NM_MOUNT_LOG"
(
    PATH="$NM_PFD_BIN:$PATH"
    DALVIK_CACHE_ROOT="$NM_PFD_DC"
    XNF_SELINUX_ACTIVE=1
    XNF_CHCON_BIN="$SE_BIN/chcon_ok"
    XNF_LS_BIN="$SE_BIN/ls_adbdata"
    export PATH DALVIK_CACHE_ROOT NM_MOUNT_LOG XNF_SELINUX_ACTIVE XNF_CHCON_BIN XNF_LS_BIN
    sh "$LEG_MOD/post-fs-data.sh" >/dev/null 2>&1
)
check "legacy _src_in_system=1 refuses delegation on SELinux failure, preserves system/ sources, and stealth-mounts" 1 \
    "$([ -f "$LEG_MOD/skip_mount" ] && [ -f "$LEG_MOD/system/framework/services.jar" ] && mount_log_has_bind_ro "$NM_MOUNT_LOG" "services.jar" && mount_log_has_bind_ro "$NM_MOUNT_LOG" "miui-services.jar" && grep -Fq 'legacy system/ tree' "$LEG_MOD/repatch.log" && echo 1 || echo 0)"

# 11d. collect_diagnostics accurately reports metamodule=nomount + mount_mode=stealth (fcm_stage) vs metamodule (no fcm_stage)
DIAG_MI="$WORK/diag_stealth_mountinfo"
DIAG_MI_EMPTY="$WORK/diag_empty_mountinfo"
: > "$DIAG_MI_EMPTY"
DIAG_FAKE_SRV="$WORK/diag_srv.jar"
DIAG_FAKE_MIUI="$WORK/diag_miui.jar"
printf 'FcmWakeFilter' > "$DIAG_FAKE_SRV"
printf 'FcmWakeFilter' > "$DIAG_FAKE_MIUI"
cat > "$DIAG_MI" <<EOF
101 1 0:99 /services.jar $DIAG_FAKE_SRV ro,relatime - tmpfs fcm_stage rw,seclabel,size=102400k,mode=755
102 1 0:99 /miui-services.jar $DIAG_FAKE_MIUI ro,relatime - tmpfs fcm_stage rw,seclabel,size=102400k,mode=755
EOF
sed -e "s|/data/adb|$NM_ADB|g" \
    -e "s|/system/framework/services.jar|$DIAG_FAKE_SRV|g" \
    "$DIR/module/common.sh" > "$WORK/common_diag_nm.sh"
cat >> "$WORK/common_diag_nm.sh" <<EOF
live_miui_services() { echo "$DIAG_FAKE_MIUI"; }
EOF
DIAG_NM_ST="$( ( . "$WORK/common_diag_nm.sh"; DIAG_MOUNTINFO="$DIAG_MI" DIAG_SS_MAPS="$WORK/ss_sys_oat.maps" collect_diagnostics "$WORK/mod" ) )"
check "collect_diagnostics reports metamodule=nomount + mount_mode=stealth when stealth active over NoMount" "nomount:stealth" \
    "$(printf '%s\n' "$DIAG_NM_ST" | awk -F= '$1=="metamodule"{m=$2} $1=="mount_mode"{mm=$2} END{print m ":" mm}')"
DIAG_NM_MM="$( ( . "$WORK/common_diag_nm.sh"; DIAG_MOUNTINFO="$DIAG_MI_EMPTY" DIAG_SS_MAPS="$WORK/ss_sys_oat.maps" collect_diagnostics "$WORK/mod" ) )"
check "collect_diagnostics reports metamodule=nomount + mount_mode=metamodule when fcm_stage absent" "nomount:metamodule" \
    "$(printf '%s\n' "$DIAG_NM_MM" | awk -F= '$1=="metamodule"{m=$2} $1=="mount_mode"{mm=$2} END{print m ":" mm}')"

# Verify tests never leaked stock_settings.conf or temp files into repo module/
check "no test artifact leaked into repo module/stock_settings.conf" 0 "$([ -e "$DIR/module/stock_settings.conf" ] && echo 1 || echo 0)"

# ── 8. Static checks: i18n parity, shell syntax, LF endings, JS check ────────
I18N_ERR="$(python3 - "$DIR/module/webroot/lang" <<'PY'
import glob, json, os, re, sys
lang_dir = sys.argv[1]
errs = []

index_path = os.path.join(lang_dir, "index.json")
try:
    with open(index_path, encoding="utf-8") as f:
        index_data = json.load(f)
except Exception as e:
    print(f"index.json invalid: {e}")
    sys.exit(0)

if not isinstance(index_data, list):
    print("index.json must be a JSON array")
    sys.exit(0)

index_codes = []
for entry in index_data:
    if not isinstance(entry, dict) or not isinstance(entry.get("code"), str) or not entry["code"].strip() or not isinstance(entry.get("name"), str) or not entry["name"].strip():
        errs.append(f"invalid index.json entry: {entry!r}")
    else:
        index_codes.append(entry["code"])

if len(index_codes) != len(set(index_codes)):
    errs.append("duplicate language codes in index.json")

disk_files = sorted(
    os.path.basename(p) for p in glob.glob(os.path.join(lang_dir, "*.json"))
    if os.path.basename(p) != "index.json"
)
disk_codes = [fn[:-5] for fn in disk_files]

if len(disk_files) != 8:
    errs.append(f"expected exactly 8 language files, found {len(disk_files)} ({disk_files})")
if sorted(index_codes) != sorted(disk_codes):
    errs.append(f"index.json codes {sorted(index_codes)} != disk files {sorted(disk_codes)}")

en_path = os.path.join(lang_dir, "en.json")
try:
    with open(en_path, encoding="utf-8") as f:
        en_data = json.load(f)
except Exception as e:
    print(f"en.json invalid: {e}")
    sys.exit(0)

if not isinstance(en_data, dict) or not en_data:
    print("en.json must be a non-empty JSON object")
    sys.exit(0)

ph_re = re.compile(r"\{[A-Za-z0-9_]+\}")
en_keys = set(en_data.keys())
en_ph = {}
for k, v in en_data.items():
    if not isinstance(v, str) or not v.strip():
        errs.append(f"en.json empty/non-string value for {k}")
    else:
        en_ph[k] = sorted(ph_re.findall(v))

for name in disk_files:
    if name == "en.json":
        continue
    path = os.path.join(lang_dir, name)
    try:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
    except Exception as e:
        errs.append(f"{name}: invalid JSON ({e})")
        continue
    if not isinstance(data, dict):
        errs.append(f"{name}: root must be object")
        continue
    keys = set(data.keys())
    missing = sorted(en_keys - keys)
    extra = sorted(keys - en_keys)
    if missing:
        errs.append(f"{name} missing {len(missing)}: {missing[:5]}")
    if extra:
        errs.append(f"{name} extra {len(extra)}: {extra[:5]}")
    empty_keys = [k for k, v in data.items() if not isinstance(v, str) or not v.strip()]
    if empty_keys:
        errs.append(f"{name} empty values {len(empty_keys)}: {empty_keys[:5]}")
    ph_bad = [
        k for k in (en_keys & keys)
        if isinstance(data[k], str) and k in en_ph and sorted(ph_re.findall(data[k])) != en_ph[k]
    ]
    if ph_bad:
        errs.append(f"{name} placeholder mismatch {len(ph_bad)}: {ph_bad[:5]}")

if errs:
    print("; ".join(errs))
PY
)"
check "all 8 WebUI lang/*.json match index.json with 100% key, non-empty & {placeholder} parity" "" "$I18N_ERR"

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
# mksh and ash end the whole script when a redirection of ":" fails (full disk); "true" just returns 1
check "no device script creates files with ': > file'" "" \
    "$(grep -nE '(^|[^A-Za-z0-9_$"]): *(2>/dev/null)? *>' "$DIR"/module/*.sh "$DIR/module/webroot/cgi-bin/exec")"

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

NODE_BIN=""
APP_JS_PATH="$DIR/module/webroot/app.js"
if command -v node >/dev/null 2>&1; then
    NODE_BIN="node"
elif command -v node.exe >/dev/null 2>&1; then
    NODE_BIN="node.exe"
    if command -v wslpath >/dev/null 2>&1; then
        APP_JS_PATH="$(wslpath -w "$APP_JS_PATH")"
    elif command -v cygpath >/dev/null 2>&1; then
        APP_JS_PATH="$(cygpath -w "$APP_JS_PATH")"
    fi
fi
if [ -n "$NODE_BIN" ]; then
    case "$APP_JS_PATH" in
        \\\\*)
            check "module/webroot/app.js passes $NODE_BIN --check" 0 "$("$NODE_BIN" --check < "$DIR/module/webroot/app.js" 2>/dev/null; echo $?)"
            ;;
        *)
            check "module/webroot/app.js passes $NODE_BIN --check" 0 "$("$NODE_BIN" --check "$APP_JS_PATH" 2>/dev/null; echo $?)"
            ;;
    esac
    # The draft is rebuilt on the live lists (a cached snapshot may be older than the
    # device), and package search works with the letters of a Turkish keyboard.
    UI_LOGIC="$("$NODE_BIN" -e '
        const src = require("fs").readFileSync(0, "utf8");
        const code = n => src.match(new RegExp("    function " + n + "\\([\\s\\S]*?\\n    \\}\\n"))[0];
        const rebaseSet = new Function(code("rebaseSet") + "return rebaseSet;")();
        const box = { getElementById: () => ({ value: " \u0130nst\u0131gram" }) };
        const searchQuery = new Function("document", code("searchQuery") + "return searchQuery;")(box);
        const next = rebaseSet(new Set(["kept", "added"]), new Set(["kept", "removed"]), new Set(["kept", "removed", "device"]));
        console.log([...next].sort().join(",") + " " + searchQuery("x"));
    ' < "$DIR/module/webroot/app.js" 2>&1)"
    check "WebUI draft is replayed on the live lists, search accepts Turkish letters" "added,device,kept instigram" "$UI_LOGIC"
elif [ "${CI:-}" = "true" ]; then
    check "node installed in CI for module/webroot/app.js syntax check" "installed" "missing"
else
    echo "  [SKIP] node / node.exe not installed; skipping app.js syntax check"
fi

# toybox tr never exits when read() fails, so a per-process /proc file must not be its stdin
check "no script feeds a per-process /proc file straight into tr" 0 \
    "$(grep -rnE "(^|[^a-zA-Z_])tr [^|]*<[^|]*/(cmdline|environ|status|stat|maps|comm)([^a-zA-Z_]|\$)" "$DIR/module" --include='*.sh' --include=exec | wc -l | tr -d ' ')"

echo
if [ "$FAILURES" -eq 0 ]; then
    echo "Module helpers & static tests PASSED"
    exit 0
fi
echo "Module helpers & static tests FAILED ($FAILURES)"
exit 1
