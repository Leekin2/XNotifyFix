#!/system/bin/sh
# ==============================================================================
# HyperOS FCM Notification Fix - Complete Stock Restoration & Uninstall Script
# ==============================================================================
# Executed automatically by KernelSU / APatch / Magisk when the module is removed.
# Removes module files and mounts, then stages framework-service restoration for
# the first completed boot after removal.
# ==============================================================================

MODDIR="${0%/*}"
if [ -z "$MODDIR" ] || [ "$MODDIR" = "." ] || [ "$MODDIR" = "$0" ] || [ ! -d "$MODDIR" ]; then
    if [ -n "$MODPATH" ] && [ -d "$MODPATH" ]; then
        MODDIR="$MODPATH"
    elif [ -d "/data/adb/modules/fcm_notification_fix" ]; then
        MODDIR="/data/adb/modules/fcm_notification_fix"
    elif [ -d "/data/adb/modules_update/fcm_notification_fix" ]; then
        MODDIR="/data/adb/modules_update/fcm_notification_fix"
    fi
fi

[ -f "$MODDIR/common.sh" ] && . "$MODDIR/common.sh"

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
    case "$_src" in
        "$MODDIR"/*|/data/adb/modules/fcm_notification_fix/*|/data/adb/modules_update/fcm_notification_fix/*)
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
# tmpfs (including system-trusted AOT .odex/.vdex/.art bind-mounts).
if [ -r /proc/self/mountinfo ]; then
    _fcm_mounts=$(awk '
        {
            for (i = 6; i <= NF; i++) {
                if ($i == "-") {
                    if ($(i+2) == "fcm_stage") m[++n] = $5
                    break
                }
            }
        }
        END {
            for (j = n; j >= 1; j--) print m[j]
        }
    ' /proc/self/mountinfo 2>/dev/null)
    for _mp in $_fcm_mounts; do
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
# module leaves no artifact behind whatever the patterns above missed.
if command -v forget_aot_cache >/dev/null 2>&1 && [ -d "$MODDIR/cache" ]; then
    for _isa_dir in "$MODDIR"/cache/*/; do
        [ -d "$_isa_dir" ] || continue
        _isa="$(basename "$_isa_dir")"
        forget_aot_cache "$MODDIR/cache" "$_isa"
    done
fi
rm -rf "$MODDIR/cache" "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null

# ==============================================================================
# 3. Remove FCM Wake Filter Configuration and Staging Artifacts
# ==============================================================================
# Collect FSI packages from BOTH /data/system/fcm_wake.conf AND any recorded
# fsi_appop:<pkg>:<op> entries in stock_settings.conf, so FSI AppOps are still
# restored even if fcm_wake.conf is missing or corrupted during uninstall.
_FSI_RAW=""
if [ -f "/data/system/fcm_wake.conf" ]; then
    _FSI_RAW=$(LC_ALL=C grep -i "^FSI_PKG=" "/data/system/fcm_wake.conf" 2>/dev/null | cut -d= -f2 | tr -d '\r')
fi
if [ -f "$MODDIR/stock_settings.conf" ]; then
    _FSI_BACKUP=$(tr -d '\000\r' < "$MODDIR/stock_settings.conf" 2>/dev/null | LC_ALL=C awk -F= '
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

# Give the FSI AppOps back to the modes recorded before the module granted them,
# while the configuration naming the packages still exists. The records are kept
# rather than dropped: section 4 stages stock_settings.conf as the restore conf,
# and the boot-time pass repeats this for anything that could not be set here -
# during removal the framework may already be gone.
if [ -n "$FSI_UNINSTALL_PKGS" ] && command -v restore_fsi_appops >/dev/null 2>&1; then
    printf '%s\n' "$FSI_UNINSTALL_PKGS" | while IFS= read -r _pkg; do
        [ -z "$_pkg" ] && continue
        restore_fsi_appops "$MODDIR/stock_settings.conf" "$_pkg" keep || true
    done
fi

# Restore stock Xiaomi Unimportant Notifications state (global user_fold and
# per-package foldImportance) ONLY for keys backed up in stock_settings.conf,
# keeping those records intact so section 4 stages them into $RESTORE_CONF for
# restore-on-boot.sh (never clobber dormant UNFOLD_PKG entries when OFF).
if [ -f "$MODDIR/stock_settings.conf" ]; then
    if command -v restore_unfold_user_fold >/dev/null 2>&1; then
        restore_unfold_user_fold "$MODDIR/stock_settings.conf" keep || true
    fi
    if command -v restore_unfold_pkg_importance >/dev/null 2>&1; then
        tr -d '\000\r' < "$MODDIR/stock_settings.conf" 2>/dev/null | LC_ALL=C awk -F= '
            index($1, "unfold_imp:") == 1 {
                p = substr($1, 12)
                if (p ~ /^[A-Za-z0-9][A-Za-z0-9._-]*$/) print p
            }
        ' | while IFS= read -r _upkg; do
            [ -z "$_upkg" ] && continue
            restore_unfold_pkg_importance "$MODDIR/stock_settings.conf" "$_upkg" keep || true
        done
    fi
fi

# Preserve Sound Anti-Mute backup for restore-on-boot before cleaning /data/system
RESTORE_SOUND_BACKUP="/data/adb/fcm_notification_fix_sound_backup.json"
if [ -f "/data/system/fcm_sound_backup.json" ]; then
    cp -f "/data/system/fcm_sound_backup.json" "$RESTORE_SOUND_BACKUP" 2>/dev/null || true
    chmod 0600 "$RESTORE_SOUND_BACKUP" 2>/dev/null || true
else
    rm -f "$RESTORE_SOUND_BACKUP" 2>/dev/null || true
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
rm -f /data/system/fcm_sync_stats.tmp.* 2>/dev/null
rm -f /data/system/fcm_sync_ok.tmp.* 2>/dev/null
rm -rf /data/local/tmp/fcm_* 2>/dev/null
rm -rf /data/local/tmp/fcm_patch_stage_* 2>/dev/null
rm -rf /data/local/tmp/fcm_repatch_* 2>/dev/null
rm -f /data/local/tmp/xnf_pkgs* 2>/dev/null

# ── Restore PowerKeeper GmsObserver and userTable rows to stock behavior ──
# Only touch PowerKeeper if we actually recorded PowerKeeper state in stock_settings.conf
# (avoids writing CN gms_control keys onto Global ROMs where PowerKeeper was never modified).
# Never overwrite a backed-up stock value (such as "false") with a hardcoded "true"
# if restore_powerkeeper_state fails — restore-on-boot.sh retries with the exact backup.
if [ -f "$MODDIR/stock_settings.conf" ] && grep -Eq '^powerkeeper_(gms_control|user:)' "$MODDIR/stock_settings.conf" 2>/dev/null; then
    if command -v restore_powerkeeper_state >/dev/null 2>&1; then
        restore_powerkeeper_state "$MODDIR/stock_settings.conf" || true
    elif grep -q '^powerkeeper_gms_control=' "$MODDIR/stock_settings.conf" 2>/dev/null; then
        _u_pk_ctrl=$(awk -F= '$1 == "powerkeeper_gms_control" { print substr($0, index($0, "=") + 1); exit }' "$MODDIR/stock_settings.conf" 2>/dev/null | tr -d '\r')
        case "$_u_pk_ctrl" in
            true|false)
                content call --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
                  --method PUT_misc --arg gms_control --extra value:s:"$_u_pk_ctrl" >/dev/null 2>&1 || true
                ;;
        esac
    fi
fi

# ==============================================================================
# 4. Stage Framework-State Restoration for the Next Completed Boot
# ==============================================================================
RESTORE_DIR="/data/adb/service.d"
RESTORE_SCRIPT="$RESTORE_DIR/fcm_notification_fix_restore.sh"
RESTORE_CONF="/data/adb/fcm_notification_fix_restore.conf"

mkdir -p "$RESTORE_DIR" 2>/dev/null || true
if [ -f "$MODDIR/stock_settings.conf" ]; then
    # Normalize NUL bytes and guarantee a trailing newline so appended fsi_pkg:
    # lines can never merge onto the last key=value entry.
    if [ -r "$MODDIR/stock_settings.conf" ] && { tr -d '\000' < "$MODDIR/stock_settings.conf" | awk '{ print }' > "$RESTORE_CONF"; } 2>/dev/null; then
        chmod 0600 "$RESTORE_CONF" 2>/dev/null || true
    else
        cp -f "$MODDIR/stock_settings.conf" "$RESTORE_CONF" 2>/dev/null || true
        chmod 0600 "$RESTORE_CONF" 2>/dev/null || true
    fi
else
    rm -f "$RESTORE_CONF" 2>/dev/null || true
fi
if [ -n "$FSI_UNINSTALL_PKGS" ]; then
    printf '%s\n' "$FSI_UNINSTALL_PKGS" | while IFS= read -r _pkg; do
        [ -n "$_pkg" ] && echo "fsi_pkg:$_pkg" >> "$RESTORE_CONF" 2>/dev/null || true
    done
    chmod 0600 "$RESTORE_CONF" 2>/dev/null || true
fi
if [ -f "$MODDIR/restore-on-boot.sh" ]; then
    cp -f "$MODDIR/restore-on-boot.sh" "$RESTORE_SCRIPT.tmp.$$" 2>/dev/null && \
        chmod 0755 "$RESTORE_SCRIPT.tmp.$$" 2>/dev/null && \
        mv -f "$RESTORE_SCRIPT.tmp.$$" "$RESTORE_SCRIPT" 2>/dev/null
    rm -f "$RESTORE_SCRIPT.tmp.$$" 2>/dev/null || true
fi

# ==============================================================================
# 5. Clean Up Module Runtime Flags and Transient Files
# ==============================================================================
rm -rf "$MODDIR/repatch_pending" "$MODDIR/repatch_running" "$MODDIR/repatch_failed" "$MODDIR/repatch_reboot" \
    "$MODDIR/wipe_cache_once" "$MODDIR/replace_cache_once" "$MODDIR/.defaults_applied" "$MODDIR/.gms_aot_compiled" "$MODDIR/skip_mount" \
    "$MODDIR/boot_attempts" "$MODDIR/.repatch.lock" "$MODDIR/repatch.log" \
    "$MODDIR"/framework_staging_* "$MODDIR"/framework.old.* "$MODDIR"/stock.tmp.* "$MODDIR"/stock.old.* \
    "$MODDIR/patch_report.json" "$MODDIR"/patch_report.json.tmp.* \
    "$MODDIR/stock_settings.conf" "$MODDIR"/stock_settings.conf.tmp.* "$MODDIR"/*.lock* 2>/dev/null || true

exit 0
