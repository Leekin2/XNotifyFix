#!/system/bin/sh
# ==============================================================================
# HyperOS FCM Notification Fix - Post-OTA Re-Patch Engine
# ==============================================================================
# The module serves framework jars that were patched against one specific
# firmware build. After an OTA those jars no longer match the rest of the ROM,
# and serving them is a bootloop. post-fs-data.sh therefore compares the build
# recorded at install time (rom.fingerprint) with the running build and, when
# they differ, creates skip_mount, skips its own bind mounts and leaves the
# device on 100% stock framework.
#
# This script is what repairs that state: it re-runs the transactional patch
# engine against the (now stock, unmounted) framework jars of the new firmware,
# swaps the result into the module and asks for a reboot. It is invoked
# automatically by service.sh when a re-patch is pending, and manually from the
# WebUI button.
#
# Usage: repatch.sh status | run
# ==============================================================================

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
LOG="$MODDIR/repatch.log"

# shellcheck source=common.sh
. "$MODDIR/common.sh"

FLAG_PENDING="$MODDIR/repatch_pending"
FLAG_RUNNING="$MODDIR/repatch_running"
FLAG_FAILED="$MODDIR/repatch_failed"
FLAG_REBOOT="$MODDIR/repatch_reboot"
LOCK_DIR="$MODDIR/.repatch.lock"
SKIP_MOUNT="$MODDIR/skip_mount"

# A run that outlives this many seconds without finishing was killed (reboot,
# low-memory kill); its flag must not wedge the module in "running" forever.
STALE_RUN_SECONDS=1800

SERVICES_LIVE="/system/framework/services.jar"
MIUI_LIVE="$(live_miui_services)"

log() {
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] $1" >> "$LOG"
}

current_fp() {
    if command -v get_rom_fingerprint >/dev/null 2>&1; then
        get_rom_fingerprint
    else
        echo "$(getprop ro.build.fingerprint)|$(getprop ro.system.build.fingerprint)|$(getprop ro.system_ext.build.fingerprint)|$(getprop ro.build.version.incremental)|$(getprop persist.sys.xms.version)"
    fi
}

stored_fp() {
    cat "$MODDIR/rom.fingerprint" 2>/dev/null
}

notify() {
    cmd notification post -S bigtext -t "XNotifyFix" fcm_repatch "$1" >/dev/null 2>&1 || true
}

# Drops a running flag / lock left behind by a killed run (LMKD, SIGTERM, reboot).
clear_stale_running() {
    [ -f "$FLAG_RUNNING" ] || [ -d "$LOCK_DIR" ] || return 0
    _sr_pid=""
    [ -f "$LOCK_DIR/pid" ] && _sr_pid="$(cat "$LOCK_DIR/pid" 2>/dev/null | tr -cd '0-9')"
    [ -z "$_sr_pid" ] && [ -f "$FLAG_RUNNING" ] && _sr_pid="$(cat "$FLAG_RUNNING" 2>/dev/null | tr -cd '0-9')"
    if [ -n "$_sr_pid" ]; then
        if ! kill -0 "$_sr_pid" 2>/dev/null; then
            rm -rf "$LOCK_DIR" "$FLAG_RUNNING" 2>/dev/null
            log "cleared stale running lock (previous re-patch pid $_sr_pid exited)"
            return 0
        fi
    fi

    _sr_ref="$FLAG_RUNNING"
    [ -f "$_sr_ref" ] || _sr_ref="$LOCK_DIR"
    NOW="$(date +%s 2>/dev/null || echo 0)"
    TS="$(stat -c %Y "$_sr_ref" 2>/dev/null || date -r "$_sr_ref" +%s 2>/dev/null || echo 0)"
    if [ "$NOW" -gt 0 ] && [ "$TS" -gt 0 ] && [ "$((NOW - TS))" -gt "$STALE_RUN_SECONDS" ]; then
        rm -rf "$LOCK_DIR" "$FLAG_RUNNING" 2>/dev/null
        log "cleared stale running flag (previous re-patch never finished)"
    fi
}

format_fp_display() {
    _ffd_fp="$1"
    _ffd_cur="$2"
    _ffd_cur_disp="$3"
    if [ "$_ffd_fp" = "$_ffd_cur" ]; then
        printf '%s\n' "$_ffd_cur_disp"
        return 0
    fi
    if [ "$_ffd_fp" = "-" ] || [ -z "$_ffd_fp" ]; then
        printf '%s\n' "-"
        return 0
    fi
    case "$_ffd_fp" in
        *"|"*)
            _ffd_inc=$(echo "$_ffd_fp" | cut -d'|' -f4 2>/dev/null)
            _ffd_xms=$(echo "$_ffd_fp" | cut -d'|' -f5 2>/dev/null)
            if [ -n "$_ffd_inc" ] && [ -n "$_ffd_xms" ]; then
                case "$_ffd_inc" in
                    *"."*"$_ffd_xms"*) printf '%s\n' "$_ffd_inc" ;;
                    *) printf '%s\n' "${_ffd_inc}.${_ffd_xms}" ;;
                esac
            elif [ -n "$_ffd_inc" ]; then
                printf '%s\n' "$_ffd_inc"
            else
                printf '%s\n' "$_ffd_fp"
            fi
            ;;
        *)
            printf '%s\n' "$_ffd_fp"
            ;;
    esac
}


cmd_status() {
    clear_stale_running

    CUR="$(current_fp)"
    STORED="$(stored_fp)"
    [ -z "$STORED" ] && STORED="-"

    # User-friendly display versions for UI
    if command -v get_rom_display_version >/dev/null 2>&1; then
        CUR_DISPLAY="$(get_rom_display_version)"
    else
        CUR_DISPLAY="$(getprop ro.build.version.incremental)"
    fi

    STORED_DISPLAY="$(format_fp_display "$STORED" "$CUR" "$CUR_DISPLAY")"

    # Whether the patch is actually live is a property of the jar the system
    # reads, not of /proc/mounts: KernelSU and APatch serve modules through
    # OverlayFS, where individual file mounts are not listed there at all.
    ACTIVE=no
    if [ -n "$MIUI_LIVE" ] && ! is_stock_jar "$MIUI_LIVE" && ! is_stock_jar "$SERVICES_LIVE"; then
        ACTIVE=yes
    elif { [ -n "$MIUI_LIVE" ] && ! is_stock_jar "$MIUI_LIVE"; } || ! is_stock_jar "$SERVICES_LIVE"; then
        ACTIVE=partial
    fi
    CONFLICTS="$(framework_jar_conflicts 2>/dev/null)"

    if [ -f "$FLAG_RUNNING" ] || [ -d "$LOCK_DIR" ]; then
        STATE=running
    elif [ -f "$FLAG_REBOOT" ]; then
        STATE=reboot
    elif [ -f "$FLAG_FAILED" ]; then
        STATE=failed
    elif [ -f "$FLAG_PENDING" ]; then
        STATE=pending
    elif [ "$STORED" != "-" ] && ! is_fingerprint_match "$STORED" "$CUR"; then
        STATE=pending
    elif [ "$ACTIVE" != yes ]; then
        # Firmware matches, yet the system runs (partly) stock jars: something
        # else is on top of our framework, or it was never mounted this boot.
        STATE=inactive
    else
        STATE=ok
    fi

    LAST="$(tail -n 1 "$LOG" 2>/dev/null | tr -d '\r')"

    echo "state=$STATE"
    echo "current=$CUR_DISPLAY"
    echo "stored=$STORED_DISPLAY"
    echo "active=$ACTIVE"
    echo "conflicts=$CONFLICTS"
    echo "last=$LAST"
}

cmd_run() {
    clear_stale_running
    if ! mkdir "$LOCK_DIR" 2>/dev/null; then
        echo "RESULT=BUSY"
        return 0
    fi
    echo "$$" > "$LOCK_DIR/pid" 2>/dev/null || true
    echo "$$" > "$FLAG_RUNNING" 2>/dev/null || true

    STAGE_DIR=""
    PUB_DIR=""
    _repatch_cleanup() {
        [ -n "$STAGE_DIR" ] && rm -rf "$STAGE_DIR" 2>/dev/null
        [ -n "$PUB_DIR" ] && rm -rf "$PUB_DIR" 2>/dev/null
        rm -rf "$MODDIR/stock.tmp.$$" "$MODDIR/cache/.build.$$" 2>/dev/null
        rm -rf "$LOCK_DIR" "$FLAG_RUNNING" 2>/dev/null
    }
    trap _repatch_cleanup EXIT INT TERM

    CUR="$(current_fp)"
    PATCHER_JAR="$MODDIR/tools/patcher.jar"

    if [ ! -f "$PATCHER_JAR" ]; then
        log "re-patch aborted: patcher engine missing (re-flash the module zip)"
        touch "$FLAG_FAILED"
        notify "Firmware changed and the patch engine is missing. Re-flash the module zip to restore push notifications."
        echo "RESULT=FAIL"
        return 1
    fi

    if [ -z "$MIUI_LIVE" ]; then
        log "re-patch aborted: no miui-services.jar found on this ROM"
        touch "$FLAG_FAILED"
        echo "RESULT=FAIL"
        return 1
    fi

    # Require at least 150 MB free on /data before staging and AOT compilation.
    _data_free_kb=$(df -Pk /data 2>/dev/null | awk 'NR>1 {print $(NF-2)}' | tail -n 1 | tr -cd '0-9')
    if [ -n "$_data_free_kb" ] && [ "$_data_free_kb" -lt 150000 ]; then
        log "re-patch aborted: low /data storage (${_data_free_kb} KB free; 150 MB required)"
        touch "$FLAG_FAILED"
        notify "Automatic re-patch skipped: low /data storage (${_data_free_kb} KB free). Free at least 150 MB and retry."
        echo "RESULT=FAIL"
        return 1
    fi

    # The OTA may have moved the device onto a profile this module cannot patch
    # (new Android level, region switch). Resolve it exactly like customize.sh.
    detect_rom_profile
    if ! REASON="$(rom_profile_supported)"; then
        log "re-patch aborted: $REASON"
        touch "$FLAG_FAILED"
        notify "Firmware changed to a profile this module cannot patch: $REASON The device stays on stock framework."
        echo "RESULT=FAIL"
        return 1
    fi

    # Never patch an already patched jar: that would stack hooks on hooks.
    # Only fall back to the stock stash when its recorded firmware matches $CUR;
    # otherwise we would re-patch old-firmware jars and stamp them with $CUR.
    SERVICES_READ="$SERVICES_LIVE"
    MIUI_READ="$MIUI_LIVE"
    if ! is_stock_jar "$SERVICES_LIVE" || ! is_stock_jar "$MIUI_LIVE"; then
        _stash_fp="$(cat "$MODDIR/stock/fingerprint" 2>/dev/null)"
        if [ -f "$MODDIR/stock/services.jar" ] && [ -f "$MODDIR/stock/miui-services.jar" ] \
            && is_fingerprint_match "$_stash_fp" "$CUR" \
            && is_stock_jar "$MODDIR/stock/services.jar" && is_stock_jar "$MODDIR/stock/miui-services.jar"; then
            log "live framework jars are patched; falling back to pristine stock stash (firmware match)"
            SERVICES_READ="$MODDIR/stock/services.jar"
            MIUI_READ="$MODDIR/stock/miui-services.jar"
        elif [ -n "$_stash_fp" ] && ! is_fingerprint_match "$_stash_fp" "$CUR"; then
            log "re-patch aborted: live jars are patched and stock stash is from another firmware ($_stash_fp != $CUR)"
            touch "$FLAG_FAILED"
            notify "Automatic re-patch aborted: framework overlay is still active on a new firmware. Disable module, reboot, and re-flash."
            echo "RESULT=FAIL"
            return 1
        else
            log "re-patch aborted: live framework jars are not stock (module overlay still active?)"
            touch "$FLAG_FAILED"
            notify "Automatic re-patch could not run because the framework is not in its stock state. Re-flash the module zip."
            echo "RESULT=FAIL"
            return 1
        fi
    fi

    rm -f "$FLAG_FAILED"
    STAGE_DIR="/data/local/tmp/fcm_repatch_$$"
    mkdir -p "$STAGE_DIR"

    CUR_DISPLAY="$(get_rom_display_version 2>/dev/null || echo "$CUR")"
    STORED_RAW="$(stored_fp)"
    [ -z "$STORED_RAW" ] && STORED_RAW="-"
    STORED_DISPLAY="$(format_fp_display "$STORED_RAW" "$CUR" "$CUR_DISPLAY")"

    log "re-patching for firmware $CUR_DISPLAY (was $STORED_DISPLAY) - profile $ROM_OS/$ROM_REGION, SDK $ROM_SDK"

    execute_patcher_engine "$PATCHER_JAR" "$STAGE_DIR" \
        --services "$SERVICES_READ" \
        --miui-services "$MIUI_READ" \
        --patcher "$PATCHER_JAR" \
        --out-dir "$STAGE_DIR" \
        --sdk "$ROM_SDK" \
        --os "$ROM_OS" \
        --region "$ROM_REGION" >> "$LOG" 2>&1
    STATUS=$?

    if [ "$STATUS" -ne 0 ] || [ ! -f "$STAGE_DIR/services.jar" ] || [ ! -f "$STAGE_DIR/miui-services.jar" ]; then
        log "re-patch FAILED (exit $STATUS) - device stays on stock framework"
        touch "$FLAG_FAILED"
        notify "Automatic re-patch failed on firmware $CUR_DISPLAY. The device runs on stock framework; push notifications are unfixed until the module is re-flashed."
        echo "RESULT=FAIL"
        return 1
    fi

    # Same ART verifier gate as the installer. After an OTA is exactly when a
    # changed method signature can make a hook resolve a register wrongly, and
    # these jars are served on the next boot without anyone flashing anything.
    VERIFY_RC=0
    verify_patched_jars "$STAGE_DIR/services.jar" "$SERVICES_LIVE" \
                        "$STAGE_DIR/miui-services.jar" "$MIUI_LIVE" || VERIFY_RC=$?
    if [ "$VERIFY_RC" -eq 1 ]; then
        log "re-patch FAILED: ART rejected the patched $VERIFY_FAILED_JAR (${VERIFY_FAILED_REASON:-no reason given}) - device stays on stock framework"
        touch "$FLAG_FAILED"
        notify "Automatic re-patch for firmware $CUR_DISPLAY was rejected by the ART verifier, so it was not applied. The device runs on stock framework."
        echo "RESULT=FAIL"
        return 1
    elif [ "$VERIFY_RC" -eq 2 ]; then
        log "re-patch: no dex2oat on this device, patched framework left unverified"
    else
        log "re-patch: patched framework passes ART verification"
    fi

    PUB_DIR="$MODDIR/framework_staging_$$"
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
        log "re-patch FAILED: staged framework JARs validation failed"
        touch "$FLAG_FAILED"
        notify "Automatic re-patch failed on firmware $CUR_DISPLAY: framework publication staging failed."
        echo "RESULT=FAIL"
        return 1
    fi

    for f in "$PUB_DIR/services.jar" "$PUB_DIR/miui-services.jar"; do
        chown 0:0 "$f" 2>/dev/null || true
        chmod 0644 "$f" 2>/dev/null || true
        chcon u:object_r:system_file:s0 "$f" 2>/dev/null || true
    done

    # Atomic swap with .old rollback so a failed mv never leaves $MODDIR/framework absent.
    # Never delete $MODDIR/system (or top-level partition links) while a live patched
    # framework is actively served via OverlayFS/NoMount/meta-overlayfs (deleting the
    # live lowerdir/target causes ESTALE/ENOENT before reboot; post-fs-data.sh rebuilds
    # $MODDIR/system cleanly from the new $MODDIR/framework on next boot).
    _fw_old="$MODDIR/framework.old.$$"
    rm -rf "$_fw_old" 2>/dev/null
    _system_in_use=0
    if ! is_stock_jar "$SERVICES_LIVE" || ! is_stock_jar "$MIUI_LIVE"; then
        _system_in_use=1
    elif [ -r /proc/self/mountinfo ] && grep -Fq "fcm_notification_fix/system" /proc/self/mountinfo 2>/dev/null; then
        _system_in_use=1
    elif [ ! -f "$SKIP_MOUNT" ] && [ -d "$MODDIR/system" ]; then
        _system_in_use=1
    fi
    if [ "$_system_in_use" -eq 0 ]; then
        rm -rf "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null
    else
        log "re-patch: preserving live $MODDIR/system tree until reboot (active overlay/redirection)"
    fi
    if [ -d "$MODDIR/framework" ]; then
        if ! mv "$MODDIR/framework" "$_fw_old" 2>/dev/null; then
            log "re-patch FAILED: failed to rotate previous framework directory"
            touch "$FLAG_FAILED"
            echo "RESULT=FAIL"
            return 1
        fi
    fi
    if ! mv "$PUB_DIR" "$MODDIR/framework"; then
        [ -d "$_fw_old" ] && mv "$_fw_old" "$MODDIR/framework" 2>/dev/null
        log "re-patch FAILED: failed to move staged framework directory"
        touch "$FLAG_FAILED"
        echo "RESULT=FAIL"
        return 1
    fi
    PUB_DIR=""
    rm -rf "$_fw_old" 2>/dev/null

    # Publish machine-readable patcher vector report atomically if emitted by Main.java
    if [ -s "$STAGE_DIR/patch_report.json" ]; then
        if cp -f "$STAGE_DIR/patch_report.json" "$MODDIR/patch_report.json.tmp.$$" 2>/dev/null; then
            chown 0:0 "$MODDIR/patch_report.json.tmp.$$" 2>/dev/null || true
            chmod 0644 "$MODDIR/patch_report.json.tmp.$$" 2>/dev/null || true
            mv -f "$MODDIR/patch_report.json.tmp.$$" "$MODDIR/patch_report.json" 2>/dev/null || \
                rm -f "$MODDIR/patch_report.json.tmp.$$" 2>/dev/null
        fi
    fi

    # Atomically refresh the pristine stock stash so manual upgrades keep working:
    # stage BOTH jars and the new fingerprint in a temp dir first, verify sizes,
    # and only swap into $MODDIR/stock when both copies succeed (prevents mixed
    # firmware versions if one copy fails mid-way).
    if [ -d "$MODDIR/stock" ]; then
        _stock_tmp="$MODDIR/stock.tmp.$$"
        _stock_old="$MODDIR/stock.old.$$"
        rm -rf "$_stock_tmp" "$_stock_old" 2>/dev/null
        _stash_ok=0
        if mkdir -p "$_stock_tmp" 2>/dev/null && \
           [ -s "$SERVICES_READ" ] && [ -s "$MIUI_READ" ] && \
           cp -f "$SERVICES_READ" "$_stock_tmp/services.jar" 2>/dev/null && \
           cp -f "$MIUI_READ" "$_stock_tmp/miui-services.jar" 2>/dev/null; then
            _st_srv_src=$(wc -c < "$SERVICES_READ" 2>/dev/null || echo 0)
            _st_srv_dst=$(wc -c < "$_stock_tmp/services.jar" 2>/dev/null || echo 0)
            _st_miui_src=$(wc -c < "$MIUI_READ" 2>/dev/null || echo 0)
            _st_miui_dst=$(wc -c < "$_stock_tmp/miui-services.jar" 2>/dev/null || echo 0)
            if [ "$_st_srv_dst" -gt 0 ] && [ "$_st_srv_dst" -eq "$_st_srv_src" ] && \
               [ "$_st_miui_dst" -gt 0 ] && [ "$_st_miui_dst" -eq "$_st_miui_src" ] && \
               printf '%s\n' "$CUR" > "$_stock_tmp/fingerprint" 2>/dev/null; then
                command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$_stock_tmp/services.jar" "$_stock_tmp/miui-services.jar" "$_stock_tmp/fingerprint" "$_stock_tmp"
                if mv "$MODDIR/stock" "$_stock_old" 2>/dev/null; then
                    if mv "$_stock_tmp" "$MODDIR/stock" 2>/dev/null; then
                        command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
                        rm -rf "$_stock_old" 2>/dev/null
                        _stash_ok=1
                    else
                        mv "$_stock_old" "$MODDIR/stock" 2>/dev/null || true
                    fi
                fi
            fi
        fi
        if [ "$_stash_ok" -ne 1 ]; then
            rm -rf "$_stock_tmp" 2>/dev/null
            log "WARNING: atomic stock stash refresh incomplete; keeping previous $MODDIR/stock intact"
        fi
    fi

    # Pre-compile system_server AOT cache (dex2oat) in archive-only staging mode
    # so live /data/dalvik-cache is NEVER overwritten while stock system_server
    # is still running. post-fs-data.sh atomically deploys the staged cache on
    # the next boot via replace_cache_once before zygote starts.
    if compile_aot_cache "$MODDIR/framework/services.jar" "$SERVICES_LIVE" "$MODDIR/framework/miui-services.jar" "$MIUI_LIVE" "$MODDIR/cache" "archive-only"; then
        if [ -n "$COMPILED_DOWNSTREAM_COUNT" ] && [ "$COMPILED_DOWNSTREAM_COUNT" -gt 0 ]; then
            log "native AOT speed compilation staged for next boot (services + $COMPILED_DOWNSTREAM_COUNT downstream components)"
        else
            log "native AOT speed compilation staged for next boot"
        fi
        if [ -n "$AOT_ARCHIVE_WARNING" ]; then
            log "WARNING: AOT cache archive incomplete ($AOT_ARCHIVE_WARNING): the compiled cache will not survive ART's nightly cleanup"
        fi
        if [ -d "$MODDIR/cache" ]; then
            for _aot_f in "$MODDIR"/cache/*/*; do
                [ -f "$_aot_f" ] || continue
                case "${_aot_f##*/}" in .*) continue ;; esac
                chmod 0644 "$_aot_f" 2>/dev/null || true
                chown 0:0 "$_aot_f" 2>/dev/null || true
                chcon u:object_r:system_file:s0 "$_aot_f" 2>/dev/null || true
            done
        fi
        touch "$MODDIR/replace_cache_once"
        rm -f "$MODDIR/wipe_cache_once"
    else
        # Fallback: signal post-fs-data to purge stale dalvik-cache on first boot.
        # No archive either - a half-built cache must not be restored at boot.
        log "WARNING: native AOT compilation failed (${AOT_COMPILE_ERROR:-unknown}); stale dalvik-cache will be purged on next boot"
        rm -rf "$MODDIR/cache" "$MODDIR/replace_cache_once" 2>/dev/null
        touch "$MODDIR/wipe_cache_once"
    fi

    echo "$CUR" > "$MODDIR/rom.fingerprint"
    rm -f "$FLAG_PENDING" "$MODDIR/boot_attempts" "$MODDIR/.delegated_metamodule"
    touch "$FLAG_REBOOT"
    touch "$SKIP_MOUNT"

    # Stealth in-memory tmpfs mount will be activated by post-fs-data.sh on next boot
    log "re-patch OK for firmware $CUR_DISPLAY - reboot required to serve the new jars"
    notify "Framework re-patched for firmware $CUR_DISPLAY. Reboot to re-enable push notification fixes."
    echo "RESULT=OK"
    return 0
}

case "$1" in
    run)  cmd_run ;;
    *)    cmd_status ;;
esac
