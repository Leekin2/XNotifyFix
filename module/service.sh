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
[ -f "$MODDIR/common.sh" ] && . "$MODDIR/common.sh"

# Clears the boot-loop guard counter (post-fs-data.sh) and the transient
# delegation marker (keeping any sticky .metamodule_bypass intact). The count
# stays in boot_unproven for one more minute: when system_server dies right
# behind the home screen, the next post-fs-data.sh still counts this boot.
_boot_reached() {
  rm -f "$MODDIR/boot_unproven" "$MODDIR/.delegated_metamodule" 2>/dev/null
  _br_pid="$(pidof system_server 2>/dev/null)"
  if [ -n "$_br_pid" ] && mv -f "$MODDIR/boot_attempts" "$MODDIR/boot_unproven" 2>/dev/null; then
    touch "$MODDIR/boot_unproven"
    ( exec </dev/null >/dev/null 2>&1
      sleep 60
      [ "$(pidof system_server)" = "$_br_pid" ] && rm -f "$MODDIR/boot_unproven" ) &
  fi
  rm -f "$MODDIR/boot_attempts" 2>/dev/null
  command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
}

# Wait for Android boot completion (bounded at 300s so the script never hangs forever)
_boot_wait=0
until [ "$(getprop sys.boot_completed)" = "1" ] || [ "$_boot_wait" -ge 150 ]; do
  sleep 2
  _boot_wait=$((_boot_wait + 1))
done
if [ "$(getprop sys.boot_completed)" != "1" ]; then
  # On slow first boots (e.g. post-odrefresh), system_server / PackageManager may
  # already be alive even if sys.boot_completed lagged past 300s. Clear boot_attempts
  # if pm responds so the boot-loop guard does not false-disable the module.
  if pm path android >/dev/null 2>&1; then
    _boot_reached
  else
    exit 0
  fi
else
  _boot_reached
fi

# Wait briefly for PackageManager, SettingsProvider & AppOps binder readiness (bounded at 10s)
_svc_wait=0
while [ "$_svc_wait" -lt 10 ]; do
  if pm path android >/dev/null 2>&1 && \
     settings get global device_provisioned >/dev/null 2>&1 && \
     { ! command -v cmd >/dev/null 2>&1 || cmd appops get android WAKE_LOCK >/dev/null 2>&1; }; then
    break
  fi
  sleep 1
  _svc_wait=$((_svc_wait + 1))
done

# Record what system_server really runs: the jars at the live paths, whoever
# mounted them. A "mounted" log line alone proved nothing when another layer
# (an overlay metamodule, a second framework module) ended up on top.
if [ ! -f "$MODDIR/repatch_pending" ] && command -v is_stock_jar >/dev/null 2>&1; then
    _live_miui="$(live_miui_services 2>/dev/null)"
    if [ ! -f /system/framework/services.jar ]; then
        _live_srv=missing
    elif is_stock_jar /system/framework/services.jar; then
        _live_srv=STOCK
    else
        _live_srv=patched
    fi
    if [ -z "$_live_miui" ]; then
        _live_mi=missing
    elif is_stock_jar "$_live_miui"; then
        _live_mi=STOCK
    else
        _live_mi=patched
    fi
    if [ "$_live_srv" = patched ] && [ "$_live_mi" = patched ]; then
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] boot check: live framework is patched (services.jar, miui-services.jar)" >> "$MODDIR/repatch.log"
    else
        _bc_conf="$(framework_jar_conflicts 2>/dev/null)"
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] boot check: live framework NOT patched (services.jar=$_live_srv, miui-services.jar=$_live_mi)${_bc_conf:+; other modules carrying framework jars: $_bc_conf}" >> "$MODDIR/repatch.log"
    fi
fi

# post-fs-data.sh lets a boot pass when only the 5th fingerprint field (XMS
# version, a persistent property) is not readable yet. It is readable now: on a
# real change ask for a strict check, so the next boot is stock and re-patches.
if [ ! -f "$MODDIR/repatch_pending" ] && [ ! -f "$MODDIR/.fp_strict" ] && \
   command -v get_rom_fingerprint >/dev/null 2>&1; then
    _xms_old="$(tr -d '\000\r\n' < "$MODDIR/rom.fingerprint" 2>/dev/null)"
    _xms_new="$(get_rom_fingerprint)"
    if [ "$_xms_old" != "$_xms_new" ] && [ -n "${_xms_new##*\|}" ] && \
       [ "${_xms_old%\|*}" = "${_xms_new%\|*}" ]; then
        touch "$MODDIR/.fp_strict"
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] XMS version changed (${_xms_old##*\|} -> ${_xms_new##*\|}): next boot is stock and re-patches" >> "$MODDIR/repatch.log"
    fi
fi

# ==============================================================================
# 0. Post-OTA Re-Patch
# ==============================================================================
# When the firmware build changed under the module, post-fs-data.sh skipped every
# framework mount and left a pending flag: the device is running stock. Re-patch
# against the new stock jars in the background and notify the user to reboot. On
# failure the device simply stays stock and the state remains visible in the WebUI.
if [ -f "$MODDIR/repatch_pending" ] && [ -f "$MODDIR/repatch.sh" ]; then
    ( sleep 20; sh "$MODDIR/repatch.sh" run ) </dev/null >/dev/null 2>&1 &
fi

# Patched framework served, but system_server runs it uncompiled: have the
# compiled code built once for the next boot (repatch.sh limits the attempts).
if [ "${_live_srv:-}" = patched ] && [ "${_live_mi:-}" = patched ] && \
   command -v system_server_aot_count >/dev/null 2>&1; then
    case "$(system_server_aot_count)" in
        0|1) ( sleep 90; sh "$MODDIR/repatch.sh" aot ) </dev/null >/dev/null 2>&1 & ;;
    esac
fi

# ==============================================================================
# 1. Global Lockscreen & Always-On Display (AOD) Notification Lighting & Wakeup
# ==============================================================================
STOCK_CONF="$MODDIR/stock_settings.conf"

SETTINGS_LIST="
secure:notification_animation_style
system:wake_up_for_notification
secure:lock_screen_wake_up_for_notification
system:wakeup_for_keyguard_notification
secure:full_screen_aod_notification
secure:lock_screen_show_notifications
secure:lock_screen_allow_private_notifications
system:pref_key_enable_notification_body
secure:lock_screen_show_only_unseen_notifications
"

GMS_APPOPS="
RUN_IN_BACKGROUND
RUN_ANY_IN_BACKGROUND
10008
WAKE_LOCK
"

_svc_pid="$$"
if command -v _resolve_self_pid >/dev/null 2>&1; then
    _resolve_self_pid
    _svc_pid="$_SELF_PID"
fi

# Safely copy a config file while stripping F2FS NUL (\0) bytes and CR (\r),
# and guaranteeing a trailing newline on non-empty files. Fails closed (returns
# 1 and cleans partial files) without masking `tr` errors behind POSIX pipelines.
_copy_clean_conf() {
    _ccc_src="$1"
    _ccc_dst="$2"
    [ -n "$_ccc_src" ] && [ -n "$_ccc_dst" ] || return 1
    [ -f "$_ccc_src" ] && [ -r "$_ccc_src" ] || return 1
    rm -f "$_ccc_dst" 2>/dev/null
    # Not awk: the BusyBox one returns 0 on a full disk.
    if tr -d '\000\r' < "$_ccc_src" > "$_ccc_dst" 2>/dev/null; then
        [ -z "$(tail -c 1 "$_ccc_dst" 2>/dev/null)" ] && return 0
        { printf '\n' >> "$_ccc_dst"; } 2>/dev/null && return 0
    fi
    rm -f "$_ccc_dst" 2>/dev/null
    return 1
}

# Dynamically resolve Google Play Services UID(s) across User 0 and active extra
# users (e.g. HyperOS Dual Apps User 999) before backup so initial and newly
# created secondary users always have their stock GMS AppOps backed up first.
_active_users="0"
if command -v list_active_users >/dev/null 2>&1; then
    _active_users="$(list_active_users 2>/dev/null)"
    [ -z "$_active_users" ] && _active_users="0"
fi

GMS_UIDS=""
GMS_USERS=""
_add_gms_uid() {
    _agu_uid="$1"
    case "$_agu_uid" in ""|*[!0-9]*) return 0 ;; esac
    case " $GMS_UIDS " in
        *" $_agu_uid "*) ;;
        *) GMS_UIDS="${GMS_UIDS}${GMS_UIDS:+ }$_agu_uid" ;;
    esac
    _agu_u=$((_agu_uid / 100000))
    case " $GMS_USERS " in
        *" $_agu_u "*) ;;
        *) GMS_USERS="${GMS_USERS}${GMS_USERS:+ }$_agu_u" ;;
    esac
}

# Parse comma-separated UIDs returned by Android 14+/HyperOS 4
# (e.g. `package:com.google.android.gms uid:10259,99910259`).
_all_gms_uids=$(pm list packages -U com.google.android.gms 2>/dev/null \
    | grep -E '^package:com\.google\.android\.gms ' \
    | grep -o 'uid:[0-9,]*' | cut -d: -f2 | tr ',' '\n')
for _one_uid in $_all_gms_uids; do
    _add_gms_uid "$_one_uid"
done

for _u in $_active_users; do
    case "$_u" in ""|*[!0-9]*) continue ;; esac
    _u_uids=$(pm list packages -U --user "$_u" com.google.android.gms 2>/dev/null \
        | grep -E '^package:com\.google\.android\.gms ' \
        | grep -o 'uid:[0-9,]*' | cut -d: -f2 | tr ',' '\n')
    if [ -z "$_u_uids" ] && [ "$_u" = "0" ] && [ -z "$GMS_UIDS" ]; then
        _u_uids=$(stat -c %u /data/data/com.google.android.gms 2>/dev/null | tr -cd '0-9')
    fi
    for _one_uid in $_u_uids; do
        _add_gms_uid "$_one_uid"
    done
done

# Safely read one GMS AppOp mode for user $_rgas_u; returns 1 when appops is
# unavailable or returns an error so unready boots never poison stock_settings.conf
# with bogus "unknown" records.
_read_gms_appop_safe() {
    _rgas_u="$1"
    _rgas_op="$2"
    command -v cmd >/dev/null 2>&1 || return 1
    command -v read_appop_mode >/dev/null 2>&1 || return 1
    _rgas_rc=0
    if [ "$_rgas_u" = "0" ]; then
        _rgas_raw=$(cmd appops get com.google.android.gms "$_rgas_op" 2>&1) || _rgas_rc=$?
    else
        _rgas_raw=$(cmd appops get --user "$_rgas_u" com.google.android.gms "$_rgas_op" 2>&1) || _rgas_rc=$?
    fi
    [ "$_rgas_rc" -eq 0 ] && [ -n "$_rgas_raw" ] || return 1
    if printf '%s\n' "$_rgas_raw" | LC_ALL=C grep -Eqi "(can't find service|no uid|unknown package|exception|error:|failed|invalid user)"; then
        return 1
    fi
    if [ "$_rgas_u" = "0" ]; then
        _rgas_mode=$(read_appop_mode com.google.android.gms "$_rgas_op")
    else
        _rgas_mode=$(read_appop_mode com.google.android.gms "$_rgas_op" "$_rgas_u")
    fi
    case "$_rgas_mode" in
        allow|ignore|deny|foreground|default|ask)
            printf '%s\n' "$_rgas_mode"
            return 0
            ;;
        unknown)
            # Accept "unknown" only when appops genuinely printed a package record
            # for this op, never on unready/error responses.
            if printf '%s\n' "$_rgas_raw" | awk -v op="$_rgas_op" '
                {
                    line = $0
                    sub(/^[[:space:]]+/, "", line)
                    if (index(line, "Uid mode:") == 1) next
                    p = index(line, ":")
                    if (p == 0) next
                    name = substr(line, 1, p - 1)
                    sub(/[[:space:]]+$/, "", name)
                    if (name == op || name == "MIUIOP(" op ")") { found = 1; exit }
                }
                END { exit found ? 0 : 1 }
            '; then
                printf '%s\n' "unknown"
                return 0
            fi
            return 1
            ;;
        *)
            return 1
            ;;
    esac
}

# Appends any missing GMS Doze / multi-user AppOps stock records to $1.
# Sets _GMS_ADDED=1 when at least one line is appended; returns 1 on write error.
_append_missing_gms_backups() {
    _amg_tmp="$1"
    _GMS_ADDED=0
    [ -n "$GMS_UIDS" ] || return 0

    if ! grep -Eq '^gms_user_whitelisted=(0|1)$' "$_amg_tmp" 2>/dev/null; then
        _wl_rc=0
        _wl_out="$(cmd deviceidle whitelist 2>/dev/null)" || _wl_rc=$?
        if [ "$_wl_rc" -eq 0 ] && [ -n "$_wl_out" ] && \
           ! printf '%s\n' "$_wl_out" | LC_ALL=C grep -Eqi "(can't find service|exception|error:)"; then
            if printf '%s\n' "$_wl_out" | grep -Eq '^user,com\.google\.android\.gms(,|$)'; then
                printf 'gms_user_whitelisted=1\n' >> "$_amg_tmp" 2>/dev/null || return 1
            else
                printf 'gms_user_whitelisted=0\n' >> "$_amg_tmp" 2>/dev/null || return 1
            fi
            _GMS_ADDED=1
        fi
    fi

    for _amg_u in $GMS_USERS; do
        case "$_amg_u" in ""|*[!0-9]*) continue ;; esac
        for _amg_op in $GMS_APPOPS; do
            [ -z "$_amg_op" ] && continue
            if [ "$_amg_u" = "0" ]; then
                _amg_key="gms_appop:${_amg_op}"
            else
                _amg_key="gms_appop:${_amg_u}:${_amg_op}"
            fi
            grep -q "^${_amg_key}=" "$_amg_tmp" 2>/dev/null && continue
            if _amg_mode=$(_read_gms_appop_safe "$_amg_u" "$_amg_op"); then
                printf '%s=%s\n' "$_amg_key" "$_amg_mode" >> "$_amg_tmp" 2>/dev/null || return 1
                _GMS_ADDED=1
            fi
        done
    done
    return 0
}

_gms_backups_missing() {
    [ -n "$GMS_UIDS" ] || return 1
    [ -f "$STOCK_CONF" ] || return 0
    grep -Eq '^gms_user_whitelisted=(0|1)$' "$STOCK_CONF" 2>/dev/null || return 0
    for _gbm_u in $GMS_USERS; do
        case "$_gbm_u" in ""|*[!0-9]*) continue ;; esac
        for _gbm_op in $GMS_APPOPS; do
            [ -z "$_gbm_op" ] && continue
            if [ "$_gbm_u" = "0" ]; then
                grep -q "^gms_appop:${_gbm_op}=" "$STOCK_CONF" 2>/dev/null || return 0
            else
                grep -q "^gms_appop:${_gbm_u}:${_gbm_op}=" "$STOCK_CONF" 2>/dev/null || return 0
            fi
        done
    done
    return 1
}

_pk_backup_complete() {
    [ -f "$STOCK_CONF" ] || return 1
    grep -q '^powerkeeper_gms_control=' "$STOCK_CONF" 2>/dev/null || return 1
    grep -Fq 'powerkeeper_user:com.google.android.gms:exists=' "$STOCK_CONF" 2>/dev/null || return 1
    grep -Fq 'powerkeeper_user:com.android.vending:exists=' "$STOCK_CONF" 2>/dev/null || return 1
    return 0
}

# Self-heal any F2FS NUL (\0) byte corruption in stock_settings.conf under lock
# before reading; never rewrite if the lock cannot be acquired or read fails.
if [ -f "$STOCK_CONF" ] && [ -r "$STOCK_CONF" ]; then
    _sc_raw_sz=$(wc -c < "$STOCK_CONF" 2>/dev/null | tr -cd '0-9')
    _sc_clean_sz=$(tr -d '\000' < "$STOCK_CONF" 2>/dev/null | wc -c | tr -cd '0-9')
    if [ "${_sc_raw_sz:-0}" -ne "${_sc_clean_sz:-0}" ]; then
        _sc_locked=0
        _sc_lock_ok=1
        if command -v acquire_file_lock >/dev/null 2>&1; then
            if acquire_file_lock "${STOCK_CONF}.lock" 30; then
                _sc_locked=1
            else
                _sc_lock_ok=0
            fi
        fi
        if [ "$_sc_lock_ok" -eq 1 ]; then
            _sc_tmp="${STOCK_CONF}.clean.${_svc_pid}"
            if _copy_clean_conf "$STOCK_CONF" "$_sc_tmp"; then
                chmod 0600 "$_sc_tmp" 2>/dev/null || true
                command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$_sc_tmp"
                if mv -f "$_sc_tmp" "$STOCK_CONF" 2>/dev/null; then
                    command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
                else
                    rm -f "$_sc_tmp" 2>/dev/null
                fi
            else
                rm -f "$_sc_tmp" 2>/dev/null
            fi
        fi
        [ "$_sc_locked" -eq 1 ] && release_file_lock "${STOCK_CONF}.lock"
    fi
fi

# First boot: backup stock settings and GMS state if not already recorded. The
# key check also lets service.sh complete a PowerKeeper-only backup created by
# an early WebUI request without overwriting it. Fail closed on any read/write
# failure; never apply module defaults or mutate GMS without a verified backup.
_stock_backup_ready=0
if [ -f "$STOCK_CONF" ] && grep -q '^secure:notification_animation_style=' "$STOCK_CONF" 2>/dev/null; then
    _stock_backup_ready=1
else
    _stock_locked=0
    _stock_lock_ok=1
    if command -v acquire_file_lock >/dev/null 2>&1; then
        if acquire_file_lock "${STOCK_CONF}.lock" 30; then
            _stock_locked=1
        else
            _stock_lock_ok=0
        fi
    fi
    if [ "$_stock_lock_ok" -eq 1 ]; then
        if [ -f "$STOCK_CONF" ] && grep -q '^secure:notification_animation_style=' "$STOCK_CONF" 2>/dev/null; then
            _stock_backup_ready=1
        else
            STOCK_TMP="$MODDIR/stock_settings.conf.tmp.${_svc_pid}"
            rm -f "$STOCK_TMP" 2>/dev/null
            _stock_backup_ok=1
            if [ -f "$STOCK_CONF" ]; then
                if ! _copy_clean_conf "$STOCK_CONF" "$STOCK_TMP"; then
                    _stock_backup_ok=0
                fi
            else
                if ! { true > "$STOCK_TMP"; } 2>/dev/null; then
                    _stock_backup_ok=0
                fi
            fi

            if [ "$_stock_backup_ok" -eq 1 ]; then
                for entry in $SETTINGS_LIST; do
                    [ -z "$entry" ] && continue
                    ns="${entry%%:*}"
                    k="${entry#*:}"
                    _sg_rc=0
                    val=$(settings get "$ns" "$k" 2>/dev/null) || _sg_rc=$?
                    if [ "$_sg_rc" -ne 0 ]; then
                        # SettingsProvider failed/unavailable: never record a corrupt "null"
                        # that would later delete stock settings on uninstall; retry next boot.
                        _stock_backup_ok=0
                        break
                    fi
                    val=$(printf '%s' "$val" | tr -d '\r')
                    [ -z "$val" ] && val="null"
                    if ! printf '%s:%s=%s\n' "$ns" "$k" "$val" >> "$STOCK_TMP" 2>/dev/null; then
                        _stock_backup_ok=0
                        break
                    fi
                done
            fi

            if [ "$_stock_backup_ok" -eq 1 ]; then
                if ! _append_missing_gms_backups "$STOCK_TMP"; then
                    _stock_backup_ok=0
                fi
            fi

            if [ "$_stock_backup_ok" -eq 1 ]; then
                chmod 0600 "$STOCK_TMP" 2>/dev/null || true
                command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$STOCK_TMP"
                if mv -f "$STOCK_TMP" "$STOCK_CONF" 2>/dev/null; then
                    command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
                    _stock_backup_ready=1
                else
                    rm -f "$STOCK_TMP" 2>/dev/null
                fi
            else
                rm -f "$STOCK_TMP" 2>/dev/null
            fi
        fi
    fi
    [ "$_stock_locked" -eq 1 ] && release_file_lock "${STOCK_CONF}.lock"
fi

# Resolve ROM profile once via cheap getprop checks so CN-only PowerKeeper
# steps never spawn content/ART JVMs or wait loops on Global ROMs.
if [ -z "${ROM_REGION:-}" ] && command -v detect_rom_profile >/dev/null 2>&1; then
    detect_rom_profile
fi

# Capture both PowerKeeper userTable rows without blocking Direct Boot.
# Skip completely when the PowerKeeper backup is already complete or on Global
# ROMs (avoids redundant foreground content JVM + F2FS rewrites on every boot).
if [ "${ROM_REGION:-}" = "cn" ] && \
   command -v ensure_powerkeeper_backup >/dev/null 2>&1 && \
   ! _pk_backup_complete && \
   [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ]; then
    ensure_powerkeeper_backup "$STOCK_CONF" || true
fi

# Wake screen / Light up screen on notification and notification privacy settings
# Applied only once on initial module setup AFTER stock settings backup succeeded,
# preserving both original stock recovery on uninstall and later user tweaks.
if [ ! -f "$MODDIR/.defaults_applied" ] && [ "$_stock_backup_ready" -eq 1 ] && \
   [ -f "$STOCK_CONF" ] && grep -q '^secure:notification_animation_style=' "$STOCK_CONF" 2>/dev/null; then
    DEFAULTS_APPLIED=0
    settings put secure notification_animation_style screen_on 2>/dev/null && DEFAULTS_APPLIED=$((DEFAULTS_APPLIED + 1))
    settings put system wake_up_for_notification 1 2>/dev/null && DEFAULTS_APPLIED=$((DEFAULTS_APPLIED + 1))
    settings put secure lock_screen_wake_up_for_notification 1 2>/dev/null && DEFAULTS_APPLIED=$((DEFAULTS_APPLIED + 1))
    settings put system wakeup_for_keyguard_notification 1 2>/dev/null && DEFAULTS_APPLIED=$((DEFAULTS_APPLIED + 1))
    settings put secure full_screen_aod_notification 1 2>/dev/null && DEFAULTS_APPLIED=$((DEFAULTS_APPLIED + 1))

    # Show all notifications and their full contents on lock screen (No hidden content):
    settings put secure lock_screen_show_notifications 1 2>/dev/null && DEFAULTS_APPLIED=$((DEFAULTS_APPLIED + 1))
    settings put secure lock_screen_allow_private_notifications 1 2>/dev/null && DEFAULTS_APPLIED=$((DEFAULTS_APPLIED + 1))
    settings put system pref_key_enable_notification_body 1 2>/dev/null && DEFAULTS_APPLIED=$((DEFAULTS_APPLIED + 1))
    settings put secure lock_screen_show_only_unseen_notifications 0 2>/dev/null && DEFAULTS_APPLIED=$((DEFAULTS_APPLIED + 1))

    if [ "$DEFAULTS_APPLIED" -gt 0 ]; then
        if touch "$MODDIR/.defaults_applied" 2>/dev/null; then
            command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR/.defaults_applied" "$MODDIR"
        fi
    fi
fi

# ==============================================================================
# 2. Google Play Services (GMS) Surgical Exemption (Multi-User / Dual Apps)
# ==============================================================================
# Complete any missing GMS Doze or secondary-user (e.g. Dual Apps User 999)
# AppOps stock backups under lock before mutating GMS, and skip all disk I/O
# when every active GMS user is already backed up.
if [ -n "$GMS_UIDS" ] && [ "$_stock_backup_ready" -eq 1 ] && _gms_backups_missing; then
    _gms_locked=0
    _gms_lock_ok=1
    if command -v acquire_file_lock >/dev/null 2>&1; then
        if acquire_file_lock "${STOCK_CONF}.lock" 30; then
            _gms_locked=1
        else
            _gms_lock_ok=0
        fi
    fi
    if [ "$_gms_lock_ok" -eq 1 ] && _gms_backups_missing; then
        _gms_tmp="$MODDIR/stock_settings.conf.gms.${_svc_pid}"
        rm -f "$_gms_tmp" 2>/dev/null
        if _copy_clean_conf "$STOCK_CONF" "$_gms_tmp" && _append_missing_gms_backups "$_gms_tmp"; then
            if [ "${_GMS_ADDED:-0}" -eq 1 ]; then
                chmod 0600 "$_gms_tmp" 2>/dev/null || true
                command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$_gms_tmp"
                if mv -f "$_gms_tmp" "$STOCK_CONF" 2>/dev/null; then
                    command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
                else
                    rm -f "$_gms_tmp" 2>/dev/null
                fi
            else
                rm -f "$_gms_tmp" 2>/dev/null
            fi
        else
            rm -f "$_gms_tmp" 2>/dev/null
        fi
    fi
    [ "$_gms_locked" -eq 1 ] && release_file_lock "${STOCK_CONF}.lock"
fi

if [ -n "$GMS_UIDS" ]; then
    # Never mutate GMS Doze whitelist or AppOps until the stock backup succeeded
    # and the corresponding stock key is verified in stock_settings.conf.
    if [ "$_stock_backup_ready" -eq 1 ] && [ -f "$STOCK_CONF" ]; then
        if grep -Eq '^gms_user_whitelisted=(0|1)$' "$STOCK_CONF" 2>/dev/null; then
            cmd deviceidle whitelist +com.google.android.gms 2>/dev/null
            cmd deviceidle sys-whitelist +com.google.android.gms 2>/dev/null
        fi

        for _u in $GMS_USERS; do
            case "$_u" in ""|*[!0-9]*) continue ;; esac
            for _op in $GMS_APPOPS; do
                [ -z "$_op" ] && continue
                if [ "$_u" = "0" ]; then
                    grep -Eq "^gms_appop:${_op}=(allow|ignore|deny|foreground|default|ask|unknown)$" "$STOCK_CONF" 2>/dev/null || continue
                    cmd appops set com.google.android.gms "$_op" allow 2>/dev/null
                else
                    grep -Eq "^gms_appop:${_u}:${_op}=(allow|ignore|deny|foreground|default|ask|unknown)$" "$STOCK_CONF" 2>/dev/null || continue
                    cmd appops set --user "$_u" com.google.android.gms "$_op" allow 2>/dev/null
                fi
            done
        done
    fi

    for _gms_uid in $GMS_UIDS; do
        # 2nd argument to `cmd greezer thuid <uid> <fromWho>` is caller UID (1000 = system), not duration
        cmd greezer thuid "$_gms_uid" 1000 2>/dev/null
        cmd greezer unmonitor "$_gms_uid" 2>/dev/null

        # Unfreeze GMS cgroup freezer nodes across cgroup v1 and v2 hierarchies
        for fz in "/sys/fs/cgroup/apps/uid_${_gms_uid}/cgroup.freeze" \
                  "/sys/fs/cgroup/uid_${_gms_uid}/cgroup.freeze" \
                  "/sys/fs/cgroup/apps/uid_${_gms_uid}"/*/cgroup.freeze \
                  "/sys/fs/cgroup/uid_${_gms_uid}"/*/cgroup.freeze \
                  "/dev/freezer/apps/uid_${_gms_uid}/freezer.state"; do
            if [ -f "$fz" ]; then
                case "$fz" in
                    *freezer.state) echo "THAWED" > "$fz" 2>/dev/null ;;
                    *)              echo 0 > "$fz" 2>/dev/null ;;
                esac
            fi
        done
    done

    # ── Gap 1: GMS Socket Recovery ─────────────────────────────────────────────
    # Trigger GCM_RECONNECT broadcast to force immediate MCS socket establishment
    for _u in $GMS_USERS; do
        am broadcast --user "$_u" -a com.google.android.intent.action.GCM_RECONNECT \
            -p com.google.android.gms >/dev/null 2>&1 || true
    done
fi

# ==============================================================================
# 3. Disarm PowerKeeper GMS Firewall & DNS Blocker (China ROM Boot Apply)
# ==============================================================================
# PowerKeeper's GmsObserver creates iptables CHAIN_GMS_WALL to block all GMS
# TCP/DNS when Google servers are unreachable. On CN ROM, defaultState=true
# (IS_INTERNATIONAL_BUILD=false). Setting gms_control=false completely disarms
# the firewall chain, DNS blocker, wakelock revocation, and alarm suppression.
apply_pk_boot_disarm() {
    # PowerKeeper GMS firewall/DNS blocker only exists on China ROMs: never wait
    # or spawn ART content JVMs on Global ROMs (e.g. MIUI 14 Global).
    if [ -z "${ROM_REGION:-}" ] && command -v detect_rom_profile >/dev/null 2>&1; then
        detect_rom_profile
    fi
    [ "${ROM_REGION:-}" = "cn" ] || return 0

    _pk_boot="true"
    if [ -f "/data/system/fcm_pk_boot.conf" ]; then
        _v=$(tr -d '\000 \r\n' < "/data/system/fcm_pk_boot.conf" 2>/dev/null)
        [ "$_v" = "false" ] || [ "$_v" = "0" ] && _pk_boot="false"
    fi
    [ "$_pk_boot" = "true" ] || return 0
    command -v disarm_powerkeeper_gms >/dev/null 2>&1 || return 0

    # Strictly bounded, two-phase wait for Direct Boot CE unlock using only
    # cheap `getprop sys.user.0.ce_available` (zero ART `content` JVMs while
    # screen is locked; max ~300s total: 20 x 3s fast + 24 x 10s slow, then exit).
    _pk_fast_n="${XNF_PK_FAST_TRIES:-20}"
    _pk_fast_s="${XNF_PK_FAST_SLEEP:-3}"
    _pk_slow_n="${XNF_PK_SLOW_TRIES:-24}"
    _pk_slow_s="${XNF_PK_SLOW_SLEEP:-10}"
    _pk_ce_wait=0
    while [ "$_pk_ce_wait" -lt "$_pk_fast_n" ]; do
        [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ] && break
        [ "$_pk_fast_s" -gt 0 ] 2>/dev/null && sleep "$_pk_fast_s"
        _pk_ce_wait=$((_pk_ce_wait + 1))
    done
    if [ "$(getprop sys.user.0.ce_available 2>/dev/null)" != "true" ]; then
        _pk_ce_wait=0
        while [ "$_pk_ce_wait" -lt "$_pk_slow_n" ]; do
            [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ] && break
            [ "$_pk_slow_s" -gt 0 ] 2>/dev/null && sleep "$_pk_slow_s"
            _pk_ce_wait=$((_pk_ce_wait + 1))
        done
    fi
    # Final check after the last sleep so an unlock in the final window is not missed.
    if [ "$(getprop sys.user.0.ce_available 2>/dev/null)" != "true" ]; then
        return 0
    fi

    # Retries at +0s, +5s, and +15s (+10s after the +5s pass)
    # to prevent PowerKeeper's delayed startup on China ROM from overriding the
    # disarmed state. Uses the single shared implementation in common.sh and
    # requires a valid backup before mutating PowerKeeper.
    for _delay in ${XNF_PK_PASS_DELAYS:-0 5 10}; do
        [ "$_delay" -gt 0 ] 2>/dev/null && sleep "$_delay"
        disarm_powerkeeper_gms "$STOCK_CONF" require-backup || true
    done
}

# ==============================================================================
# 4. Notification Channel Permission Synchronization
# ==============================================================================
# In HyperOS China ROM, unconfigured 3rd-party app channels default to "Don't show"
# on keyguard and have sound/vibration silenced due to CN whitelist fallback.
# We delegate startup synchronization directly to the backend exec handler.
sync_notification_channels() {
    _sync_init="${XNF_SYNC_INIT_SLEEP:-5}"
    [ "$_sync_init" -gt 0 ] 2>/dev/null && sleep "$_sync_init"
    # Strictly bounded, two-phase wait for user 0 CE storage unlock (Direct Boot)
    # (zero background CPU; max ~300s: 20 x 2s = 40s fast + 26 x 10s = 260s slow).
    _ce_fast_n="${XNF_SYNC_FAST_TRIES:-20}"
    _ce_fast_s="${XNF_SYNC_FAST_SLEEP:-2}"
    _ce_slow_n="${XNF_SYNC_SLOW_TRIES:-26}"
    _ce_slow_s="${XNF_SYNC_SLOW_SLEEP:-10}"
    _ce_wait=0
    while [ "$_ce_wait" -lt "$_ce_fast_n" ]; do
        [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ] && break
        [ "$_ce_fast_s" -gt 0 ] 2>/dev/null && sleep "$_ce_fast_s"
        _ce_wait=$((_ce_wait + 1))
    done
    if [ "$(getprop sys.user.0.ce_available 2>/dev/null)" != "true" ]; then
        _ce_wait=0
        while [ "$_ce_wait" -lt "$_ce_slow_n" ]; do
            [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ] && break
            [ "$_ce_slow_s" -gt 0 ] 2>/dev/null && sleep "$_ce_slow_s"
            _ce_wait=$((_ce_wait + 1))
        done
    fi
    if [ "$(getprop sys.user.0.ce_available 2>/dev/null)" != "true" ]; then
        # User 0 CE storage is still locked (PIN not entered): skip boot_sync so
        # failed Direct Boot calls are never poisoned into fcm_synced_channels.txt.
        return 0
    fi
    if [ -n "${GMS_USERS:-}" ]; then
        for _u in $GMS_USERS; do
            am broadcast --user "$_u" -a com.google.android.intent.action.GCM_RECONNECT \
                -p com.google.android.gms >/dev/null 2>&1 || true
        done
    else
        am broadcast --user 0 -a com.google.android.intent.action.GCM_RECONNECT \
            -p com.google.android.gms >/dev/null 2>&1 || true
    fi
    if [ -f "$MODDIR/webroot/cgi-bin/exec" ]; then
        sh "$MODDIR/webroot/cgi-bin/exec" boot_sync >/dev/null 2>&1
    fi
}

# ==============================================================================
# 5. FCM Wake Filter Configuration & WebUI Permissions
# ==============================================================================
CONF_FILE="/data/system/fcm_wake.conf"
_chcon_bin=""
if command -v resolve_chcon >/dev/null 2>&1; then
    _chcon_bin="$(resolve_chcon)"
elif [ -x /system/bin/chcon ]; then
    _chcon_bin="/system/bin/chcon"
else
    _chcon_bin="$(command -v chcon 2>/dev/null || true)"
fi

_conf_locked=0
_conf_lock_ok=1
if command -v acquire_file_lock >/dev/null 2>&1; then
    if acquire_file_lock "${CONF_FILE}.lock" 30; then
        _conf_locked=1
    else
        _conf_lock_ok=0
    fi
fi
if [ "$_conf_lock_ok" -eq 1 ]; then
    if [ ! -f "$CONF_FILE" ]; then
        CONF_TMP="${CONF_FILE}.tmp.${_svc_pid}"
        if cat <<'EOF' > "$CONF_TMP" 2>/dev/null; then
# HyperOS FCM Dynamic Wake Filter Configuration
# Modes: MODE=ALL | MODE=WHITELIST | MODE=BLACKLIST
MODE=ALL
EOF
            chmod 0644 "$CONF_TMP" 2>/dev/null || true
            chown 1000:1000 "$CONF_TMP" 2>/dev/null || true
            [ -n "$_chcon_bin" ] && "$_chcon_bin" u:object_r:system_data_file:s0 "$CONF_TMP" 2>/dev/null || true
            command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$CONF_TMP"
            if mv -f "$CONF_TMP" "$CONF_FILE" 2>/dev/null; then
                command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$(dirname "$CONF_FILE")"
            else
                rm -f "$CONF_TMP" 2>/dev/null
            fi
        else
            rm -f "$CONF_TMP" 2>/dev/null
        fi
    else
        # Repair permissions/ownership/SELinux label only when mismatched so
        # unchanged boots do not trigger unnecessary FileObserver ATTRIB reloads.
        _cf_perm="$(stat -c '%a' "$CONF_FILE" 2>/dev/null | tr -cd '0-9')"
        [ "$_cf_perm" = "644" ] || chmod 0644 "$CONF_FILE" 2>/dev/null || true
        _cf_ug="$(stat -c '%u:%g' "$CONF_FILE" 2>/dev/null | tr -d ' \r\n')"
        [ "$_cf_ug" = "1000:1000" ] || chown 1000:1000 "$CONF_FILE" 2>/dev/null || true
        if [ -n "$_chcon_bin" ]; then
            _cf_ls="/system/bin/ls"
            [ -x "$_cf_ls" ] || _cf_ls="ls"
            _cf_ctx="$("$_cf_ls" -Z "$CONF_FILE" 2>/dev/null || true)"
            case "$_cf_ctx" in
                *:system_data_file:*) ;;
                *) "$_chcon_bin" u:object_r:system_data_file:s0 "$CONF_FILE" 2>/dev/null || true ;;
            esac
        fi
    fi
fi
[ "$_conf_locked" -eq 1 ] && release_file_lock "${CONF_FILE}.lock"

[ -f "$MODDIR/webroot/cgi-bin/exec" ] && chmod 0755 "$MODDIR/webroot/cgi-bin/exec" 2>/dev/null

# ==============================================================================
# 6. Per-App VoIP FullScreen Intent AppOps
# ==============================================================================
# There is deliberately no boot-time re-grant here.
#
# The FSI ops are granted once, when a package is added in the WebUI, and given
# back when it is removed. They are not re-applied on boot, for two reasons.
#
# They do not need it: on HyperOS 3 CN they are ordinary AppOps records in
# /data/system/appops.xml. Set to deny for a package, reboot, and they read deny
# still - measured on OS3.0.307.0.WNVCNXM.C11.
#
# And a boot pass cannot be made correct even if some platform did drop them. A
# reverted op and an op the user set by hand are the same value; nothing in
# AppOps says which happened. Any rule for re-granting therefore overwrites some
# deliberate choice - including the case where the user restores exactly the
# mode the module recorded. Better to leave the ops alone than to guess on every
# boot.
#
# If a ROM is found that really does drop them, this belongs back here with that
# device's evidence, and with a signal that distinguishes a reset from a user
# change rather than a heuristic over the mode.

# Run PowerKeeper boot disarm (CN ROM only) and channel sync asynchronously on boot completion
if [ "${ROM_REGION:-}" = "cn" ]; then
    apply_pk_boot_disarm </dev/null >/dev/null 2>&1 &
fi
sync_notification_channels </dev/null >/dev/null 2>&1 &

# Show how many apps may post notifications on the module card. Read only.
if command -v notif_scan >/dev/null 2>&1 && command -v notif_update_description >/dev/null 2>&1; then
    (
        _card_sleep="${XNF_CARD_SLEEP:-30}"
        [ "$_card_sleep" -gt 0 ] && sleep "$_card_sleep"
        notif_scan | notif_update_description "$MODDIR"
    ) </dev/null >/dev/null 2>&1 &
fi

