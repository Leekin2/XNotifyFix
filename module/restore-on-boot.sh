#!/system/bin/sh
# One-shot stock-state restoration staged by uninstall.sh.

RESTORE_CONF="${RESTORE_CONF:-/data/adb/fcm_notification_fix_restore.conf}"
RESTORE_SOUND_BACKUP="${RESTORE_SOUND_BACKUP:-/data/adb/fcm_notification_fix_sound_backup.json}"
RESTORE_ATTEMPTS="${RESTORE_ATTEMPTS:-/data/adb/fcm_notification_fix_restore.attempts}"
RESTORE_SCRIPT="${RESTORE_SCRIPT:-/data/adb/service.d/fcm_notification_fix_restore.sh}"
MODULE_DIR="${MODULE_DIR:-/data/adb/modules/fcm_notification_fix}"
MODULE_UPDATE_DIR="${MODULE_UPDATE_DIR:-/data/adb/modules_update/fcm_notification_fix}"

_rob_sync() {
    if command -v fsync >/dev/null 2>&1; then
        for _rs_p in "$@"; do
            [ -e "$_rs_p" ] && fsync "$_rs_p" 2>/dev/null || true
        done
    elif command -v sync >/dev/null 2>&1; then
        sync 2>/dev/null || true
    fi
}

cleanup_restore() {
    rm -f "$RESTORE_CONF" "${RESTORE_CONF}".clean.* "${RESTORE_CONF}".tmp.* \
          "$RESTORE_SOUND_BACKUP" "${RESTORE_SOUND_BACKUP}".clean.* "${RESTORE_SOUND_BACKUP}".tmp.* \
          "$RESTORE_ATTEMPTS" "${RESTORE_ATTEMPTS}".tmp.* \
          "$RESTORE_SCRIPT" "${RESTORE_SCRIPT}".tmp.* 2>/dev/null || true
    _rob_sync "$(dirname "$RESTORE_CONF")" "$(dirname "$RESTORE_SOUND_BACKUP")" "$(dirname "$RESTORE_ATTEMPTS")" "$(dirname "$RESTORE_SCRIPT")"
}

_check_reinstalled() {
    if { [ -d "$MODULE_DIR" ] && [ ! -f "$MODULE_DIR/remove" ]; } || [ -d "$MODULE_UPDATE_DIR" ]; then
        cleanup_restore
        exit 0
    fi
}

_pm_binder_ok() {
    command -v pm >/dev/null 2>&1 && pm path android >/dev/null 2>&1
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
_check_reinstalled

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
    exit 0
fi

# Re-check after the up-to-300s CE wait in case the module was reinstalled
# while Direct Boot was locked.
_check_reinstalled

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
_pm_healthy=0
_pm_binder_ok && _pm_healthy=1

_gms_installed=0
if [ -n "$GMS_UIDS" ]; then
    _gms_installed=1
elif [ "$_pm_healthy" -eq 1 ]; then
    if pm path com.google.android.gms >/dev/null 2>&1; then
        _gms_installed=1
        [ -z "$GMS_USERS" ] && GMS_USERS="0"
    fi
fi

# Sanitize any F2FS NUL (\0) bytes in RESTORE_CONF before parsing keys
if [ -f "$RESTORE_CONF" ] && [ -r "$RESTORE_CONF" ]; then
    _rc_raw_sz=$(wc -c < "$RESTORE_CONF" 2>/dev/null | tr -cd '0-9')
    _rc_clean_sz=$(tr -d '\000' < "$RESTORE_CONF" 2>/dev/null | wc -c | tr -cd '0-9')
    if [ "${_rc_raw_sz:-0}" -ne "${_rc_clean_sz:-0}" ]; then
        _rc_clean_tmp="${RESTORE_CONF}.clean.$$"
        if tr -d '\000' < "$RESTORE_CONF" > "$_rc_clean_tmp" 2>/dev/null; then
            chmod 0600 "$_rc_clean_tmp" 2>/dev/null || true
            _rob_sync "$_rc_clean_tmp"
            if mv -f "$_rc_clean_tmp" "$RESTORE_CONF" 2>/dev/null; then
                _rob_sync "$(dirname "$RESTORE_CONF")"
            else
                rm -f "$_rc_clean_tmp" 2>/dev/null || true
            fi
        else
            rm -f "$_rc_clean_tmp" 2>/dev/null || true
        fi
    fi
fi

RESTORE_FAILED=0
_retry_sleep="${XNF_RETRY_SLEEP:-2}"

# Restore the Doze whitelist ONLY when GMS is installed and the backup explicitly
# recorded gms_user_whitelisted=0. When GMS is uninstalled (e.g. Google Basic
# Services disabled on CN ROM), skip cleanly instead of triggering false 3-boot
# retries; when pm binder itself is unhealthy, mark RESTORE_FAILED=1 to retry.
if [ -f "$RESTORE_CONF" ] && grep -q '^gms_user_whitelisted=0$' "$RESTORE_CONF" 2>/dev/null; then
    if [ "$_gms_installed" -eq 1 ]; then
        cmd deviceidle whitelist -com.google.android.gms >/dev/null 2>&1 || RESTORE_FAILED=1
    elif [ "$_pm_healthy" -eq 0 ]; then
        RESTORE_FAILED=1
    fi
fi

# Restore GMS AppOps ONLY when GMS is installed and matching per-user backup
# entries exist in RESTORE_CONF (User 0: gms_appop:<op>; secondary users such
# as Dual Apps User 999: gms_appop:<uid>:<op>). Never overwrite unbacked-up
# secondary-user GMS ops with "default".
if [ -f "$RESTORE_CONF" ] && grep -q '^gms_appop:' "$RESTORE_CONF" 2>/dev/null; then
    if [ "$_gms_installed" -eq 1 ]; then
        for _u in $GMS_USERS; do
            case "$_u" in ""|*[!0-9]*) continue ;; esac
            for op in $GMS_APPOPS; do
                [ -z "$op" ] && continue
                if [ "$_u" = "0" ]; then
                    grep -q "^gms_appop:${op}=" "$RESTORE_CONF" 2>/dev/null || continue
                    saved_mode=$(awk -F= -v key="gms_appop:$op" '
                        $1 == key { print substr($0, index($0, "=") + 1); exit }
                    ' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
                    case "$saved_mode" in
                        allow|ignore|deny|foreground|default|ask) mode="$saved_mode" ;;
                        *) mode="default" ;;
                    esac
                    cmd appops set com.google.android.gms "$op" "$mode" >/dev/null 2>&1 || RESTORE_FAILED=1
                else
                    grep -q "^gms_appop:${_u}:${op}=" "$RESTORE_CONF" 2>/dev/null || continue
                    saved_mode=$(awk -F= -v key="gms_appop:${_u}:${op}" '
                        $1 == key { print substr($0, index($0, "=") + 1); exit }
                    ' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
                    case "$saved_mode" in
                        allow|ignore|deny|foreground|default|ask) mode="$saved_mode" ;;
                        *) mode="default" ;;
                    esac
                    cmd appops set --user "$_u" com.google.android.gms "$op" "$mode" >/dev/null 2>&1 || RESTORE_FAILED=1
                fi
            done
        done
    elif [ "$_pm_healthy" -eq 0 ]; then
        RESTORE_FAILED=1
    fi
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
        _fsi_pm_ok=0
        _pm_binder_ok && _fsi_pm_ok=1
        while IFS= read -r _entry; do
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
            # Skip already-uninstalled packages ONLY when `pm path android`
            # confirms PackageManager binder is healthy (never silently drop
            # packages on a transient pm binder failure).
            if [ "$_fsi_pm_ok" -eq 1 ]; then
                if [ "$_fsi_u" = "0" ]; then
                    pm path "$_pkg" >/dev/null 2>&1 || continue
                else
                    _fsi_u_rc=0
                    _fsi_u_out=$(pm list packages --user "$_fsi_u" "$_pkg" 2>/dev/null) || _fsi_u_rc=$?
                    if [ "$_fsi_u_rc" -eq 0 ]; then
                        printf '%s\n' "$_fsi_u_out" | tr -d '\r' | grep -Fqx "package:${_pkg}" || continue
                    elif ! printf '%s\n' "$_active_users" | grep -Fqx "$_fsi_u"; then
                        continue
                    fi
                fi
            fi
            _fsi_key_pkg="$_pkg"
            [ "$_fsi_u" != "0" ] && _fsi_key_pkg="${_fsi_u}:${_pkg}"
            for _op in $FSI_APPOPS; do
                _mode=$(awk -F= -v key="fsi_appop:${_fsi_key_pkg}:${_op}" '
                    $1 == key { print substr($0, index($0, "=") + 1); exit }
                ' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
                case "$_mode" in
                    allow|ignore|deny|foreground|default|ask) ;;
                    *) _mode="default" ;;
                esac
                if [ "$_fsi_u" = "0" ]; then
                    cmd appops set "$_pkg" "$_op" "$_mode" >/dev/null 2>&1 || RESTORE_FAILED=1
                else
                    cmd appops set --user "$_fsi_u" "$_pkg" "$_op" "$_mode" >/dev/null 2>&1 || RESTORE_FAILED=1
                fi
            done
        done <<EOF
$_fsi_entries
EOF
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
            if (p ~ /^[A-Za-z0-9][A-Za-z0-9._-]*$/ && !seen[p]++) {
                if (v != "-1" && v != "0" && v != "1") v = "0"
                print p "=" v
            }
        }
    ' "$RESTORE_CONF" 2>/dev/null)
    if [ -n "$_unfold_entries" ]; then
        _uf_pm_ok=0
        _pm_binder_ok && _uf_pm_ok=1
        _uf_try=0
        _uf_max="${XNF_UNFOLD_RETRIES:-5}"
        _uf_failed=0
        while [ "$_uf_try" -lt "$_uf_max" ]; do
            _uf_failed=0
            _uf_pending=""
            while IFS= read -r _uf_line; do
                [ -n "$_uf_line" ] || continue
                _upkg="${_uf_line%%=*}"
                _uval="${_uf_line#*=}"
                case "$_uval" in
                    -1|0|1) ;;
                    *) _uval="0" ;;
                esac
                # Skip uninstalled packages when pm binder is healthy so they
                # never trigger 5x2s retries or false 3-boot RESTORE_FAILED=1.
                if [ "$_uf_pm_ok" -eq 1 ]; then
                    pm path "$_upkg" >/dev/null 2>&1 || continue
                fi
                _uf_rc=0
                _uf_out=$(content call --uri content://statusbar.notification --method setFoldImportance \
                    --extra package:s:"$_upkg" --extra foldImportance:i:"$_uval" 2>&1) || _uf_rc=$?
                if ! _content_op_ok "$_uf_rc" "$_uf_out" 'Result:'; then
                    _uf_failed=1
                    _uf_pending="${_uf_pending}${_uf_pending:+
}${_upkg}=${_uval}"
                fi
            done <<EOF
$_unfold_entries
EOF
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
    # Rows of further users (Dual Apps 999) are recorded with their user id.
    _pk_rows="com.google.android.gms com.android.vending $(tr -d '\000\r' < "$RESTORE_CONF" 2>/dev/null |
        sed -n 's/^powerkeeper_user:\([0-9][0-9]*:[A-Za-z0-9._]*\):exists=.*/\1/p' | tr '\n' ' ')"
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

        for pk_row_id in $_pk_rows; do
            pk_pkg="${pk_row_id#*:}"
            pk_uid=0
            [ "$pk_pkg" = "$pk_row_id" ] || pk_uid="${pk_row_id%%:*}"
            pk_existed=$(awk -F= -v key="powerkeeper_user:${pk_row_id}:exists" \
              '$1 == key { print substr($0, index($0, "=") + 1); exit }' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
            if [ "$pk_existed" = "0" ]; then
                _pk_d_rc=0
                _pk_d_out=$(content delete --uri content://com.miui.powerkeeper.configure/userTable \
                  --where "pkgName='${pk_pkg}' AND userId=${pk_uid}" 2>&1) || _pk_d_rc=$?
                _content_op_ok "$_pk_d_rc" "$_pk_d_out" || _pk_failed=1
            elif [ "$pk_existed" = "1" ]; then
                pk_bg_control=$(awk -F= -v key="powerkeeper_user:${pk_row_id}:bg_control" \
                  '$1 == key { print substr($0, index($0, "=") + 1); exit }' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
                if [ -z "$pk_bg_control" ]; then
                    _pk_failed=1
                    continue
                fi
                pk_query_status=0
                pk_row=$(content query --uri content://com.miui.powerkeeper.configure/userTable \
                  --where "pkgName='${pk_pkg}' AND userId=${pk_uid}" 2>&1) || pk_query_status=$?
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
                      --bind "$pk_binding" --where "pkgName='${pk_pkg}' AND userId=${pk_uid}" 2>&1) || _pk_u_rc=$?
                    _content_op_ok "$_pk_u_rc" "$_pk_u_out" || _pk_failed=1
                elif [ "$pk_uid" = 0 ]; then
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
# Sanitize any F2FS NUL (\0) bytes in RESTORE_SOUND_BACKUP before parsing, and
# restore sound keys ONLY when the file is non-empty and contains at least one
# recognized backup key (never delete all 11 stock sound settings on a 0-byte or
# NUL-corrupted backup file).
if [ -f "$RESTORE_SOUND_BACKUP" ] && [ -r "$RESTORE_SOUND_BACKUP" ]; then
    _sb_raw_sz=$(wc -c < "$RESTORE_SOUND_BACKUP" 2>/dev/null | tr -cd '0-9')
    _sb_clean_sz=$(tr -d '\000' < "$RESTORE_SOUND_BACKUP" 2>/dev/null | wc -c | tr -cd '0-9')
    if [ "${_sb_raw_sz:-0}" -ne "${_sb_clean_sz:-0}" ]; then
        _sb_clean_tmp="${RESTORE_SOUND_BACKUP}.clean.$$"
        if tr -d '\000' < "$RESTORE_SOUND_BACKUP" > "$_sb_clean_tmp" 2>/dev/null; then
            chmod 0600 "$_sb_clean_tmp" 2>/dev/null || true
            _rob_sync "$_sb_clean_tmp"
            if mv -f "$_sb_clean_tmp" "$RESTORE_SOUND_BACKUP" 2>/dev/null; then
                _rob_sync "$(dirname "$RESTORE_SOUND_BACKUP")"
            else
                rm -f "$_sb_clean_tmp" 2>/dev/null || true
            fi
        else
            rm -f "$_sb_clean_tmp" 2>/dev/null || true
        fi
    fi
fi

_sound_b_has() {
    tr -d '\000\r' < "$RESTORE_SOUND_BACKUP" 2>/dev/null | grep -Fq "\"$1\":"
}
_sound_b_val() {
    _sb_key="$1"
    _sb_primary="${2:-0}"
    if _sound_b_has "$_sb_key"; then
        tr -d '\000\r' < "$RESTORE_SOUND_BACKUP" 2>/dev/null | sed -n "s/.*\"$_sb_key\":\"\([^\"]*\)\".*/\1/p"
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
        tr -d '\000\r' < "$RESTORE_SOUND_BACKUP" 2>/dev/null | sed -n "s/.*\"$_sb_leg\":\"\([^\"]*\)\".*/\1/p"
    fi
}
if [ -s "$RESTORE_SOUND_BACKUP" ] && \
   tr -d '\000\r' < "$RESTORE_SOUND_BACKUP" 2>/dev/null | LC_ALL=C grep -Eq '"(rnm_mute|rnm_seq_time|rnm_seq_num|cooldown_en|cooldown_en_sys|cooldown_en_glob|cooldown_all|cooldown_all_sys|cooldown_all_glob|cooldown_vib|cooldown_vib_sys|cooldown_vib_glob|mute_off_body|mute_off_body_sys|mute_off_body_glob)"[[:space:]]*:'; then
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
# `settings` hands its stdin to system_server, and SELinux denies system_server
# files below /data/adb: without </dev/null every call in this loop fails.
if [ -f "$RESTORE_CONF" ] && grep -Eq '^(secure|system|global):[^=]+=' "$RESTORE_CONF" 2>/dev/null; then
    while IFS= read -r line || [ -n "$line" ]; do
        line=$(printf '%s' "$line" | tr -d '\000\r')
        case "$line" in
            secure:*=*|system:*=*|global:*=*)
                ns_k="${line%%=*}"
                val="${line#*=}"
                ns="${ns_k%%:*}"
                k="${ns_k#*:}"
                [ -n "$k" ] || continue
                if [ -z "$val" ] || [ "$val" = "null" ] || [ "$val" = "NULL" ]; then
                    settings delete "$ns" "$k" </dev/null >/dev/null 2>&1 || RESTORE_FAILED=1
                else
                    settings put "$ns" "$k" "$val" </dev/null >/dev/null 2>&1 || RESTORE_FAILED=1
                fi
                ;;
        esac
    done < "$RESTORE_CONF"
fi

# App pre-launch property, recorded when the WebUI switch first changed it.
if [ -f "$RESTORE_CONF" ] && grep -q '^prop:persist\.sys\.miui\.prestart=' "$RESTORE_CONF" 2>/dev/null; then
    setprop persist.sys.miui.prestart \
        "$(sed -n 's/^prop:persist\.sys\.miui\.prestart=//p' "$RESTORE_CONF" 2>/dev/null | head -n1 | tr -d '\r')" \
        >/dev/null 2>&1 || RESTORE_FAILED=1
fi

cmd notification cancel fcm_repatch 2>/dev/null || true
cmd notification cancel fcm_repatch 0 2>/dev/null || true
rm -f /data/system/fcm_stats.json /data/system/fcm_stats.json.tmp /data/system/fcm_stats.json.tmp.* /data/system/fcm_stats.json.*.tmp 2>/dev/null || true

if [ "$RESTORE_FAILED" -ne 0 ]; then
    _r_att=$(tr -cd '0-9' < "$RESTORE_ATTEMPTS" 2>/dev/null || true)
    _r_att=$(( ${_r_att:-0} + 1 ))
    if [ "$_r_att" -lt 3 ]; then
        _r_att_tmp="${RESTORE_ATTEMPTS}.tmp.$$"
        if printf '%s\n' "$_r_att" > "$_r_att_tmp" 2>/dev/null; then
            chmod 0600 "$_r_att_tmp" 2>/dev/null || true
            _rob_sync "$_r_att_tmp"
            if mv -f "$_r_att_tmp" "$RESTORE_ATTEMPTS" 2>/dev/null; then
                _rob_sync "$(dirname "$RESTORE_ATTEMPTS")"
                exit 1
            fi
        fi
        rm -f "$_r_att_tmp" 2>/dev/null || true
        # If persisting the attempt counter failed (e.g. ENOSPC), avoid an
        # infinite boot-retry loop and fall through to cleanup_restore.
    fi
fi

cleanup_restore
exit 0
