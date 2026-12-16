#!/system/bin/sh
# One-shot stock-state restoration staged by uninstall.sh.

RESTORE_CONF="/data/adb/fcm_notification_fix_restore.conf"
RESTORE_SOUND_BACKUP="/data/adb/fcm_notification_fix_sound_backup.json"
RESTORE_ATTEMPTS="/data/adb/fcm_notification_fix_restore.attempts"
RESTORE_SCRIPT="/data/adb/service.d/fcm_notification_fix_restore.sh"
MODULE_DIR="/data/adb/modules/fcm_notification_fix"
MODULE_UPDATE_DIR="/data/adb/modules_update/fcm_notification_fix"

cleanup_restore() {
    rm -f "$RESTORE_CONF" "$RESTORE_SOUND_BACKUP" "$RESTORE_ATTEMPTS" "$RESTORE_SCRIPT" 2>/dev/null || true
}

_boot_wait=0
until [ "$(getprop sys.boot_completed)" = "1" ] || [ "$_boot_wait" -ge 150 ]; do
    sleep 2
    _boot_wait=$((_boot_wait + 1))
done
[ "$(getprop sys.boot_completed)" = "1" ] || exit 0

# Allow SettingsProvider, PowerKeeper, and SystemUI statusbar provider to settle
sleep 3
_svc_wait=0
while [ "$_svc_wait" -lt 10 ]; do
    if pm path android >/dev/null 2>&1 && settings get global device_provisioned >/dev/null 2>&1; then
        break
    fi
    sleep 1
    _svc_wait=$((_svc_wait + 1))
done

# A reinstall before reboot supersedes the pending uninstall restoration.
if { [ -d "$MODULE_DIR" ] && [ ! -f "$MODULE_DIR/remove" ]; } || [ -d "$MODULE_UPDATE_DIR" ]; then
    cleanup_restore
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

# Restore the Doze whitelist only when the package was not user-whitelisted
# before installation. A missing backup retains the previous default fallback.
GMS_WAS_WHITELISTED=0
if [ -f "$RESTORE_CONF" ] && grep -q "^gms_user_whitelisted=1" "$RESTORE_CONF" 2>/dev/null; then
    GMS_WAS_WHITELISTED=1
fi
if [ "$GMS_WAS_WHITELISTED" -eq 0 ]; then
    cmd deviceidle whitelist -com.google.android.gms 2>/dev/null || true
fi

# Restore all AppOps touched by the module. Unknown, invalid, or unavailable
# records are normalized to the operation's default rather than left allowed.
for _u in $GMS_USERS; do
    for op in $GMS_APPOPS; do
        [ -z "$op" ] && continue
        mode="default"
        if [ "$_u" = "0" ] && [ -f "$RESTORE_CONF" ]; then
            saved_mode=$(awk -F= -v key="gms_appop:$op" '
                $1 == key { print substr($0, index($0, "=") + 1); exit }
            ' "$RESTORE_CONF" 2>/dev/null)
            case "$saved_mode" in
                allow|ignore|deny|foreground|default) mode="$saved_mode" ;;
                unknown|"") mode="default" ;;
            esac
        fi
        if [ "$_u" = "0" ]; then
            cmd appops set com.google.android.gms "$op" "$mode" 2>/dev/null || true
        else
            cmd appops set --user "$_u" com.google.android.gms "$op" "$mode" 2>/dev/null || true
        fi
    done
done

# Return GMS to stock freezer monitoring.
for _gms_uid in $GMS_UIDS; do
    cmd greezer monitor "$_gms_uid" 2>/dev/null || true
done

# Restore FSI AppOps for user packages if staged by uninstall.sh. This script is
# copied to /data/adb/service.d and runs with no module directory to source from,
# so the op set and the record lookup are spelled out here; they must stay in
# step with FSI_APPOPS and saved_fsi_appop_mode in common.sh.
#
#   USE_FULL_SCREEN_INTENT             AOSP full-screen notification access
#   10020 OP_SHOW_WHEN_LOCKED          MIUI, App info > Other permissions
#   10021 OP_BACKGROUND_START_ACTIVITY MIUI, the op checkFullScreenIntent reads
#
# A missing or unrecognised record falls back to "default" - the mode an
# untouched op sits at - and never to "ignore", which actively denies the op.
FSI_APPOPS="USE_FULL_SCREEN_INTENT 10020 10021"

if [ -f "$RESTORE_CONF" ]; then
    grep "^fsi_pkg:" "$RESTORE_CONF" 2>/dev/null | cut -d: -f2- | tr -d '\r' | while read -r _entry; do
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
        _fsi_key_pkg="$_pkg"
        [ "$_fsi_u" != "0" ] && _fsi_key_pkg="${_fsi_u}:${_pkg}"
        for _op in $FSI_APPOPS; do
            _mode=$(awk -F= -v key="fsi_appop:${_fsi_key_pkg}:${_op}" '
                $1 == key { print substr($0, index($0, "=") + 1); exit }
            ' "$RESTORE_CONF" 2>/dev/null)
            case "$_mode" in
                allow|ignore|deny|foreground|default) ;;
                *) _mode="default" ;;
            esac
            if [ "$_fsi_u" = "0" ]; then
                cmd appops set "$_pkg" "$_op" "$_mode" 2>/dev/null || true
            else
                cmd appops set --user "$_fsi_u" "$_pkg" "$_op" "$_mode" 2>/dev/null || true
            fi
        done
    done

    # Restore stock HyperOS notification folding for any UNFOLD_PKG entries staged by uninstall.sh
    grep "^unfold_pkg:" "$RESTORE_CONF" 2>/dev/null | cut -d: -f2- | tr -d '\r' | while read -r _upkg; do
        [ -z "$_upkg" ] && continue
        content call --uri content://statusbar.notification --method setFold \
            --extra package:s:"$_upkg" --extra canFold:b:true >/dev/null 2>&1 || true
    done
fi

# Restore PowerKeeper gms_control and both userTable rows to stock ONLY when
# PowerKeeper keys were recorded in the backup. Retry up to 5x2s for slow
# PowerKeeper provider startup; cap boot-level retries at 3 so missing/debloated
# PowerKeeper never traps this script in an infinite boot loop.
RESTORE_FAILED=0
if [ -f "$RESTORE_CONF" ] && grep -Eq '^powerkeeper_(gms_control|user:)' "$RESTORE_CONF" 2>/dev/null; then
    _pk_try=0
    while [ "$_pk_try" -lt 5 ]; do
        RESTORE_FAILED=0
        if grep -q '^powerkeeper_gms_control=' "$RESTORE_CONF" 2>/dev/null; then
            pk_ctrl=$(awk -F= '$1 == "powerkeeper_gms_control" { print substr($0, index($0, "=") + 1); exit }' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
            [ -z "$pk_ctrl" ] && pk_ctrl="true"
            content call --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
              --method PUT_misc --arg gms_control --extra value:s:"$pk_ctrl" >/dev/null 2>&1 || RESTORE_FAILED=1
        fi

        for pk_pkg in com.google.android.gms com.android.vending; do
            pk_existed=$(awk -F= -v key="powerkeeper_user:${pk_pkg}:exists" \
              '$1 == key { print substr($0, index($0, "=") + 1); exit }' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
            if [ "$pk_existed" = "0" ]; then
                content delete --uri content://com.miui.powerkeeper.configure/userTable \
                  --where "pkgName='${pk_pkg}' AND userId=0" >/dev/null 2>&1 || RESTORE_FAILED=1
            elif [ "$pk_existed" = "1" ]; then
                pk_bg_control=$(awk -F= -v key="powerkeeper_user:${pk_pkg}:bg_control" \
                  '$1 == key { print substr($0, index($0, "=") + 1); exit }' "$RESTORE_CONF" 2>/dev/null | tr -d '\r')
                if [ -z "$pk_bg_control" ]; then
                    RESTORE_FAILED=1
                    continue
                fi
                pk_row=$(content query --uri content://com.miui.powerkeeper.configure/userTable \
                  --where "pkgName='${pk_pkg}' AND userId=0" 2>/dev/null)
                pk_query_status=$?
                if [ "$pk_query_status" -ne 0 ] || [ -z "$pk_row" ]; then
                    RESTORE_FAILED=1
                    continue
                fi
                if [ "$pk_bg_control" = "NULL" ] || [ "$pk_bg_control" = "null" ]; then
                    pk_binding="bgControl:n:"
                else
                    pk_binding="bgControl:s:${pk_bg_control}"
                fi
                if printf '%s\n' "$pk_row" | grep -Fq "pkgName=${pk_pkg}"; then
                    content update --uri content://com.miui.powerkeeper.configure/userTable \
                      --bind "$pk_binding" --where "pkgName='${pk_pkg}' AND userId=0" >/dev/null 2>&1 || RESTORE_FAILED=1
                else
                    content insert --uri content://com.miui.powerkeeper.configure/userTable \
                      --bind pkgName:s:"$pk_pkg" --bind userId:i:0 --bind "$pk_binding" >/dev/null 2>&1 || RESTORE_FAILED=1
                fi
            fi
        done

        [ "$RESTORE_FAILED" -eq 0 ] && break
        sleep 2
        _pk_try=$((_pk_try + 1))
    done
fi

# Restore Sound Anti-Mute settings if WebUI created a stock backup.
_restore_sound_key() {
    _rs_ns="$1"; _rs_key="$2"; _rs_val="$3"
    if [ -z "$_rs_val" ] || [ "$_rs_val" = "null" ]; then
        settings delete "$_rs_ns" "$_rs_key" 2>/dev/null || true
    else
        settings put "$_rs_ns" "$_rs_key" "$_rs_val" 2>/dev/null || true
    fi
}
_sound_b_val() {
    sed -n "s/.*\"$1\":\"\([^\"]*\)\".*/\1/p" "$RESTORE_SOUND_BACKUP" 2>/dev/null | tr -d '\r'
}
if [ -f "$RESTORE_SOUND_BACKUP" ]; then
    _restore_sound_key system random_note_mode_mute_time_interval_ms "$(_sound_b_val rnm_mute)"
    _restore_sound_key system random_note_mode_sequence_time_interval_ms "$(_sound_b_val rnm_seq_time)"
    _restore_sound_key system random_note_mode_sequence_sound_number "$(_sound_b_val rnm_seq_num)"
    _restore_sound_key system notification_cooldown_enabled "$(_sound_b_val cooldown_en)"
    _restore_sound_key global notification_cooldown_enabled "$(_sound_b_val cooldown_en)"
    _restore_sound_key system notification_cooldown_all "$(_sound_b_val cooldown_all)"
    _restore_sound_key global notification_cooldown_all "$(_sound_b_val cooldown_all)"
    _restore_sound_key system notification_cooldown_vibrate_unlocked "$(_sound_b_val cooldown_vib)"
    _restore_sound_key global notification_cooldown_vibrate_unlocked "$(_sound_b_val cooldown_vib)"
    _restore_sound_key global obtain_mute_when_off_body "$(_sound_b_val mute_off_body)"
    _restore_sound_key system obtain_mute_when_off_body "$(_sound_b_val mute_off_body)"
fi

if [ -f "$RESTORE_CONF" ]; then
    while IFS= read -r line || [ -n "$line" ]; do
        line=$(printf '%s' "$line" | tr -d '\r')
        case "$line" in
            secure:*|system:*|global:*)
                ns_k="${line%%=*}"
                val="${line#*=}"
                ns="${ns_k%%:*}"
                k="${ns_k#*:}"
                if [ "$val" = "null" ] || [ -z "$val" ]; then
                    settings delete "$ns" "$k" 2>/dev/null || true
                else
                    settings put "$ns" "$k" "$val" 2>/dev/null || true
                fi
                ;;
        esac
    done < "$RESTORE_CONF"
else
    settings delete secure notification_animation_style 2>/dev/null || true
    settings delete system wake_up_for_notification 2>/dev/null || true
    settings delete secure lock_screen_wake_up_for_notification 2>/dev/null || true
    settings delete system wakeup_for_keyguard_notification 2>/dev/null || true
    settings delete secure full_screen_aod_notification 2>/dev/null || true
    settings delete secure lock_screen_show_notifications 2>/dev/null || true
    settings delete secure lock_screen_allow_private_notifications 2>/dev/null || true
    settings delete system pref_key_enable_notification_body 2>/dev/null || true
    settings delete secure lock_screen_show_only_unseen_notifications 2>/dev/null || true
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
