#!/system/bin/sh
MODDIR=${0%/*}
[ -f "$MODDIR/common.sh" ] && . "$MODDIR/common.sh"

# Wait for Android boot completion (bounded at 300s so the script never hangs forever)
_boot_wait=0
until [ "$(getprop sys.boot_completed)" = "1" ] || [ "$_boot_wait" -ge 150 ]; do
  sleep 2
  _boot_wait=$((_boot_wait + 1))
done
[ "$(getprop sys.boot_completed)" = "1" ] || exit 0
# Boot reached the home screen: clear the boot-loop guard counter (post-fs-data.sh)
rm -f "$MODDIR/boot_attempts" 2>/dev/null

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

# First boot: backup stock settings and GMS state if not already recorded. The
# key check also lets service.sh complete a PowerKeeper-only backup created by
# an early WebUI request without overwriting it.
if [ ! -f "$STOCK_CONF" ] || ! grep -q '^secure:notification_animation_style=' "$STOCK_CONF" 2>/dev/null; then
    _stock_locked=0
    if command -v acquire_file_lock >/dev/null 2>&1 && acquire_file_lock "${STOCK_CONF}.lock" 30; then
        _stock_locked=1
    fi
    if [ ! -f "$STOCK_CONF" ] || ! grep -q '^secure:notification_animation_style=' "$STOCK_CONF" 2>/dev/null; then
        STOCK_TMP="$MODDIR/stock_settings.conf.tmp.$$"
        rm -f "$STOCK_TMP" 2>/dev/null
        if [ -f "$STOCK_CONF" ]; then
            cp -f "$STOCK_CONF" "$STOCK_TMP" 2>/dev/null || : > "$STOCK_TMP"
        else
            : > "$STOCK_TMP"
        fi

        for entry in $SETTINGS_LIST; do
            [ -z "$entry" ] && continue
            ns="${entry%%:*}"
            k="${entry#*:}"
            val=$(settings get "$ns" "$k" 2>/dev/null | tr -d '\r')
            [ -z "$val" ] && val="null"
            echo "${ns}:${k}=${val}" >> "$STOCK_TMP"
        done

        # Backup initial GMS Doze user-whitelist state (anchor on ^user, so system/system-exemption lines do not match)
        if cmd deviceidle whitelist 2>/dev/null | grep -Eq '^user,com\.google\.android\.gms(,|$)'; then
            echo "gms_user_whitelisted=1" >> "$STOCK_TMP"
        else
            echo "gms_user_whitelisted=0" >> "$STOCK_TMP"
        fi

        # Backup initial GMS AppOps state for surgical restoration on uninstall.
        # read_appop_mode is the same reader the per-app FSI backup uses, so both
        # sides record modes by identical rules.
        for op in $GMS_APPOPS; do
            [ -z "$op" ] && continue
            op_mode=$(read_appop_mode com.google.android.gms "$op")
            echo "gms_appop:${op}=${op_mode}" >> "$STOCK_TMP"
        done

        chmod 0600 "$STOCK_TMP" 2>/dev/null
        mv -f "$STOCK_TMP" "$STOCK_CONF" 2>/dev/null
    fi
    [ "$_stock_locked" -eq 1 ] && release_file_lock "${STOCK_CONF}.lock"
fi

# Capture both PowerKeeper userTable rows before any service or WebUI path can
# change them. If the provider is unavailable, disarm_powerkeeper_gms (called
# with require-backup below) will retry and leave PowerKeeper untouched if
# backup still cannot succeed.
if command -v ensure_powerkeeper_backup >/dev/null 2>&1; then
    _pk_retries=0
    while [ "$_pk_retries" -lt 5 ]; do
        if ensure_powerkeeper_backup "$STOCK_CONF"; then
            break
        fi
        sleep 2
        _pk_retries=$((_pk_retries + 1))
    done
fi

# Wake screen / Light up screen on notification and notification privacy settings
# Applied only once on initial module setup to preserve subsequent user modifications
if [ ! -f "$MODDIR/.defaults_applied" ]; then
    DEFAULTS_OK=1
    settings put secure notification_animation_style screen_on 2>/dev/null || DEFAULTS_OK=0
    settings put system wake_up_for_notification 1 2>/dev/null || DEFAULTS_OK=0
    settings put secure lock_screen_wake_up_for_notification 1 2>/dev/null || DEFAULTS_OK=0
    settings put system wakeup_for_keyguard_notification 1 2>/dev/null || DEFAULTS_OK=0
    settings put secure full_screen_aod_notification 1 2>/dev/null || DEFAULTS_OK=0

    # Show all notifications and their full contents on lock screen (No hidden content):
    settings put secure lock_screen_show_notifications 1 2>/dev/null || DEFAULTS_OK=0
    settings put secure lock_screen_allow_private_notifications 1 2>/dev/null || DEFAULTS_OK=0
    settings put system pref_key_enable_notification_body 1 2>/dev/null || DEFAULTS_OK=0
    settings put secure lock_screen_show_only_unseen_notifications 0 2>/dev/null || DEFAULTS_OK=0

    [ "$DEFAULTS_OK" -eq 1 ] && touch "$MODDIR/.defaults_applied" 2>/dev/null
fi

# ==============================================================================
# 2. Google Play Services (GMS) Surgical Exemption
# ==============================================================================
# Dynamically resolve Google Play Services UID with exact package anchoring
GMS_UID=$(pm list packages -U com.google.android.gms 2>/dev/null | grep -E '^package:com\.google\.android\.gms ' | grep -o 'uid:[0-9]*' | cut -d: -f2 | head -n1)
[ -z "$GMS_UID" ] && GMS_UID=$(stat -c %u /data/data/com.google.android.gms 2>/dev/null)

if [ -n "$GMS_UID" ]; then
  cmd greezer thuid "$GMS_UID" 86400000 2>/dev/null
  cmd greezer unmonitor "$GMS_UID" 2>/dev/null
  cmd deviceidle whitelist +com.google.android.gms 2>/dev/null
  cmd deviceidle sys-whitelist +com.google.android.gms 2>/dev/null
  cmd appops set com.google.android.gms RUN_IN_BACKGROUND allow 2>/dev/null
  cmd appops set com.google.android.gms RUN_ANY_IN_BACKGROUND allow 2>/dev/null
  cmd appops set com.google.android.gms 10008 allow 2>/dev/null
  cmd appops set com.google.android.gms WAKE_LOCK allow 2>/dev/null

  # Unfreeze GMS cgroup freezer nodes across cgroup v1 and v2 hierarchies
  for fz in "/sys/fs/cgroup/apps/uid_${GMS_UID}/cgroup.freeze" \
            "/sys/fs/cgroup/uid_${GMS_UID}/cgroup.freeze" \
            "/sys/fs/cgroup/apps/uid_${GMS_UID}"/*/cgroup.freeze \
            "/sys/fs/cgroup/uid_${GMS_UID}"/*/cgroup.freeze \
            "/dev/freezer/apps/uid_${GMS_UID}/freezer.state"; do
    if [ -f "$fz" ]; then
      case "$fz" in
        *freezer.state) echo "THAWED" > "$fz" 2>/dev/null ;;
        *)              echo 0 > "$fz" 2>/dev/null ;;
      esac
    fi
  done

  # ── Gap 1: GMS Socket Recovery ─────────────────────────────────────────────
  # Trigger GCM_RECONNECT broadcast to force immediate MCS socket establishment
  am broadcast -a com.google.android.intent.action.GCM_RECONNECT \
    -p com.google.android.gms >/dev/null 2>&1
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

    # Retries at boot completion (+0s), +5s, and +15s (+10s after the +5s pass)
    # to prevent PowerKeeper's delayed startup on China ROM from overriding the
    # disarmed state. Uses the single shared implementation in common.sh and
    # requires a valid backup before mutating PowerKeeper.
    for _delay in 0 5 10; do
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
    sleep 5
    if [ -f "$MODDIR/webroot/cgi-bin/exec" ]; then
        sh "$MODDIR/webroot/cgi-bin/exec" boot_sync >/dev/null 2>&1
    fi
}

# ==============================================================================
# 5. FCM Wake Filter Configuration & WebUI Permissions
# ==============================================================================
CONF_FILE="/data/system/fcm_wake.conf"
if [ ! -f "$CONF_FILE" ]; then
    cat <<'EOF' > "$CONF_FILE"
# HyperOS FCM Dynamic Wake Filter Configuration
# Modes: MODE=ALL | MODE=WHITELIST | MODE=BLACKLIST
MODE=ALL
EOF
fi
chmod 0644 "$CONF_FILE" 2>/dev/null
chown system:system "$CONF_FILE" 2>/dev/null
chcon u:object_r:system_data_file:s0 "$CONF_FILE" 2>/dev/null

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
    ( sleep 30; notif_scan | notif_update_description "$MODDIR" ) </dev/null >/dev/null 2>&1 &
fi

