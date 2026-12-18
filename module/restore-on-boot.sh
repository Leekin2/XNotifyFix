#!/system/bin/sh
# One-shot stock-state restoration staged by uninstall.sh.

RESTORE_CONF="${RESTORE_CONF:-/data/adb/fcm_notification_fix_restore.conf}"
RESTORE_SOUND_BACKUP="${RESTORE_SOUND_BACKUP:-/data/adb/fcm_notification_fix_sound_backup.json}"
RESTORE_ATTEMPTS="${RESTORE_ATTEMPTS:-/data/adb/fcm_notification_fix_restore.attempts}"
RESTORE_SCRIPT="${RESTORE_SCRIPT:-/data/adb/service.d/fcm_notification_fix_restore.sh}"
MODULE_DIR="${MODULE_DIR:-/data/adb/modules/fcm_notification_fix}"
MODULE_UPDATE_DIR="${MODULE_UPDATE_DIR:-/data/adb/modules_update/fcm_notification_fix}"

cleanup_restore() {
    rm -f "$RESTORE_CONF" "$RESTORE_SOUND_BACKUP" "$RESTORE_ATTEMPTS" "$RESTORE_SCRIPT" 2>/dev/null || true
}

# Android `content` CLI prints Java exceptions to stderr and still exits 0.
# Self-contained copy of common.sh's content_op_ok because this script runs
# from /data/adb/service.d after the module directory has been removed.
_content_op_ok() {
    _coo_rc="${1:-1}"
    _coo_out="${2:-}"
    _coo_pat="${3:-}"
    [ "$_coo_rc" -eq 0 ] || return 1
    if [ -n "$_coo_out" ] && printf '%s\n' "$_coo_out" | LC_ALL=C grep -Eq '(IllegalStateException|SecurityException|UnsupportedOperationException|NullPointerException|RuntimeException|Could not find provider|Error while accessing provider|Unknown method|Exception|Error:)'; then
        return 1
    fi
    if [ -n "$_coo_pat" ]; then
        printf '%s\n' "$_coo_out" | LC_ALL=C grep -Eq "$_coo_pat" || return 1
    fi
    return 0
}

_boot_wait=0
_boot_max="${XNF_BOOT_WAIT_TRIES:-150}"
_boot_step="${XNF_BOOT_WAIT_SLEEP:-2}"
until [ "$(getprop sys.boot_completed)" = "1" ] || [ "$_boot_wait" -ge "$_boot_max" ]; do
    sleep "$_boot_step"
    _boot_wait=$((_boot_wait + 1))
done
[ "$(getprop sys.boot_completed)" = "1" ] || exit 0

# Allow SettingsProvider, PowerKeeper, and SystemUI statusbar provider to settle
_settle_sleep="${XNF_RESTORE_SETTLE_SLEEP:-3}"
[ "$_settle_sleep" -gt 0 ] && sleep "$_settle_sleep"
_svc_wait=0
_svc_max="${XNF_SVC_WAIT_TRIES:-10}"
while [ "$_svc_wait" -lt "$_svc_max" ]; do
    if pm path android >/dev/null 2>&1 && settings get global device_provisioned >/dev/null 2>&1; then
        break
    fi
    sleep "${XNF_SVC_WAIT_SLEEP:-1}"
    _svc_wait=$((_svc_wait + 1))
done

# A reinstall before reboot supersedes the pending uninstall restoration.
if { [ -d "$MODULE_DIR" ] && [ ! -f "$MODULE_DIR/remove" ]; } || [ -d "$MODULE_UPDATE_DIR" ]; then
    cleanup_restore
    exit 0
fi

# Strictly bounded, two-phase wait for user 0 CE storage unlock (Direct Boot)
# before attempting PowerKeeper, Unimportant Notifications, AppOps, or Settings
# restoration (zero background CPU; max 300s: 15 x 2s fast + 27 x 10s slow).
# If CE is still locked (PIN not entered), exit cleanly WITHOUT incrementing
# $RESTORE_ATTEMPTS so locked reboots never burn the 3-boot budget.
_ce_fast_n="${XNF_CE_FAST_TRIES:-15}"
_ce_fast_s="${XNF_CE_FAST_SLEEP:-2}"
_ce_slow_n="${XNF_CE_SLOW_TRIES:-27}"
_ce_slow_s="${XNF_CE_SLOW_SLEEP:-10}"
_ce_wait=0
while [ "$_ce_wait" -lt "$_ce_fast_n" ]; do
    [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ] && break
    sleep "$_ce_fast_s"
    _ce_wait=$((_ce_wait + 1))
done
if [ "$(getprop sys.user.0.ce_available 2>/dev/null)" != "true" ]; then
    _ce_wait=0
    while [ "$_ce_wait" -lt "$_ce_slow_n" ]; do
        [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ] && break
        sleep "$_ce_slow_s"
        _ce_wait=$((_ce_wait + 1))
    done
fi
if [ "$(getprop sys.user.0.ce_available 2>/dev/null)" != "true" ]; then
    exit 0
fi

XML="/data/user_de/0/com.android.systemui/shared_prefs/app_notification.xml"
if [ -f "$XML" ]; then
    restorecon -F "$XML" 2>/dev/null || true
fi
if [ -d "/data/user_de/0/com.android.systemui/shared_prefs" ]; then
    restorecon -R "/data/user_de/0/com.android.systemui/shared_prefs" 2>/dev/null || true
fi

GMS_APPOPS="
RUN_IN_BACKGROUND
RUN_ANY_IN_BACKGROUND
10008
WAKE_LOCK
"

# Dynamically resolve Google Play Services UID(s) across User 0 and Dual Apps
_active_users=$(pm list users 2>/dev/null | awk '
    BEGIN { seen["0"] = 1; print "0" }
    /UserInfo\{[0-9]+:/ {
        s = $0; sub(/.*UserInfo\{/, "", s); sub(/:.*/, "", s)
        if (s ~ /^[0-9]+$/ && !(s in seen)) { seen[s] = 1; print s }
    }
')
[ -z "$_active_users" ] && _active_users="0"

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
[ -z "$GMS_USERS" ] && GMS_USERS="0"

# Sanitize any F2FS NUL (\0) bytes in RESTORE_CONF before parsing keys
if [ -f "$RESTORE_CONF" ]; then
    _rc_raw_sz=$(wc -c < "$RESTORE_CONF" 2>/dev/null | tr -cd '0-9')
    _rc_clean_sz=$(tr -d '\000' < "$RESTORE_CONF" 2>/dev/null | wc -c | tr -cd '0-9')
    if [ "${_rc_raw_sz:-0}" -ne "${_rc_clean_sz:-0}" ]; then
        if tr -d '\000' < "$RESTORE_CONF" > "${RESTORE_CONF}.clean.$$" 2>/dev/null; then
            chmod 0600 "${RESTORE_CONF}.clean.$$" 2>/dev/null || true
            fsync "${RESTORE_CONF}.clean.$$" 2>/dev/null || sync 2>/dev/null || true
            mv -f "${RESTORE_CONF}.clean.$$" "$RESTORE_CONF" 2>/dev/null || rm -f "${RESTORE_CONF}.clean.$$" 2>/dev/null
        else
            rm -f "${RESTORE_CONF}.clean.$$" 2>/dev/null
        fi
    fi
fi

RESTORE_FAILED=0
_retry_sleep="${XNF_RETRY_SLEEP:-2}"

# Restore the Doze whitelist ONLY when the backup explicitly recorded
# gms_user_whitelisted=0. When the backup key is absent (e.g. module removed
# before first boot or deviceidle failed during backup), never strip stock GMS
# from the user whitelist.
if [ -f "$RESTORE_CONF" ] && grep -q '^gms_user_whitelisted=0$' "$RESTORE_CONF" 2>/dev/null; then
    cmd deviceidle whitelist -com.google.android.gms >/dev/null 2>&1 || RESTORE_FAILED=1
fi

# Restore GMS AppOps ONLY when gms_appop:* backup entries exist in RESTORE_CONF.
# Never reset stock GMS AppOps to "default" when no backup was ever captured.
if [ -f "$RESTORE_CONF" ] && grep -q '^gms_appop:' "$RESTORE_CONF" 2>/dev/null; then
    for _u in $GMS_USERS; do
        for op in $GMS_APPOPS; do
            [ -z "$op" ] && continue
            if [ "$_u" = "0" ]; then
                grep -q "^gms_appop:${op}=" "$RESTORE_CONF" 2>/dev/null || continue
                saved_mode=$(awk -F= -v key="gms_appop:$op" '
                    $1 == key { print substr($0, index($0, "=") + 1); exit }
                ' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
                case "$saved_mode" in
                    allow|ignore|deny|foreground|default) mode="$saved_mode" ;;
                    *) mode="default" ;;
                esac
                cmd appops set com.google.android.gms "$op" "$mode" >/dev/null 2>&1 || RESTORE_FAILED=1
            else
                saved_mode=$(awk -F= -v key="gms_appop:${_u}:${op}" '
                    $1 == key { print substr($0, index($0, "=") + 1); exit }
                ' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
                case "$saved_mode" in
                    allow|ignore|deny|foreground|default) mode="$saved_mode" ;;
                    *) mode="default" ;;
                esac
                cmd appops set --user "$_u" com.google.android.gms "$op" "$mode" >/dev/null 2>&1 || RESTORE_FAILED=1
            fi
        done
    done
fi

# Return GMS to stock freezer monitoring when first-boot service.sh had run.
if [ -f "$RESTORE_CONF" ] && grep -Eq '^(gms_appop:|gms_user_whitelisted=|secure:|system:|global:)' "$RESTORE_CONF" 2>/dev/null; then
    for _gms_uid in $GMS_UIDS; do
        cmd greezer monitor "$_gms_uid" 2>/dev/null || true
    done
fi

# Restore FSI AppOps for user packages staged by uninstall.sh (both explicit
# fsi_pkg: entries and any orphaned fsi_appop:<pkg>:<op> backup records so
# restoration works even when fcm_wake.conf was absent or corrupt at uninstall).
# This script runs standalone from /data/adb/service.d with no common.sh.
#
#   USE_FULL_SCREEN_INTENT             AOSP full-screen notification access
#   10020 OP_SHOW_WHEN_LOCKED          MIUI, App info > Other permissions
#   10021 OP_BACKGROUND_START_ACTIVITY MIUI, the op checkFullScreenIntent reads
#
# A missing or unrecognised record falls back to "default" - the mode an
# untouched op sits at - and never to "ignore", which actively denies the op.
FSI_APPOPS="USE_FULL_SCREEN_INTENT 10020 10021"

if [ -f "$RESTORE_CONF" ]; then
    _fsi_entries=$(LC_ALL=C awk '
        { gsub(/\r/, "") }
        /^fsi_pkg:/ {
            e = substr($0, 9)
            if (e ~ /^([0-9]+:)?[A-Za-z0-9][A-Za-z0-9._-]*$/ && !seen[e]++) print e
            next
        }
        /^fsi_appop:/ {
            k = $0
            sub(/=.*/, "", k)
            sub(/^fsi_appop:/, "", k)
            sub(/:[^:]+$/, "", k)
            if (k ~ /^([0-9]+:)?[A-Za-z0-9][A-Za-z0-9._-]*$/ && !seen[k]++) print k
        }
    ' "$RESTORE_CONF" 2>/dev/null)
    if [ -n "$_fsi_entries" ]; then
        for _entry in $_fsi_entries; do
            [ -z "$_entry" ] && continue
            _fsi_u="0"
            _pkg="$_entry"
            case "$_entry" in
                *:*)
                    _fsi_u="${_entry%%:*}"
                    _pkg="${_entry#*:}"
                    ;;
            esac
            case "$_fsi_u" in ""|*[!0-9]*) _fsi_u="0" ;; esac
            [ -z "$_pkg" ] && continue
            # Skip already-uninstalled packages so they never trigger false retry failures.
            if command -v pm >/dev/null 2>&1; then
                if [ "$_fsi_u" = "0" ]; then
                    pm path "$_pkg" >/dev/null 2>&1 || continue
                else
                    pm list packages --user "$_fsi_u" "$_pkg" 2>/dev/null | tr -d '\r' | grep -Fqx "package:${_pkg}" || continue
                fi
            fi
            _fsi_key_pkg="$_pkg"
            [ "$_fsi_u" != "0" ] && _fsi_key_pkg="${_fsi_u}:${_pkg}"
            for _op in $FSI_APPOPS; do
                _mode=$(awk -F= -v key="fsi_appop:${_fsi_key_pkg}:${_op}" '
                    $1 == key { print substr($0, index($0, "=") + 1); exit }
                ' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
                case "$_mode" in
                    allow|ignore|deny|foreground|default) ;;
                    *) _mode="default" ;;
                esac
                if [ "$_fsi_u" = "0" ]; then
                    cmd appops set "$_pkg" "$_op" "$_mode" >/dev/null 2>&1 || RESTORE_FAILED=1
                else
                    cmd appops set --user "$_fsi_u" "$_pkg" "$_op" "$_mode" >/dev/null 2>&1 || RESTORE_FAILED=1
                fi
            done
        done
    fi

    # Restore stock Xiaomi Unimportant Notifications state (global user_fold and
    # per-package foldImportance) recorded in $RESTORE_CONF. Any failure marks
    # RESTORE_FAILED=1 so the 3-boot budget retries instead of silently dropping
    # the backup while SystemUI's provider is still starting up.
    if grep -q '^unfold_user_fold=' "$RESTORE_CONF" 2>/dev/null; then
        _uf_val=$(awk -F= '$1 == "unfold_user_fold" { print substr($0, index($0, "=") + 1); exit }' "$RESTORE_CONF" 2>/dev/null | tr -d '\r\n')
        if [ -z "$_uf_val" ] || [ "$_uf_val" = "NULL" ] || [ "$_uf_val" = "null" ]; then
            settings delete global user_fold >/dev/null 2>&1 || RESTORE_FAILED=1
        else
            settings put global user_fold "$_uf_val" >/dev/null 2>&1 || RESTORE_FAILED=1
        fi
    fi

    _unfold_entries=$(LC_ALL=C awk -F= '
        index($1, "unfold_imp:") == 1 {
            p = substr($1, 12)
            v = substr($0, index($0, "=") + 1)
            gsub(/\r/, "", p)
            gsub(/\r/, "", v)
            if (p ~ /^[A-Za-z0-9][A-Za-z0-9._-]*$/) print p "=" v
        }
    ' "$RESTORE_CONF" 2>/dev/null)
    if [ -n "$_unfold_entries" ]; then
        _uf_try=0
        _uf_max="${XNF_UNFOLD_RETRIES:-5}"
        _uf_failed=0
        while [ "$_uf_try" -lt "$_uf_max" ]; do
            _uf_failed=0
            _uf_pending=""
            _uf_old_ifs="$IFS"
            IFS='
'
            for _uf_line in $_unfold_entries; do
                IFS="$_uf_old_ifs"
                [ -n "$_uf_line" ] || continue
                _upkg="${_uf_line%%=*}"
                _uval="${_uf_line#*=}"
                case "$_uval" in
                    -1|0|1) ;;
                    *) _uval="0" ;;
                esac
                _uf_rc=0
                _uf_out=$(content call --uri content://statusbar.notification --method setFoldImportance \
                    --extra package:s:"$_upkg" --extra foldImportance:i:"$_uval" 2>&1) || _uf_rc=$?
                if ! _content_op_ok "$_uf_rc" "$_uf_out" 'Result:'; then
                    _uf_failed=1
                    _uf_pending="${_uf_pending}${_uf_pending:+
}${_upkg}=${_uval}"
                fi
            done
            IFS="$_uf_old_ifs"
            [ "$_uf_failed" -eq 0 ] && break
            _unfold_entries="$_uf_pending"
            _uf_try=$((_uf_try + 1))
            [ "$_uf_try" -lt "$_uf_max" ] && [ "$_retry_sleep" -gt 0 ] && sleep "$_retry_sleep"
        done
        [ "$_uf_failed" -ne 0 ] && RESTORE_FAILED=1
    fi
fi

# Restore PowerKeeper gms_control and both userTable rows to stock ONLY when
# PowerKeeper keys were recorded in the backup. Validate combined output with
# _content_op_ok (catching exit-0 Java exceptions), retry up to 5x2s for slow
# PowerKeeper startup, and preserve any earlier RESTORE_FAILED flag.
if [ -f "$RESTORE_CONF" ] && grep -Eq '^powerkeeper_(gms_control|user:)' "$RESTORE_CONF" 2>/dev/null; then
    _pk_try=0
    _pk_max="${XNF_PK_RETRIES:-5}"
    _pk_failed=0
    while [ "$_pk_try" -lt "$_pk_max" ]; do
        _pk_failed=0
        if grep -q '^powerkeeper_gms_control=' "$RESTORE_CONF" 2>/dev/null; then
            pk_ctrl=$(awk -F= '$1 == "powerkeeper_gms_control" { print substr($0, index($0, "=") + 1); exit }' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
            [ -z "$pk_ctrl" ] && pk_ctrl="true"
            _pk_c_rc=0
            _pk_c_out=$(content call --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
              --method PUT_misc --arg gms_control --extra value:s:"$pk_ctrl" 2>&1) || _pk_c_rc=$?
            _content_op_ok "$_pk_c_rc" "$_pk_c_out" 'Result:' || _pk_failed=1
        fi

        for pk_pkg in com.google.android.gms com.android.vending; do
            pk_existed=$(awk -F= -v key="powerkeeper_user:${pk_pkg}:exists" \
              '$1 == key { print substr($0, index($0, "=") + 1); exit }' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
            if [ "$pk_existed" = "0" ]; then
                _pk_d_rc=0
                _pk_d_out=$(content delete --uri content://com.miui.powerkeeper.configure/userTable \
                  --where "pkgName='${pk_pkg}' AND userId=0" 2>&1) || _pk_d_rc=$?
                _content_op_ok "$_pk_d_rc" "$_pk_d_out" || _pk_failed=1
            elif [ "$pk_existed" = "1" ]; then
                pk_bg_control=$(awk -F= -v key="powerkeeper_user:${pk_pkg}:bg_control" \
                  '$1 == key { print substr($0, index($0, "=") + 1); exit }' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
                if [ -z "$pk_bg_control" ]; then
                    _pk_failed=1
                    continue
                fi
                pk_query_status=0
                pk_row=$(content query --uri content://com.miui.powerkeeper.configure/userTable \
                  --where "pkgName='${pk_pkg}' AND userId=0" 2>&1) || pk_query_status=$?
                if ! _content_op_ok "$pk_query_status" "$pk_row" '(Row:|No result found)'; then
                    _pk_failed=1
                    continue
                fi
                if [ "$pk_bg_control" = "NULL" ] || [ "$pk_bg_control" = "null" ]; then
                    pk_binding="bgControl:n:"
                else
                    pk_binding="bgControl:s:${pk_bg_control}"
                fi
                if printf '%s\n' "$pk_row" | grep -Fq "pkgName=${pk_pkg}"; then
                    _pk_u_rc=0
                    _pk_u_out=$(content update --uri content://com.miui.powerkeeper.configure/userTable \
                      --bind "$pk_binding" --where "pkgName='${pk_pkg}' AND userId=0" 2>&1) || _pk_u_rc=$?
                    _content_op_ok "$_pk_u_rc" "$_pk_u_out" || _pk_failed=1
                else
                    _pk_i_rc=0
                    _pk_i_out=$(content insert --uri content://com.miui.powerkeeper.configure/userTable \
                      --bind pkgName:s:"$pk_pkg" --bind userId:i:0 --bind "$pk_binding" 2>&1) || _pk_i_rc=$?
                    _content_op_ok "$_pk_i_rc" "$_pk_i_out" || _pk_failed=1
                fi
            fi
        done

        [ "$_pk_failed" -eq 0 ] && break
        _pk_try=$((_pk_try + 1))
        [ "$_pk_try" -lt "$_pk_max" ] && [ "$_retry_sleep" -gt 0 ] && sleep "$_retry_sleep"
    done
    [ "$_pk_failed" -ne 0 ] && RESTORE_FAILED=1
fi

# Restore Sound Anti-Mute settings if WebUI created a stock backup.
# Supports per-namespace *_sys / *_glob keys (matching cgi-bin/exec) while
# staying backward-compatible with legacy single-key backup files.
_restore_sound_key() {
    _rs_ns="$1"; _rs_key="$2"; _rs_val="$3"
    if [ -z "$_rs_val" ] || [ "$_rs_val" = "null" ] || [ "$_rs_val" = "NULL" ]; then
        settings delete "$_rs_ns" "$_rs_key" >/dev/null 2>&1 || RESTORE_FAILED=1
    else
        settings put "$_rs_ns" "$_rs_key" "$_rs_val" >/dev/null 2>&1 || RESTORE_FAILED=1
    fi
}
_sound_b_has() {
    grep -Fq "\"$1\":" "$RESTORE_SOUND_BACKUP" 2>/dev/null
}
_sound_b_val() {
    _sb_key="$1"
    _sb_primary="${2:-0}"
    if _sound_b_has "$_sb_key"; then
        sed -n "s/.*\"$_sb_key\":\"\([^\"]*\)\".*/\1/p" "$RESTORE_SOUND_BACKUP" 2>/dev/null | tr -d '\r'
        return 0
    fi
    # Legacy single-key backup fallback: restore only into the primary namespace
    # when neither split *_sys nor *_glob key exists, avoiding cross-namespace leaks.
    [ "$_sb_primary" = "1" ] || return 0
    case "$_sb_key" in
        *_sys)  _sb_leg="${_sb_key%_sys}" ;;
        *_glob) _sb_leg="${_sb_key%_glob}" ;;
        *)      return 0 ;;
    esac
    if ! _sound_b_has "${_sb_leg}_sys" && ! _sound_b_has "${_sb_leg}_glob" && _sound_b_has "$_sb_leg"; then
        sed -n "s/.*\"$_sb_leg\":\"\([^\"]*\)\".*/\1/p" "$RESTORE_SOUND_BACKUP" 2>/dev/null | tr -d '\r'
    fi
}
if [ -f "$RESTORE_SOUND_BACKUP" ]; then
    _restore_sound_key system random_note_mode_mute_time_interval_ms "$(_sound_b_val rnm_mute)"
    _restore_sound_key system random_note_mode_sequence_time_interval_ms "$(_sound_b_val rnm_seq_time)"
    _restore_sound_key system random_note_mode_sequence_sound_number "$(_sound_b_val rnm_seq_num)"
    _restore_sound_key system notification_cooldown_enabled "$(_sound_b_val cooldown_en_sys 1)"
    _restore_sound_key global notification_cooldown_enabled "$(_sound_b_val cooldown_en_glob 0)"
    _restore_sound_key system notification_cooldown_all "$(_sound_b_val cooldown_all_sys 1)"
    _restore_sound_key global notification_cooldown_all "$(_sound_b_val cooldown_all_glob 0)"
    _restore_sound_key system notification_cooldown_vibrate_unlocked "$(_sound_b_val cooldown_vib_sys 1)"
    _restore_sound_key global notification_cooldown_vibrate_unlocked "$(_sound_b_val cooldown_vib_glob 0)"
    _restore_sound_key global obtain_mute_when_off_body "$(_sound_b_val mute_off_body_glob 1)"
    _restore_sound_key system obtain_mute_when_off_body "$(_sound_b_val mute_off_body_sys 0)"
fi

# Restore stock lockscreen/AOD settings ONLY when backup records exist.
# Never destructively delete stock settings when no ^(secure|system|global):
# entries were captured (e.g. uninstall before first completed boot).
if [ -f "$RESTORE_CONF" ] && grep -Eq '^(secure|system|global):' "$RESTORE_CONF" 2>/dev/null; then
    while IFS= read -r line || [ -n "$line" ]; do
        line=$(printf '%s' "$line" | tr -d '\r')
        case "$line" in
            secure:*|system:*|global:*)
                ns_k="${line%%=*}"
                val="${line#*=}"
                ns="${ns_k%%:*}"
                k="${ns_k#*:}"
                if [ "$val" = "null" ] || [ -z "$val" ]; then
                    settings delete "$ns" "$k" 2>/dev/null || RESTORE_FAILED=1
                else
                    settings put "$ns" "$k" "$val" 2>/dev/null || RESTORE_FAILED=1
                fi
                ;;
        esac
    done < "$RESTORE_CONF"
fi

cmd notification cancel fcm_repatch 2>/dev/null || true
cmd notification cancel fcm_repatch 0 2>/dev/null || true
rm -f /data/system/fcm_stats.json /data/system/fcm_stats.json.tmp /data/system/fcm_stats.json.tmp.* /data/system/fcm_stats.json.*.tmp 2>/dev/null || true

if [ "$RESTORE_FAILED" -ne 0 ]; then
    _r_att=$(cat "$RESTORE_ATTEMPTS" 2>/dev/null | tr -cd '0-9')
    _r_att=$(( ${_r_att:-0} + 1 ))
    if [ "$_r_att" -lt 3 ]; then
        echo "$_r_att" > "$RESTORE_ATTEMPTS" 2>/dev/null || true
        exit 1
    fi
fi

cleanup_restore
exit 0
