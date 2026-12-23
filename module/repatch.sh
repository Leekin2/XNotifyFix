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
# Usage: repatch.sh status | run | aot
#   aot  compiles the already patched framework again when system_server runs it
#        uncompiled (called once after boot by service.sh)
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

_CHCON_BIN="$(resolve_chcon 2>/dev/null || true)"
[ -z "$_CHCON_BIN" ] && _CHCON_BIN="chcon"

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

_atomic_write_rp() {
    _awr_dst="$1"
    _awr_val="$2"
    _awr_tmp="${_awr_dst}.tmp.$$"
    if printf '%s\n' "$_awr_val" > "$_awr_tmp" 2>/dev/null && [ -s "$_awr_tmp" ]; then
        command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$_awr_tmp"
        if mv -f "$_awr_tmp" "$_awr_dst" 2>/dev/null; then
            command -v _aot_sync >/dev/null 2>&1 && _aot_sync "${_awr_dst%/*}"
            return 0
        fi
    fi
    rm -f "$_awr_tmp" 2>/dev/null
    return 1
}

current_fp() {
    if command -v get_rom_fingerprint >/dev/null 2>&1; then
        get_rom_fingerprint
    else
        _cf_xms="$(getprop ro.mi.xms.version.incremental | tr -d '\r\n')"
        [ -z "$_cf_xms" ] && _cf_xms="$(getprop persist.sys.xms.version | tr -d '\r\n')"
        printf '%s\n' "$(getprop ro.build.fingerprint | tr -d '\r\n')|$(getprop ro.system.build.fingerprint | tr -d '\r\n')|$(getprop ro.system_ext.build.fingerprint | tr -d '\r\n')|$(getprop ro.build.version.incremental | tr -d '\r\n')|${_cf_xms}"
    fi
}

stored_fp() {
    [ -r "$MODDIR/rom.fingerprint" ] && tr -d '\000' 2>/dev/null < "$MODDIR/rom.fingerprint" | tr -d '\r\n'
}

notify() {
    cmd notification post -S bigtext -t "XNotifyFix" fcm_repatch "$1" >/dev/null 2>&1 || true
}

_rp_boot_id() {
    if [ -r /proc/sys/kernel/random/boot_id ]; then
        tr -d '\r\n ' < /proc/sys/kernel/random/boot_id 2>/dev/null || true
    fi
}

# Returns 0 if the repatch running lock/flag is stale (previous boot, dead/invalid
# PID <= 1, or abandoned unowned lock older than STALE_RUN_SECONDS).
# Never treats a live repatch process as stale on NTP/NITZ wall-clock jumps.
_repatch_lock_is_stale() {
    _rls_bid="$1"
    [ -d "$LOCK_DIR" ] || [ -f "$FLAG_RUNNING" ] || return 1

    if [ -d "$LOCK_DIR" ]; then
        _rls_lbid=""
        [ -r "$LOCK_DIR/boot_id" ] && _rls_lbid="$(tr -d '\000\r\n ' 2>/dev/null < "$LOCK_DIR/boot_id" || true)"
        if [ -n "$_rls_lbid" ] && [ -n "$_rls_bid" ] && [ "$_rls_lbid" != "$_rls_bid" ]; then
            return 0
        fi
        _rls_pid=""
        [ -r "$LOCK_DIR/pid" ] && _rls_pid="$(tr -d '\000' 2>/dev/null < "$LOCK_DIR/pid" | tr -cd '0-9' || true)"
        if [ -n "$_rls_pid" ]; then
            if [ "$_rls_pid" -le 1 ] 2>/dev/null; then
                return 0
            fi
            if ! kill -0 "$_rls_pid" 2>/dev/null; then
                return 0
            fi
            # Live PID: only a repatch process keeps the lock, the PID may belong
            # to something else by now (do NOT expire on NTP clock jumps). Locks
            # without boot_id come from old versions: any shell counts there.
            if [ -r "/proc/$_rls_pid/cmdline" ]; then
                _rls_cmd="$(cat "/proc/$_rls_pid/cmdline" 2>/dev/null | tr '\0' ' ' || true)"
                case "$_rls_cmd" in
                    *repatch*) return 1 ;;
                    *sh*) [ -z "$_rls_lbid" ] && return 1; return 0 ;;
                    ?*) return 0 ;;
                esac
            fi
            return 1
        fi
        # Empty pid inside LOCK_DIR: could be between mkdir and pid write (1ms),
        # or abandoned after crash; only expire after STALE_RUN_SECONDS (or 30s if clock skewed).
        _rls_now="$(date +%s 2>/dev/null | tr -cd '0-9' || echo 0)"
        _rls_ts="$(stat -c %Y "$LOCK_DIR" 2>/dev/null | tr -cd '0-9' || date -r "$LOCK_DIR" +%s 2>/dev/null | tr -cd '0-9' || echo 0)"
        if [ "${_rls_now:-0}" -gt 0 ] && [ "${_rls_ts:-0}" -gt 0 ]; then
            if [ $((_rls_now - _rls_ts)) -gt 60 ] || [ $((_rls_ts - _rls_now)) -gt 60 ]; then
                return 0
            fi
        fi
        return 1
    fi

    # Orphan FLAG_RUNNING with no LOCK_DIR
    _rls_pid=""
    [ -r "$FLAG_RUNNING" ] && _rls_pid="$(tr -d '\000' 2>/dev/null < "$FLAG_RUNNING" | tr -cd '0-9' || true)"
    if [ -n "$_rls_pid" ]; then
        if [ "$_rls_pid" -le 1 ] 2>/dev/null || ! kill -0 "$_rls_pid" 2>/dev/null; then
            return 0
        fi
        return 1
    fi
    _rls_now="$(date +%s 2>/dev/null | tr -cd '0-9' || echo 0)"
    _rls_ts="$(stat -c %Y "$FLAG_RUNNING" 2>/dev/null | tr -cd '0-9' || date -r "$FLAG_RUNNING" +%s 2>/dev/null | tr -cd '0-9' || echo 0)"
    if [ "${_rls_now:-0}" -gt 0 ] && [ "${_rls_ts:-0}" -gt 0 ] && [ $((_rls_now - _rls_ts)) -gt "$STALE_RUN_SECONDS" ]; then
        return 0
    fi
    return 1
}

# Drops a running flag / lock left behind by a killed run (LMKD, SIGTERM, reboot)
# atomically under a serialized .reclaim guard so concurrent calls never delete
# a freshly acquired active lock.
clear_stale_running() {
    [ -f "$FLAG_RUNNING" ] || [ -d "$LOCK_DIR" ] || return 0
    _csr_bid="$(_rp_boot_id)"
    _repatch_lock_is_stale "$_csr_bid" || return 0

    _csr_reclaim="${LOCK_DIR}.reclaim"
    if mkdir "$_csr_reclaim" 2>/dev/null; then
        if _repatch_lock_is_stale "$_csr_bid"; then
            _csr_old_pid=""
            [ -r "$LOCK_DIR/pid" ] && _csr_old_pid="$(tr -d '\000' 2>/dev/null < "$LOCK_DIR/pid" | tr -cd '0-9' || true)"
            if [ -d "$LOCK_DIR" ]; then
                if mv "$LOCK_DIR" "${LOCK_DIR}.stale.$$" 2>/dev/null; then
                    rm -rf "${LOCK_DIR}.stale.$$" 2>/dev/null
                fi
            fi
            rm -f "$FLAG_RUNNING" 2>/dev/null
            log "cleared stale running lock (previous re-patch pid ${_csr_old_pid:-unknown} exited)"
        fi
        rmdir "$_csr_reclaim" 2>/dev/null || rm -rf "$_csr_reclaim" 2>/dev/null
    else
        _csr_now="$(date +%s 2>/dev/null | tr -cd '0-9' || echo 0)"
        _csr_ts="$(stat -c %Y "$_csr_reclaim" 2>/dev/null | tr -cd '0-9' || echo 0)"
        if [ "${_csr_now:-0}" -gt 0 ] && [ "${_csr_ts:-0}" -gt 0 ] && [ $((_csr_now - _csr_ts)) -gt 30 ]; then
            rm -rf "$_csr_reclaim" 2>/dev/null
        fi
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
            _ffd_inc=$(printf '%s\n' "$_ffd_fp" | cut -d'|' -f4 2>/dev/null)
            _ffd_xms=$(printf '%s\n' "$_ffd_fp" | cut -d'|' -f5 2>/dev/null)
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
    _stored_np="$(printf '%s' "$STORED" | tr -d '|')"
    [ -z "$_stored_np" ] && STORED="-"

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

    if [ -f "$FLAG_RUNNING" ] || { [ -d "$LOCK_DIR" ] && [ ! -f "$LOCK_DIR/aot" ]; }; then
        STATE=running
    elif [ -f "$FLAG_FAILED" ]; then
        STATE=failed
    elif [ -f "$FLAG_PENDING" ] || [ "$STORED" = "-" ] || ! is_fingerprint_match "$STORED" "$CUR"; then
        STATE=pending
    elif [ -f "$FLAG_REBOOT" ]; then
        STATE=reboot
    elif [ "$ACTIVE" != yes ]; then
        # Firmware matches, yet the system runs (partly) stock jars: something
        # else is on top of our framework, or it was never mounted this boot.
        STATE=inactive
    else
        STATE=ok
    fi

    LAST="$(tail -n 1 "$LOG" 2>/dev/null | tr -d '\r')"

    printf '%s\n' "state=$STATE"
    printf '%s\n' "current=$CUR_DISPLAY"
    printf '%s\n' "stored=$STORED_DISPLAY"
    printf '%s\n' "active=$ACTIVE"
    printf '%s\n' "conflicts=$CONFLICTS"
    printf '%s\n' "last=$LAST"
}

# Takes the lock and installs the cleanup traps. After printing the result line,
# returns 2 when another run holds the lock and 1 when it cannot be written.
_repatch_begin() {
    clear_stale_running
    if ! mkdir "$LOCK_DIR" 2>/dev/null; then
        echo "RESULT=BUSY"
        return 2
    fi
    _run_bid="$(_rp_boot_id)"
    [ -n "$_run_bid" ] && printf '%s\n' "$_run_bid" > "$LOCK_DIR/boot_id" 2>/dev/null || true
    if ! { printf '%s\n' "$$" > "$LOCK_DIR/.pid.$$" 2>/dev/null && mv -f "$LOCK_DIR/.pid.$$" "$LOCK_DIR/pid" 2>/dev/null; }; then
        rm -rf "$LOCK_DIR" 2>/dev/null
        echo "RESULT=FAIL"
        return 1
    fi

    STAGE_DIR=""
    PUB_DIR=""
    _REPATCH_CLEANED=0
    _repatch_cleanup() {
        [ "$_REPATCH_CLEANED" -eq 1 ] && return 0
        _REPATCH_CLEANED=1
        [ -n "$STAGE_DIR" ] && rm -rf "$STAGE_DIR" 2>/dev/null
        [ -n "$PUB_DIR" ] && rm -rf "$PUB_DIR" 2>/dev/null
        rm -rf "$MODDIR/stock.tmp.$$" "$MODDIR/cache/.build.$$" \
               "$MODDIR/patch_report.json.tmp.$$" "$MODDIR/rom.fingerprint.tmp.$$" \
               "${TMPDIR:-/data/local/tmp}/fcm_verify.$$" 2>/dev/null
        _own_pid=""
        [ -r "$LOCK_DIR/pid" ] && _own_pid="$(tr -d '\000' 2>/dev/null < "$LOCK_DIR/pid" | tr -cd '0-9' || true)"
        if [ -n "$_own_pid" ] && [ "$_own_pid" = "$$" ]; then
            rm -rf "$LOCK_DIR" "$FLAG_RUNNING" 2>/dev/null
        fi
    }
    _repatch_on_int() {
        _repatch_cleanup
        exit 130
    }
    _repatch_on_term() {
        _repatch_cleanup
        exit 143
    }
    trap _repatch_cleanup EXIT
    trap _repatch_on_int INT
    trap _repatch_on_term TERM
    trap _repatch_on_term HUP
}

# Labels a freshly built archive like the framework jars.
_label_aot_archive() {
    for _aot_f in "$MODDIR"/cache/*/*; do
        [ -f "$_aot_f" ] || continue
        case "${_aot_f##*/}" in .*) continue ;; esac
        chmod 0644 "$_aot_f" 2>/dev/null || true
        chown 0:0 "$_aot_f" 2>/dev/null || true
        "$_CHCON_BIN" u:object_r:system_file:s0 "$_aot_f" 2>/dev/null || true
    done
}

# The compiled code can be missing although the patched framework is served:
# dex2oat failed or had no room for it, or the boot-loop guard dropped it and the
# module was enabled again. Nothing else would ever build it, and an uncompiled
# system_server costs battery and heat. The running system is not touched, the
# result is used from the next boot on. One attempt per firmware, a second one
# only when the first was cut off by a reboot.
cmd_aot() {
    [ ! -f "$FLAG_PENDING" ] && [ -n "$MIUI_LIVE" ] || return 0
    cmp -s "$MODDIR/framework/services.jar" "$SERVICES_LIVE" || return 0
    cmp -s "$MODDIR/framework/miui-services.jar" "$MIUI_LIVE" || return 0
    _aot_mark="$MODDIR/.aot_rebuild"
    CUR="$(current_fp)"
    case "$(cat "$_aot_mark" 2>/dev/null)" in
        "done $CUR"|"second $CUR") return 0 ;;
        "first $CUR") _aot_try=second ;;
        *)            _aot_try=first ;;
    esac
    _repatch_begin || return 0
    true > "$LOCK_DIR/aot"
    _atomic_write_rp "$_aot_mark" "$_aot_try $CUR" || return 1

    log "system_server runs the patched framework uncompiled: compiling it for the next boot"
    _aot_rc=0
    compile_aot_cache "$MODDIR/framework/services.jar" "$SERVICES_LIVE" \
                      "$MODDIR/framework/miui-services.jar" "$MIUI_LIVE" "$MODDIR/cache" "archive-only" || _aot_rc=$?
    if [ "$_aot_rc" -eq 0 ]; then
        _label_aot_archive
        touch "$MODDIR/replace_cache_once"
        rm -f "$MODDIR/wipe_cache_once"
        _aot_sync "$MODDIR/replace_cache_once" "$MODDIR"
        log "native AOT speed compilation staged for next boot (services + ${COMPILED_DOWNSTREAM_COUNT:-0} downstream components)"
    else
        log "WARNING: native AOT compilation failed (${AOT_COMPILE_ERROR:-unknown})"
    fi
    # Low storage is worth another look on every boot, anything else is final.
    if [ "$_aot_rc" -eq 3 ]; then
        rm -f "$_aot_mark"
    else
        _atomic_write_rp "$_aot_mark" "done $CUR"
    fi
    [ "$_aot_rc" -eq 0 ] && echo "RESULT=OK" || echo "RESULT=FAIL"
}

cmd_run() {
    _repatch_begin || { [ $? -eq 2 ]; return $?; }
    printf '%s\n' "$$" > "$FLAG_RUNNING" 2>/dev/null || true

    CUR="$(current_fp)"
    PATCHER_JAR="$MODDIR/tools/patcher.jar"

    if [ ! -f "$PATCHER_JAR" ]; then
        log "re-patch aborted: patcher engine missing (re-flash the module zip)"
        touch "$FLAG_FAILED"
        _aot_sync "$FLAG_FAILED" "$MODDIR"
        notify "Firmware changed and the patch engine is missing. Re-flash the module zip to restore push notifications."
        echo "RESULT=FAIL"
        return 1
    fi

    if [ -z "$MIUI_LIVE" ]; then
        log "re-patch aborted: no miui-services.jar found on this ROM"
        touch "$FLAG_FAILED"
        _aot_sync "$FLAG_FAILED" "$MODDIR"
        echo "RESULT=FAIL"
        return 1
    fi

    # Require at least 150 MB free on /data and $MODDIR before staging and AOT compilation.
    _data_free_kb=$(df -Pk /data 2>/dev/null | awk 'NR>1 {print $(NF-2)}' | tail -n 1 | tr -cd '0-9')
    if [ -n "$_data_free_kb" ] && [ "$_data_free_kb" -lt 150000 ]; then
        log "re-patch aborted: low /data storage (${_data_free_kb} KB free; 150 MB required)"
        touch "$FLAG_FAILED"
        _aot_sync "$FLAG_FAILED" "$MODDIR"
        notify "Automatic re-patch skipped: low /data storage (${_data_free_kb} KB free). Free at least 150 MB and retry."
        echo "RESULT=FAIL"
        return 1
    fi
    _mod_free_kb=$(df -Pk "$MODDIR" 2>/dev/null | awk 'NR>1 {print $(NF-2)}' | tail -n 1 | tr -cd '0-9')
    if [ -n "$_mod_free_kb" ] && [ "$_mod_free_kb" -lt 150000 ]; then
        log "re-patch aborted: low module storage on $MODDIR (${_mod_free_kb} KB free; 150 MB required)"
        touch "$FLAG_FAILED"
        _aot_sync "$FLAG_FAILED" "$MODDIR"
        notify "Automatic re-patch skipped: low module storage (${_mod_free_kb} KB free). Free at least 150 MB and retry."
        echo "RESULT=FAIL"
        return 1
    fi

    # The OTA may have moved the device onto a profile this module cannot patch
    # (new Android level, region switch). Resolve it exactly like customize.sh.
    detect_rom_profile
    if ! REASON="$(rom_profile_supported)"; then
        log "re-patch aborted: $REASON"
        touch "$FLAG_FAILED"
        _aot_sync "$FLAG_FAILED" "$MODDIR"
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
        _stash_fp=""
        [ -r "$MODDIR/stock/fingerprint" ] && _stash_fp="$(tr -d '\000' 2>/dev/null < "$MODDIR/stock/fingerprint" | tr -d '\r\n')"
        if [ -f "$MODDIR/stock/services.jar" ] && [ -f "$MODDIR/stock/miui-services.jar" ] \
            && is_fingerprint_match "$_stash_fp" "$CUR" \
            && is_stock_jar "$MODDIR/stock/services.jar" && is_stock_jar "$MODDIR/stock/miui-services.jar"; then
            log "live framework jars are patched; falling back to pristine stock stash (firmware match)"
            SERVICES_READ="$MODDIR/stock/services.jar"
            MIUI_READ="$MODDIR/stock/miui-services.jar"
        elif [ -n "$_stash_fp" ] && ! is_fingerprint_match "$_stash_fp" "$CUR"; then
            log "re-patch aborted: live jars are patched and stock stash is from another firmware ($_stash_fp != $CUR)"
            touch "$FLAG_FAILED"
            _aot_sync "$FLAG_FAILED" "$MODDIR"
            notify "Automatic re-patch aborted: framework overlay is still active on a new firmware. Disable module, reboot, and re-flash."
            echo "RESULT=FAIL"
            return 1
        else
            log "re-patch aborted: live framework jars are not stock (module overlay still active?)"
            touch "$FLAG_FAILED"
            _aot_sync "$FLAG_FAILED" "$MODDIR"
            notify "Automatic re-patch could not run because the framework is not in its stock state. Re-flash the module zip."
            echo "RESULT=FAIL"
            return 1
        fi
    fi

    rm -f "$FLAG_FAILED"
    STAGE_DIR="/data/local/tmp/fcm_repatch_$$"
    rm -rf "$STAGE_DIR" 2>/dev/null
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
        _aot_sync "$FLAG_FAILED" "$MODDIR"
        notify "Automatic re-patch failed on firmware $CUR_DISPLAY. The device runs on stock framework; push notifications are unfixed until the module is re-flashed."
        echo "RESULT=FAIL"
        return 1
    fi

    # Same fail-closed ART verifier gate as customize.sh: only 0 passes and 2 skips
    # (no dex2oat); any other exit code (including crashes/signals) fails closed.
    VERIFY_RC=0
    verify_patched_jars "$STAGE_DIR/services.jar" "$SERVICES_LIVE" \
                        "$STAGE_DIR/miui-services.jar" "$MIUI_LIVE" || VERIFY_RC=$?
    if [ "$VERIFY_RC" -eq 0 ]; then
        log "re-patch: patched framework passes ART verification"
    elif [ "$VERIFY_RC" -eq 2 ]; then
        log "re-patch: no dex2oat on this device, patched framework left unverified"
    else
        log "re-patch FAILED: ART rejected or errored verifying ${VERIFY_FAILED_JAR:-framework} (rc=$VERIFY_RC, ${VERIFY_FAILED_REASON:-no reason given}) - device stays on stock framework"
        touch "$FLAG_FAILED"
        _aot_sync "$FLAG_FAILED" "$MODDIR"
        notify "Automatic re-patch for firmware $CUR_DISPLAY was rejected by the ART verifier, so it was not applied. The device runs on stock framework."
        echo "RESULT=FAIL"
        return 1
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
        _aot_sync "$FLAG_FAILED" "$MODDIR"
        notify "Automatic re-patch failed on firmware $CUR_DISPLAY: framework publication staging failed."
        echo "RESULT=FAIL"
        return 1
    fi

    chown 0:0 "$PUB_DIR" 2>/dev/null || true
    chmod 0755 "$PUB_DIR" 2>/dev/null || true
    "$_CHCON_BIN" u:object_r:system_file:s0 "$PUB_DIR" 2>/dev/null || true
    for f in "$PUB_DIR/services.jar" "$PUB_DIR/miui-services.jar"; do
        chown 0:0 "$f" 2>/dev/null || true
        chmod 0644 "$f" 2>/dev/null || true
        "$_CHCON_BIN" u:object_r:system_file:s0 "$f" 2>/dev/null || true
    done
    # Flush staged JARs and PUB_DIR metadata before any swap (F2FS crash safety)
    _aot_sync "$PUB_DIR/services.jar" "$PUB_DIR/miui-services.jar" "$PUB_DIR"
    # The copy above is the one used from here on; free the room for dex2oat.
    rm -f "$STAGE_DIR/services.jar" "$STAGE_DIR/miui-services.jar"

    # Pre-compile system_server AOT cache (dex2oat) in archive-only staging mode
    # BEFORE swapping $MODDIR/framework so an LMKD/power interruption during the
    # 30-120s compile never leaves framework/ and cache/ out of sync.
    _aot_compiled=0
    if compile_aot_cache "$PUB_DIR/services.jar" "$SERVICES_LIVE" "$PUB_DIR/miui-services.jar" "$MIUI_LIVE" "$MODDIR/cache" "archive-only"; then
        _aot_compiled=1
        if [ -n "$COMPILED_DOWNSTREAM_COUNT" ] && [ "$COMPILED_DOWNSTREAM_COUNT" -gt 0 ]; then
            log "native AOT speed compilation staged for next boot (services + $COMPILED_DOWNSTREAM_COUNT downstream components)"
        else
            log "native AOT speed compilation staged for next boot"
        fi
        if [ -n "$AOT_ARCHIVE_WARNING" ]; then
            log "WARNING: AOT cache archive incomplete ($AOT_ARCHIVE_WARNING): the compiled cache will not survive ART's nightly cleanup"
        fi
        _label_aot_archive
    else
        log "WARNING: native AOT compilation failed (${AOT_COMPILE_ERROR:-unknown}); stale dalvik-cache will be purged on next boot"
    fi

    # Atomic framework/ swap with .old rollback and F2FS fsync barriers.
    _fw_old="$MODDIR/framework.old.$$"
    rm -rf "$_fw_old" 2>/dev/null
    if [ -d "$MODDIR/framework" ]; then
        if ! mv "$MODDIR/framework" "$_fw_old" 2>/dev/null; then
            log "re-patch FAILED: failed to rotate previous framework directory"
            touch "$FLAG_FAILED"
            _aot_sync "$FLAG_FAILED" "$MODDIR"
            echo "RESULT=FAIL"
            return 1
        fi
        _aot_sync "$MODDIR"
    fi
    if ! mv "$PUB_DIR" "$MODDIR/framework"; then
        [ -d "$_fw_old" ] && mv "$_fw_old" "$MODDIR/framework" 2>/dev/null
        _aot_sync "$MODDIR"
        log "re-patch FAILED: failed to move staged framework directory"
        touch "$FLAG_FAILED"
        _aot_sync "$FLAG_FAILED" "$MODDIR"
        echo "RESULT=FAIL"
        return 1
    fi
    PUB_DIR=""
    _aot_sync "$MODDIR"
    rm -rf "$_fw_old" 2>/dev/null
    _aot_sync "$MODDIR"

    # Only clean staged overlay trees AFTER framework/ swap succeeded AND only
    # when not actively served by OverlayFS/NoMount/meta-overlayfs (deleting a
    # live lowerdir/target causes ESTALE/ENOENT before reboot).
    _system_in_use=0
    if ! is_stock_jar "$SERVICES_LIVE" || ! is_stock_jar "$MIUI_LIVE"; then
        _system_in_use=1
    elif [ -r /proc/self/mountinfo ] && grep -Eq 'fcm_notification_fix/(system|system_ext|product)' /proc/self/mountinfo 2>/dev/null; then
        _system_in_use=1
    elif [ -f "$MODDIR/.delegated_metamodule" ]; then
        _system_in_use=1
    elif [ ! -f "$SKIP_MOUNT" ] && { [ -d "$MODDIR/system" ] || [ -d "$MODDIR/system_ext" ] || [ -d "$MODDIR/product" ]; }; then
        _system_in_use=1
    fi
    if [ "$_system_in_use" -eq 0 ]; then
        rm -rf "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null
    else
        log "re-patch: preserving live $MODDIR/system tree until reboot (active overlay/redirection)"
    fi

    # Publish machine-readable patcher vector report atomically if emitted by Main.java
    if [ -s "$STAGE_DIR/patch_report.json" ]; then
        if cp -f "$STAGE_DIR/patch_report.json" "$MODDIR/patch_report.json.tmp.$$" 2>/dev/null; then
            chown 0:0 "$MODDIR/patch_report.json.tmp.$$" 2>/dev/null || true
            chmod 0644 "$MODDIR/patch_report.json.tmp.$$" 2>/dev/null || true
            _aot_sync "$MODDIR/patch_report.json.tmp.$$"
            if mv -f "$MODDIR/patch_report.json.tmp.$$" "$MODDIR/patch_report.json" 2>/dev/null; then
                _aot_sync "$MODDIR"
            else
                rm -f "$MODDIR/patch_report.json.tmp.$$" 2>/dev/null
            fi
        fi
    fi

    # Atomically refresh the pristine stock stash so manual upgrades keep working:
    # skip redundant ~50 MB self-copy when we already read from $MODDIR/stock/.
    if [ -d "$MODDIR/stock" ] && \
       { [ "$SERVICES_READ" != "$MODDIR/stock/services.jar" ] || [ "$MIUI_READ" != "$MODDIR/stock/miui-services.jar" ]; }; then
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

    # Commit AOT cache marker now that framework/ is published
    if [ "$_aot_compiled" -eq 1 ]; then
        touch "$MODDIR/replace_cache_once"
        rm -f "$MODDIR/wipe_cache_once"
        _aot_sync "$MODDIR/replace_cache_once" "$MODDIR"
    else
        rm -rf "$MODDIR/cache" "$MODDIR/replace_cache_once" 2>/dev/null
        touch "$MODDIR/wipe_cache_once"
        _aot_sync "$MODDIR/wipe_cache_once" "$MODDIR"
    fi

    # Atomically write rom.fingerprint with F2FS fsync so sudden power loss can
    # never truncate it to 0 bytes.
    if ! _atomic_write_rp "$MODDIR/rom.fingerprint" "$CUR"; then
        log "re-patch FAILED: could not atomically write rom.fingerprint"
        touch "$FLAG_FAILED"
        _aot_sync "$FLAG_FAILED" "$MODDIR"
        echo "RESULT=FAIL"
        return 1
    fi
    rm -f "$FLAG_PENDING" "$MODDIR/.fp_strict" "$MODDIR/boot_attempts" "$MODDIR/boot_unproven" "$MODDIR/.delegated_metamodule"
    touch "$FLAG_REBOOT"
    touch "$SKIP_MOUNT"
    _aot_sync "$FLAG_REBOOT" "$SKIP_MOUNT" "$MODDIR"

    # Stealth in-memory tmpfs mount will be activated by post-fs-data.sh on next boot
    log "re-patch OK for firmware $CUR_DISPLAY - reboot required to serve the new jars"
    notify "Framework re-patched for firmware $CUR_DISPLAY. Reboot to re-enable push notification fixes."
    echo "RESULT=OK"
    return 0
}

case "$1" in
    run)  cmd_run ;;
    aot)  cmd_aot ;;
    *)    cmd_status ;;
esac
