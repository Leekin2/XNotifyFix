#!/system/bin/sh
# ==============================================================================
# HyperOS FCM Notification Fix - Complete Stock Restoration & Uninstall Script
# ==============================================================================
# Executed automatically by KernelSU / APatch / Magisk when the module is removed.
# Removes module files and mounts, then stages framework-service restoration for
# the first completed boot after removal.
# ==============================================================================

case "$0" in
    */*) _u_dir="${0%/*}" ;;
    *)   _u_dir="." ;;
esac
MODDIR=""
if [ -d "$_u_dir" ]; then
    _u_abs="$(cd "$_u_dir" 2>/dev/null && pwd || true)"
    if [ -n "$_u_abs" ] && [ "$_u_abs" != "/" ] && \
       { [ -f "$_u_abs/common.sh" ] || [ -f "$_u_abs/module.prop" ] || [ -f "$_u_abs/restore-on-boot.sh" ] || [ -f "$_u_abs/stock_settings.conf" ]; }; then
        MODDIR="$_u_abs"
    fi
fi
if [ -z "$MODDIR" ]; then
    if [ -n "${MODPATH:-}" ] && [ -d "$MODPATH" ]; then
        MODDIR="$MODPATH"
    elif [ -d "/data/adb/modules/fcm_notification_fix" ]; then
        MODDIR="/data/adb/modules/fcm_notification_fix"
    elif [ -d "/data/adb/modules_update/fcm_notification_fix" ]; then
        MODDIR="/data/adb/modules_update/fcm_notification_fix"
    fi
fi

# Strictly guard MODDIR against empty or "/" so mount checks and rm -rf can
# never match unrelated paths or root directories on abnormal invocation.
_MODDIR_VALID=0
case "$MODDIR" in
    ""|"/"|"."|"..")
        MODDIR=""
        ;;
    *)
        while [ "${MODDIR%/}" != "$MODDIR" ]; do
            MODDIR="${MODDIR%/}"
        done
        if [ -n "$MODDIR" ] && [ "$MODDIR" != "/" ] && [ -d "$MODDIR" ]; then
            _MODDIR_VALID=1
        else
            MODDIR=""
        fi
        ;;
esac

[ "$_MODDIR_VALID" -eq 1 ] && [ -f "$MODDIR/common.sh" ] && . "$MODDIR/common.sh"

_u_sync() {
    if command -v _aot_sync >/dev/null 2>&1; then
        _aot_sync "$@"
    elif command -v fsync >/dev/null 2>&1; then
        for _us_p in "$@"; do
            [ -e "$_us_p" ] && fsync "$_us_p" 2>/dev/null || true
        done
    elif command -v sync >/dev/null 2>&1; then
        sync 2>/dev/null || true
    fi
}

# Safely copy a config file while stripping F2FS NUL (\0) bytes and CR (\r),
# and guaranteeing a trailing newline without masking `tr` errors behind a
# POSIX sh pipeline.
_u_copy_clean_conf() {
    _ucc_src="$1"
    _ucc_dst="$2"
    [ -n "$_ucc_src" ] && [ -n "$_ucc_dst" ] || return 1
    [ -f "$_ucc_src" ] && [ -r "$_ucc_src" ] || return 1
    rm -f "$_ucc_dst" 2>/dev/null || true
    # Not awk: the BusyBox one returns 0 on a full disk.
    if tr -d '\000\r' < "$_ucc_src" > "$_ucc_dst" 2>/dev/null; then
        [ -z "$(tail -c 1 "$_ucc_dst" 2>/dev/null)" ] && return 0
        { printf '\n' >> "$_ucc_dst"; } 2>/dev/null && return 0
    fi
    rm -f "$_ucc_dst" 2>/dev/null || true
    return 1
}

# ==============================================================================
# 1. Unmount Active In-Memory Stealth Framework Mounts (If Live & Owned)
# ==============================================================================
# Verify against /proc/self/mountinfo and bytecode signature so we only detach
# mounts created by this module (e.g. source fcm_stage or containing FcmWakeFilter),
# strictly preserving any mounts owned by other modules.
is_module_mount() {
    _tgt="$1"
    [ -f /proc/self/mountinfo ] || return 1

    # Extract exact fstype, mount source, and root for the top mount on target
    _mount_info=$(awk -v tgt="$_tgt" '
        $5 == tgt {
            r = $4;
            for (i = 6; i <= NF; i++) {
                if ($i == "-") {
                    fs = $(i+1);
                    src = $(i+2);
                    break;
                }
            }
        }
        END {
            if (fs != "") print fs, src, r;
        }
    ' /proc/self/mountinfo 2>/dev/null)

    [ -z "$_mount_info" ] && return 1

    _fs="${_mount_info%% *}"
    _rest="${_mount_info#* }"
    _src="${_rest%% *}"
    _root="${_rest#* }"

    # Check 1: Exact mount source created by our stealth staging (fcm_stage)
    if [ "$_src" = "fcm_stage" ]; then
        return 0
    fi

    # Check 2: Direct bind mount originating from this module directory
    if [ "$_MODDIR_VALID" -eq 1 ] && [ -n "$MODDIR" ] && [ "$MODDIR" != "/" ]; then
        case "$_src" in
            "$MODDIR"/*) return 0 ;;
        esac
    fi
    case "$_src" in
        /data/adb/modules/fcm_notification_fix/*|/data/adb/modules_update/fcm_notification_fix/*)
            return 0
            ;;
    esac
    case "$_root" in
        /adb/modules/fcm_notification_fix/*|/adb/modules_update/fcm_notification_fix/*)
            return 0
            ;;
    esac

    # Check 3: If source is generic tmpfs from an older session, verify exact root jar
    # AND verify that the live file contains our unique FcmWakeFilter bytecode signature
    if [ "$_fs" = "tmpfs" ] && { [ "$_root" = "/services.jar" ] || [ "$_root" = "/miui-services.jar" ]; }; then
        if [ -f "$_tgt" ] && grep -aqm1 FcmWakeFilter "$_tgt" 2>/dev/null; then
            return 0
        fi
    fi

    # Ownership cannot be proven; leave mount intact
    return 1
}

for _target in \
    /system/framework/services.jar \
    /system_ext/framework/miui-services.jar \
    /system/system_ext/framework/miui-services.jar \
    /system/framework/miui-services.jar \
    /product/framework/miui-services.jar \
    /system/product/framework/miui-services.jar; do
    if is_module_mount "$_target"; then
        umount -l "$_target" 2>/dev/null || umount "$_target" 2>/dev/null || true
    fi
done

# Also detach any remaining stealth bind-mounts originating from our fcm_stage
# tmpfs (including system-trusted AOT .odex/.vdex/.art bind-mounts), ONLY when
# the top-most mount at each target is genuinely fcm_stage (preserving any
# foreign module mount stacked on top).
if [ -r /proc/self/mountinfo ]; then
    awk '
        {
            tgt = $5
            src = ""
            for (i = 6; i <= NF; i++) {
                if ($i == "-") {
                    src = $(i+2)
                    break
                }
            }
            if (!(tgt in seen)) {
                seen[tgt] = 1
                order[++n] = tgt
            }
            top_src[tgt] = src
        }
        END {
            for (j = n; j >= 1; j--) {
                t = order[j]
                if (top_src[t] == "fcm_stage") print t
            }
        }
    ' /proc/self/mountinfo 2>/dev/null | while IFS= read -r _mp; do
        [ -n "$_mp" ] || continue
        umount -l "$_mp" 2>/dev/null || umount "$_mp" 2>/dev/null || true
    done
fi

# Clean up any transient staging mounts in /dev
for _stg in /dev/.fcm_stage_*; do
    if [ -d "$_stg" ]; then
        umount -l "$_stg" 2>/dev/null || true
        rm -rf "$_stg" 2>/dev/null || true
    fi
done

# ==============================================================================
# 2. Purge Compiled dex2oat / AOT Dalvik-Cache Artifacts
# ==============================================================================
# Dropping the pre-compiled AOT cache ensures that system_server on the next boot
# compiles fresh stock framework bytecode without mismatched method offsets or hooks.
#
# Only the artifacts this module actually wrote are dropped, all of which live in
# the legacy /data/dalvik-cache tree. The ART-managed tree under
# /data/misc/apexdata/com.android.art/dalvik-cache is left untouched: it holds
# odrefresh's own artifacts, which were built against the stock jars this
# uninstall restores and therefore stay valid. Clearing them would force a full
# boot-classpath and system-server recompile on the next boot for no benefit -
# turning an uninstall into a multi-minute apparent hang.
# Only the names compile_aot_cache writes (<path with @>@classes.*). A bare
# "*services*" also matched unrelated artifacts such as GoogleServicesFramework.
rm -rf /data/dalvik-cache/*/*@framework@services.jar@classes.* 2>/dev/null
rm -rf /data/dalvik-cache/*/*@framework@miui-services.jar@classes.* 2>/dev/null
rm -rf /data/dalvik-cache/*/*apprecovery* 2>/dev/null
rm -rf /data/dalvik-cache/*/apex@*@javalib@service-* 2>/dev/null
# The archive under $MODDIR/cache and every name it lists, by manifest, so the
# module leaves no artifact behind whatever the patterns above missed. Also
# recovers interrupted <isa>.old manifests so downstream AOT entries under
# /data/dalvik-cache/<isa>/ are never orphaned.
if [ "$_MODDIR_VALID" -eq 1 ] && [ -d "$MODDIR/cache" ]; then
    _u_dc_root="${DALVIK_CACHE_ROOT:-/data/dalvik-cache}"
    _u_aot_mf="${AOT_CACHE_MANIFEST:-.manifest}"
    for _isa_dir in "$MODDIR"/cache/*/; do
        [ -d "$_isa_dir" ] || continue
        _isa_raw="$(basename "$_isa_dir")"
        case "$_isa_raw" in
            *.tmp.*|.build.*) continue ;;
            *.old)
                _isa="${_isa_raw%.old}"
                if [ -n "$_isa" ] && [ -s "$_isa_dir/$_u_aot_mf" ]; then
                    while IFS= read -r _mf_name; do
                        _mf_name="$(printf '%s' "$_mf_name" | tr -d '\000\r')"
                        [ -n "$_mf_name" ] || continue
                        case "$_mf_name" in */*|.*) continue ;; esac
                        rm -f "$_u_dc_root/$_isa/$_mf_name" 2>/dev/null
                    done < "$_isa_dir/$_u_aot_mf"
                fi
                if command -v forget_aot_cache >/dev/null 2>&1 && [ -n "$_isa" ]; then
                    forget_aot_cache "$MODDIR/cache" "$_isa"
                fi
                ;;
            *)
                if command -v forget_aot_cache >/dev/null 2>&1; then
                    forget_aot_cache "$MODDIR/cache" "$_isa_raw"
                elif [ -s "$_isa_dir/$_u_aot_mf" ]; then
                    while IFS= read -r _mf_name; do
                        _mf_name="$(printf '%s' "$_mf_name" | tr -d '\000\r')"
                        [ -n "$_mf_name" ] || continue
                        case "$_mf_name" in */*|.*) continue ;; esac
                        rm -f "$_u_dc_root/$_isa_raw/$_mf_name" 2>/dev/null
                    done < "$_isa_dir/$_u_aot_mf"
                fi
                ;;
        esac
    done
fi
if [ "$_MODDIR_VALID" -eq 1 ]; then
    rm -rf "$MODDIR/cache" "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null
fi

# ==============================================================================
# 3. Stage Restoration Artifacts & Clean /data/system Configuration
# ==============================================================================
RESTORE_DIR="/data/adb/service.d"
RESTORE_SCRIPT="$RESTORE_DIR/fcm_notification_fix_restore.sh"
RESTORE_CONF="/data/adb/fcm_notification_fix_restore.conf"
RESTORE_ATTEMPTS="/data/adb/fcm_notification_fix_restore.attempts"
RESTORE_SOUND_BACKUP="/data/adb/fcm_notification_fix_sound_backup.json"

mkdir -p "$RESTORE_DIR" "$(dirname "$RESTORE_CONF")" 2>/dev/null || true

# Produce a NUL- and CR-free working copy of stock_settings.conf with a
# guaranteed trailing newline before any parsing, staging, or live restore.
_STOCK_SRC=""
_STOCK_CLEAN=""
if [ "$_MODDIR_VALID" -eq 1 ] && [ -f "$MODDIR/stock_settings.conf" ]; then
    _STOCK_CLEAN="$MODDIR/stock_settings.conf.clean.$$"
    if _u_copy_clean_conf "$MODDIR/stock_settings.conf" "$_STOCK_CLEAN"; then
        _STOCK_SRC="$_STOCK_CLEAN"
    else
        rm -f "$_STOCK_CLEAN" 2>/dev/null || true
        _STOCK_CLEAN=""
        _STOCK_SRC="$MODDIR/stock_settings.conf"
    fi
fi

# Collect FSI packages from BOTH /data/system/fcm_wake.conf (NUL/CR-clean,
# whitespace-trimmed) AND any recorded fsi_appop:<pkg>:<op> entries in
# stock_settings.conf, so FSI AppOps are restored even if fcm_wake.conf is
# missing or corrupted during uninstall.
_FSI_RAW=""
if [ -f "/data/system/fcm_wake.conf" ] && [ -r "/data/system/fcm_wake.conf" ]; then
    _FSI_RAW=$(tr -d '\000\r' < "/data/system/fcm_wake.conf" 2>/dev/null | LC_ALL=C awk '
        {
            line = $0
            sub(/^[[:space:]]+/, "", line)
            sub(/[[:space:]]+$/, "", line)
            low = tolower(line)
            if (low ~ /^fsi_pkg[[:space:]]*=/) {
                v = substr(line, index(line, "=") + 1)
                sub(/^[[:space:]]+/, "", v)
                sub(/[[:space:]]+$/, "", v)
                if (v != "") print v
            }
        }
    ')
fi
if [ -n "$_STOCK_SRC" ] && [ -f "$_STOCK_SRC" ]; then
    _FSI_BACKUP=$(tr -d '\000\r' < "$_STOCK_SRC" 2>/dev/null | LC_ALL=C awk -F= '
        index($1, "fsi_appop:") == 1 {
            k = substr($1, 11)
            sub(/:[^:]+$/, "", k)
            if (k != "") print k
        }
    ')
    if [ -n "$_FSI_BACKUP" ]; then
        _FSI_RAW="${_FSI_RAW}${_FSI_RAW:+
}${_FSI_BACKUP}"
    fi
fi
FSI_UNINSTALL_PKGS=""
if [ -n "$_FSI_RAW" ]; then
    FSI_UNINSTALL_PKGS=$(printf '%s\n' "$_FSI_RAW" | LC_ALL=C awk '/^([0-9]+:)?[A-Za-z0-9][A-Za-z0-9._-]*$/ && !seen[$0]++')
fi

# ==============================================================================
# 4. Atomically Stage Framework-State Restoration for the Next Completed Boot
# ==============================================================================
# Stage and fsync all restore artifacts BEFORE attempting optional live calls or
# deleting sources, so a post-fs-data timeout or F2FS power loss can never lose
# stock backups or leave 0-byte restore files.

# Reset any stale attempt counter from an earlier interrupted uninstall so the
# new uninstall starts with a full 3-boot retry budget.
rm -f "$RESTORE_ATTEMPTS" "${RESTORE_ATTEMPTS}".tmp.* 2>/dev/null || true
_u_sync "$(dirname "$RESTORE_ATTEMPTS")"

# Atomically preserve Sound Anti-Mute backup ONLY when non-empty and valid
# after stripping NUL/CR bytes (a 0-byte or corrupt copy would otherwise make
# restore-on-boot delete stock sound settings).
if [ -s "/data/system/fcm_sound_backup.json" ] && [ -r "/data/system/fcm_sound_backup.json" ]; then
    _SND_TMP="${RESTORE_SOUND_BACKUP}.tmp.$$"
    rm -f "$_SND_TMP" 2>/dev/null || true
    if tr -d '\000\r' < "/data/system/fcm_sound_backup.json" > "$_SND_TMP" 2>/dev/null && \
       [ -s "$_SND_TMP" ] && \
       LC_ALL=C grep -Eq '"(rnm_mute|rnm_seq_time|rnm_seq_num|cooldown_en|cooldown_en_sys|cooldown_en_glob|cooldown_all|cooldown_all_sys|cooldown_all_glob|cooldown_vib|cooldown_vib_sys|cooldown_vib_glob|mute_off_body|mute_off_body_sys|mute_off_body_glob)"[[:space:]]*:' "$_SND_TMP" 2>/dev/null; then
        chmod 0600 "$_SND_TMP" 2>/dev/null || true
        _u_sync "$_SND_TMP"
        if mv -f "$_SND_TMP" "$RESTORE_SOUND_BACKUP" 2>/dev/null; then
            _u_sync "$(dirname "$RESTORE_SOUND_BACKUP")"
        else
            rm -f "$_SND_TMP" 2>/dev/null || true
        fi
    else
        rm -f "$_SND_TMP" "$RESTORE_SOUND_BACKUP" 2>/dev/null || true
        _u_sync "$(dirname "$RESTORE_SOUND_BACKUP")"
    fi
elif [ ! -f "$RESTORE_SCRIPT" ]; then
    # With the restore script in place this is a second run after a power cut: keep
    # what the first run staged, its sources are already gone.
    rm -f "$RESTORE_SOUND_BACKUP" 2>/dev/null || true
    _u_sync "$(dirname "$RESTORE_SOUND_BACKUP")"
fi

# Atomically stage RESTORE_CONF (NUL/CR-clean, guaranteed trailing newline).
_RC_TMP="${RESTORE_CONF}.tmp.$$"
rm -f "$_RC_TMP" 2>/dev/null || true
_rc_staged=0
if [ -n "$_STOCK_CLEAN" ] && [ -f "$_STOCK_CLEAN" ]; then
    cp -f "$_STOCK_CLEAN" "$_RC_TMP" 2>/dev/null && _rc_staged=1
elif [ -n "$_STOCK_SRC" ] && [ -f "$_STOCK_SRC" ]; then
    if _u_copy_clean_conf "$_STOCK_SRC" "$_RC_TMP"; then
        _rc_staged=1
    elif cp -f "$_STOCK_SRC" "$_RC_TMP" 2>/dev/null; then
        printf '\n' >> "$_RC_TMP" 2>/dev/null || true
        _rc_staged=1
    fi
fi
if [ -n "$FSI_UNINSTALL_PKGS" ]; then
    if [ "$_rc_staged" -eq 0 ]; then
        if { true > "$_RC_TMP"; } 2>/dev/null; then
            _rc_staged=1
        fi
    fi
    if [ "$_rc_staged" -eq 1 ]; then
        printf '%s\n' "$FSI_UNINSTALL_PKGS" | while IFS= read -r _pkg; do
            [ -n "$_pkg" ] && printf 'fsi_pkg:%s\n' "$_pkg" >> "$_RC_TMP" 2>/dev/null || true
        done
    fi
fi
if [ "$_rc_staged" -eq 1 ]; then
    chmod 0600 "$_RC_TMP" 2>/dev/null || true
    _u_sync "$_RC_TMP"
    if mv -f "$_RC_TMP" "$RESTORE_CONF" 2>/dev/null; then
        _u_sync "$(dirname "$RESTORE_CONF")"
    else
        rm -f "$_RC_TMP" 2>/dev/null || true
    fi
elif [ ! -f "$RESTORE_SCRIPT" ]; then
    rm -f "$_RC_TMP" "$RESTORE_CONF" 2>/dev/null || true
    _u_sync "$(dirname "$RESTORE_CONF")"
fi

# Atomically stage restore-on-boot.sh with fsync on both file and service.d dir.
if [ "$_MODDIR_VALID" -eq 1 ] && [ -f "$MODDIR/restore-on-boot.sh" ]; then
    _RS_TMP="${RESTORE_SCRIPT}.tmp.$$"
    rm -f "$_RS_TMP" 2>/dev/null || true
    if cp -f "$MODDIR/restore-on-boot.sh" "$_RS_TMP" 2>/dev/null && \
       chmod 0755 "$_RS_TMP" 2>/dev/null; then
        _u_sync "$_RS_TMP"
        if mv -f "$_RS_TMP" "$RESTORE_SCRIPT" 2>/dev/null; then
            _u_sync "$RESTORE_DIR"
        else
            rm -f "$_RS_TMP" 2>/dev/null || true
        fi
    else
        rm -f "$_RS_TMP" 2>/dev/null || true
    fi
fi

# Best-effort live restoration ONLY when Android has completed boot and User 0
# CE storage is unlocked. During post-fs-data or Direct Boot (when Magisk/KSU/
# APatch typically run uninstall.sh), skip live content/settings/appops calls
# completely so we never spawn ART JVMs or hit post-fs-data timeouts —
# restore-on-boot.sh staged above performs the full restoration after unlock.
_LIVE_ANDROID_READY=0
if command -v getprop >/dev/null 2>&1 && \
   [ "$(getprop sys.boot_completed 2>/dev/null)" = "1" ] && \
   [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ]; then
    _LIVE_ANDROID_READY=1
fi

if [ "$_LIVE_ANDROID_READY" -eq 1 ]; then
    if [ -n "$FSI_UNINSTALL_PKGS" ] && [ -n "$_STOCK_SRC" ] && command -v restore_fsi_appops >/dev/null 2>&1; then
        printf '%s\n' "$FSI_UNINSTALL_PKGS" | while IFS= read -r _pkg; do
            [ -z "$_pkg" ] && continue
            restore_fsi_appops "$_STOCK_SRC" "$_pkg" keep || true
        done
    fi

    # Restore stock Xiaomi Unimportant Notifications state ONLY for backed-up keys
    # (never clobber dormant UNFOLD_PKG entries when OFF).
    if [ -n "$_STOCK_SRC" ] && [ -f "$_STOCK_SRC" ]; then
        if command -v restore_unfold_user_fold >/dev/null 2>&1; then
            restore_unfold_user_fold "$_STOCK_SRC" keep || true
        fi
        if command -v restore_unfold_pkg_importance >/dev/null 2>&1; then
            tr -d '\000\r' < "$_STOCK_SRC" 2>/dev/null | LC_ALL=C awk -F= '
                index($1, "unfold_imp:") == 1 {
                    p = substr($1, 12)
                    if (p ~ /^[A-Za-z0-9][A-Za-z0-9._-]*$/ && !seen[p]++) print p
                }
            ' | while IFS= read -r _upkg; do
                [ -z "$_upkg" ] && continue
                restore_unfold_pkg_importance "$_STOCK_SRC" "$_upkg" keep || true
            done
        fi
    fi

    # Restore PowerKeeper GmsObserver and userTable rows ONLY when backed up.
    if [ -n "$_STOCK_SRC" ] && [ -f "$_STOCK_SRC" ] && \
       LC_ALL=C grep -Eq '^powerkeeper_(gms_control|user:)' "$_STOCK_SRC" 2>/dev/null; then
        if command -v restore_powerkeeper_state >/dev/null 2>&1; then
            restore_powerkeeper_state "$_STOCK_SRC" || true
        elif LC_ALL=C grep -q '^powerkeeper_gms_control=' "$_STOCK_SRC" 2>/dev/null; then
            _u_pk_ctrl=$(tr -d '\000\r' < "$_STOCK_SRC" 2>/dev/null | awk -F= '$1 == "powerkeeper_gms_control" { print substr($0, index($0, "=") + 1); exit }')
            case "$_u_pk_ctrl" in
                true|false)
                    content call --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
                      --method PUT_misc --arg gms_control --extra value:s:"$_u_pk_ctrl" >/dev/null 2>&1 || true
                    ;;
            esac
        fi
    fi
fi

rm -f /data/system/fcm_wake.conf 2>/dev/null
rm -f /data/system/fcm_wake.conf.tmp.* 2>/dev/null
rm -rf /data/system/fcm_wake.conf.lock* 2>/dev/null
rm -f /data/system/fcm_pk_boot.conf 2>/dev/null
rm -f /data/system/fcm_pk_boot.conf.tmp.* 2>/dev/null
rm -rf /data/system/fcm_pk_boot.conf.lock* 2>/dev/null
rm -f /data/system/fcm_stats.json 2>/dev/null
rm -f /data/system/fcm_stats.json.tmp 2>/dev/null
rm -f /data/system/fcm_stats.json.tmp.* /data/system/fcm_stats.json.*.tmp 2>/dev/null
rm -f /data/system/fcm_sound_backup.json 2>/dev/null
rm -f /data/system/fcm_sound_backup.json.tmp.* 2>/dev/null
rm -rf /data/system/fcm_sound_backup.json.lock* 2>/dev/null
rm -f /data/system/fcm_sound_state.json 2>/dev/null
rm -f /data/system/fcm_sound_state.json.tmp.* 2>/dev/null
rm -rf /data/system/fcm_sound_state.json.lock* 2>/dev/null
rm -rf /data/system/fcm_sound.lock* 2>/dev/null
rm -f /data/system/fcm_channel_sync.json 2>/dev/null
rm -f /data/system/fcm_channel_sync.json.tmp.* 2>/dev/null
rm -rf /data/system/fcm_channel_sync.json.lock* 2>/dev/null
rm -f /data/system/fcm_synced_channels.txt 2>/dev/null
rm -f /data/system/fcm_synced_channels.txt.tmp.* 2>/dev/null
rm -rf /data/system/fcm_synced_channels.txt.lock* 2>/dev/null
rm -rf /data/system/fcm_sync.lock* 2>/dev/null
rm -f /data/system/fcm_unfold.retry 2>/dev/null
rm -f /data/system/fcm_sync_stats.tmp.* 2>/dev/null
rm -f /data/system/fcm_sync_ok.tmp.* 2>/dev/null
rm -rf /data/local/tmp/fcm_* 2>/dev/null
rm -rf /data/local/tmp/fcm_patch_stage_* 2>/dev/null
rm -rf /data/local/tmp/fcm_repatch_* 2>/dev/null
rm -f /data/local/tmp/xnf_pkgs* 2>/dev/null

# ==============================================================================
# 5. Clean Up Module Runtime Flags and Transient Files
# ==============================================================================
if [ "$_MODDIR_VALID" -eq 1 ]; then
    rm -rf "$MODDIR/repatch_pending" "$MODDIR/repatch_running" "$MODDIR/repatch_failed" "$MODDIR/repatch_reboot" \
        "$MODDIR/wipe_cache_once" "$MODDIR/replace_cache_once" "$MODDIR/.defaults_applied" "$MODDIR/.gms_aot_compiled" "$MODDIR/skip_mount" \
        "$MODDIR/boot_attempts" "$MODDIR/boot_unproven" "$MODDIR/.fp_strict" "$MODDIR/.repatch.lock" "$MODDIR/repatch.log" \
        "$MODDIR"/framework_staging_* "$MODDIR"/framework.old.* "$MODDIR"/stock.tmp.* "$MODDIR"/stock.old.* \
        "$MODDIR/patch_report.json" "$MODDIR"/patch_report.json.tmp.* \
        "$MODDIR"/stock_settings.conf.tmp.* "$MODDIR"/stock_settings.conf.clean.* "$MODDIR"/*.lock* 2>/dev/null || true
fi

exit 0
