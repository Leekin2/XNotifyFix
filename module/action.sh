#!/system/bin/sh
# Action button in KernelSU / APatch / Magisk: runs a fast, strictly read-only
# system diagnostics summary (framework patch, AOT speed vs JIT, metamodule &
# conflicts, GMS/PowerKeeper health, app notifications including Dual Apps) and
# refreshes the notification counts on the module card.
case "$0" in
    */*) _a_dir="${0%/*}" ;;
    *)   _a_dir="." ;;
esac
MODDIR=""
if [ -d "$_a_dir" ]; then
    _a_abs="$(cd "$_a_dir" 2>/dev/null && pwd || true)"
    if [ -n "$_a_abs" ] && [ "$_a_abs" != "/" ] && [ -f "$_a_abs/common.sh" ]; then
        MODDIR="$_a_abs"
    fi
fi
if [ -z "$MODDIR" ]; then
    if [ -n "${MODPATH:-}" ] && [ -d "$MODPATH" ] && [ -f "$MODPATH/common.sh" ]; then
        MODDIR="$MODPATH"
    elif [ -d "/data/adb/modules/fcm_notification_fix" ]; then
        MODDIR="/data/adb/modules/fcm_notification_fix"
    elif [ -d "/data/adb/modules_update/fcm_notification_fix" ]; then
        MODDIR="/data/adb/modules_update/fcm_notification_fix"
    fi
fi
if [ -z "$MODDIR" ] || [ ! -f "$MODDIR/common.sh" ]; then
    echo "XNotifyFix: common.sh not found in ${MODDIR:-<unknown>}" >&2
    exit 1
fi
. "$MODDIR/common.sh"

DIAG=$(collect_diagnostics "$MODDIR")
_diag_val() {
    printf '%s\n' "$DIAG" | awk -F= -v k="$1" '$1 == k { print substr($0, index($0, "=") + 1); exit }'
}

LIVE_SRV=$(_diag_val live_services)
LIVE_MIUI=$(_diag_val live_miui)
METAMOD=$(_diag_val metamodule)
MOUNT_MODE=$(_diag_val mount_mode)
CONFLICTS=$(_diag_val conflicts)
AOT_STATUS=$(_diag_val aot_status)
AOT_COUNT=$(_diag_val aot_odex_count)
GMS_MCS=$(_diag_val gms_mcs)
GMS_DOZE=$(_diag_val gms_doze)
GMS_GREEZER=$(_diag_val gms_greezer)
PK_CTRL=$(_diag_val pk_gms_control)
WALL_RULES=$(_diag_val gms_wall_rules)
DUAL_USERS=$(_diag_val dual_users)

if command -v notif_scan_all >/dev/null 2>&1; then
    SCAN=$(notif_scan_all)
else
    SCAN=$(notif_scan)
fi
USER0_SCAN=$(printf '%s\n' "$SCAN" | awk '$1 !~ /:/')
[ -n "$USER0_SCAN" ] && printf '%s\n' "$USER0_SCAN" | notif_update_description "$MODDIR"

ON=$(printf '%s\n' "$USER0_SCAN" | grep -c ' on$' || true)
OFF=$(printf '%s\n' "$USER0_SCAN" | grep -c ' off$' || true)
ON=${ON:-0}
OFF=${OFF:-0}

DUAL_SCAN=$(printf '%s\n' "$SCAN" | awk '$1 ~ /:/')
DUAL_ON=$(printf '%s\n' "$DUAL_SCAN" | grep -c ' on$' || true)
DUAL_OFF=$(printf '%s\n' "$DUAL_SCAN" | grep -c ' off$' || true)
DUAL_ON=${DUAL_ON:-0}
DUAL_OFF=${DUAL_OFF:-0}

if notif_is_turkish; then
    echo "XNotifyFix — Sistem Tanı & Uygulama Bildirimleri"
    echo "================================================"
    echo "📦 Framework:  services=${LIVE_SRV:-?} · miui-services=${LIVE_MIUI:-?}"
    echo "🧩 Mount:      ${MOUNT_MODE:-?} (metamodül: ${METAMOD:-none})"
    [ -n "$CONFLICTS" ] && echo "⚠️  Çakışma:    $CONFLICTS"
    echo "⚡ ART AOT:    ${AOT_STATUS:-unknown} (${AOT_COUNT:-0} eşlenmiş odex)"
    echo "📡 GMS:        MCS=${GMS_MCS:-?} · Doze=${GMS_DOZE:-?} · Greezer=${GMS_GREEZER:-?}"
    echo "🛡️  PowerKeeper: gms_control=${PK_CTRL:-?} · gms_wall=${WALL_RULES:-?} kural"
    echo ""
    echo "🔔 Bildirim Açık:   $ON uygulama"
    echo "🔕 Bildirim Kapalı: $OFF uygulama"
    if [ -n "$DUAL_USERS" ] || [ $((DUAL_ON + DUAL_OFF)) -gt 0 ]; then
        echo "👥 Çift Uygulama (${DUAL_USERS:-999}): 🔔 $DUAL_ON açık · 🔕 $DUAL_OFF kapalı"
    fi
    if [ $((OFF + DUAL_OFF)) -gt 0 ]; then
        echo ""
        echo "Bildirimi kapalı olanlar:"
        printf '%s\n' "$SCAN" | awk '$2 == "off" { print "  • " $1 }'
        echo ""
        echo "Açmak için modülün WebUI'sini açın:"
        echo "Uygulama Bildirimleri → Hepsini Aç"
    fi
else
    echo "XNotifyFix — System Diagnostics & App Notifications"
    echo "==================================================="
    echo "📦 Framework:   services=${LIVE_SRV:-?} · miui-services=${LIVE_MIUI:-?}"
    echo "🧩 Mount:       ${MOUNT_MODE:-?} (metamodule: ${METAMOD:-none})"
    [ -n "$CONFLICTS" ] && echo "⚠️  Conflicts:   $CONFLICTS"
    echo "⚡ ART AOT:     ${AOT_STATUS:-unknown} (${AOT_COUNT:-0} mapped odex)"
    echo "📡 GMS:         MCS=${GMS_MCS:-?} · Doze=${GMS_DOZE:-?} · Greezer=${GMS_GREEZER:-?}"
    echo "🛡️  PowerKeeper: gms_control=${PK_CTRL:-?} · gms_wall=${WALL_RULES:-?} rules"
    echo ""
    echo "🔔 Notifications On:  $ON apps"
    echo "🔕 Notifications Off: $OFF apps"
    if [ -n "$DUAL_USERS" ] || [ $((DUAL_ON + DUAL_OFF)) -gt 0 ]; then
        echo "👥 Dual Apps (${DUAL_USERS:-999}): 🔔 $DUAL_ON on · 🔕 $DUAL_OFF off"
    fi
    if [ $((OFF + DUAL_OFF)) -gt 0 ]; then
        echo ""
        echo "Notifications off:"
        printf '%s\n' "$SCAN" | awk '$2 == "off" { print "  • " $1 }'
        echo ""
        echo "To turn them on, open the module's WebUI:"
        echo "App Notifications → Turn All On"
    fi
fi
