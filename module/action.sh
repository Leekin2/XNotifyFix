#!/system/bin/sh
# Action button in KernelSU / Magisk: shows how many apps may show notifications,
# lists the ones that may not, and refreshes the counts on the module card.
# It only reads; turning notifications on or off is done in the WebUI.
MODDIR=${0%/*}
. "$MODDIR/common.sh"

SCAN=$(notif_scan)
printf '%s\n' "$SCAN" | notif_update_description "$MODDIR"
ON=$(printf '%s\n' "$SCAN" | grep -c ' on$')
OFF=$(printf '%s\n' "$SCAN" | grep -c ' off$')

if notif_is_turkish; then
    echo "XNotifyFix - Uygulama bildirimleri"
    echo ""
    echo "🔔 Açık:   $ON uygulama"
    echo "🔕 Kapalı: $OFF uygulama"
    if [ "$OFF" -gt 0 ]; then
        echo ""
        echo "Bildirimi kapalı olanlar:"
        printf '%s\n' "$SCAN" | awk '$2 == "off" { print "  • " $1 }'
        echo ""
        echo "Açmak için modülün WebUI'sini açın:"
        echo "Uygulama Bildirimleri → Hepsini Aç"
    fi
else
    echo "XNotifyFix - App notifications"
    echo ""
    echo "🔔 On:  $ON apps"
    echo "🔕 Off: $OFF apps"
    if [ "$OFF" -gt 0 ]; then
        echo ""
        echo "Notifications off:"
        printf '%s\n' "$SCAN" | awk '$2 == "off" { print "  • " $1 }'
        echo ""
        echo "To turn them on, open the module's WebUI:"
        echo "App Notifications → Turn All On"
    fi
fi
