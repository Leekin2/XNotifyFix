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
    rm -f "$MODDIR/boot_attempts" "$MODDIR/.delegated_metamodule" 2>/dev/null
    command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
  else
    exit 0
  fi
else
  # Boot reached the home screen: clear the boot-loop guard counter (post-fs-data.sh)
  # and transient delegation marker (keeping any sticky .metamodule_bypass intact).
  rm -f "$MODDIR/boot_attempts" "$MODDIR/.delegated_metamodule" 2>/dev/null
  command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
fi

# Wait briefly for PackageManager & SettingsProvider binder readiness (bounded at 10s)
_svc_wait=0
while [ "$_svc_wait" -lt 10 ]; do
  if pm path android >/dev/null 2>&1 && settings get global device_provisioned >/dev/null 2>&1; then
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
    _live_srv=patched; is_stock_jar /system/framework/services.jar && _live_srv=STOCK
    _live_mi=patched; [ -n "$_live_miui" ] && is_stock_jar "$_live_miui" && _live_mi=STOCK
    if [ "$_live_srv" = patched ] && [ "$_live_mi" = patched ]; then
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] boot check: live framework is patched (services.jar, miui-services.jar)" >> "$MODDIR/repatch.log"
    else
        _bc_conf="$(framework_jar_conflicts 2>/dev/null)"
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] boot check: live framework NOT patched (services.jar=$_live_srv, miui-services.jar=$_live_mi)${_bc_conf:+; other modules carrying framework jars: $_bc_conf}" >> "$MODDIR/repatch.log"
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

# Self-heal any F2FS NUL (\0) byte corruption in stock_settings.conf before reading
if [ -f "$STOCK_CONF" ]; then
    _sc_raw_sz=$(wc -c < "$STOCK_CONF" 2>/dev/null | tr -cd '0-9')
    _sc_clean_sz=$(tr -d '\000' < "$STOCK_CONF" 2>/dev/null | wc -c | tr -cd '0-9')
    if [ "${_sc_raw_sz:-0}" -ne "${_sc_clean_sz:-0}" ]; then
        _sc_locked=0
        if command -v acquire_file_lock >/dev/null 2>&1 && acquire_file_lock "${STOCK_CONF}.lock" 30; then
            _sc_locked=1
        fi
        if tr -d '\000' < "$STOCK_CONF" > "${STOCK_CONF}.clean.$$" 2>/dev/null; then
            chmod 0600 "${STOCK_CONF}.clean.$$" 2>/dev/null || true
            command -v _aot_sync >/dev/null 2>&1 && _aot_sync "${STOCK_CONF}.clean.$$"
            mv -f "${STOCK_CONF}.clean.$$" "$STOCK_CONF" 2>/dev/null || rm -f "${STOCK_CONF}.clean.$$" 2>/dev/null
            command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
        else
            rm -f "${STOCK_CONF}.clean.$$" 2>/dev/null
        fi
        [ "$_sc_locked" -eq 1 ] && release_file_lock "${STOCK_CONF}.lock"
    fi
fi

# First boot: backup stock settings and GMS state if not already recorded. The
# key check also lets service.sh complete a PowerKeeper-only backup created by
# an early WebUI request without overwriting it. Never apply module defaults or
# create .defaults_applied unless this stock backup actually succeeded.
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
            _svc_pid="$$"
            if command -v _resolve_self_pid >/dev/null 2>&1; then
                _resolve_self_pid
                _svc_pid="$_SELF_PID"
            fi
            STOCK_TMP="$MODDIR/stock_settings.conf.tmp.${_svc_pid}"
            rm -f "$STOCK_TMP" 2>/dev/null
            if [ -f "$STOCK_CONF" ]; then
                if [ -r "$STOCK_CONF" ]; then
                    tr -d '\000' < "$STOCK_CONF" 2>/dev/null | awk '{ print }' > "$STOCK_TMP" 2>/dev/null || : > "$STOCK_TMP"
                else
                    : > "$STOCK_TMP"
                fi
            else
                : > "$STOCK_TMP"
            fi

            _stock_backup_ok=1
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
                echo "${ns}:${k}=${val}" >> "$STOCK_TMP"
            done

            if [ "$_stock_backup_ok" -eq 1 ]; then
                # Backup initial GMS Doze user-whitelist state (only if cmd deviceidle responded)
                if ! grep -q '^gms_user_whitelisted=' "$STOCK_TMP" 2>/dev/null; then
                    _wl_rc=0
                    _wl_out="$(cmd deviceidle whitelist 2>/dev/null)" || _wl_rc=$?
                    if [ "$_wl_rc" -eq 0 ] && [ -n "$_wl_out" ]; then
                        if printf '%s\n' "$_wl_out" | grep -Eq '^user,com\.google\.android\.gms(,|$)'; then
                            echo "gms_user_whitelisted=1" >> "$STOCK_TMP"
                        else
                            echo "gms_user_whitelisted=0" >> "$STOCK_TMP"
                        fi
                    fi
                fi

                # Backup initial GMS AppOps state for surgical restoration on uninstall.
                # read_appop_mode is the same reader the per-app FSI backup uses, so both
                # sides record modes by identical rules.
                for op in $GMS_APPOPS; do
                    [ -z "$op" ] && continue
                    grep -q "^gms_appop:${op}=" "$STOCK_TMP" 2>/dev/null && continue
                    op_mode=$(read_appop_mode com.google.android.gms "$op")
                    echo "gms_appop:${op}=${op_mode}" >> "$STOCK_TMP"
                done

                chmod 0600 "$STOCK_TMP" 2>/dev/null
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

# Capture both PowerKeeper userTable rows without blocking Direct Boot.
# When user 0 CE storage is already unlocked, perform one quick synchronous
# backup pass; if CE is still locked (PIN not entered) or the provider is not
# ready yet, do not stall synchronously — apply_pk_boot_disarm below waits
# boundedly for CE unlock and enforces require-backup before any mutation.
if command -v ensure_powerkeeper_backup >/dev/null 2>&1 && \
   [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ]; then
    if [ -z "${ROM_REGION:-}" ] && command -v detect_rom_profile >/dev/null 2>&1; then
        detect_rom_profile
    fi
    _has_pk_gms=""
    if command -v content >/dev/null 2>&1; then
        _pk_p_rc=0
        _pk_p_out=$(content query --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
            --where "name='gms_control'" 2>&1) || _pk_p_rc=$?
        if command -v content_op_ok >/dev/null 2>&1 && content_op_ok "$_pk_p_rc" "$_pk_p_out"; then
            _has_pk_gms=$(printf '%s\n' "$_pk_p_out" | LC_ALL=C grep -io 'value=' | head -n1 || true)
        fi
    fi
    if [ "${ROM_REGION:-}" = "cn" ] || [ -n "$_has_pk_gms" ]; then
        ensure_powerkeeper_backup "$STOCK_CONF" || true
    fi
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

    [ "$DEFAULTS_APPLIED" -gt 0 ] && touch "$MODDIR/.defaults_applied" 2>/dev/null
fi

# ==============================================================================
# 2. Google Play Services (GMS) Surgical Exemption (Multi-User / Dual Apps)
# ==============================================================================
# Dynamically resolve Google Play Services UID(s) across User 0 and active extra
# users (e.g. HyperOS Dual Apps User 999) with exact package anchoring.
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

if [ -n "$GMS_UIDS" ]; then
  cmd deviceidle whitelist +com.google.android.gms 2>/dev/null
  cmd deviceidle sys-whitelist +com.google.android.gms 2>/dev/null

  for _u in $GMS_USERS; do
    if [ "$_u" = "0" ]; then
      cmd appops set com.google.android.gms RUN_IN_BACKGROUND allow 2>/dev/null
      cmd appops set com.google.android.gms RUN_ANY_IN_BACKGROUND allow 2>/dev/null
      cmd appops set com.google.android.gms 10008 allow 2>/dev/null
      cmd appops set com.google.android.gms WAKE_LOCK allow 2>/dev/null
    else
      cmd appops set --user "$_u" com.google.android.gms RUN_IN_BACKGROUND allow 2>/dev/null
      cmd appops set --user "$_u" com.google.android.gms RUN_ANY_IN_BACKGROUND allow 2>/dev/null
      cmd appops set --user "$_u" com.google.android.gms 10008 allow 2>/dev/null
      cmd appops set --user "$_u" com.google.android.gms WAKE_LOCK allow 2>/dev/null
    fi
  done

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
    _pk_boot="true"
    if [ -f "/data/system/fcm_pk_boot.conf" ]; then
        _v=$(cat "/data/system/fcm_pk_boot.conf" 2>/dev/null | tr -d ' \r\n')
        [ "$_v" = "false" ] || [ "$_v" = "0" ] && _pk_boot="false"
    fi
    [ "$_pk_boot" = "true" ] || return 0
    command -v disarm_powerkeeper_gms >/dev/null 2>&1 || return 0

    # Strictly bounded, two-phase wait for Direct Boot CE unlock or live
    # PowerKeeper provider readiness (zero background CPU; max ~300s total:
    # 20 x 3s = 60s fast polling + 24 x 10s = 240s slow backoff, then exit).
    _pk_fast_n="${XNF_PK_FAST_TRIES:-20}"
    _pk_fast_s="${XNF_PK_FAST_SLEEP:-3}"
    _pk_slow_n="${XNF_PK_SLOW_TRIES:-24}"
    _pk_slow_s="${XNF_PK_SLOW_SLEEP:-10}"
    _pk_ready=0
    _pk_check_ready() {
        if [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ]; then
            return 0
        fi
        if command -v content >/dev/null 2>&1; then
            _pkr_rc=0
            _pkr_out=$(content query --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
              --where "name='gms_control'" 2>&1) || _pkr_rc=$?
            if command -v content_op_ok >/dev/null 2>&1 && \
               content_op_ok "$_pkr_rc" "$_pkr_out" && \
               printf '%s\n' "$_pkr_out" | LC_ALL=C grep -iq 'value='; then
                return 0
            fi
        fi
        return 1
    }
    _pk_ce_wait=0
    while [ "$_pk_ce_wait" -lt "$_pk_fast_n" ]; do
        if _pk_check_ready; then
            _pk_ready=1
            break
        fi
        sleep "$_pk_fast_s"
        _pk_ce_wait=$((_pk_ce_wait + 1))
    done
    if [ "$_pk_ready" -eq 0 ]; then
        _pk_ce_wait=0
        while [ "$_pk_ce_wait" -lt "$_pk_slow_n" ]; do
            if _pk_check_ready; then
                _pk_ready=1
                break
            fi
            sleep "$_pk_slow_s"
            _pk_ce_wait=$((_pk_ce_wait + 1))
        done
    fi
    [ "$_pk_ready" -eq 1 ] || return 0

    # Retries at +0s, +5s, and +15s (+10s after the +5s pass)
    # to prevent PowerKeeper's delayed startup on China ROM from overriding the
    # disarmed state. Uses the single shared implementation in common.sh and
    # requires a valid backup before mutating PowerKeeper.
    for _delay in ${XNF_PK_PASS_DELAYS:-0 5 10}; do
        [ "$_delay" -gt 0 ] && sleep "$_delay"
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
    [ "$_sync_init" -gt 0 ] && sleep "$_sync_init"
    # Strictly bounded, two-phase wait for user 0 CE storage unlock (Direct Boot)
    # (zero background CPU; max ~300s: 20 x 2s = 40s fast + 26 x 10s = 260s slow).
    _ce_fast_n="${XNF_SYNC_FAST_TRIES:-20}"
    _ce_fast_s="${XNF_SYNC_FAST_SLEEP:-2}"
    _ce_slow_n="${XNF_SYNC_SLOW_TRIES:-26}"
    _ce_slow_s="${XNF_SYNC_SLOW_SLEEP:-10}"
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
if [ ! -f "$CONF_FILE" ]; then
    CONF_TMP="${CONF_FILE}.tmp.$$"
    cat <<'EOF' > "$CONF_TMP"
# HyperOS FCM Dynamic Wake Filter Configuration
# Modes: MODE=ALL | MODE=WHITELIST | MODE=BLACKLIST
MODE=ALL
EOF
    chmod 0644 "$CONF_TMP" 2>/dev/null
    chown system:system "$CONF_TMP" 2>/dev/null
    chcon u:object_r:system_data_file:s0 "$CONF_TMP" 2>/dev/null
    command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$CONF_TMP"
    mv -f "$CONF_TMP" "$CONF_FILE" 2>/dev/null || rm -f "$CONF_TMP" 2>/dev/null
else
    chmod 0644 "$CONF_FILE" 2>/dev/null
    chown system:system "$CONF_FILE" 2>/dev/null
    chcon u:object_r:system_data_file:s0 "$CONF_FILE" 2>/dev/null
fi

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

# Run PowerKeeper boot disarm and channel sync asynchronously on boot completion
apply_pk_boot_disarm </dev/null >/dev/null 2>&1 &
sync_notification_channels </dev/null >/dev/null 2>&1 &

# Show how many apps may post notifications on the module card. Read only.
if command -v notif_scan >/dev/null 2>&1 && command -v notif_update_description >/dev/null 2>&1; then
    (
        _card_sleep="${XNF_CARD_SLEEP:-30}"
        [ "$_card_sleep" -gt 0 ] && sleep "$_card_sleep"
        notif_scan | notif_update_description "$MODDIR"
    ) </dev/null >/dev/null 2>&1 &
fi

