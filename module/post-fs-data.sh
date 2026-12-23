#!/system/bin/sh
MODDIR="${0%/*}"
if [ -z "$MODDIR" ] || [ "$MODDIR" = "." ] || [ "$MODDIR" = "$0" ] || [ ! -d "$MODDIR" ]; then
    if [ -n "${MODPATH:-}" ] && [ -d "$MODPATH" ]; then
        MODDIR="$MODPATH"
    elif [ -d "/data/adb/modules/fcm_notification_fix" ]; then
        MODDIR="/data/adb/modules/fcm_notification_fix"
    elif [ -d "/data/adb/modules_update/fcm_notification_fix" ]; then
        MODDIR="/data/adb/modules_update/fcm_notification_fix"
    fi
fi
[ -n "$MODDIR" ] && [ -d "$MODDIR" ] || exit 0
_moddir_canon="$(cd "$MODDIR" 2>/dev/null && pwd)"
[ -n "$_moddir_canon" ] && [ -d "$_moddir_canon" ] && MODDIR="$_moddir_canon"

# Source shared helpers early so _aot_sync, forget_aot_cache, and
# purge_legacy_dalvik_cache are available for recovery and wipe_cache_once.
[ -f "$MODDIR/common.sh" ] && . "$MODDIR/common.sh"

# Size from the inode: BusyBox "wc -c" reads the whole file, and this script
# runs while zygote is still waiting for it.
_fsize() {
    stat -Lc %s "$1" 2>/dev/null || wc -c < "$1" 2>/dev/null
}

_jar_is_valid_size() {
    [ -f "$1" ] || return 1
    _jvs_sz="$(_fsize "$1" 2>/dev/null | tr -cd '0-9')"
    [ "${_jvs_sz:-0}" -gt 1000000 ]
}

_atomic_write_file() {
    _awf_dst="$1"
    _awf_val="$2"
    _awf_tmp="${_awf_dst}.tmp.$$"
    if printf '%s\n' "$_awf_val" > "$_awf_tmp" 2>/dev/null; then
        command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$_awf_tmp"
        if mv -f "$_awf_tmp" "$_awf_dst" 2>/dev/null; then
            command -v _aot_sync >/dev/null 2>&1 && _aot_sync "${_awf_dst%/*}"
            return 0
        fi
    fi
    rm -f "$_awf_tmp" 2>/dev/null
    return 1
}

_canonical_path() {
    _cp_in="$1"
    if [ -n "$_cp_in" ] && [ -e "$_cp_in" ] && command -v readlink >/dev/null 2>&1; then
        _cp_out="$(readlink -f "$_cp_in" 2>/dev/null || true)"
        if [ -n "$_cp_out" ] && [ -e "$_cp_out" ]; then
            printf '%s\n' "$_cp_out"
            return 0
        fi
    fi
    printf '%s\n' "$_cp_in"
}

# Helper to drop our staged overlay dirs ($MODDIR/system, $MODDIR/system_ext,
# $MODDIR/product) without touching legacy installs whose published jars
# actually live inside those trees.
cleanup_staged_system_dir() {
    if [ -f "$MODDIR/framework/services.jar" ] && [ -f "$MODDIR/framework/miui-services.jar" ]; then
        rm -rf "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null
    fi
}

# Purges live /data/dalvik-cache artifacts owned by this module WITHOUT removing
# the permanent $MODDIR/cache archive (safe for transient mount rollbacks).
_purge_live_dalvik_cache() {
    _pldc_isa=""
    command -v resolve_isa >/dev/null 2>&1 && _pldc_isa="$(resolve_isa 2>/dev/null || true)"
    if command -v purge_legacy_dalvik_cache >/dev/null 2>&1; then
        purge_legacy_dalvik_cache "$MODDIR/cache" "$_pldc_isa"
    fi
    rm -f "$MODDIR/replace_cache_once" 2>/dev/null
    rm -f "${DALVIK_CACHE_ROOT:-/data/dalvik-cache}"/*/*@framework@services.jar@classes.* 2>/dev/null
    rm -f "${DALVIK_CACHE_ROOT:-/data/dalvik-cache}"/*/*@framework@miui-services.jar@classes.* 2>/dev/null
    rm -f "${DALVIK_CACHE_ROOT:-/data/dalvik-cache}"/*/*apprecovery* 2>/dev/null
    rm -f "${DALVIK_CACHE_ROOT:-/data/dalvik-cache}"/*/apex@*@javalib@service-* 2>/dev/null
}

# Helper to purge archived AOT cache and patched dalvik-cache artifacts when
# falling back to stock framework (boot-loop guard trip, OTA mismatch, or
# wipe_cache_once).
cleanup_aot_leftovers() {
    if command -v forget_aot_cache >/dev/null 2>&1 && [ -d "$MODDIR/cache" ]; then
        for _aot_isa_dir in "$MODDIR"/cache/*/; do
            [ -d "$_aot_isa_dir" ] || continue
            _aot_isa="$(basename "$_aot_isa_dir")"
            case "$_aot_isa" in
                .*|*.tmp.*) continue ;;
            esac
            _aot_isa="${_aot_isa%.old}"
            [ -n "$_aot_isa" ] && forget_aot_cache "$MODDIR/cache" "$_aot_isa"
        done
    fi
    _purge_live_dalvik_cache
}

# 1. Purge stale dalvik-cache artifacts ONCE on first boot after install/update
#
# Scope is deliberately limited to the legacy /data/dalvik-cache tree, which is
# the only place compile_aot_cache writes to. The ART-managed tree under
# /data/misc/apexdata/com.android.art/dalvik-cache is owned by odrefresh and must
# NOT be touched: we never write replacements there, so deleting its system-server
# artifacts only makes odrefresh recompile the whole boot classpath plus every
# SYSTEMSERVERCLASSPATH and apex system-server jar on the next boot. That runs
# before the home screen and blocks it for minutes, which reads as a hang and
# gets force-rebooted - tripping the anti-bootloop counter of any metamodule we
# delegate the mount to. Never delete artifacts this module does not replace.
if [ -f "$MODDIR/wipe_cache_once" ]; then
    cleanup_aot_leftovers
    rm -rf "$MODDIR/cache" "$MODDIR/replace_cache_once" 2>/dev/null
    rm -f "$MODDIR/wipe_cache_once" 2>/dev/null
    command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
fi

# A re-patch cannot survive a reboot, so a running flag or temp staging dir
# found this early was left behind by one that was killed (LMKD/reboot).
# Recover framework/ and stock/ if killed mid-rotation or left 0-byte/truncated
# after an F2FS sudden power loss, then drop all stale leftovers.
if [ -f "$MODDIR/repatch_running" ] || [ -d "$MODDIR/.repatch.lock" ]; then
    rm -rf "$MODDIR/repatch_running" "$MODDIR/.repatch.lock" "$MODDIR/.repatch.lock.reclaim" 2>/dev/null
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] previous re-patch was interrupted by a reboot" >> "$MODDIR/repatch.log"
fi

_fw_need_recover=0
if [ ! -d "$MODDIR/framework" ] || \
   ! _jar_is_valid_size "$MODDIR/framework/services.jar" || \
   ! _jar_is_valid_size "$MODDIR/framework/miui-services.jar"; then
    _fw_need_recover=1
fi
_fw_recovered=0
if [ "$_fw_need_recover" -eq 1 ]; then
    for _old_fw in "$MODDIR"/framework.old.*; do
        [ -d "$_old_fw" ] || continue
        if _jar_is_valid_size "$_old_fw/services.jar" && _jar_is_valid_size "$_old_fw/miui-services.jar"; then
            if [ -d "$MODDIR/framework" ]; then
                rm -rf "$MODDIR/framework.broken.$$" 2>/dev/null
                mv "$MODDIR/framework" "$MODDIR/framework.broken.$$" 2>/dev/null || continue
            fi
            if mv "$_old_fw" "$MODDIR/framework" 2>/dev/null; then
                command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
                rm -rf "$MODDIR/framework.broken.$$" 2>/dev/null
                echo "[$(date '+%Y-%m-%d %H:%M:%S')] recovered framework directory from interrupted re-patch ($_old_fw)" >> "$MODDIR/repatch.log"
                _fw_recovered=1
                break
            else
                [ -d "$MODDIR/framework.broken.$$" ] && mv "$MODDIR/framework.broken.$$" "$MODDIR/framework" 2>/dev/null || true
            fi
        fi
    done
fi

_st_need_recover=0
if [ ! -d "$MODDIR/stock" ] || \
   ! _jar_is_valid_size "$MODDIR/stock/services.jar" || \
   ! _jar_is_valid_size "$MODDIR/stock/miui-services.jar" || \
   [ ! -s "$MODDIR/stock/fingerprint" ]; then
    _st_need_recover=1
fi
_st_recovered=0
if [ "$_st_need_recover" -eq 1 ]; then
    for _old_st in "$MODDIR"/stock.old.*; do
        [ -d "$_old_st" ] || continue
        if _jar_is_valid_size "$_old_st/services.jar" && _jar_is_valid_size "$_old_st/miui-services.jar" && [ -s "$_old_st/fingerprint" ]; then
            if [ -d "$MODDIR/stock" ]; then
                rm -rf "$MODDIR/stock.broken.$$" 2>/dev/null
                mv "$MODDIR/stock" "$MODDIR/stock.broken.$$" 2>/dev/null || continue
            fi
            if mv "$_old_st" "$MODDIR/stock" 2>/dev/null; then
                command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
                rm -rf "$MODDIR/stock.broken.$$" 2>/dev/null
                echo "[$(date '+%Y-%m-%d %H:%M:%S')] recovered stock stash from interrupted re-patch ($_old_st)" >> "$MODDIR/repatch.log"
                _st_recovered=1
                break
            else
                [ -d "$MODDIR/stock.broken.$$" ] && mv "$MODDIR/stock.broken.$$" "$MODDIR/stock" 2>/dev/null || true
            fi
        fi
    done
fi

rm -rf "$MODDIR"/framework_staging_* "$MODDIR"/framework.broken.* "$MODDIR"/stock.tmp.* "$MODDIR"/stock.broken.* "$MODDIR"/cache/.build.* \
       /data/local/tmp/fcm_repatch_* /data/local/tmp/fcm_patch_stage_* /data/local/tmp/fcm_verify.* /data/local/tmp/xnf_pkgs* \
       /data/local/tmp/fcm_sync_work.* /data/system/fcm_*.lock /data/system/fcm_*.lock.* \
       /data/system/fcm_sync_*.tmp.* /data/system/fcm_stats.json /data/system/fcm_stats.json.tmp* 2>/dev/null
# Only prune backup .old.* directories when the primary directory is valid (or
# already recovered), so a failed mv never loses the last intact backup.
if [ "$_fw_need_recover" -eq 0 ] || [ "$_fw_recovered" -eq 1 ]; then
    rm -rf "$MODDIR"/framework.old.* 2>/dev/null
fi
if [ "$_st_need_recover" -eq 0 ] || [ "$_st_recovered" -eq 1 ]; then
    rm -rf "$MODDIR"/stock.old.* 2>/dev/null
fi

# Keep repatch.log bounded (last 500 lines) so it never grows unboundedly across reboots.
if [ -f "$MODDIR/repatch.log" ]; then
    _log_lines=$(wc -l < "$MODDIR/repatch.log" 2>/dev/null | tr -cd '0-9')
    if [ "${_log_lines:-0}" -gt 500 ]; then
        tail -n 500 "$MODDIR/repatch.log" > "$MODDIR/repatch.log.tmp.$$" 2>/dev/null && \
            mv -f "$MODDIR/repatch.log.tmp.$$" "$MODDIR/repatch.log" 2>/dev/null || \
            rm -f "$MODDIR/repatch.log.tmp.$$" 2>/dev/null
    fi
fi

# Ensure skip_mount is always enforced so root managers (KernelSU/APatch/Magisk)
# never auto-mount disk directories into the global namespace.
touch "$MODDIR/skip_mount"

# Helper to deploy or restore archived AOT cache into /data/dalvik-cache right
# after patched framework jars are validated and committed (never on fallback).
deploy_aot_cache() {
    if command -v restore_aot_cache >/dev/null 2>&1 && [ -d "$MODDIR/cache" ]; then
        _isa="$(resolve_isa 2>/dev/null)"
        if [ -n "$_isa" ]; then
            if [ -f "$MODDIR/replace_cache_once" ]; then
                _restored="$(restore_aot_cache "$MODDIR/cache" "$_isa" force)"
                rm -f "$MODDIR/replace_cache_once" 2>/dev/null
                if [ "${_restored:-0}" -gt 0 ] 2>/dev/null; then
                    echo "[$(date '+%Y-%m-%d %H:%M:%S')] deployed $_restored staged OTA AOT artifact(s) to /data/dalvik-cache/$_isa" >> "$MODDIR/repatch.log"
                fi
            else
                _restored="$(restore_aot_cache "$MODDIR/cache" "$_isa")"
                if [ "${_restored:-0}" -gt 0 ] 2>/dev/null; then
                    echo "[$(date '+%Y-%m-%d %H:%M:%S')] restored $_restored AOT artifact(s) removed from /data/dalvik-cache/$_isa" >> "$MODDIR/repatch.log"
                fi
            fi
        fi
    fi
}

record_boot_attempt() {
    _atomic_write_file "$MODDIR/boot_attempts" "$((_attempts + 1))"
}

# Boot-loop guard. service.sh deletes boot_attempts once sys.boot_completed=1, so
# a count that is still here means the previous boots never reached the home
# screen with the patched framework. After two such boots in a row, boot stock
# (nothing mounted), drop staged overlay/AOT leftovers, and disable the module,
# so a phone is never stuck in a loop waiting for the user to find Safe Mode.
# Note: the counter is only incremented further below, right before we actually
# mount or delegate the patched framework (never on OTA mismatch or missing jars).
# boot_unproven means the previous boot did reach the home screen but service.sh
# never saw system_server survive its first minute there. That alone may be a
# quick manual reboot; a system_server crash recorded since then makes it a
# failed boot.
if [ -f "$MODDIR/boot_unproven" ]; then
    if [ ! -f "$MODDIR/boot_attempts" ] && \
       [ -n "$(find /data/system/dropbox -type f \( -name 'system_server_crash@*' -o -name 'system_server_native_crash@*' -o -name 'system_server_watchdog@*' \) -newer "$MODDIR/boot_unproven" 2>/dev/null | head -n 1)" ]; then
        mv -f "$MODDIR/boot_unproven" "$MODDIR/boot_attempts" 2>/dev/null
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] system_server crashed within a minute of the previous boot: counted as a failed boot" >> "$MODDIR/repatch.log"
    fi
    rm -f "$MODDIR/boot_unproven" 2>/dev/null
fi
_attempts=""
[ -r "$MODDIR/boot_attempts" ] && _attempts=$(tr -d '\000' 2>/dev/null < "$MODDIR/boot_attempts" | tr -cd '0-9')
_attempts=${_attempts:-0}
if [ "$_attempts" -ge 2 ]; then
    rm -f "$MODDIR/boot_attempts" "$MODDIR/.delegated_metamodule" "$MODDIR/.metamodule_bypass"
    cleanup_staged_system_dir
    cleanup_aot_leftovers
    touch "$MODDIR/disable"
    command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR/disable" "$MODDIR"
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] boot-loop guard: $_attempts boots did not complete with the patched framework; module disabled, booting stock" >> "$MODDIR/repatch.log"
    exit 0
fi

# 2. Firmware Change Guard (OTA safety)
# The patched jars are built against one specific firmware build. After an OTA
# the rest of the ROM has moved on and serving them is a bootloop, so when the
# build recorded at install time no longer matches the running one the module
# serves nothing at all: the device boots on 100% stock framework and
# service.sh re-patches against the new firmware after boot.
if command -v get_rom_fingerprint >/dev/null 2>&1; then
    CURRENT_FP="$(get_rom_fingerprint)"
else
    _fb_fp="$(getprop ro.build.fingerprint | tr -d '\r\n')"
    _fb_sys="$(getprop ro.system.build.fingerprint | tr -d '\r\n')"
    _fb_ext="$(getprop ro.system_ext.build.fingerprint | tr -d '\r\n')"
    _fb_inc="$(getprop ro.build.version.incremental | tr -d '\r\n')"
    _fb_xms="$(getprop ro.mi.xms.version.incremental | tr -d '\r\n')"
    [ -z "$_fb_xms" ] && _fb_xms="$(getprop persist.sys.xms.version | tr -d '\r\n')"
    [ -z "$_fb_fp" ] && _fb_fp="$(getprop ro.bootimage.build.fingerprint | tr -d '\r\n')"
    [ -z "$_fb_fp" ] && _fb_fp="$_fb_inc"
    CURRENT_FP="${_fb_fp}|${_fb_sys}|${_fb_ext}|${_fb_inc}|${_fb_xms}"
fi
STORED_FP=""
[ -r "$MODDIR/rom.fingerprint" ] && STORED_FP="$(tr -d '\000' 2>/dev/null < "$MODDIR/rom.fingerprint" | tr -d '\r\n')"

if command -v is_fingerprint_match >/dev/null 2>&1; then
    MATCH_OK=0
    is_fingerprint_match "$STORED_FP" "$CURRENT_FP" && MATCH_OK=1
else
    MATCH_OK=0
    _s_np="$(printf '%s' "$STORED_FP" | tr -d '|')"
    [ -n "$_s_np" ] && [ "$STORED_FP" = "$CURRENT_FP" ] && MATCH_OK=1
fi

# Early post-fs-data runs before init's load_persist_props_action, so
# persist.sys.xms.version can read empty before ro.persistent_properties.ready=true.
# When fields 1..4 are identical and non-empty while field 5 is empty solely
# because persistent properties are not loaded yet, allow boot and let
# post-boot service.sh/repatch.sh verify the full 5-field signature.
# service.sh leaves .fp_strict when that check found another XMS version.
if [ "$MATCH_OK" -ne 1 ] && [ ! -f "$MODDIR/.fp_strict" ] && [ "$(getprop ro.persistent_properties.ready 2>/dev/null)" != "true" ]; then
    case "$STORED_FP" in
        *"|"*"|"*"|"*"|"*)
            case "$CURRENT_FP" in
                *"|"*"|"*"|"*"|")
                    _s_base="${STORED_FP%\|*}"
                    _c_base="${CURRENT_FP%\|*}"
                    _s_bnp="$(printf '%s' "$_s_base" | tr -d '|')"
                    if [ -n "$_s_bnp" ] && [ "$_s_base" = "$_c_base" ]; then
                        MATCH_OK=1
                    fi
                    ;;
            esac
            ;;
    esac
fi

if [ "$MATCH_OK" -ne 1 ]; then
    rm -f "$MODDIR/.delegated_metamodule"
    cleanup_staged_system_dir
    cleanup_aot_leftovers
    touch "$MODDIR/repatch_pending"
    rm -f "$MODDIR/repatch_reboot"
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] firmware changed or unverified ($STORED_FP -> $CURRENT_FP): module not mounted, re-patch pending" >> "$MODDIR/repatch.log"
    exit 0
fi

# Clear transient state flags
rm -f "$MODDIR/repatch_pending" "$MODDIR/repatch_reboot" "$MODDIR/repatch_failed"

# 2b. 2-Stage Boot-Loop Guard: automatic metamodule -> stealth fallback.
# If the previous boot delegated to a metamodule and failed to complete
# (boot_attempts >= 1 with .delegated_metamodule still on disk), atomically pin
# a version-scoped .metamodule_bypass FIRST and only then drop .delegated_metamodule,
# drop the staged overlay tree while preserving $MODDIR/cache (AOT), keep skip_mount
# intact so the metamodule keeps serving other modules, and immediately boot via
# our in-memory tmpfs stealth mount. If stealth also fails, Boot 3 still trips
# the hard boot-loop guard above.
if [ "$_attempts" -ge 1 ] && [ -f "$MODDIR/.delegated_metamodule" ]; then
    _failed_mm=""
    [ -r "$MODDIR/.delegated_metamodule" ] && _failed_mm="$(tr -d '\000' 2>/dev/null < "$MODDIR/.delegated_metamodule" | head -n1 | tr -d '\r\n')"
    if [ -z "$_failed_mm" ] && command -v active_metamodule_dir >/dev/null 2>&1 && command -v metamodule_signature >/dev/null 2>&1; then
        _rec_mm_dir="$(active_metamodule_dir 2>/dev/null || true)"
        [ -n "$_rec_mm_dir" ] && _failed_mm="$(metamodule_signature "$_rec_mm_dir")"
    fi
    if [ -n "$_failed_mm" ]; then
        _atomic_write_file "$MODDIR/.metamodule_bypass" "$_failed_mm" || true
    fi
    rm -f "$MODDIR/.delegated_metamodule" 2>/dev/null
    command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
    cleanup_staged_system_dir
    touch "$MODDIR/skip_mount"
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] boot-loop guard: previous delegated boot via ${_failed_mm:-metamodule} did not complete; switching to in-memory stealth mount (AOT cache preserved)" >> "$MODDIR/repatch.log"
fi

# Expire any stale .metamodule_bypass once the user upgrades, downgrades, or
# switches metamodules so fixed releases automatically resume delegation.
if [ -f "$MODDIR/.metamodule_bypass" ] && command -v active_metamodule_dir >/dev/null 2>&1 && command -v metamodule_signature >/dev/null 2>&1; then
    _bypass_sig=""
    [ -r "$MODDIR/.metamodule_bypass" ] && _bypass_sig="$(tr -d '\000' 2>/dev/null < "$MODDIR/.metamodule_bypass" | head -n1 | tr -d '\r\n')"
    _cur_mm_dir="$(active_metamodule_dir 2>/dev/null || true)"
    _cur_mm_sig=""
    if [ -n "$_cur_mm_dir" ]; then
        _cur_mm_sig="$(metamodule_signature "$_cur_mm_dir")"
    fi
    if [ -z "$_bypass_sig" ] || [ -z "$_cur_mm_sig" ] || [ "$_bypass_sig" != "$_cur_mm_sig" ]; then
        rm -f "$MODDIR/.metamodule_bypass" 2>/dev/null
        command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
        if [ -n "$_bypass_sig" ]; then
            echo "[$(date '+%Y-%m-%d %H:%M:%S')] metamodule changed (${_bypass_sig} -> ${_cur_mm_sig:-none}); cleared version-scoped bypass" >> "$MODDIR/repatch.log"
        fi
    fi
fi

# Resolve SELinux chcon binary once (preferring Android /system/bin/chcon over
# BusyBox ASH_STANDALONE=1 applets).
_CHCON_BIN="chcon"
if command -v resolve_chcon >/dev/null 2>&1; then
    _tmp_chcon="$(resolve_chcon)"
    [ -n "$_tmp_chcon" ] && _CHCON_BIN="$_tmp_chcon"
fi

# 3. Anonymous In-Memory tmpfs Stealth Mounts
# Files are staged in a transient private tmpfs in RAM, verified, bind-mounted
# to system targets with read-only enforcement, and the staging dir is destroyed.
# Inodes remain pinned in kernel VFS with clean 0:xxx device and zero root tokens.
mount_stealth_jar() {
    _src="$1"
    _dst="$2"
    _name="$3"
    [ -f "$_src" ] || return 1
    [ -e "$_dst" ] || return 1
    _sz=$(_fsize "$_src" 2>/dev/null || echo 0)
    [ "$_sz" -gt 1000000 ] || return 1

    TMP_DIR="/dev/.fcm_stage_${$}_${_name}"
    mkdir -p "$TMP_DIR" || return 1
    if ! mount -t tmpfs -o mode=0755,size=100M fcm_stage "$TMP_DIR" 2>/dev/null; then
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    _staged="$TMP_DIR/$_name"
    if ! cp -f "$_src" "$_staged" 2>/dev/null; then
        umount -l "$TMP_DIR" 2>/dev/null || true
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    _staged_sz=$(_fsize "$_staged" 2>/dev/null || echo 0)
    if [ "$_staged_sz" -ne "$_sz" ]; then
        umount -l "$TMP_DIR" 2>/dev/null || true
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    chmod 644 "$_staged" 2>/dev/null || true
    chown 0:0 "$_staged" 2>/dev/null || true
    if ! "$_CHCON_BIN" u:object_r:system_file:s0 "$_staged" 2>/dev/null; then
        umount -l "$TMP_DIR" 2>/dev/null || true
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    # Staging succeeded: validate any existing mount on canonical target before replacing
    _dst_canon="$(_canonical_path "$_dst")"
    _existing_info=$(awk -v tgt="$_dst_canon" '
        $5 == tgt {
            r = $4;
            for (i = 6; i <= NF; i++) {
                if ($i == "-") {
                    src = $(i+2);
                    break;
                }
            }
        }
        END { if (src != "") print src, r; }
    ' /proc/self/mountinfo 2>/dev/null)
    if [ -n "$_existing_info" ]; then
        _existing_src="${_existing_info%% *}"
        _existing_root="${_existing_info#* }"
        _owned_mount=0
        case "$_existing_src" in
            fcm_stage|"$MODDIR"/*|/data/adb/modules/fcm_notification_fix/*|/data/adb/modules_update/fcm_notification_fix/*)
                _owned_mount=1
                ;;
        esac
        case "$_existing_root" in
            /adb/modules/fcm_notification_fix/*|/adb/modules_update/fcm_notification_fix/*|/fcm_notification_fix/*)
                _owned_mount=1
                ;;
        esac
        if [ "$_owned_mount" -eq 1 ]; then
            umount "$_dst_canon" 2>/dev/null || umount -l "$_dst_canon" 2>/dev/null || true
        else
            # Foreign module mount detected on target: abort to avoid detaching or clobbering other modules
            umount -l "$TMP_DIR" 2>/dev/null || true
            rm -rf "$TMP_DIR" 2>/dev/null
            return 1
        fi
    fi

    if ! mount -o bind "$_staged" "$_dst_canon" 2>/dev/null; then
        umount -l "$TMP_DIR" 2>/dev/null || true
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    if ! { mount -o remount,ro,bind "$_dst_canon" 2>/dev/null || mount -o remount,ro,bind "$_staged" "$_dst_canon" 2>/dev/null; }; then
        umount -l "$_dst_canon" 2>/dev/null || true
        umount -l "$TMP_DIR" 2>/dev/null || true
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    # Clean up staging mount; pinned VFS inode at $_dst_canon persists
    umount -l "$TMP_DIR" 2>/dev/null || true
    rm -rf "$TMP_DIR" 2>/dev/null
    return 0
}

SERVICES_DST="/system/framework/services.jar"

# Resolve patched services.jar
SERVICES_SRC=""
if [ -f "$MODDIR/framework/services.jar" ]; then
    SERVICES_SRC="$MODDIR/framework/services.jar"
elif [ -f "$MODDIR/system/framework/services.jar" ]; then
    SERVICES_SRC="$MODDIR/system/framework/services.jar"
fi

# Resolve patched miui-services.jar (never follow transient top-level symlinks)
MIUI_SRC=""
if [ -f "$MODDIR/framework/miui-services.jar" ]; then
    MIUI_SRC="$MODDIR/framework/miui-services.jar"
elif [ ! -L "$MODDIR/system_ext" ] && [ -f "$MODDIR/system_ext/framework/miui-services.jar" ]; then
    MIUI_SRC="$MODDIR/system_ext/framework/miui-services.jar"
elif [ ! -L "$MODDIR/product" ] && [ -f "$MODDIR/product/framework/miui-services.jar" ]; then
    MIUI_SRC="$MODDIR/product/framework/miui-services.jar"
elif [ -f "$MODDIR/system/system_ext/framework/miui-services.jar" ]; then
    MIUI_SRC="$MODDIR/system/system_ext/framework/miui-services.jar"
else
    MIUI_SRC="$(find "$MODDIR" -path "*/framework/miui-services.jar" ! -path "$MODDIR/stock/*" -type f 2>/dev/null | head -n1)"
fi

# Resolve live system destination for miui-services.jar
if command -v live_miui_services >/dev/null 2>&1; then
    MIUI_DST="$(live_miui_services)"
else
    MIUI_DST=""
    for _p in /system_ext/framework/miui-services.jar \
             /system/system_ext/framework/miui-services.jar \
             /system/framework/miui-services.jar \
             /product/framework/miui-services.jar \
             /system/product/framework/miui-services.jar; do
        if [ -f "$_p" ]; then
            MIUI_DST="$_p"
            break
        fi
    done
fi
[ -z "$MIUI_DST" ] && MIUI_DST="/system_ext/framework/miui-services.jar"

# Both source JARs and target destinations must be present and valid
if [ -z "$SERVICES_SRC" ] || [ ! -f "$SERVICES_SRC" ] || [ ! -e "$SERVICES_DST" ] || \
   [ -z "$MIUI_SRC" ] || [ ! -f "$MIUI_SRC" ] || [ -z "$MIUI_DST" ] || [ ! -e "$MIUI_DST" ]; then
    cleanup_staged_system_dir
    cleanup_aot_leftovers
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] ERROR: framework source or destination missing (services: $SERVICES_SRC -> $SERVICES_DST, miui: $MIUI_SRC -> $MIUI_DST)" >> "$MODDIR/repatch.log"
    exit 0
fi

# Validate minimum JAR size (> 1 MB) for BOTH delegation and stealth paths so
# F2FS sudden power-loss 0-byte / truncated JARs are never delegated or mounted.
if ! _jar_is_valid_size "$SERVICES_SRC" || ! _jar_is_valid_size "$MIUI_SRC"; then
    cleanup_staged_system_dir
    cleanup_aot_leftovers
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] ERROR: framework source JAR truncated/corrupt (services=$(_fsize "$SERVICES_SRC" 2>/dev/null || echo 0) bytes, miui=$(_fsize "$MIUI_SRC" 2>/dev/null || echo 0) bytes)" >> "$MODDIR/repatch.log"
    exit 0
fi

# 3a. Prefer handing the mount to a skip_mount-respecting metamodule (mountify,
#     or NoMount, which redirects the paths in the VFS without any mount).
# Its OverlayFS mounts show a clean /mnt/vendor source with no /adb/modules token
# and are read-only, so integrity checkers (banking / payment apps) stop flagging
# a module mount over /system. We build the overlay layout it consumes as
# hardlinks to the already-published jars (no data copy, same filesystem) and
# clear skip_mount so the metamodule's later metamount phase overlays them.
# On a firmware mismatch we already exited above with skip_mount intact, so the
# metamodule skips us after an OTA exactly like the self-mount path.
# Any failure here falls through to the in-memory stealth mount below.
# The resolvers above also accept published layouts that already live inside
# $MODDIR/system, $MODDIR/system_ext, or $MODDIR/product (legacy installs).
# There the tree IS the published source, not a stale staging artifact, so it
# must never be deleted: doing so would destroy the patched jars and leave both
# the delegated and the self-mount path with a missing source.
_src_in_system=0
case "$SERVICES_SRC" in
    "$MODDIR"/system/*|"$MODDIR"/system_ext/*|"$MODDIR"/product/*) _src_in_system=1 ;;
esac
case "$MIUI_SRC" in
    "$MODDIR"/system/*|"$MODDIR"/system_ext/*|"$MODDIR"/product/*) _src_in_system=1 ;;
esac

# Maps a canonical live target path (/system/..., /system_ext/..., /product/...)
# to its module staging path for the active metamodule. Single-directory
# meta-overlayfs mounts real top-level partition dirs ($MODDIR/system,
# $MODDIR/system_ext, $MODDIR/product) and MUST NOT have $MODDIR/system/system_ext
# or $MODDIR/system/product (which would mask SAR /system/system_ext symlinks
# under Linux OverlayFS and cause a bootloop).
_mod_stage_path() {
    case "${METAMODULE_ID:-}" in
        meta-overlayfs|meta_overlayfs)
            case "$1" in
                /system/*)     printf '%s\n' "$MODDIR/system/${1#/system/}" ;;
                /system_ext/*) printf '%s\n' "$MODDIR/system_ext/${1#/system_ext/}" ;;
                /product/*)    printf '%s\n' "$MODDIR/product/${1#/product/}" ;;
            esac
            ;;
        *)
            _msp_rel="$(target_to_module_rel "$1")"
            [ -n "$_msp_rel" ] && printf '%s\n' "$MODDIR/system/$_msp_rel"
            ;;
    esac
}

# Labels and verifies SELinux system_file context across all participating
# staged trees (fail-closed if label_staged_system_tree is unavailable).
_label_all_staged_trees() {
    command -v label_staged_system_tree >/dev/null 2>&1 || return 1
    case "${METAMODULE_ID:-}" in
        meta-overlayfs|meta_overlayfs)
            _lat_srv_rel="${_srv_stage#$MODDIR/system/}"
            label_staged_system_tree "$MODDIR/system" "$_lat_srv_rel" || return 1
            if [ -d "$MODDIR/system_ext" ]; then
                case "$_miui_stage" in
                    "$MODDIR"/system_ext/*)
                        label_staged_system_tree "$MODDIR/system_ext" "${_miui_stage#$MODDIR/system_ext/}" || return 1
                        ;;
                    *)
                        label_staged_system_tree "$MODDIR/system_ext" || return 1
                        ;;
                esac
            fi
            if [ -d "$MODDIR/product" ]; then
                case "$_miui_stage" in
                    "$MODDIR"/product/*)
                        label_staged_system_tree "$MODDIR/product" "${_miui_stage#$MODDIR/product/}" || return 1
                        ;;
                    *)
                        label_staged_system_tree "$MODDIR/product" || return 1
                        ;;
                esac
            fi
            return 0
            ;;
        *)
            label_staged_system_tree "$MODDIR/system" "$_srv_rel" "$_miui_rel"
            return $?
            ;;
    esac
}

# Another enabled module that carries the same jars decides, not us, which
# framework is on top under an overlay. Say so in the log the WebUI shows.
_conflicts="$(framework_jar_conflicts 2>/dev/null)"
if [ -n "$_conflicts" ]; then
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] WARNING: other enabled module(s) also replace services.jar / miui-services.jar: $_conflicts - only one copy can be active; disable them or remove their framework jars" >> "$MODDIR/repatch.log"
fi

if metamodule_will_mount "$MODDIR" && mountify_maps_cleanly "$SERVICES_DST" "$MIUI_DST"; then
    _srv_rel="$(target_to_module_rel "$SERVICES_DST")"
    _miui_rel="$(target_to_module_rel "$MIUI_DST")"
    _srv_stage="$(_mod_stage_path "$SERVICES_DST")"
    _miui_stage="$(_mod_stage_path "$MIUI_DST")"
    _staged=0
    _oat_staged=0
    _oat_core_ok=0
    _isa="$(resolve_isa 2>/dev/null)"
    if [ -n "$_srv_rel" ] && [ -n "$_miui_rel" ] && [ -n "$_srv_stage" ] && [ -n "$_miui_stage" ]; then
        if [ "$_src_in_system" -eq 1 ]; then
            # Sources already sit in the overlay tree: keep them as published and
            # delegate ONLY when the resolved sources exactly match the expected
            # staged paths, never mask SAR partition symlinks under meta-overlayfs,
            # and pass fail-closed SELinux system_file verification.
            _leg_safe=1
            if [ "$SERVICES_SRC" != "$_srv_stage" ] || [ "$MIUI_SRC" != "$_miui_stage" ]; then
                _leg_safe=0
            fi
            case "${METAMODULE_ID:-}" in
                meta-overlayfs|meta_overlayfs)
                    if { [ -L /system/system_ext ] && [ -d "$MODDIR/system/system_ext" ]; } || \
                       { [ -L /system/product ] && [ -d "$MODDIR/system/product" ]; }; then
                        _leg_safe=0
                    fi
                    ;;
            esac
            if [ "$_leg_safe" -eq 1 ] && [ -f "$_srv_stage" ] && [ -f "$_miui_stage" ]; then
                if _label_all_staged_trees; then
                    _staged=1
                else
                    echo "[$(date '+%Y-%m-%d %H:%M:%S')] SELinux system_file labeling/verification failed for legacy system/ tree; refusing metamodule delegation" >> "$MODDIR/repatch.log"
                fi
            fi
        else
            rm -rf "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null
            if mkdir -p "${_srv_stage%/*}" "${_miui_stage%/*}" 2>/dev/null && \
               ln -f "$SERVICES_SRC" "$_srv_stage" 2>/dev/null && \
               ln -f "$MIUI_SRC" "$_miui_stage" 2>/dev/null; then
                if [ -n "$_isa" ] && command -v stage_system_aot_overlay >/dev/null 2>&1; then
                    _oat_staged="$(stage_system_aot_overlay "$MODDIR" "$_isa" "${METAMODULE_ID:-}")"
                fi
                # Enforce and verify clean 0755/0644, 0:0, and u:object_r:system_file:s0
                # labels across all staged trees (fail-closed to stealth).
                if _label_all_staged_trees; then
                    _staged=1
                else
                    echo "[$(date '+%Y-%m-%d %H:%M:%S')] SELinux system_file labeling/verification failed for staged system/; refusing metamodule delegation" >> "$MODDIR/repatch.log"
                    rm -rf "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null
                fi
            else
                rm -rf "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null
            fi
        fi
    fi
    if [ "$_staged" -eq 1 ]; then
        if [ -n "$_isa" ] && [ "${_oat_staged:-0}" -gt 0 ] 2>/dev/null && command -v jar_to_system_oat_base >/dev/null 2>&1; then
            _srv_oat_stage="$(_mod_stage_path "$(jar_to_system_oat_base "$SERVICES_DST" "$_isa")")"
            _miui_oat_stage="$(_mod_stage_path "$(jar_to_system_oat_base "$MIUI_DST" "$_isa")")"
            if [ -n "$_srv_oat_stage" ] && [ -n "$_miui_oat_stage" ] && \
               [ -s "${_srv_oat_stage}.odex" ] && [ -s "${_srv_oat_stage}.vdex" ] && \
               [ -s "${_miui_oat_stage}.odex" ] && [ -s "${_miui_oat_stage}.vdex" ]; then
                _oat_core_ok=1
            fi
        fi
        if [ "$_oat_core_ok" -eq 1 ]; then
            command -v purge_legacy_dalvik_cache >/dev/null 2>&1 && purge_legacy_dalvik_cache "$MODDIR/cache" "$_isa"
            rm -f "$MODDIR/replace_cache_once" 2>/dev/null
            echo "[$(date '+%Y-%m-%d %H:%M:%S')] staged $_oat_staged system-trusted AOT artifact(s) into overlay for ${METAMODULE_ID:-?}" >> "$MODDIR/repatch.log"
        else
            if [ "${_oat_staged:-0}" -gt 0 ] 2>/dev/null; then
                # Purge partial overlay AOT files and any empty partition/framework
                # directories left behind before falling back to /data/dalvik-cache.
                if [ "$_src_in_system" -eq 0 ]; then
                    for _oat_tree in "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product"; do
                        [ -d "$_oat_tree" ] || continue
                        find "$_oat_tree" -path '*/oat/*' -exec rm -f {} \; 2>/dev/null || true
                        find "$_oat_tree" -type d -name oat -exec rm -rf {} \; 2>/dev/null || true
                    done
                    # Prune empty partition dirs created solely for partial APEX OAT
                    for _empty_p in \
                        "$MODDIR/system/product/framework" "$MODDIR/system/product" \
                        "$MODDIR/system/system_ext/framework" "$MODDIR/system/system_ext" \
                        "$MODDIR/product/framework" "$MODDIR/product" \
                        "$MODDIR/system_ext/framework" "$MODDIR/system_ext"; do
                        [ -d "$_empty_p" ] && rmdir "$_empty_p" 2>/dev/null || true
                    done
                fi
                echo "[$(date '+%Y-%m-%d %H:%M:%S')] partial system-trusted AOT staging ($_oat_staged file(s), missing core services/miui-services pair); cleaned partial overlay AOT and deploying dalvik-cache fallback" >> "$MODDIR/repatch.log"
            fi
            deploy_aot_cache
        fi
        if [ -n "${METAMODULE_SIG:-}" ]; then
            _atomic_write_file "$MODDIR/.delegated_metamodule" "$METAMODULE_SIG" || true
        fi
        # No counter means no boot-loop guard: stay on stock instead.
        if ! record_boot_attempt; then
            rm -f "$MODDIR/.delegated_metamodule" 2>/dev/null
            cleanup_staged_system_dir
            echo "[$(date '+%Y-%m-%d %H:%M:%S')] ERROR: boot counter not writable (disk full or read-only); booting stock" >> "$MODDIR/repatch.log"
            exit 0
        fi
        rm -f "$MODDIR/skip_mount" 2>/dev/null
        command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
        if [ ! -f "$MODDIR/skip_mount" ]; then
            echo "[$(date '+%Y-%m-%d %H:%M:%S')] framework mount delegated to metamodule ${METAMODULE_ID:-?} (skip_mount cleared): $_srv_rel $(_fsize "$_srv_stage" 2>/dev/null) bytes, $_miui_rel $(_fsize "$_miui_stage" 2>/dev/null) bytes" >> "$MODDIR/repatch.log"
            exit 0
        fi
        # skip_mount could not be cleared: revert delegation markers and fall back to stealth
        rm -f "$MODDIR/.delegated_metamodule" 2>/dev/null
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] WARNING: failed to remove skip_mount for metamodule delegation; falling back to stealth mount" >> "$MODDIR/repatch.log"
    fi
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] metamodule overlay staging unavailable, falling back to in-memory stealth mount" >> "$MODDIR/repatch.log"
fi

if [ -n "${METAMODULE_ID:-}" ]; then
    if [ -n "${METAMODULE_SKIP_REASON:-}" ]; then
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] metamodule ${METAMODULE_ID} skipped (${METAMODULE_SKIP_REASON}); using in-memory stealth mount (skip_mount kept so ${METAMODULE_ID} continues mounting other modules)" >> "$MODDIR/repatch.log"
    else
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] metamodule ${METAMODULE_ID} not used for delegation; using in-memory stealth mount (a metamodule that overlays /system/framework afterwards can hide it)" >> "$MODDIR/repatch.log"
    fi
fi

# Not delegating: drop only a staging tree we own - never one holding the
# published sources - and keep skip_mount enforced so no root manager
# auto-mounts our on-disk module directory into the namespace.
if [ "$_src_in_system" -eq 0 ]; then
    rm -rf "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null
fi
touch "$MODDIR/skip_mount"

# Mount transactionally with automatic rollback on any failure.
# Preserves permanent $MODDIR/cache archive (only purges live /data/dalvik-cache)
# so a transient mount conflict never destroys 115 MB of compiled AOT cache.
MOUNTED_TARGETS=""

rollback_mounts() {
    for _tgt in $MOUNTED_TARGETS; do
        umount -l "$_tgt" 2>/dev/null || umount "$_tgt" 2>/dev/null || true
    done
    _purge_live_dalvik_cache
}

# Checks whether an existing mount at $1 is foreign (neither absent nor ours).
# Returns 0 if safe to mount (unmounting our own previous mount if present), 1 if foreign.
_prepare_stealth_target() {
    _pst_dst="$(_canonical_path "$1")"
    _pst_info=$(awk -v tgt="$_pst_dst" '
        $5 == tgt {
            r = $4;
            for (i = 6; i <= NF; i++) {
                if ($i == "-") { src = $(i+2); break; }
            }
        }
        END { if (src != "") print src, r; }
    ' /proc/self/mountinfo 2>/dev/null)
    [ -z "$_pst_info" ] && return 0
    _pst_src="${_pst_info%% *}"
    _pst_root="${_pst_info#* }"
    _pst_owned=0
    case "$_pst_src" in
        fcm_stage|"$MODDIR"/*|/data/adb/modules/fcm_notification_fix/*|/data/adb/modules_update/fcm_notification_fix/*)
            _pst_owned=1 ;;
    esac
    case "$_pst_root" in
        /adb/modules/fcm_notification_fix/*|/adb/modules_update/fcm_notification_fix/*|/fcm_notification_fix/*)
            _pst_owned=1 ;;
    esac
    if [ "$_pst_owned" -eq 1 ]; then
        umount "$_pst_dst" 2>/dev/null || umount -l "$_pst_dst" 2>/dev/null || true
        return 0
    fi
    return 1
}

# Mounts archived system-trusted AOT artifacts (.odex/.vdex/optional .art) over
# existing stock /system/.../oat/<isa>/ targets via a single transient tmpfs
# (no noexec, u:object_r:system_file:s0) so system_server gets real r-xp AOT
# without a metamodule. Never aborts boot on individual artifact failures.
mount_stealth_system_aot() {
    _msa_mod="$1"
    _msa_isa="$2"
    STEALTH_AOT_MOUNTED=0
    STEALTH_AOT_CORE_OK=0

    [ -n "$_msa_mod" ] && [ -n "$_msa_isa" ] || return 1
    command -v recover_aot_cache_dir >/dev/null 2>&1 || return 1
    recover_aot_cache_dir "$_msa_mod/cache" "$_msa_isa" || return 1

    _msa_cdir="$_msa_mod/cache/$_msa_isa"
    _msa_map="$_msa_cdir/${AOT_SYS_MAP:-.sysmap}"
    [ -s "$_msa_map" ] || return 1

    # RAM budget guard: skip under severe memory pressure; core-only below 1 GB.
    _msa_mem="$(awk '/^MemAvailable:/ { print $2; exit }' /proc/meminfo 2>/dev/null | tr -cd '0-9')"
    _msa_core_only=0
    if [ -n "$_msa_mem" ]; then
        if [ "$_msa_mem" -lt 384000 ]; then
            echo "[$(date '+%Y-%m-%d %H:%M:%S')] stealth AOT skipped (low MemAvailable=${_msa_mem} kB)" >> "$MODDIR/repatch.log"
            return 1
        elif [ "$_msa_mem" -lt 1048576 ]; then
            _msa_core_only=1
        fi
    fi

    _msa_ext_sym=0
    [ -L "${SYSTEM_OAT_ROOT_PREFIX:-}/system/system_ext" ] && _msa_ext_sym=1
    _msa_prod_sym=0
    [ -L "${SYSTEM_OAT_ROOT_PREFIX:-}/system/product" ] && _msa_prod_sym=1

    _msa_groups="$(awk -F'|' -v ext_sym="$_msa_ext_sym" -v prod_sym="$_msa_prod_sym" '
        NF < 2 { next }
        {
            name = $1; tgt = $2
            if (name == "" || name ~ /\// || name ~ /^\./) next
            if (tgt == "" || index(tgt, "..") > 0) next
            if (ext_sym == 1 && tgt ~ /^\/system\/system_ext\//) sub(/^\/system/, "", tgt)
            if (prod_sym == 1 && tgt ~ /^\/system\/product\//) sub(/^\/system/, "", tgt)
            if (tgt !~ /^\/(system|system_ext|product)\//) next
            if (tgt ~ /\.odex$/) {
                base = substr(tgt, 1, length(tgt) - 5)
                if (!(base in seen)) { seen[base] = 1; order[++nb] = base }
                on[base] = name; ot[base] = tgt
            } else if (tgt ~ /\.vdex$/) {
                base = substr(tgt, 1, length(tgt) - 5)
                if (!(base in seen)) { seen[base] = 1; order[++nb] = base }
                vn[base] = name; vt[base] = tgt
            } else if (tgt ~ /\.art$/) {
                base = substr(tgt, 1, length(tgt) - 4)
                if (!(base in seen)) { seen[base] = 1; order[++nb] = base }
                an[base] = name; at[base] = tgt
            }
        }
        END {
            for (i = 1; i <= nb; i++) {
                b = order[i]
                if (on[b] != "" && vn[b] != "") {
                    print on[b] "|" ot[b] "|" vn[b] "|" vt[b] "|" an[b] "|" at[b]
                }
            }
        }
    ' "$_msa_map" 2>/dev/null)"
    [ -n "$_msa_groups" ] || return 1

    # Sum uncompressed logical file sizes so F2FS transparent compression never
    # causes du -sk to underestimate the uncompressed tmpfs RAM quota.
    _msa_bytes=0
    for _msa_af in "$_msa_cdir"/*; do
        [ -f "$_msa_af" ] || continue
        _msa_fsz="$(_fsize "$_msa_af" 2>/dev/null | tr -cd '0-9')"
        _msa_bytes=$((_msa_bytes + ${_msa_fsz:-0}))
    done
    if [ "$_msa_bytes" -gt 0 ]; then
        _msa_du_kb=$(( (_msa_bytes + 1023) / 1024 ))
    else
        _msa_du_kb="$(du -sk "$_msa_cdir" 2>/dev/null | awk '{print $1}' | tr -cd '0-9')"
        _msa_du_kb="${_msa_du_kb:-0}"
    fi
    _msa_size_mb=$(( (_msa_du_kb + 32768 + 1023) / 1024 ))
    [ "$_msa_size_mb" -lt 180 ] && _msa_size_mb=180
    if [ -n "$_msa_mem" ] && [ "$_msa_mem" -gt 0 ]; then
        _msa_cap_mb=$(( _msa_mem / 3072 ))
        [ "$_msa_cap_mb" -lt 64 ] && _msa_cap_mb=64
        [ "$_msa_size_mb" -gt "$_msa_cap_mb" ] && _msa_size_mb="$_msa_cap_mb"
    fi

    _msa_tmp="/dev/.fcm_stage_aot_$$"
    mkdir -p "$_msa_tmp" || return 1
    if ! mount -t tmpfs -o mode=0755,size=${_msa_size_mb}M fcm_stage "$_msa_tmp" 2>/dev/null; then
        rm -rf "$_msa_tmp" 2>/dev/null
        return 1
    fi

    _msa_srv_ok=0
    _msa_miui_ok=0
    STEALTH_AOT_TARGETS=""
    _msa_old_ifs="$IFS"
    IFS='
'
    for _msa_row in $_msa_groups; do
        IFS="$_msa_old_ifs"
        [ -n "$_msa_row" ] || continue
        _msa_rest="$_msa_row"
        _on="${_msa_rest%%\|*}"; _msa_rest="${_msa_rest#*\|}"
        _ot="${_msa_rest%%\|*}"; _msa_rest="${_msa_rest#*\|}"
        _vn="${_msa_rest%%\|*}"; _msa_rest="${_msa_rest#*\|}"
        _vt="${_msa_rest%%\|*}"; _msa_rest="${_msa_rest#*\|}"
        _an="${_msa_rest%%\|*}"; _at="${_msa_rest#*\|}"

        if [ "$_msa_core_only" -eq 1 ]; then
            case "$_ot" in
                */services.odex|*/miui-services.odex) ;;
                *) continue ;;
            esac
        fi

        # Require both archive files and existing stock target files
        [ -s "$_msa_cdir/$_on" ] && [ -s "$_msa_cdir/$_vn" ] || continue
        [ -f "$_ot" ] && [ -f "$_vt" ] || continue
        _ot="$(_canonical_path "$_ot")"
        _vt="$(_canonical_path "$_vt")"

        _use_art=0
        if [ -n "$_an" ] && [ -n "$_at" ] && [ -s "$_msa_cdir/$_an" ] && [ -f "$_at" ]; then
            _at="$(_canonical_path "$_at")"
            _use_art=1
        fi

        # Validate no foreign mount owns ANY target in this JAR's OAT set
        # (including .art when present so we never mix our .odex/.vdex with a foreign .art)
        _prepare_stealth_target "$_ot" || continue
        _prepare_stealth_target "$_vt" || continue
        if [ "$_use_art" -eq 1 ] && ! _prepare_stealth_target "$_at"; then
            continue
        fi

        # Stage copy + size check + 0644/0:0/system_file
        _st_o="$_msa_tmp/$_on"
        _st_v="$_msa_tmp/$_vn"
        _sz_o=$(_fsize "$_msa_cdir/$_on" 2>/dev/null || echo 0)
        _sz_v=$(_fsize "$_msa_cdir/$_vn" 2>/dev/null || echo 0)
        if ! cp -f "$_msa_cdir/$_on" "$_st_o" 2>/dev/null || ! cp -f "$_msa_cdir/$_vn" "$_st_v" 2>/dev/null; then
            rm -f "$_st_o" "$_st_v" 2>/dev/null
            continue
        fi
        if [ "$(_fsize "$_st_o" 2>/dev/null || echo 0)" -ne "$_sz_o" ] || \
           [ "$(_fsize "$_st_v" 2>/dev/null || echo 0)" -ne "$_sz_v" ]; then
            rm -f "$_st_o" "$_st_v" 2>/dev/null
            continue
        fi
        chmod 0644 "$_st_o" "$_st_v" 2>/dev/null || true
        chown 0:0 "$_st_o" "$_st_v" 2>/dev/null || true
        if ! "$_CHCON_BIN" u:object_r:system_file:s0 "$_st_o" 2>/dev/null || \
           ! "$_CHCON_BIN" u:object_r:system_file:s0 "$_st_v" 2>/dev/null; then
            rm -f "$_st_o" "$_st_v" 2>/dev/null
            continue
        fi

        _st_a=""
        if [ "$_use_art" -eq 1 ]; then
            _st_a="$_msa_tmp/$_an"
            _sz_a=$(_fsize "$_msa_cdir/$_an" 2>/dev/null || echo 0)
            if cp -f "$_msa_cdir/$_an" "$_st_a" 2>/dev/null && \
               [ "$(_fsize "$_st_a" 2>/dev/null || echo 0)" -eq "$_sz_a" ]; then
                chmod 0644 "$_st_a" 2>/dev/null || true
                chown 0:0 "$_st_a" 2>/dev/null || true
                "$_CHCON_BIN" u:object_r:system_file:s0 "$_st_a" 2>/dev/null || _use_art=0
            else
                _use_art=0
            fi
            [ "$_use_art" -eq 0 ] && rm -f "$_st_a" 2>/dev/null
        fi

        # Atomic per-JAR bind + remount,ro,bind (rollback this JAR's set on partial failure)
        _jar_mounted=""
        _jar_ok=1
        if mount -o bind "$_st_o" "$_ot" 2>/dev/null && \
           { mount -o remount,ro,bind "$_ot" 2>/dev/null || mount -o remount,ro,bind "$_st_o" "$_ot" 2>/dev/null; }; then
            _jar_mounted="$_ot"
        else
            umount -l "$_ot" 2>/dev/null || true
            _jar_ok=0
        fi
        if [ "$_jar_ok" -eq 1 ]; then
            if mount -o bind "$_st_v" "$_vt" 2>/dev/null && \
               { mount -o remount,ro,bind "$_vt" 2>/dev/null || mount -o remount,ro,bind "$_st_v" "$_vt" 2>/dev/null; }; then
                _jar_mounted="$_jar_mounted $_vt"
            else
                umount -l "$_vt" 2>/dev/null || true
                _jar_ok=0
            fi
        fi
        if [ "$_jar_ok" -eq 1 ] && [ "$_use_art" -eq 1 ]; then
            if mount -o bind "$_st_a" "$_at" 2>/dev/null && \
               { mount -o remount,ro,bind "$_at" 2>/dev/null || mount -o remount,ro,bind "$_st_a" "$_at" 2>/dev/null; }; then
                _jar_mounted="$_jar_mounted $_at"
            else
                umount -l "$_at" 2>/dev/null || true
                _jar_ok=0
            fi
        fi

        if [ "$_jar_ok" -eq 1 ]; then
            STEALTH_AOT_TARGETS="$STEALTH_AOT_TARGETS $_jar_mounted"
            STEALTH_AOT_MOUNTED=$((STEALTH_AOT_MOUNTED + 2 + _use_art))
            case "$_ot" in
                */services.odex) _msa_srv_ok=1 ;;
                */miui-services.odex) _msa_miui_ok=1 ;;
            esac
        else
            for _rb in $_jar_mounted; do
                umount -l "$_rb" 2>/dev/null || umount "$_rb" 2>/dev/null || true
            done
            # Delete rolled-back staged files from tmpfs immediately so they do
            # not stay pinned in RAM for the rest of the boot while sibling
            # bind-mounts keep the tmpfs superblock alive.
            rm -f "$_st_o" "$_st_v" 2>/dev/null || true
            [ -n "$_st_a" ] && rm -f "$_st_a" 2>/dev/null || true
        fi
    done
    IFS="$_msa_old_ifs"

    if [ "$_msa_srv_ok" -eq 1 ] && [ "$_msa_miui_ok" -eq 1 ]; then
        STEALTH_AOT_CORE_OK=1
    elif [ "$STEALTH_AOT_MOUNTED" -gt 0 ]; then
        # Partial stealth AOT without both core pairs: undo every partial AOT
        # bind-mount and clear tmpfs before falling back to /data/dalvik-cache.
        for _rb in $STEALTH_AOT_TARGETS; do
            umount -l "$_rb" 2>/dev/null || umount "$_rb" 2>/dev/null || true
        done
        rm -rf "$_msa_tmp"/* 2>/dev/null || true
        STEALTH_AOT_TARGETS=""
    fi

    umount -l "$_msa_tmp" 2>/dev/null || true
    rm -rf "$_msa_tmp" 2>/dev/null || true

    [ "$STEALTH_AOT_MOUNTED" -gt 0 ]
}

if mount_stealth_jar "$SERVICES_SRC" "$SERVICES_DST" "services.jar"; then
    MOUNTED_TARGETS="$MOUNTED_TARGETS $(_canonical_path "$SERVICES_DST")"
else
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] ERROR: failed to stealth-mount services.jar" >> "$MODDIR/repatch.log"
    rollback_mounts
    exit 0
fi

if mount_stealth_jar "$MIUI_SRC" "$MIUI_DST" "miui-services.jar"; then
    MOUNTED_TARGETS="$MOUNTED_TARGETS $(_canonical_path "$MIUI_DST")"
else
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] ERROR: failed to stealth-mount miui-services.jar to $MIUI_DST, rolling back" >> "$MODDIR/repatch.log"
    rollback_mounts
    exit 0
fi

if ! record_boot_attempt; then
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] ERROR: boot counter not writable (disk full or read-only); booting stock" >> "$MODDIR/repatch.log"
    rollback_mounts
    exit 0
fi
_isa="$(resolve_isa 2>/dev/null)"
if [ -n "$_isa" ] && mount_stealth_system_aot "$MODDIR" "$_isa"; then
    if [ "$STEALTH_AOT_CORE_OK" -eq 1 ]; then
        command -v purge_legacy_dalvik_cache >/dev/null 2>&1 && purge_legacy_dalvik_cache "$MODDIR/cache" "$_isa"
        rm -f "$MODDIR/replace_cache_once" 2>/dev/null
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] stealth-mounted $STEALTH_AOT_MOUNTED system-trusted AOT artifact(s) (core_ok=1)" >> "$MODDIR/repatch.log"
    else
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] rolled back $STEALTH_AOT_MOUNTED partial system-trusted stealth AOT mount(s) (core_ok=0); deploying dalvik-cache fallback" >> "$MODDIR/repatch.log"
        deploy_aot_cache
    fi
else
    deploy_aot_cache
fi

_ok_srv=no; grep -aqm1 FcmWakeFilter "$SERVICES_DST" 2>/dev/null && _ok_srv=yes
_ok_miui=no; grep -aqm1 FcmWakeFilter "$MIUI_DST" 2>/dev/null && _ok_miui=yes
echo "[$(date '+%Y-%m-%d %H:%M:%S')] stealth mount done: $SERVICES_DST ($(_fsize "$SERVICES_SRC" 2>/dev/null) bytes, patched=$_ok_srv), $MIUI_DST ($(_fsize "$MIUI_SRC" 2>/dev/null) bytes, patched=$_ok_miui)" >> "$MODDIR/repatch.log"
