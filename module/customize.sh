#!/system/bin/sh
# ====================================================================
# HyperOS FCM Push Notification Fix - On-The-Fly Patcher
# ====================================================================

ui_print "***********************************************"
ui_print "*                 XNotifyFix                  *"
ui_print "*      HyperOS FCM Push Notification Fix      *"
ui_print "*   On-Device Surgical Bytecode Patcher       *"
ui_print "*   based on biplobsd/fcm_notification_fix    *"
ui_print "***********************************************"

STAGE_DIR="/data/local/tmp/fcm_patch_stage_$$"
rm -rf "$STAGE_DIR" 2>/dev/null || true
mkdir -p "$STAGE_DIR"

_xnf_cleanup() {
    rm -rf "$STAGE_DIR" 2>/dev/null || true
}
# Do not register `trap _xnf_cleanup EXIT` here: customize.sh is sourced by the root
# manager installer (Magisk/KernelSU/APatch), so overwriting the EXIT trap would
# clobber the manager's own temporary directory cleanup trap.

abort_install() {
    ui_print ""
    ui_print "[!] ERROR: $1"
    ui_print "[!] Aborting installation. Stock system remains 100% untouched."
    _xnf_cleanup
    abort "$1"
}

# 0. Reject recovery flashes (TWRP/OrangeFox) where ART/APEX and live props are absent
if [ "${BOOTMODE:-false}" != "true" ]; then
    ui_print ""
    ui_print "[!] RECOVERY INSTALLATION IS NOT SUPPORTED."
    ui_print "[!] Please flash XNotifyFix from Magisk / KernelSU / APatch Manager while booted in Android."
    abort_install "Recovery installation is not supported (BOOTMODE=${BOOTMODE:-false})."
fi

# Ensure sufficient storage on /data and $MODPATH for staging and AOT compilation
DATA_FREE_KB=$(df -Pk /data 2>/dev/null | awk 'NR>1 {print $(NF-2)}' | tail -n 1 | tr -cd '0-9')
if [ -n "$DATA_FREE_KB" ] && [ "$DATA_FREE_KB" -lt 150000 ]; then
    ui_print ""
    ui_print "[!] LOW DISK SPACE: ${DATA_FREE_KB} KB free on /data"
    ui_print "[!] At least 150 MB is required for framework staging and AOT compilation."
    abort_install "Low /data storage (${DATA_FREE_KB} KB free)."
fi
MOD_FREE_KB=$(df -Pk "$MODPATH" 2>/dev/null | awk 'NR>1 {print $(NF-2)}' | tail -n 1 | tr -cd '0-9')
if [ -n "$MOD_FREE_KB" ] && [ "$MOD_FREE_KB" -lt 150000 ]; then
    ui_print ""
    ui_print "[!] LOW MODULE STORAGE: ${MOD_FREE_KB} KB free on $MODPATH"
    ui_print "[!] At least 150 MB is required for framework publication and AOT archive."
    abort_install "Low module storage (${MOD_FREE_KB} KB free)."
fi

# ==========================================
# Pre-Flight Compatibility & ROM Checks
# ==========================================

# 1. Check Android SDK Version (Require Android 13+ / SDK 33+)
API_LEVEL=$(getprop ro.build.version.sdk)
[ -z "$API_LEVEL" ] && API_LEVEL=0

if [ "$API_LEVEL" -lt 33 ]; then
    ui_print ""
    ui_print "[!] INCOMPATIBLE ANDROID VERSION: SDK $API_LEVEL (Android $(getprop ro.build.version.release))"
    ui_print "[!] This surgical patch requires Android 13+ (SDK 33, 34, 35, 36+) for HyperOS."
    abort_install "Unsupported Android version (SDK $API_LEVEL < 33)."
fi

# 2. Check Device Manufacturer & ROM (Xiaomi / Redmi / POCO / HyperOS)
MANUFACTURER=$(getprop ro.product.manufacturer | LC_ALL=C tr '[:upper:]' '[:lower:]')
BRAND=$(getprop ro.product.brand | LC_ALL=C tr '[:upper:]' '[:lower:]')
SYS_MANUFACTURER=$(getprop ro.product.system.manufacturer | LC_ALL=C tr '[:upper:]' '[:lower:]')
VND_MANUFACTURER=$(getprop ro.product.vendor.manufacturer | LC_ALL=C tr '[:upper:]' '[:lower:]')
ODM_MANUFACTURER=$(getprop ro.product.odm.manufacturer | LC_ALL=C tr '[:upper:]' '[:lower:]')
MIUI_VER=$(getprop ro.miui.ui.version.name)
HYPEROS_VER=$(getprop ro.mi.os.version.name)
HYPEROS_CODE=$(getprop ro.mi.os.version.code)
INCREMENTAL=$(getprop ro.build.version.incremental)

IS_XIAOMI=false
for _m in "$MANUFACTURER" "$BRAND" "$SYS_MANUFACTURER" "$VND_MANUFACTURER" "$ODM_MANUFACTURER"; do
    case "$_m" in
        *xiaomi*|*redmi*|*poco*|*blackshark*) IS_XIAOMI=true ;;
    esac
done
if [ -n "$MIUI_VER" ] || [ -n "$HYPEROS_VER" ] || [ -n "$HYPEROS_CODE" ]; then
    IS_XIAOMI=true
fi

if [ "$IS_XIAOMI" != "true" ]; then
    ui_print ""
    ui_print "[!] NON-XIAOMI DEVICE DETECTED: $MANUFACTURER $BRAND"
    ui_print "[!] This module is strictly designed for Xiaomi / Redmi / POCO devices running HyperOS."
    abort_install "Non-Xiaomi device detected ($MANUFACTURER)."
fi

# Detect OS & Region Profile. The detection lives in common.sh so that the
# post-OTA re-patch resolves exactly the same patcher strategy as this install.
. "$MODPATH/common.sh"
_CHCON_BIN="$(resolve_chcon 2>/dev/null || true)"
[ -z "$_CHCON_BIN" ] && _CHCON_BIN="chcon"

_xnf_valid_jar() {
    [ -f "$1" ] || return 1
    _xvj_sz="$(wc -c < "$1" 2>/dev/null | tr -cd '0-9')"
    [ "${_xvj_sz:-0}" -ge 1000000 ]
}

_xnf_atomic_write() {
    _xaw_dst="$1"
    _xaw_val="$2"
    _xaw_tmp="${_xaw_dst}.tmp.$$"
    if printf '%s\n' "$_xaw_val" > "$_xaw_tmp" 2>/dev/null && [ -s "$_xaw_tmp" ]; then
        _aot_sync "$_xaw_tmp"
        if mv -f "$_xaw_tmp" "$_xaw_dst" 2>/dev/null; then
            _aot_sync "${_xaw_dst%/*}"
            return 0
        fi
    fi
    rm -f "$_xaw_tmp" 2>/dev/null
    return 1
}

detect_rom_profile
OS_TYPE="$ROM_OS"
REGION_TYPE="$ROM_REGION"

# Guard against unsupported profiles
if ! PROFILE_REASON="$(rom_profile_supported)"; then
    abort_install "$PROFILE_REASON"
fi

# 3. Framework Source Files Verification
SERVICES_STOCK="/system/framework/services.jar"
MIUI_SERVICES_STOCK="$(live_miui_services 2>/dev/null || true)"

[ ! -f "$SERVICES_STOCK" ] && abort_install "Missing stock $SERVICES_STOCK"
[ -z "$MIUI_SERVICES_STOCK" ] && abort_install "Missing stock miui-services.jar (Ensure you are on HyperOS/MIUI)"

ui_print "- Device: $(getprop ro.product.model) ($(getprop ro.product.manufacturer))"
ui_print "- OS Target: $OS_TYPE ($REGION_TYPE, $INCREMENTAL, Android $(getprop ro.build.version.release) / SDK $API_LEVEL)"
ui_print "- Found stock services.jar ($(ls -lh "$SERVICES_STOCK" | awk '{print $5}'))"
ui_print "- Found stock miui-services.jar ($(ls -lh "$MIUI_SERVICES_STOCK" | awk '{print $5}'))"
_mm_dir="$(active_metamodule_dir 2>/dev/null || true)"
if [ -n "$_mm_dir" ]; then
    if metamodule_will_mount "/data/adb/modules/fcm_notification_fix" && \
       mountify_maps_cleanly "$SERVICES_STOCK" "$MIUI_SERVICES_STOCK"; then
        if [ "$METAMODULE_ID" = "nomount" ]; then
            ui_print "- NoMount detected: the patched framework will be redirected by NoMount (no mounts) after reboot"
        else
            ui_print "- Metamodule: ${_mm_dir##*/} (the framework will be handed to it on reboot)"
        fi
    elif [ -n "${METAMODULE_SKIP_REASON:-}" ]; then
        ui_print "- Metamodule: ${_mm_dir##*/} (${METAMODULE_SKIP_REASON}; using in-memory stealth mount)"
    else
        ui_print "- Metamodule: ${_mm_dir##*/} (using in-memory stealth mount)"
    fi
fi
_fw_conflicts="$(framework_jar_conflicts 2>/dev/null || true)"
if [ -n "$_fw_conflicts" ]; then
    ui_print ""
    ui_print "[!] WARNING: these enabled modules also replace services.jar /"
    ui_print "[!] miui-services.jar: $_fw_conflicts"
    ui_print "[!] Only one copy can be active. Disable them, or the patch may"
    ui_print "[!] not take effect."
    ui_print ""
fi

# ==========================================
# 4. Stock Jar Stash — upgrade support.
# First install stashes pristine jars inside the module so future updates can
# re-patch from true stock while the old overlay is still mounted. The stash
# is carried across updates via the modules -> modules_update window.
# ==========================================
MODULE_ID="fcm_notification_fix"
OLD_MOD_DIR="/data/adb/modules/$MODULE_ID"
STOCK_DIR="$MODPATH/stock"
STASH_STATUS="none"   # none | kept | created | carried | skipped
HAD_PREV_INSTALL=0

# is_stock_jar() comes from common.sh (shared with repatch.sh)

# Carry existing stash and state markers forward across modules -> modules_update,
# skipping self-copies when OLD_MOD_DIR == MODPATH (in-place install).
if [ -d "$OLD_MOD_DIR" ]; then
    if [ -f "$OLD_MOD_DIR/.defaults_applied" ] || [ -f "$OLD_MOD_DIR/stock_settings.conf" ]; then
        HAD_PREV_INSTALL=1
    fi
fi

if [ "$OLD_MOD_DIR" != "$MODPATH" ]; then
    # Carry forward stock settings backup atomically with NUL-stripping + fsync;
    # refuse to continue if an existing backup cannot be preserved.
    if [ -f "$OLD_MOD_DIR/stock_settings.conf" ]; then
        _sc_tmp="$MODPATH/stock_settings.conf.tmp.$$"
        if _clean_copy_conf_to_tmp "$OLD_MOD_DIR/stock_settings.conf" "$_sc_tmp" && \
           { [ ! -s "$OLD_MOD_DIR/stock_settings.conf" ] || [ -s "$_sc_tmp" ]; }; then
            chmod 0600 "$_sc_tmp" 2>/dev/null || true
            _aot_sync "$_sc_tmp"
            if mv -f "$_sc_tmp" "$MODPATH/stock_settings.conf" 2>/dev/null; then
                chmod 0600 "$MODPATH/stock_settings.conf" 2>/dev/null || true
                _aot_sync "$MODPATH"
            else
                rm -f "$_sc_tmp" 2>/dev/null
                abort_install "Failed to preserve existing stock_settings.conf across upgrade."
            fi
        else
            rm -f "$_sc_tmp" 2>/dev/null
            abort_install "Failed to copy existing stock_settings.conf across upgrade."
        fi
    fi

    if [ -f "$OLD_MOD_DIR/.defaults_applied" ]; then
        _da_tmp="$MODPATH/.defaults_applied.tmp.$$"
        if cp -f "$OLD_MOD_DIR/.defaults_applied" "$_da_tmp" 2>/dev/null; then
            _aot_sync "$_da_tmp"
            if mv -f "$_da_tmp" "$MODPATH/.defaults_applied" 2>/dev/null; then
                _aot_sync "$MODPATH"
            else
                rm -f "$_da_tmp" 2>/dev/null
                ui_print "- [WARN] Could not carry .defaults_applied marker across upgrade"
            fi
        else
            rm -f "$_da_tmp" 2>/dev/null
            ui_print "- [WARN] Could not copy .defaults_applied marker across upgrade"
        fi
    fi

    if [ -f "$OLD_MOD_DIR/.metamodule_bypass" ]; then
        _mb_tmp="$MODPATH/.metamodule_bypass.tmp.$$"
        if tr -d '\000' < "$OLD_MOD_DIR/.metamodule_bypass" > "$_mb_tmp" 2>/dev/null; then
            _aot_sync "$_mb_tmp"
            if mv -f "$_mb_tmp" "$MODPATH/.metamodule_bypass" 2>/dev/null; then
                _aot_sync "$MODPATH"
            else
                rm -f "$_mb_tmp" 2>/dev/null
                abort_install "Failed to preserve .metamodule_bypass guard across upgrade."
            fi
        else
            rm -f "$_mb_tmp" 2>/dev/null
            abort_install "Failed to copy .metamodule_bypass guard across upgrade."
        fi
    fi

    # The 60 MB jar copy comes last: an install that is cut off here must already hold the
    # backup and markers, or the next boot would save the changed settings as "stock".
    if _xnf_valid_jar "$OLD_MOD_DIR/stock/services.jar" && \
       _xnf_valid_jar "$OLD_MOD_DIR/stock/miui-services.jar" && \
       [ -s "$OLD_MOD_DIR/stock/fingerprint" ]; then
        rm -rf "$STOCK_DIR" 2>/dev/null || true
        mkdir -p "$STOCK_DIR"
        _os_sz_s=$(wc -c < "$OLD_MOD_DIR/stock/services.jar" 2>/dev/null | tr -cd '0-9')
        _os_sz_m=$(wc -c < "$OLD_MOD_DIR/stock/miui-services.jar" 2>/dev/null | tr -cd '0-9')
        if cp -f "$OLD_MOD_DIR/stock/services.jar" "$STOCK_DIR/services.jar" 2>/dev/null && \
           cp -f "$OLD_MOD_DIR/stock/miui-services.jar" "$STOCK_DIR/miui-services.jar" 2>/dev/null && \
           cp -f "$OLD_MOD_DIR/stock/fingerprint" "$STOCK_DIR/fingerprint" 2>/dev/null && \
           [ "$(wc -c < "$STOCK_DIR/services.jar" 2>/dev/null | tr -cd '0-9')" = "$_os_sz_s" ] && \
           [ "$(wc -c < "$STOCK_DIR/miui-services.jar" 2>/dev/null | tr -cd '0-9')" = "$_os_sz_m" ] && \
           [ -s "$STOCK_DIR/fingerprint" ]; then
            _aot_sync "$STOCK_DIR/services.jar" "$STOCK_DIR/miui-services.jar" "$STOCK_DIR/fingerprint" "$STOCK_DIR"
        else
            rm -rf "$STOCK_DIR" 2>/dev/null || true
        fi
    fi
fi

# Decide which jar copies the patch engine should read
SERVICES_READ="$SERVICES_STOCK"
MIUI_READ="$MIUI_SERVICES_STOCK"
USING_STASH=0

LIVE_IS_STOCK=1
is_stock_jar "$SERVICES_STOCK" || LIVE_IS_STOCK=0
is_stock_jar "$MIUI_SERVICES_STOCK" || LIVE_IS_STOCK=0

CURRENT_FP="$(get_rom_fingerprint)"
STASHED_FP=""
[ -r "$STOCK_DIR/fingerprint" ] && STASHED_FP="$(tr -d '\000' 2>/dev/null < "$STOCK_DIR/fingerprint" | tr -d '\r\n' || true)"

if [ "$LIVE_IS_STOCK" != "1" ]; then
    ui_print "- Live framework jars already contain a previous patch"
    if _xnf_valid_jar "$STOCK_DIR/services.jar" && _xnf_valid_jar "$STOCK_DIR/miui-services.jar" \
        && is_fingerprint_match "$STASHED_FP" "$CURRENT_FP" \
        && is_stock_jar "$STOCK_DIR/services.jar" && is_stock_jar "$STOCK_DIR/miui-services.jar"; then
        SERVICES_READ="$STOCK_DIR/services.jar"
        MIUI_READ="$STOCK_DIR/miui-services.jar"
        USING_STASH=1
        STASH_STATUS="carried"
        _xnf_atomic_write "$STOCK_DIR/fingerprint" "$CURRENT_FP" || true
        ui_print "- Valid stock stash found (firmware match)"
        ui_print "- Re-patching engine input: stashed stock jars"
    elif [ -n "$STASHED_FP" ] && ! is_fingerprint_match "$STASHED_FP" "$CURRENT_FP"; then
        abort_install "Firmware changed since the stock stash was taken. Disable this module in your manager, reboot, then re-flash this zip to re-stash against the current firmware."
    else
        abort_install "No valid stock stash found for a live upgrade. Disable this module in your manager, reboot, then re-flash this zip — the first install on stock jars will create the stash automatically."
    fi
elif [ -d "$STOCK_DIR" ] && [ -n "$STASHED_FP" ] && ! is_fingerprint_match "$STASHED_FP" "$CURRENT_FP"; then
    rm -rf "$STOCK_DIR"   # stale stash from older firmware; recreate below
fi

if [ "$USING_STASH" != "1" ] && [ "$LIVE_IS_STOCK" = "1" ]; then
    if _xnf_valid_jar "$STOCK_DIR/services.jar" && _xnf_valid_jar "$STOCK_DIR/miui-services.jar" \
        && is_fingerprint_match "$STASHED_FP" "$CURRENT_FP" \
        && is_stock_jar "$STOCK_DIR/services.jar" && is_stock_jar "$STOCK_DIR/miui-services.jar"; then
        STASH_STATUS="kept"
        _xnf_atomic_write "$STOCK_DIR/fingerprint" "$CURRENT_FP" || true
    else
        # Always drop any invalid/corrupt carried stash before space check so
        # a broken stash never survives if space is tight (skipped).
        rm -rf "$STOCK_DIR" 2>/dev/null || true
        FREE_KB=$(df -Pk "$MODPATH" 2>/dev/null | awk 'NR>1 {print $(NF-2)}' | tail -n 1 | tr -cd '0-9')
        [ -z "$FREE_KB" ] && FREE_KB=$(df -Pk /data/adb 2>/dev/null | awk 'NR>1 {print $(NF-2)}' | tail -n 1 | tr -cd '0-9')
        _sz_s=$(wc -c < "$SERVICES_STOCK" 2>/dev/null | tr -cd '0-9')
        _sz_m=$(wc -c < "$MIUI_SERVICES_STOCK" 2>/dev/null | tr -cd '0-9')
        NEED_KB=$(( (${_sz_s:-0} + ${_sz_m:-0}) / 1024 + 4096 ))
        if [ "${FREE_KB:-0}" -ge "$NEED_KB" ]; then
            mkdir -p "$STOCK_DIR"
            if cp -f "$SERVICES_STOCK" "$STOCK_DIR/services.jar" 2>/dev/null && \
               cp -f "$MIUI_SERVICES_STOCK" "$STOCK_DIR/miui-services.jar" 2>/dev/null && \
               _xnf_valid_jar "$STOCK_DIR/services.jar" && _xnf_valid_jar "$STOCK_DIR/miui-services.jar" && \
               [ "$(wc -c < "$STOCK_DIR/services.jar" 2>/dev/null | tr -cd '0-9')" = "${_sz_s:-0}" ] && \
               [ "$(wc -c < "$STOCK_DIR/miui-services.jar" 2>/dev/null | tr -cd '0-9')" = "${_sz_m:-0}" ] && \
               _xnf_atomic_write "$STOCK_DIR/fingerprint" "$CURRENT_FP"; then
                _aot_sync "$STOCK_DIR/services.jar" "$STOCK_DIR/miui-services.jar" "$STOCK_DIR" "$MODPATH"
                STASH_STATUS="created"
            else
                rm -rf "$STOCK_DIR" 2>/dev/null || true
                STASH_STATUS="skipped"
            fi
        else
            STASH_STATUS="skipped"
            ui_print "- [!] Low module space (${FREE_KB:-0} KB free): skipping stock stash."
            ui_print "- [!] Future live upgrades will need disable + reboot + re-flash."
        fi
    fi
fi

ui_print "- Launching on-device DEX patch engine..."
ui_print ""

# 5. Execute Transactional Patcher
PATCHER_JAR="$MODPATH/tools/patcher.jar"
[ ! -f "$PATCHER_JAR" ] && abort_install "Patcher engine not found at $PATCHER_JAR"

PATCH_STATUS=0
execute_patcher_engine "$PATCHER_JAR" "$STAGE_DIR" \
    --services "$SERVICES_READ" \
    --miui-services "$MIUI_READ" \
    --patcher "$PATCHER_JAR" \
    --out-dir "$STAGE_DIR" \
    --sdk "$API_LEVEL" \
    --os "$OS_TYPE" \
    --region "$REGION_TYPE" || PATCH_STATUS=$?

if [ $PATCH_STATUS -ne 0 ]; then
    abort_install "Bytecode patch verification failed (exit code $PATCH_STATUS). Check log above."
fi

# 6. Verify staged output files exist
if [ ! -f "$STAGE_DIR/services.jar" ] || [ ! -f "$STAGE_DIR/miui-services.jar" ]; then
    abort_install "Patched output JAR files are missing from staging."
fi

ui_print ""
ui_print "- [PASS] All patch checkpoints verified successfully!"
ui_print "- Performing atomic swap into module filesystem..."

# 7. Atomic Swap into Module Framework Directory
PUB_DIR="$MODPATH/framework_staging_$$"
rm -rf "$PUB_DIR"
mkdir -p "$PUB_DIR"

PUB_OK=1
cp -f "$STAGE_DIR/services.jar" "$PUB_DIR/services.jar" || PUB_OK=0
cp -f "$STAGE_DIR/miui-services.jar" "$PUB_DIR/miui-services.jar" || PUB_OK=0

_sz_srv_src=$(wc -c < "$STAGE_DIR/services.jar" 2>/dev/null || echo 0)
_sz_srv_pub=$(wc -c < "$PUB_DIR/services.jar" 2>/dev/null || echo 0)
_sz_miui_src=$(wc -c < "$STAGE_DIR/miui-services.jar" 2>/dev/null || echo 0)
_sz_miui_pub=$(wc -c < "$PUB_DIR/miui-services.jar" 2>/dev/null || echo 0)

if [ "$PUB_OK" -ne 1 ] || \
   [ "$_sz_srv_pub" -lt 1000000 ] || [ "$_sz_srv_pub" -ne "$_sz_srv_src" ] || \
   [ "$_sz_miui_pub" -lt 1000000 ] || [ "$_sz_miui_pub" -ne "$_sz_miui_src" ]; then
    rm -rf "$PUB_DIR"
    abort_install "Failed to stage and validate patched framework JARs for publication."
fi

# Flush staged jars and directory metadata before atomic swap (F2FS crash safety)
chmod 0755 "$PUB_DIR" 2>/dev/null || true
chown 0:0 "$PUB_DIR" 2>/dev/null || true
"$_CHCON_BIN" u:object_r:system_file:s0 "$PUB_DIR" 2>/dev/null || true
for _pub_jar in "$PUB_DIR/services.jar" "$PUB_DIR/miui-services.jar"; do
    chmod 0644 "$_pub_jar" 2>/dev/null || true
    chown 0:0 "$_pub_jar" 2>/dev/null || true
    "$_CHCON_BIN" u:object_r:system_file:s0 "$_pub_jar" 2>/dev/null || true
done
_aot_sync "$PUB_DIR/services.jar" "$PUB_DIR/miui-services.jar" "$PUB_DIR"

# Purge any legacy disk overlay directories and atomically replace framework
rm -rf "$MODPATH/framework" "$MODPATH/system" "$MODPATH/system_ext" "$MODPATH/product"

if ! mv "$PUB_DIR" "$MODPATH/framework"; then
    rm -rf "$PUB_DIR"
    abort_install "Failed to publish framework directory into module."
fi
_aot_sync "$MODPATH"

# Publish machine-readable patcher vector report atomically if emitted by Main.java
if [ -s "$STAGE_DIR/patch_report.json" ]; then
    if cp -f "$STAGE_DIR/patch_report.json" "$MODPATH/patch_report.json.tmp.$$" 2>/dev/null; then
        set_perm "$MODPATH/patch_report.json.tmp.$$" 0 0 0644
        _aot_sync "$MODPATH/patch_report.json.tmp.$$"
        if mv -f "$MODPATH/patch_report.json.tmp.$$" "$MODPATH/patch_report.json" 2>/dev/null; then
            _aot_sync "$MODPATH"
        else
            rm -f "$MODPATH/patch_report.json.tmp.$$" 2>/dev/null
        fi
    fi
fi

# Free staging space (~40-60 MB) now that jars and patch_report are published,
# before ART verifier and 115 MB AOT pre-compilation run.
_xnf_cleanup

# 7.4 Verify the patched jars with ART's own verifier before touching /data/system
# or letting anything be mounted. A vector that resolved a register or a type
# wrongly produces a jar that looks fine to every structural check and is only
# rejected when ART loads system_server - a device that never finishes booting.
# Catching it here turns that into a clean failed install with /data/system untouched.
ui_print "- Verifying patched framework with ART verifier..."
# Capture through `|| VERIFY_RC=$?` rather than a bare `$?` on the next line, so the
# status survives an errexit shell instead of terminating the installer.
VERIFY_RC=0
verify_patched_jars "$MODPATH/framework/services.jar" "$SERVICES_STOCK" \
                    "$MODPATH/framework/miui-services.jar" "$MIUI_SERVICES_STOCK" || VERIFY_RC=$?
if [ "$VERIFY_RC" -eq 0 ]; then
    ui_print "- [PASS] Patched framework passes ART verification."
elif [ "$VERIFY_RC" -eq 2 ]; then
    # Say so rather than claiming a pass: on a device with no dex2oat there is nothing to
    # verify with, and the install is no worse off than before this check existed.
    ui_print "- [SKIP] No dex2oat on this device; framework left unverified."
else
    ui_print ""
    ui_print "[!] ART rejected the patched framework: $VERIFY_FAILED_JAR"
    [ -n "$VERIFY_FAILED_REASON" ] && ui_print "[!] $VERIFY_FAILED_REASON"
    ui_print "[!] Installing it would leave the device unable to boot."
    abort_install "Patched framework failed ART verification ($VERIFY_FAILED_JAR)."
fi

# An uninstall whose restore has not finished still holds the true stock values, and its
# script drops them once it sees this install: take them over as this install's backup.
_pend="/data/adb/fcm_notification_fix_restore.conf"
_pend_snd="/data/adb/fcm_notification_fix_sound_backup.json"
if [ ! -f "$MODPATH/stock_settings.conf" ] && [ -s "$_pend" ]; then
    _sc_tmp="$MODPATH/stock_settings.conf.tmp.$$"
    if _clean_copy_conf_to_tmp "$_pend" "${_sc_tmp}.clean" && \
       _filter_to_file "$_sc_tmp" awk '!/^fsi_pkg:/' "${_sc_tmp}.clean" && \
       [ -s "$_sc_tmp" ] && chmod 0600 "$_sc_tmp" 2>/dev/null; then
        _aot_sync "$_sc_tmp"
        mv -f "$_sc_tmp" "$MODPATH/stock_settings.conf" 2>/dev/null && _aot_sync "$MODPATH" && \
            ui_print "- Kept the stock settings backup of the unfinished uninstall."
    fi
    rm -f "$_sc_tmp" "${_sc_tmp}.clean" 2>/dev/null
fi
if [ ! -s /data/system/fcm_sound_backup.json ] && [ -s "$_pend_snd" ]; then
    cp -f "$_pend_snd" /data/system/fcm_sound_backup.json 2>/dev/null && _aot_sync /data/system/fcm_sound_backup.json /data/system
fi

# Initialize default FCM dynamic filter config atomically AFTER ART verification passes
CONF_FILE="/data/system/fcm_wake.conf"
if [ ! -f "$CONF_FILE" ]; then
    CONF_TMP="${CONF_FILE}.tmp.$$"
    if cat <<'EOF' > "$CONF_TMP" 2>/dev/null && [ -s "$CONF_TMP" ]; then
# HyperOS FCM Dynamic Wake Filter Configuration
# Modes: MODE=ALL | MODE=WHITELIST | MODE=BLACKLIST
MODE=ALL
EOF
        chmod 0644 "$CONF_TMP" 2>/dev/null || true
        chown 1000:1000 "$CONF_TMP" 2>/dev/null || true
        # system_data_file is deliberate - system_server reads this at runtime.
        # restorecon would force the /data/system default back and undo it.
        "$_CHCON_BIN" u:object_r:system_data_file:s0 "$CONF_TMP" 2>/dev/null || true
        _aot_sync "$CONF_TMP"
        if mv -f "$CONF_TMP" "$CONF_FILE" 2>/dev/null; then
            _aot_sync "/data/system"
        else
            rm -f "$CONF_TMP" 2>/dev/null
        fi
    else
        rm -f "$CONF_TMP" 2>/dev/null
    fi
fi

PK_BOOT_CONF="/data/system/fcm_pk_boot.conf"
if [ ! -f "$PK_BOOT_CONF" ]; then
    PK_BOOT_TMP="${PK_BOOT_CONF}.tmp.$$"
    if printf 'true\n' > "$PK_BOOT_TMP" 2>/dev/null && [ -s "$PK_BOOT_TMP" ]; then
        chmod 0644 "$PK_BOOT_TMP" 2>/dev/null || true
        chown 1000:1000 "$PK_BOOT_TMP" 2>/dev/null || true
        "$_CHCON_BIN" u:object_r:system_data_file:s0 "$PK_BOOT_TMP" 2>/dev/null || true
        _aot_sync "$PK_BOOT_TMP"
        if mv -f "$PK_BOOT_TMP" "$PK_BOOT_CONF" 2>/dev/null; then
            _aot_sync "/data/system"
        else
            rm -f "$PK_BOOT_TMP" 2>/dev/null
        fi
    else
        rm -f "$PK_BOOT_TMP" 2>/dev/null
    fi
fi

# 7.5 Pre-compile system_server AOT cache (dex2oat) directly into module archive
# (archive-only mode avoids touching live /data/dalvik-cache during install and
# avoids 115 MB duplicate flash writes; post-fs-data.sh stages these artifacts
# into system-trusted /system/.../oat/<isa>/ on next boot for real r-xp AOT).
ui_print "- Pre-compiling system_server native AOT cache (dex2oat)..."
if compile_aot_cache "$MODPATH/framework/services.jar" "$SERVICES_STOCK" "$MODPATH/framework/miui-services.jar" "$MIUI_SERVICES_STOCK" "$MODPATH/cache" "archive-only"; then
    if [ -n "$COMPILED_DOWNSTREAM_COUNT" ] && [ "$COMPILED_DOWNSTREAM_COUNT" -gt 0 ]; then
        ui_print "- [PASS] Native AOT speed compilation staged (services + $COMPILED_DOWNSTREAM_COUNT downstream components)."
    else
        ui_print "- [PASS] Native AOT speed compilation staged."
    fi
    touch "$MODPATH/replace_cache_once"
    rm -f "$MODPATH/wipe_cache_once"
    _aot_sync "$MODPATH/replace_cache_once" "$MODPATH"
else
    ui_print "- [WARN] Native AOT pre-compilation skipped (${AOT_COMPILE_ERROR:-will rebuild on boot})."
    # Fallback: signal post-fs-data to purge stale dalvik-cache on first boot.
    # No archive either - a half-built cache must not be restored at boot.
    rm -rf "$MODPATH/cache" "$MODPATH/replace_cache_once" 2>/dev/null
    touch "$MODPATH/wipe_cache_once"
    _aot_sync "$MODPATH/wipe_cache_once" "$MODPATH"
fi

# 7.6 Backup PowerKeeper stock configuration at install time (fresh stock installs only;
# during live upgrades PowerKeeper is already disarmed, so capturing live values would
# poison stock_settings.conf with disarmed values instead of true stock).
if [ "$LIVE_IS_STOCK" = "1" ] && [ "$HAD_PREV_INSTALL" -eq 0 ] && \
   command -v content >/dev/null 2>&1 && [ "$(getprop sys.boot_completed)" = "1" ]; then
    _has_pk_gms=""
    _pk_q_rc=0
    _pk_q_out=$(content query --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc --where "name='gms_control'" 2>&1) || _pk_q_rc=$?
    if content_op_ok "$_pk_q_rc" "$_pk_q_out"; then
        _has_pk_gms=$(printf '%s\n' "$_pk_q_out" | LC_ALL=C grep -io 'value=' | head -n1 || true)
    fi
    if [ "$ROM_REGION" = "cn" ] || [ -n "$_has_pk_gms" ]; then
        ui_print "- Backing up stock PowerKeeper configuration..."
        STOCK_CONF="$MODPATH/stock_settings.conf"
        if command -v ensure_powerkeeper_backup >/dev/null 2>&1 && ensure_powerkeeper_backup "$STOCK_CONF"; then
            ui_print "- [PASS] PowerKeeper stock configuration backed up."
        else
            ui_print "- [WARN] PowerKeeper backup skipped (provider unavailable); will retry at boot."
        fi
    fi
elif [ "$LIVE_IS_STOCK" != "1" ] || [ "$HAD_PREV_INSTALL" -eq 1 ]; then
    if [ -s "$MODPATH/stock_settings.conf" ]; then
        ui_print "- Preserved existing PowerKeeper/stock backup across live upgrade."
    else
        ui_print "- Skipping live PowerKeeper capture during upgrade (already disarmed)."
    fi
fi

# Keep the patch engine inside the module: after an OTA the firmware guard in
# post-fs-data.sh skips every mount, and repatch.sh needs the engine to rebuild
# the jars against the new firmware without a re-flash.
# (~1.3 MB; delete tools/ manually if you prefer the lean ~30 KB module.)

# Atomically record the firmware this patch was built against - the OTA guard
# compares it with the running build on every boot.
if ! _xnf_atomic_write "$MODPATH/rom.fingerprint" "$CURRENT_FP"; then
    abort_install "Failed to write rom.fingerprint."
fi
rm -f "$MODPATH/repatch_pending" "$MODPATH/repatch_failed" "$MODPATH/repatch_reboot" "$MODPATH/repatch_running" "$MODPATH/boot_attempts" "$MODPATH/boot_unproven" "$MODPATH/.fp_strict" "$MODPATH/.delegated_metamodule"
touch "$MODPATH/skip_mount"
_aot_sync "$MODPATH/skip_mount" "$MODPATH"

# 8. Apply File Permissions and SELinux Attributes
set_perm "$MODPATH/framework" 0 0 0755 "u:object_r:system_file:s0"
"$_CHCON_BIN" u:object_r:system_file:s0 "$MODPATH/framework" 2>/dev/null || true
for jar in "$MODPATH/framework/services.jar" "$MODPATH/framework/miui-services.jar"; do
    # Never restorecon these: they live under /data/adb, so restoring the path's
    # default context relabels them away from system_file. A metamodule overlay
    # exposes this very file as /system/framework/services.jar, so with the wrong
    # label system_server cannot open it, ART silently drops both jars from
    # SYSTEMSERVERCLASSPATH, and com.android.server.SystemServer is not found -
    # zygote then crash-loops on every boot.
    if [ -f "$jar" ]; then
        set_perm "$jar" 0 0 0644 "u:object_r:system_file:s0"
        chmod 0644 "$jar" 2>/dev/null || true
        chown 0:0 "$jar" 2>/dev/null || true
        if ! "$_CHCON_BIN" u:object_r:system_file:s0 "$jar" 2>/dev/null; then
            if selinux_is_active; then
                ui_print "- [WARN] Failed to apply system_file SELinux label to ${jar##*/}; post-fs-data will re-verify at boot."
            fi
        fi
    fi
done
set_perm "$MODPATH/post-fs-data.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
[ -f "$MODPATH/uninstall.sh" ] && set_perm "$MODPATH/uninstall.sh" 0 0 0755
[ -f "$MODPATH/restore-on-boot.sh" ] && set_perm "$MODPATH/restore-on-boot.sh" 0 0 0755
[ -f "$MODPATH/repatch.sh" ] && set_perm "$MODPATH/repatch.sh" 0 0 0755
[ -f "$MODPATH/common.sh" ] && set_perm "$MODPATH/common.sh" 0 0 0755
[ -f "$MODPATH/action.sh" ] && set_perm "$MODPATH/action.sh" 0 0 0755
[ -f "$MODPATH/tools/patcher" ] && set_perm "$MODPATH/tools/patcher" 0 0 0755
if [ -f "$MODPATH/tools/patcher" ]; then
    ln -sf "tools/patcher" "$MODPATH/patcher" 2>/dev/null || cp -f "$MODPATH/tools/patcher" "$MODPATH/patcher"
    set_perm "$MODPATH/patcher" 0 0 0755
fi

if [ -d "$MODPATH/webroot" ]; then
    set_perm_recursive "$MODPATH/webroot" 0 0 0755 0644
    [ -f "$MODPATH/webroot/cgi-bin/exec" ] && set_perm "$MODPATH/webroot/cgi-bin/exec" 0 0 0755
fi

# Ensure archived AOT cache files have clean 0644/0:0 permissions and
# system_file SELinux context so hardlinks staged into overlay trees
# immediately satisfy ART's LocationIsTrusted() and coredomain->system_file:execute.
if [ -d "$MODPATH/cache" ]; then
    for _aot_f in "$MODPATH"/cache/*/*; do
        [ -f "$_aot_f" ] || continue
        case "${_aot_f##*/}" in .*) continue ;; esac
        set_perm "$_aot_f" 0 0 0644 "u:object_r:system_file:s0"
        chmod 0644 "$_aot_f" 2>/dev/null || true
        chown 0:0 "$_aot_f" 2>/dev/null || true
        "$_CHCON_BIN" u:object_r:system_file:s0 "$_aot_f" 2>/dev/null || true
    done
fi

# Clean up staging directory
_xnf_cleanup

case "$STASH_STATUS" in
    carried) ui_print "- Stock jars re-patched from carried-forward stash" ;;
    kept)    ui_print "- Stock stash verified intact for future upgrades" ;;
    created) ui_print "- Pristine stock jars stashed inside module for future upgrades (~$(du -k "$STOCK_DIR" 2>/dev/null | cut -f1 | tail -n1) KB)" ;;
esac

ui_print "- Firmware recorded: $(get_rom_display_version)"
ui_print "- After an OTA the module stays unmounted and re-patches itself on the next boot"
ui_print "- [PASS] Atomic swap completed. Module ready!"
ui_print "***********************************************"
