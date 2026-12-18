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

# 1. Purge stale dalvik-cache artifacts ONCE on first boot after install/update
#
# Scope is deliberately limited to the legacy /data/dalvik-cache tree, which is
# the only place compile_aot_cache writes to. The ART-managed tree under
# /data/misc/apexdata/com.android.art/dalvik-cache is owned by odrefresh and must
# NOT be touched: we never write replacements there, so deleting its system-server
# artifacts only makes odrefresh recompile the whole boot classpath plus every
# SYSTEMSERVERCLASSPATH and apex system-server jar on the next boot. That runs
# before the home screen and blocks it for minutes, which reads as a hang and
# gets force-rebooted - tripping the anti-bootloop counter of any metamodule we
# delegate the mount to. Never delete artifacts this module does not replace.
if [ -f "$MODDIR/wipe_cache_once" ]; then
    rm -rf /data/dalvik-cache/*/*@framework@services.jar@classes.* 2>/dev/null
    rm -rf /data/dalvik-cache/*/*@framework@miui-services.jar@classes.* 2>/dev/null
    rm -rf /data/dalvik-cache/*/*apprecovery* 2>/dev/null
    rm -rf /data/dalvik-cache/*/apex@*@javalib@service-* 2>/dev/null
    rm -rf "$MODDIR/cache" "$MODDIR/replace_cache_once" 2>/dev/null
    rm -f "$MODDIR/wipe_cache_once"
fi

# A re-patch cannot survive a reboot, so a running flag or temp staging dir
# found this early was left behind by one that was killed (LMKD/reboot).
# Recover framework/ if killed mid-rotation, then drop all stale leftovers.
if [ -f "$MODDIR/repatch_running" ] || [ -d "$MODDIR/.repatch.lock" ]; then
    rm -rf "$MODDIR/repatch_running" "$MODDIR/.repatch.lock" 2>/dev/null
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] previous re-patch was interrupted by a reboot" >> "$MODDIR/repatch.log"
fi
if [ ! -d "$MODDIR/framework" ]; then
    for _old_fw in "$MODDIR"/framework.old.*; do
        if [ -f "$_old_fw/services.jar" ] && [ -f "$_old_fw/miui-services.jar" ]; then
            if mv "$_old_fw" "$MODDIR/framework" 2>/dev/null; then
                echo "[$(date '+%Y-%m-%d %H:%M:%S')] recovered framework directory from interrupted re-patch ($_old_fw)" >> "$MODDIR/repatch.log"
            fi
            break
        fi
    done
fi
if [ ! -d "$MODDIR/stock" ]; then
    for _old_st in "$MODDIR"/stock.old.*; do
        if [ -f "$_old_st/services.jar" ] && [ -f "$_old_st/miui-services.jar" ]; then
            if mv "$_old_st" "$MODDIR/stock" 2>/dev/null; then
                echo "[$(date '+%Y-%m-%d %H:%M:%S')] recovered stock stash from interrupted re-patch ($_old_st)" >> "$MODDIR/repatch.log"
            fi
            break
        fi
    done
fi
rm -rf "$MODDIR"/framework_staging_* "$MODDIR"/framework.old.* "$MODDIR"/stock.tmp.* "$MODDIR"/stock.old.* "$MODDIR"/cache/.build.* \
       /data/local/tmp/fcm_repatch_* /data/local/tmp/fcm_verify.* /data/local/tmp/xnf_pkgs* 2>/dev/null

# Keep repatch.log bounded (last 500 lines) so it never grows unboundedly across reboots.
if [ -f "$MODDIR/repatch.log" ]; then
    _log_lines=$(wc -l < "$MODDIR/repatch.log" 2>/dev/null | tr -cd '0-9')
    if [ "${_log_lines:-0}" -gt 500 ]; then
        tail -n 500 "$MODDIR/repatch.log" > "$MODDIR/repatch.log.tmp.$$" 2>/dev/null && \
            mv -f "$MODDIR/repatch.log.tmp.$$" "$MODDIR/repatch.log" 2>/dev/null || \
            rm -f "$MODDIR/repatch.log.tmp.$$" 2>/dev/null
    fi
fi

# Ensure skip_mount is always enforced so root managers (KernelSU/APatch/Magisk)
# never auto-mount disk directories into the global namespace.
touch "$MODDIR/skip_mount"

# Sourced helpers (e.g. get_rom_fingerprint, live_miui_services, _aot_sync, forget_aot_cache)
[ -f "$MODDIR/common.sh" ] && . "$MODDIR/common.sh"

# Helper to drop our staged $MODDIR/system overlay dir (and any meta-overlayfs
# top-level partition symlinks) without touching legacy installs whose published
# jars actually live inside $MODDIR/system/.
cleanup_staged_system_dir() {
    if [ -f "$MODDIR/framework/services.jar" ] && [ -f "$MODDIR/framework/miui-services.jar" ]; then
        rm -rf "$MODDIR/system" 2>/dev/null
        [ -L "$MODDIR/system_ext" ] && rm -f "$MODDIR/system_ext" 2>/dev/null
        [ -L "$MODDIR/product" ] && rm -f "$MODDIR/product" 2>/dev/null
    fi
}

# Helper to purge archived AOT cache and patched dalvik-cache artifacts when
# falling back to stock framework (boot-loop guard trip, OTA mismatch, or
# mount rollback).
cleanup_aot_leftovers() {
    if command -v forget_aot_cache >/dev/null 2>&1 && [ -d "$MODDIR/cache" ]; then
        for _aot_isa_dir in "$MODDIR"/cache/*/; do
            [ -d "$_aot_isa_dir" ] || continue
            forget_aot_cache "$MODDIR/cache" "$(basename "$_aot_isa_dir")"
        done
    fi
    rm -f "$MODDIR/replace_cache_once" 2>/dev/null
    rm -f /data/dalvik-cache/*/*@framework@services.jar@classes.* 2>/dev/null
    rm -f /data/dalvik-cache/*/*@framework@miui-services.jar@classes.* 2>/dev/null
    rm -f /data/dalvik-cache/*/*apprecovery* 2>/dev/null
    rm -f /data/dalvik-cache/*/apex@*@javalib@service-* 2>/dev/null
}

# Helper to deploy or restore archived AOT cache into /data/dalvik-cache right
# after patched framework jars are validated and committed (never on fallback).
deploy_aot_cache() {
    if command -v restore_aot_cache >/dev/null 2>&1 && [ -d "$MODDIR/cache" ]; then
        _isa="$(resolve_isa 2>/dev/null)"
        if [ -n "$_isa" ]; then
            if [ -f "$MODDIR/replace_cache_once" ]; then
                _restored="$(restore_aot_cache "$MODDIR/cache" "$_isa" force)"
                rm -f "$MODDIR/replace_cache_once" 2>/dev/null
                if [ "${_restored:-0}" -gt 0 ] 2>/dev/null; then
                    echo "[$(date '+%Y-%m-%d %H:%M:%S')] deployed $_restored staged OTA AOT artifact(s) to /data/dalvik-cache/$_isa" >> "$MODDIR/repatch.log"
                fi
            else
                _restored="$(restore_aot_cache "$MODDIR/cache" "$_isa")"
                if [ "${_restored:-0}" -gt 0 ] 2>/dev/null; then
                    echo "[$(date '+%Y-%m-%d %H:%M:%S')] restored $_restored AOT artifact(s) removed from /data/dalvik-cache/$_isa" >> "$MODDIR/repatch.log"
                fi
            fi
        fi
    fi
}

record_boot_attempt() {
    echo $((_attempts + 1)) > "$MODDIR/boot_attempts" 2>/dev/null
    command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR/boot_attempts" "$MODDIR"
}

# Boot-loop guard. service.sh deletes boot_attempts once sys.boot_completed=1, so
# a count that is still here means the previous boots never reached the home
# screen with the patched framework. After two such boots in a row, boot stock
# (nothing mounted), drop staged overlay/AOT leftovers, and disable the module,
# so a phone is never stuck in a loop waiting for the user to find Safe Mode.
# Note: the counter is only incremented further below, right before we actually
# mount or delegate the patched framework (never on OTA mismatch or missing jars).
_attempts=$(cat "$MODDIR/boot_attempts" 2>/dev/null | tr -cd '0-9')
_attempts=${_attempts:-0}
if [ "$_attempts" -ge 2 ]; then
    rm -f "$MODDIR/boot_attempts" "$MODDIR/.delegated_metamodule" "$MODDIR/.metamodule_bypass"
    cleanup_staged_system_dir
    cleanup_aot_leftovers
    touch "$MODDIR/disable"
    command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR/disable" "$MODDIR"
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] boot-loop guard: $_attempts boots did not complete with the patched framework; module disabled, booting stock" >> "$MODDIR/repatch.log"
    exit 0
fi

# 2. Firmware Change Guard (OTA safety)
# The patched jars are built against one specific firmware build. After an OTA
# the rest of the ROM has moved on and serving them is a bootloop, so when the
# build recorded at install time no longer matches the running one the module
# serves nothing at all: the device boots on 100% stock framework and
# service.sh re-patches against the new firmware after boot.
if command -v get_rom_fingerprint >/dev/null 2>&1; then
    CURRENT_FP="$(get_rom_fingerprint)"
else
    CURRENT_FP="$(getprop ro.build.fingerprint)|$(getprop ro.system.build.fingerprint)|$(getprop ro.system_ext.build.fingerprint)|$(getprop ro.build.version.incremental)|$(getprop persist.sys.xms.version)"
fi
STORED_FP="$(cat "$MODDIR/rom.fingerprint" 2>/dev/null)"

if command -v is_fingerprint_match >/dev/null 2>&1; then
    MATCH_OK=0
    is_fingerprint_match "$STORED_FP" "$CURRENT_FP" && MATCH_OK=1
else
    MATCH_OK=0
    [ -n "$STORED_FP" ] && [ "$STORED_FP" = "$CURRENT_FP" ] && MATCH_OK=1
fi

if [ "$MATCH_OK" -ne 1 ]; then
    rm -f "$MODDIR/.delegated_metamodule"
    cleanup_staged_system_dir
    cleanup_aot_leftovers
    touch "$MODDIR/repatch_pending"
    rm -f "$MODDIR/repatch_reboot"
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] firmware changed or unverified ($STORED_FP -> $CURRENT_FP): module not mounted, re-patch pending" >> "$MODDIR/repatch.log"
    exit 0
fi

# Clear transient state flags
rm -f "$MODDIR/repatch_pending" "$MODDIR/repatch_reboot" "$MODDIR/repatch_failed"

# 2b. 2-Stage Boot-Loop Guard: automatic metamodule -> stealth fallback.
# If the previous boot delegated to a metamodule and failed to complete
# (boot_attempts >= 1 with .delegated_metamodule still on disk), pin a
# version-scoped .metamodule_bypass for that exact <id>|<versionCode>, drop the
# staged system/ tree while preserving $MODDIR/cache (AOT), keep skip_mount
# intact so the metamodule keeps serving other modules, and immediately boot via
# our in-memory tmpfs stealth mount. If stealth also fails, Boot 3 still trips
# the hard boot-loop guard above.
if [ "$_attempts" -ge 1 ] && [ -s "$MODDIR/.delegated_metamodule" ]; then
    _failed_mm="$(head -n1 "$MODDIR/.delegated_metamodule" 2>/dev/null | tr -d '\r\n')"
    rm -f "$MODDIR/.delegated_metamodule" 2>/dev/null
    if [ -n "$_failed_mm" ]; then
        printf '%s\n' "$_failed_mm" > "$MODDIR/.metamodule_bypass" 2>/dev/null
        command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR/.metamodule_bypass" "$MODDIR"
    fi
    cleanup_staged_system_dir
    touch "$MODDIR/skip_mount"
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] boot-loop guard: previous delegated boot via ${_failed_mm:-metamodule} did not complete; switching to in-memory stealth mount (AOT cache preserved)" >> "$MODDIR/repatch.log"
fi

# Expire any stale .metamodule_bypass once the user upgrades, downgrades, or
# switches metamodules so fixed releases automatically resume delegation.
if [ -f "$MODDIR/.metamodule_bypass" ]; then
    _bypass_sig="$(head -n1 "$MODDIR/.metamodule_bypass" 2>/dev/null | tr -d '\r\n')"
    _cur_mm_dir="$(active_metamodule_dir 2>/dev/null || true)"
    _cur_mm_sig=""
    if [ -n "$_cur_mm_dir" ] && command -v metamodule_signature >/dev/null 2>&1; then
        _cur_mm_sig="$(metamodule_signature "$_cur_mm_dir")"
    fi
    if [ -z "$_bypass_sig" ] || [ -z "$_cur_mm_sig" ] || [ "$_bypass_sig" != "$_cur_mm_sig" ]; then
        rm -f "$MODDIR/.metamodule_bypass" 2>/dev/null
        command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR"
        if [ -n "$_bypass_sig" ]; then
            echo "[$(date '+%Y-%m-%d %H:%M:%S')] metamodule changed (${_bypass_sig} -> ${_cur_mm_sig:-none}); cleared version-scoped bypass" >> "$MODDIR/repatch.log"
        fi
    fi
fi

# Resolve SELinux chcon binary once (preferring Android /system/bin/chcon over
# BusyBox ASH_STANDALONE=1 applets).
_CHCON_BIN="chcon"
if command -v resolve_chcon >/dev/null 2>&1; then
    _tmp_chcon="$(resolve_chcon)"
    [ -n "$_tmp_chcon" ] && _CHCON_BIN="$_tmp_chcon"
fi

# 3. Anonymous In-Memory tmpfs Stealth Mounts
# Files are staged in a transient private tmpfs in RAM, verified, bind-mounted
# to system targets with read-only enforcement, and the staging dir is destroyed.
# Inodes remain pinned in kernel VFS with clean 0:xxx device and zero root tokens.
mount_stealth_jar() {
    _src="$1"
    _dst="$2"
    _name="$3"
    [ -f "$_src" ] || return 1
    [ -e "$_dst" ] || return 1
    _sz=$(wc -c < "$_src" 2>/dev/null || echo 0)
    [ "$_sz" -gt 1000000 ] || return 1

    TMP_DIR="/dev/.fcm_stage_${$}_${_name}"
    mkdir -p "$TMP_DIR" || return 1
    if ! mount -t tmpfs -o mode=0755,size=100M fcm_stage "$TMP_DIR" 2>/dev/null; then
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    _staged="$TMP_DIR/$_name"
    if ! cp -f "$_src" "$_staged" 2>/dev/null; then
        umount -l "$TMP_DIR" 2>/dev/null || true
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    _staged_sz=$(wc -c < "$_staged" 2>/dev/null || echo 0)
    if [ "$_staged_sz" -ne "$_sz" ]; then
        umount -l "$TMP_DIR" 2>/dev/null || true
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    chmod 644 "$_staged" 2>/dev/null || true
    chown 0:0 "$_staged" 2>/dev/null || true
    if ! "$_CHCON_BIN" u:object_r:system_file:s0 "$_staged" 2>/dev/null; then
        umount -l "$TMP_DIR" 2>/dev/null || true
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    # Staging succeeded: validate any existing mount before replacing
    _existing_info=$(awk -v tgt="$_dst" '
        $5 == tgt {
            r = $4;
            for (i = 6; i <= NF; i++) {
                if ($i == "-") {
                    src = $(i+2);
                    break;
                }
            }
        }
        END { if (src != "") print src, r; }
    ' /proc/self/mountinfo 2>/dev/null)
    if [ -n "$_existing_info" ]; then
        _existing_src="${_existing_info%% *}"
        _existing_root="${_existing_info#* }"
        _owned_mount=0
        case "$_existing_src" in
            fcm_stage|"$MODDIR"/*|/data/adb/modules/fcm_notification_fix/*|/data/adb/modules_update/fcm_notification_fix/*)
                _owned_mount=1
                ;;
        esac
        case "$_existing_root" in
            /adb/modules/fcm_notification_fix/*|/adb/modules_update/fcm_notification_fix/*)
                _owned_mount=1
                ;;
        esac
        if [ "$_owned_mount" -eq 1 ]; then
            umount "$_dst" 2>/dev/null || umount -l "$_dst" 2>/dev/null || true
        else
            # Foreign module mount detected on target: abort to avoid detaching or clobbering other modules
            umount -l "$TMP_DIR" 2>/dev/null || true
            rm -rf "$TMP_DIR" 2>/dev/null
            return 1
        fi
    fi

    if ! mount -o bind "$_staged" "$_dst" 2>/dev/null; then
        umount -l "$TMP_DIR" 2>/dev/null || true
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    if ! mount -o remount,ro,bind "$_dst" 2>/dev/null; then
        umount -l "$_dst" 2>/dev/null || true
        umount -l "$TMP_DIR" 2>/dev/null || true
        rm -rf "$TMP_DIR" 2>/dev/null
        return 1
    fi

    # Clean up staging mount; pinned VFS inode at $_dst persists
    umount -l "$TMP_DIR" 2>/dev/null || true
    rm -rf "$TMP_DIR" 2>/dev/null
    return 0
}

SERVICES_DST="/system/framework/services.jar"

# Resolve patched services.jar
SERVICES_SRC=""
if [ -f "$MODDIR/framework/services.jar" ]; then
    SERVICES_SRC="$MODDIR/framework/services.jar"
elif [ -f "$MODDIR/system/framework/services.jar" ]; then
    SERVICES_SRC="$MODDIR/system/framework/services.jar"
fi

# Resolve patched miui-services.jar
MIUI_SRC=""
if [ -f "$MODDIR/framework/miui-services.jar" ]; then
    MIUI_SRC="$MODDIR/framework/miui-services.jar"
elif [ -f "$MODDIR/system_ext/framework/miui-services.jar" ]; then
    MIUI_SRC="$MODDIR/system_ext/framework/miui-services.jar"
elif [ -f "$MODDIR/system/system_ext/framework/miui-services.jar" ]; then
    MIUI_SRC="$MODDIR/system/system_ext/framework/miui-services.jar"
else
    MIUI_SRC="$(find "$MODDIR" -path "*/framework/miui-services.jar" -type f 2>/dev/null | head -n1)"
fi

# Resolve live system destination for miui-services.jar
if command -v live_miui_services >/dev/null 2>&1; then
    MIUI_DST="$(live_miui_services)"
else
    MIUI_DST=""
    for _p in /system_ext/framework/miui-services.jar \
             /system/system_ext/framework/miui-services.jar \
             /system/framework/miui-services.jar \
             /product/framework/miui-services.jar \
             /system/product/framework/miui-services.jar; do
        if [ -f "$_p" ]; then
            MIUI_DST="$_p"
            break
        fi
    done
fi
[ -z "$MIUI_DST" ] && MIUI_DST="/system_ext/framework/miui-services.jar"

# Both source JARs and target destinations must be present and valid
if [ -z "$SERVICES_SRC" ] || [ ! -f "$SERVICES_SRC" ] || [ ! -e "$SERVICES_DST" ] || \
   [ -z "$MIUI_SRC" ] || [ ! -f "$MIUI_SRC" ] || [ -z "$MIUI_DST" ] || [ ! -e "$MIUI_DST" ]; then
    cleanup_staged_system_dir
    cleanup_aot_leftovers
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] ERROR: framework source or destination missing (services: $SERVICES_SRC -> $SERVICES_DST, miui: $MIUI_SRC -> $MIUI_DST)" >> "$MODDIR/repatch.log"
    exit 0
fi

# 3a. Prefer handing the mount to a skip_mount-respecting metamodule (mountify,
#     or NoMount, which redirects the paths in the VFS without any mount).
# Its OverlayFS mounts show a clean /mnt/vendor source with no /adb/modules token
# and are read-only, so integrity checkers (banking / payment apps) stop flagging
# a module mount over /system. We build the system/ layout it consumes as
# hardlinks to the already-published jars (no data copy, same filesystem) and
# clear skip_mount so mountify's later metamount phase overlays them. On a
# firmware mismatch we already exited above with skip_mount intact, so mountify
# skips us after an OTA exactly like the self-mount path — the OTA guard holds.
# Any failure here falls through to the in-memory stealth mount below.
# The resolvers above also accept published layouts that already live inside
# $MODDIR/system (legacy installs, and the find() fallback). There the tree IS
# the published source, not a stale staging artifact, so it must never be
# deleted: doing so would destroy the patched jars and leave both the delegated
# and the self-mount path with a missing source.
_src_in_system=0
case "$SERVICES_SRC" in "$MODDIR"/system/*) _src_in_system=1 ;; esac
case "$MIUI_SRC" in "$MODDIR"/system/*) _src_in_system=1 ;; esac

# Another enabled module that carries the same jars decides, not us, which
# framework is on top under an overlay. Say so in the log the WebUI shows.
_conflicts="$(framework_jar_conflicts 2>/dev/null)"
if [ -n "$_conflicts" ]; then
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] WARNING: other enabled module(s) also replace services.jar / miui-services.jar: $_conflicts - only one copy can be active; disable them or remove their framework jars" >> "$MODDIR/repatch.log"
fi

if metamodule_will_mount "$MODDIR" && mountify_maps_cleanly "$SERVICES_DST" "$MIUI_DST"; then
    _srv_rel="$(target_to_module_rel "$SERVICES_DST")"
    _miui_rel="$(target_to_module_rel "$MIUI_DST")"
    _staged=0
    _oat_staged=0
    _oat_core_ok=0
    _isa="$(resolve_isa 2>/dev/null)"
    if [ -n "$_srv_rel" ] && [ -n "$_miui_rel" ]; then
        if [ "$_src_in_system" -eq 1 ]; then
            # Sources already sit in the system/ tree: keep it as published and
            # delegate only when its layout matches the live targets and carries
            # verified system_file SELinux contexts.
            if [ -f "$MODDIR/system/$_srv_rel" ] && [ -f "$MODDIR/system/$_miui_rel" ]; then
                _mo_link_ok=1
                if [ "${METAMODULE_ID:-}" = "meta-overlayfs" ] || [ "${METAMODULE_ID:-}" = "meta_overlayfs" ]; then
                    if [ -d "$MODDIR/system/system_ext" ] && [ ! -e "$MODDIR/system_ext" ]; then
                        ln -sfn ./system/system_ext "$MODDIR/system_ext" 2>/dev/null || _mo_link_ok=0
                    fi
                    if [ -d "$MODDIR/system/product" ] && [ ! -e "$MODDIR/product" ]; then
                        ln -sfn ./system/product "$MODDIR/product" 2>/dev/null || _mo_link_ok=0
                    fi
                fi
                if [ "$_mo_link_ok" -eq 1 ]; then
                    if ! command -v label_staged_system_tree >/dev/null 2>&1 || \
                       label_staged_system_tree "$MODDIR/system" "$_srv_rel" "$_miui_rel"; then
                        _staged=1
                    else
                        echo "[$(date '+%Y-%m-%d %H:%M:%S')] SELinux system_file labeling/verification failed for legacy system/ tree; refusing metamodule delegation" >> "$MODDIR/repatch.log"
                    fi
                fi
            fi
        else
            rm -rf "$MODDIR/system"
            [ -L "$MODDIR/system_ext" ] && rm -f "$MODDIR/system_ext" 2>/dev/null
            [ -L "$MODDIR/product" ] && rm -f "$MODDIR/product" 2>/dev/null
            if mkdir -p "$MODDIR/system/${_srv_rel%/*}" "$MODDIR/system/${_miui_rel%/*}" 2>/dev/null && \
               ln -f "$SERVICES_SRC" "$MODDIR/system/$_srv_rel" 2>/dev/null && \
               ln -f "$MIUI_SRC" "$MODDIR/system/$_miui_rel" 2>/dev/null; then
                if [ -n "$_isa" ] && command -v stage_system_aot_overlay >/dev/null 2>&1; then
                    _oat_staged="$(stage_system_aot_overlay "$MODDIR" "$_isa" "${METAMODULE_ID:-}")"
                fi
                # Enforce and verify clean 0755/0644, 0:0, and u:object_r:system_file:s0
                # labels for OverlayFS / NoMount consumers (fail closed to stealth).
                _lbl_ok=1
                if command -v label_staged_system_tree >/dev/null 2>&1; then
                    label_staged_system_tree "$MODDIR/system" "$_srv_rel" "$_miui_rel" || _lbl_ok=0
                fi
                if [ "$_lbl_ok" -eq 1 ]; then
                    # Single-directory meta-overlayfs mounts top-level partition dirs
                    # ($MODDIR/system_ext, $MODDIR/product) rather than auto-mapping
                    # $MODDIR/system/system_ext. Expose them via relative symlinks.
                    _mo_link_ok=1
                    if [ "${METAMODULE_ID:-}" = "meta-overlayfs" ] || [ "${METAMODULE_ID:-}" = "meta_overlayfs" ]; then
                        if [ -d "$MODDIR/system/system_ext" ]; then
                            rm -rf "$MODDIR/system_ext" 2>/dev/null || true
                            ln -sfn ./system/system_ext "$MODDIR/system_ext" 2>/dev/null || _mo_link_ok=0
                        fi
                        if [ -d "$MODDIR/system/product" ]; then
                            rm -rf "$MODDIR/product" 2>/dev/null || true
                            ln -sfn ./system/product "$MODDIR/product" 2>/dev/null || _mo_link_ok=0
                        fi
                    fi
                    if [ "$_mo_link_ok" -eq 1 ]; then
                        _staged=1
                    else
                        rm -rf "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null
                    fi
                else
                    echo "[$(date '+%Y-%m-%d %H:%M:%S')] SELinux system_file labeling/verification failed for staged system/; refusing metamodule delegation" >> "$MODDIR/repatch.log"
                    rm -rf "$MODDIR/system" "$MODDIR/system_ext" "$MODDIR/product" 2>/dev/null
                fi
            else
                rm -rf "$MODDIR/system"
            fi
        fi
    fi
    if [ "$_staged" -eq 1 ]; then
        record_boot_attempt
        if [ -n "${METAMODULE_SIG:-}" ]; then
            printf '%s\n' "$METAMODULE_SIG" > "$MODDIR/.delegated_metamodule" 2>/dev/null
            command -v _aot_sync >/dev/null 2>&1 && _aot_sync "$MODDIR/.delegated_metamodule" "$MODDIR"
        fi
        if [ -n "$_isa" ] && [ "${_oat_staged:-0}" -gt 0 ] 2>/dev/null && command -v jar_to_system_oat_base >/dev/null 2>&1; then
            _srv_oat_core="$(target_to_module_rel "$(jar_to_system_oat_base "$SERVICES_DST" "$_isa")")"
            _miui_oat_core="$(target_to_module_rel "$(jar_to_system_oat_base "$MIUI_DST" "$_isa")")"
            if [ -n "$_srv_oat_core" ] && [ -n "$_miui_oat_core" ] && \
               [ -s "$MODDIR/system/${_srv_oat_core}.odex" ] && [ -s "$MODDIR/system/${_srv_oat_core}.vdex" ] && \
               [ -s "$MODDIR/system/${_miui_oat_core}.odex" ] && [ -s "$MODDIR/system/${_miui_oat_core}.vdex" ]; then
                _oat_core_ok=1
            fi
        fi
        if [ "$_oat_core_ok" -eq 1 ]; then
            command -v purge_legacy_dalvik_cache >/dev/null 2>&1 && purge_legacy_dalvik_cache "$MODDIR/cache" "$_isa"
            rm -f "$MODDIR/replace_cache_once" 2>/dev/null
            echo "[$(date '+%Y-%m-%d %H:%M:%S')] staged $_oat_staged system-trusted AOT artifact(s) into system/ overlay for ${METAMODULE_ID:-?}" >> "$MODDIR/repatch.log"
        else
            if [ "${_oat_staged:-0}" -gt 0 ] 2>/dev/null; then
                # Purge partial overlay AOT files before falling back to /data/dalvik-cache
                # so ART never sees half-staged system-trusted OAT alongside dalvik-cache.
                if [ "$_src_in_system" -eq 0 ] && [ -d "$MODDIR/system" ]; then
                    rm -rf "$MODDIR/system/framework/oat" "$MODDIR/system/system_ext/framework/oat" "$MODDIR/system/product/framework/oat" 2>/dev/null || true
                    find "$MODDIR/system" -path '*/oat/*' -exec rm -f {} \; 2>/dev/null || true
                    find "$MODDIR/system" -type d -name oat -exec rm -rf {} \; 2>/dev/null || true
                fi
                echo "[$(date '+%Y-%m-%d %H:%M:%S')] partial system-trusted AOT staging ($_oat_staged file(s), missing core services/miui-services pair); cleaned partial overlay AOT and deploying dalvik-cache fallback" >> "$MODDIR/repatch.log"
            fi
            deploy_aot_cache
        fi
        rm -f "$MODDIR/skip_mount"
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] framework mount delegated to metamodule ${METAMODULE_ID:-?} via system/ (skip_mount cleared): $_srv_rel $(wc -c < "$MODDIR/system/$_srv_rel" 2>/dev/null) bytes, $_miui_rel $(wc -c < "$MODDIR/system/$_miui_rel" 2>/dev/null) bytes" >> "$MODDIR/repatch.log"
        exit 0
    fi
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] metamodule overlay staging unavailable, falling back to in-memory stealth mount" >> "$MODDIR/repatch.log"
fi

if [ -n "${METAMODULE_ID:-}" ]; then
    if [ -n "${METAMODULE_SKIP_REASON:-}" ]; then
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] metamodule ${METAMODULE_ID} skipped (${METAMODULE_SKIP_REASON}); using in-memory stealth mount (skip_mount kept so ${METAMODULE_ID} continues mounting other modules)" >> "$MODDIR/repatch.log"
    else
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] metamodule ${METAMODULE_ID} not used for delegation; using in-memory stealth mount (a metamodule that overlays /system/framework afterwards can hide it)" >> "$MODDIR/repatch.log"
    fi
fi

# Not delegating: drop only a staging tree we own - never one holding the
# published sources - and keep skip_mount enforced so no root manager
# auto-mounts our on-disk module directory into the namespace.
if [ "$_src_in_system" -eq 0 ]; then
    rm -rf "$MODDIR/system"
    [ -L "$MODDIR/system_ext" ] && rm -f "$MODDIR/system_ext" 2>/dev/null
    [ -L "$MODDIR/product" ] && rm -f "$MODDIR/product" 2>/dev/null
fi
touch "$MODDIR/skip_mount"

# Mount transactionally with automatic rollback on any failure
MOUNTED_TARGETS=""

rollback_mounts() {
    for _tgt in $MOUNTED_TARGETS; do
        umount -l "$_tgt" 2>/dev/null || umount "$_tgt" 2>/dev/null || true
    done
    cleanup_aot_leftovers
}

# Checks whether an existing mount at $1 is foreign (neither absent nor ours).
# Returns 0 if safe to mount (unmounting our own previous mount if present), 1 if foreign.
_prepare_stealth_target() {
    _pst_dst="$1"
    _pst_info=$(awk -v tgt="$_pst_dst" '
        $5 == tgt {
            r = $4;
            for (i = 6; i <= NF; i++) {
                if ($i == "-") { src = $(i+2); break; }
            }
        }
        END { if (src != "") print src, r; }
    ' /proc/self/mountinfo 2>/dev/null)
    [ -z "$_pst_info" ] && return 0
    _pst_src="${_pst_info%% *}"
    _pst_root="${_pst_info#* }"
    _pst_owned=0
    case "$_pst_src" in
        fcm_stage|"$MODDIR"/*|/data/adb/modules/fcm_notification_fix/*|/data/adb/modules_update/fcm_notification_fix/*)
            _pst_owned=1 ;;
    esac
    case "$_pst_root" in
        /adb/modules/fcm_notification_fix/*|/adb/modules_update/fcm_notification_fix/*)
            _pst_owned=1 ;;
    esac
    if [ "$_pst_owned" -eq 1 ]; then
        umount "$_pst_dst" 2>/dev/null || umount -l "$_pst_dst" 2>/dev/null || true
        return 0
    fi
    return 1
}

# Mounts archived system-trusted AOT artifacts (.odex/.vdex/optional .art) over
# existing stock /system/.../oat/<isa>/ targets via a single transient tmpfs
# (no noexec, u:object_r:system_file:s0) so system_server gets real r-xp AOT
# without a metamodule. Never aborts boot on individual artifact failures.
mount_stealth_system_aot() {
    _msa_mod="$1"
    _msa_isa="$2"
    STEALTH_AOT_MOUNTED=0
    STEALTH_AOT_CORE_OK=0

    [ -n "$_msa_mod" ] && [ -n "$_msa_isa" ] || return 1
    command -v recover_aot_cache_dir >/dev/null 2>&1 || return 1
    recover_aot_cache_dir "$_msa_mod/cache" "$_msa_isa" || return 1

    _msa_cdir="$_msa_mod/cache/$_msa_isa"
    _msa_map="$_msa_cdir/${AOT_SYS_MAP:-.sysmap}"
    [ -s "$_msa_map" ] || return 1

    # RAM budget guard: skip under severe memory pressure; core-only below 1 GB.
    _msa_mem="$(awk '/^MemAvailable:/ { print $2; exit }' /proc/meminfo 2>/dev/null | tr -cd '0-9')"
    _msa_core_only=0
    if [ -n "$_msa_mem" ]; then
        if [ "$_msa_mem" -lt 384000 ]; then
            echo "[$(date '+%Y-%m-%d %H:%M:%S')] stealth AOT skipped (low MemAvailable=${_msa_mem} kB)" >> "$MODDIR/repatch.log"
            return 1
        elif [ "$_msa_mem" -lt 1048576 ]; then
            _msa_core_only=1
        fi
    fi

    _msa_groups="$(awk -F'|' '
        NF < 2 { next }
        {
            name = $1; tgt = $2
            if (name == "" || name ~ /\// || name ~ /^\./) next
            if (tgt == "" || index(tgt, "..") > 0) next
            if (tgt !~ /^\/(system|system_ext|product)\//) next
            if (tgt ~ /\.odex$/) {
                base = substr(tgt, 1, length(tgt) - 5)
                if (!(base in seen)) { seen[base] = 1; order[++nb] = base }
                on[base] = name; ot[base] = tgt
            } else if (tgt ~ /\.vdex$/) {
                base = substr(tgt, 1, length(tgt) - 5)
                if (!(base in seen)) { seen[base] = 1; order[++nb] = base }
                vn[base] = name; vt[base] = tgt
            } else if (tgt ~ /\.art$/) {
                base = substr(tgt, 1, length(tgt) - 4)
                if (!(base in seen)) { seen[base] = 1; order[++nb] = base }
                an[base] = name; at[base] = tgt
            }
        }
        END {
            for (i = 1; i <= nb; i++) {
                b = order[i]
                if (on[b] != "" && vn[b] != "") {
                    print on[b] "|" ot[b] "|" vn[b] "|" vt[b] "|" an[b] "|" at[b]
                }
            }
        }
    ' "$_msa_map" 2>/dev/null)"
    [ -n "$_msa_groups" ] || return 1

    _msa_du_kb="$(du -sk "$_msa_cdir" 2>/dev/null | awk '{print $1}' | tr -cd '0-9')"
    _msa_du_kb="${_msa_du_kb:-0}"
    _msa_size_mb=$(( (_msa_du_kb + 32768 + 1023) / 1024 ))
    [ "$_msa_size_mb" -lt 180 ] && _msa_size_mb=180
    if [ -n "$_msa_mem" ] && [ "$_msa_mem" -gt 0 ]; then
        _msa_cap_mb=$(( _msa_mem / 3072 ))
        [ "$_msa_cap_mb" -lt 64 ] && _msa_cap_mb=64
        [ "$_msa_size_mb" -gt "$_msa_cap_mb" ] && _msa_size_mb="$_msa_cap_mb"
    fi

    _msa_tmp="/dev/.fcm_stage_aot_$$"
    mkdir -p "$_msa_tmp" || return 1
    if ! mount -t tmpfs -o mode=0755,size=${_msa_size_mb}M fcm_stage "$_msa_tmp" 2>/dev/null; then
        rm -rf "$_msa_tmp" 2>/dev/null
        return 1
    fi

    _msa_srv_ok=0
    _msa_miui_ok=0
    STEALTH_AOT_TARGETS=""
    _msa_old_ifs="$IFS"
    IFS='
'
    for _msa_row in $_msa_groups; do
        IFS="$_msa_old_ifs"
        [ -n "$_msa_row" ] || continue
        _on=""; _ot=""; _vn=""; _vt=""; _an=""; _at=""
        IFS='|' read -r _on _ot _vn _vt _an _at <<EOF
$_msa_row
EOF
        IFS="$_msa_old_ifs"

        if [ "$_msa_core_only" -eq 1 ]; then
            case "$_ot" in
                */services.odex|*/miui-services.odex) ;;
                *) continue ;;
            esac
        fi

        # Require both archive files and existing stock target files
        [ -s "$_msa_cdir/$_on" ] && [ -s "$_msa_cdir/$_vn" ] || continue
        [ -f "$_ot" ] && [ -f "$_vt" ] || continue

        _use_art=0
        if [ -n "$_an" ] && [ -n "$_at" ] && [ -s "$_msa_cdir/$_an" ] && [ -f "$_at" ]; then
            _use_art=1
        fi

        # Validate no foreign mount owns any target in this JAR's OAT set
        _prepare_stealth_target "$_ot" || continue
        _prepare_stealth_target "$_vt" || continue
        if [ "$_use_art" -eq 1 ] && ! _prepare_stealth_target "$_at"; then
            _use_art=0
        fi

        # Stage copy + size check + 0644/0:0/system_file
        _st_o="$_msa_tmp/$_on"
        _st_v="$_msa_tmp/$_vn"
        _sz_o=$(wc -c < "$_msa_cdir/$_on" 2>/dev/null || echo 0)
        _sz_v=$(wc -c < "$_msa_cdir/$_vn" 2>/dev/null || echo 0)
        if ! cp -f "$_msa_cdir/$_on" "$_st_o" 2>/dev/null || ! cp -f "$_msa_cdir/$_vn" "$_st_v" 2>/dev/null; then
            rm -f "$_st_o" "$_st_v" 2>/dev/null
            continue
        fi
        if [ "$(wc -c < "$_st_o" 2>/dev/null || echo 0)" -ne "$_sz_o" ] || \
           [ "$(wc -c < "$_st_v" 2>/dev/null || echo 0)" -ne "$_sz_v" ]; then
            rm -f "$_st_o" "$_st_v" 2>/dev/null
            continue
        fi
        chmod 0644 "$_st_o" "$_st_v" 2>/dev/null || true
        chown 0:0 "$_st_o" "$_st_v" 2>/dev/null || true
        if ! "$_CHCON_BIN" u:object_r:system_file:s0 "$_st_o" 2>/dev/null || \
           ! "$_CHCON_BIN" u:object_r:system_file:s0 "$_st_v" 2>/dev/null; then
            rm -f "$_st_o" "$_st_v" 2>/dev/null
            continue
        fi

        _st_a=""
        if [ "$_use_art" -eq 1 ]; then
            _st_a="$_msa_tmp/$_an"
            _sz_a=$(wc -c < "$_msa_cdir/$_an" 2>/dev/null || echo 0)
            if cp -f "$_msa_cdir/$_an" "$_st_a" 2>/dev/null && \
               [ "$(wc -c < "$_st_a" 2>/dev/null || echo 0)" -eq "$_sz_a" ]; then
                chmod 0644 "$_st_a" 2>/dev/null || true
                chown 0:0 "$_st_a" 2>/dev/null || true
                "$_CHCON_BIN" u:object_r:system_file:s0 "$_st_a" 2>/dev/null || _use_art=0
            else
                _use_art=0
            fi
            [ "$_use_art" -eq 0 ] && rm -f "$_st_a" 2>/dev/null
        fi

        # Atomic per-JAR bind + remount,ro,bind (rollback this JAR's set on partial failure)
        _jar_mounted=""
        _jar_ok=1
        if mount -o bind "$_st_o" "$_ot" 2>/dev/null && mount -o remount,ro,bind "$_ot" 2>/dev/null; then
            _jar_mounted="$_ot"
        else
            umount -l "$_ot" 2>/dev/null || true
            _jar_ok=0
        fi
        if [ "$_jar_ok" -eq 1 ]; then
            if mount -o bind "$_st_v" "$_vt" 2>/dev/null && mount -o remount,ro,bind "$_vt" 2>/dev/null; then
                _jar_mounted="$_jar_mounted $_vt"
            else
                umount -l "$_vt" 2>/dev/null || true
                _jar_ok=0
            fi
        fi
        if [ "$_jar_ok" -eq 1 ] && [ "$_use_art" -eq 1 ]; then
            if mount -o bind "$_st_a" "$_at" 2>/dev/null && mount -o remount,ro,bind "$_at" 2>/dev/null; then
                _jar_mounted="$_jar_mounted $_at"
            else
                umount -l "$_at" 2>/dev/null || true
                _jar_ok=0
            fi
        fi

        if [ "$_jar_ok" -eq 1 ]; then
            STEALTH_AOT_TARGETS="$STEALTH_AOT_TARGETS $_jar_mounted"
            STEALTH_AOT_MOUNTED=$((STEALTH_AOT_MOUNTED + 2 + _use_art))
            case "$_ot" in
                */services.odex) _msa_srv_ok=1 ;;
                */miui-services.odex) _msa_miui_ok=1 ;;
            esac
        else
            for _rb in $_jar_mounted; do
                umount -l "$_rb" 2>/dev/null || umount "$_rb" 2>/dev/null || true
            done
            # Delete rolled-back staged files from tmpfs immediately so they do
            # not stay pinned in RAM for the rest of the boot while sibling
            # bind-mounts keep the tmpfs superblock alive.
            rm -f "$_st_o" "$_st_v" 2>/dev/null || true
            [ -n "$_st_a" ] && rm -f "$_st_a" 2>/dev/null || true
        fi
    done
    IFS="$_msa_old_ifs"

    if [ "$_msa_srv_ok" -eq 1 ] && [ "$_msa_miui_ok" -eq 1 ]; then
        STEALTH_AOT_CORE_OK=1
        MOUNTED_TARGETS="$MOUNTED_TARGETS $STEALTH_AOT_TARGETS"
    elif [ "$STEALTH_AOT_MOUNTED" -gt 0 ]; then
        # Partial stealth AOT without both core pairs: undo every partial AOT
        # bind-mount and clear tmpfs before falling back to /data/dalvik-cache.
        for _rb in $STEALTH_AOT_TARGETS; do
            umount -l "$_rb" 2>/dev/null || umount "$_rb" 2>/dev/null || true
        done
        rm -rf "$_msa_tmp"/* 2>/dev/null || true
        STEALTH_AOT_TARGETS=""
    fi

    umount -l "$_msa_tmp" 2>/dev/null || true
    rm -rf "$_msa_tmp" 2>/dev/null || true

    [ "$STEALTH_AOT_MOUNTED" -gt 0 ]
}

if mount_stealth_jar "$SERVICES_SRC" "$SERVICES_DST" "services.jar"; then
    MOUNTED_TARGETS="$MOUNTED_TARGETS $SERVICES_DST"
else
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] ERROR: failed to stealth-mount services.jar" >> "$MODDIR/repatch.log"
    rollback_mounts
    exit 0
fi

if mount_stealth_jar "$MIUI_SRC" "$MIUI_DST" "miui-services.jar"; then
    MOUNTED_TARGETS="$MOUNTED_TARGETS $MIUI_DST"
else
    echo "[$(date '+%Y-%m-%d %H:%M:%S')] ERROR: failed to stealth-mount miui-services.jar to $MIUI_DST, rolling back" >> "$MODDIR/repatch.log"
    rollback_mounts
    exit 0
fi

record_boot_attempt
_isa="$(resolve_isa 2>/dev/null)"
if [ -n "$_isa" ] && mount_stealth_system_aot "$MODDIR" "$_isa"; then
    if [ "$STEALTH_AOT_CORE_OK" -eq 1 ]; then
        command -v purge_legacy_dalvik_cache >/dev/null 2>&1 && purge_legacy_dalvik_cache "$MODDIR/cache" "$_isa"
        rm -f "$MODDIR/replace_cache_once" 2>/dev/null
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] stealth-mounted $STEALTH_AOT_MOUNTED system-trusted AOT artifact(s) (core_ok=1)" >> "$MODDIR/repatch.log"
    else
        echo "[$(date '+%Y-%m-%d %H:%M:%S')] rolled back $STEALTH_AOT_MOUNTED partial system-trusted stealth AOT mount(s) (core_ok=0); deploying dalvik-cache fallback" >> "$MODDIR/repatch.log"
        deploy_aot_cache
    fi
else
    deploy_aot_cache
fi

_ok_srv=no; grep -aqm1 FcmWakeFilter "$SERVICES_DST" 2>/dev/null && _ok_srv=yes
_ok_miui=no; grep -aqm1 FcmWakeFilter "$MIUI_DST" 2>/dev/null && _ok_miui=yes
echo "[$(date '+%Y-%m-%d %H:%M:%S')] stealth mount done: $SERVICES_DST ($(wc -c < "$SERVICES_SRC" 2>/dev/null) bytes, patched=$_ok_srv), $MIUI_DST ($(wc -c < "$MIUI_SRC" 2>/dev/null) bytes, patched=$_ok_miui)" >> "$MODDIR/repatch.log"
