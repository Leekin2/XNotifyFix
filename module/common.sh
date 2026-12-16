#!/system/bin/sh
# ==============================================================================
# HyperOS FCM Notification Fix - shared shell helpers
# ==============================================================================
# Sourced by customize.sh (install time) and repatch.sh (post-OTA re-patch), so
# both resolve the ROM profile and inspect jars with exactly the same rules. Any
# drift between them would mean the re-patch resolves a different patcher
# strategy than the install did.
# ==============================================================================

# Shared atomic directory-based mutex for config/backup/module.prop writes.
# Fails fast if the parent directory does not exist; reclaims dead-PID locks.
acquire_file_lock() {
    _afl_dir="$1"
    _afl_tries="${2:-30}"
    [ -n "$_afl_dir" ] || return 1
    case "$_afl_dir" in
        */*) [ -d "${_afl_dir%/*}" ] || return 1 ;;
    esac
    while [ "$_afl_tries" -gt 0 ]; do
        if mkdir "$_afl_dir" 2>/dev/null; then
            echo "$$" > "$_afl_dir/pid" 2>/dev/null || true
            return 0
        fi
        _afl_tries=$((_afl_tries - 1))
        _afl_pid=$(cat "$_afl_dir/pid" 2>/dev/null | tr -cd '0-9')
        if [ -n "$_afl_pid" ]; then
            if ! kill -0 "$_afl_pid" 2>/dev/null; then
                # Atomically rename stale lock before removal so two concurrent
                # waiters cannot delete each other's newly created lock.
                if mv "$_afl_dir" "${_afl_dir}.stale.$$" 2>/dev/null; then
                    rm -rf "${_afl_dir}.stale.$$" 2>/dev/null || true
                fi
                continue
            fi
        else
            _afl_now=$(date +%s 2>/dev/null || echo 0)
            _afl_ts=$(stat -c %Y "$_afl_dir" 2>/dev/null || echo 0)
            if [ "$_afl_now" -gt 0 ] && [ "$_afl_ts" -gt 0 ] && [ $((_afl_now - _afl_ts)) -gt 60 ]; then
                if mv "$_afl_dir" "${_afl_dir}.stale.$$" 2>/dev/null; then
                    rm -rf "${_afl_dir}.stale.$$" 2>/dev/null || true
                fi
                continue
            fi
        fi
        if ! sleep 0.1 2>/dev/null; then
            # BusyBox without float sleep: fall back to 1s step and bound total wait to ~5s.
            sleep 1
            _afl_tries=$((_afl_tries - 5))
        fi
    done
    return 1
}

release_file_lock() {
    _rfl_dir="$1"
    [ -n "$_rfl_dir" ] && [ -d "$_rfl_dir" ] || return 0
    _rfl_pid=$(cat "$_rfl_dir/pid" 2>/dev/null | tr -cd '0-9')
    if [ -z "$_rfl_pid" ] || [ "$_rfl_pid" = "$$" ]; then
        rm -rf "$_rfl_dir" 2>/dev/null || true
    fi
}

# PowerKeeper state touched by the module is stored in stock_settings.conf.
# Each userTable backup records both row existence and the bgControl value so
# restoration can remove rows that the module had to create.
backup_powerkeeper_state() {
    _pk_conf="$1"
    [ -n "$_pk_conf" ] || return 1

    if ! grep -q '^powerkeeper_gms_control=' "$_pk_conf" 2>/dev/null; then
        _pk_gms_ctrl=$(content query --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
          --where "name='gms_control'" 2>/dev/null)
        _pk_query_status=$?
        [ "$_pk_query_status" -eq 0 ] || return 1
        [ -n "$_pk_gms_ctrl" ] || return 1
        _pk_gms_ctrl=$(printf '%s\n' "$_pk_gms_ctrl" | LC_ALL=C grep -io 'value=[a-z]*' | head -n1 | cut -d= -f2 | LC_ALL=C tr '[:upper:]' '[:lower:]')
        [ -z "$_pk_gms_ctrl" ] && _pk_gms_ctrl="true"
        echo "powerkeeper_gms_control=${_pk_gms_ctrl}" >> "$_pk_conf"
    fi

    for _pk_pkg in com.google.android.gms com.android.vending; do
        _pk_exists_key="powerkeeper_user:${_pk_pkg}:exists"
        if grep -Fq "${_pk_exists_key}=" "$_pk_conf" 2>/dev/null; then
            continue
        fi

        _pk_row=$(content query --uri content://com.miui.powerkeeper.configure/userTable \
          --where "pkgName='${_pk_pkg}' AND userId=0" 2>/dev/null)
        _pk_query_status=$?
        [ "$_pk_query_status" -eq 0 ] || return 1
        [ -n "$_pk_row" ] || return 1

        if printf '%s\n' "$_pk_row" | grep -Fq "pkgName=${_pk_pkg}"; then
            _pk_bg_control=$(printf '%s\n' "$_pk_row" | grep -o 'bgControl=[^,]*' | cut -d= -f2- | head -n1 | tr -d '\r')
            _pk_bg_control=$(printf '%s' "$_pk_bg_control" | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')
            [ -z "$_pk_bg_control" ] && _pk_bg_control="NULL"
            echo "${_pk_exists_key}=1" >> "$_pk_conf"
            echo "powerkeeper_user:${_pk_pkg}:bg_control=${_pk_bg_control}" >> "$_pk_conf"
        else
            echo "${_pk_exists_key}=0" >> "$_pk_conf"
        fi
    done
}

ensure_powerkeeper_backup() {
    _pk_target_conf="$1"
    [ -n "$_pk_target_conf" ] || return 1
    _pk_lock="${_pk_target_conf}.lock"
    acquire_file_lock "$_pk_lock" 30 || return 1

    _pk_tmp="${_pk_target_conf}.tmp.$$"
    rm -f "$_pk_tmp" 2>/dev/null
    if [ -f "$_pk_target_conf" ]; then
        if ! tr -d '\000' < "$_pk_target_conf" > "$_pk_tmp" 2>/dev/null; then
            release_file_lock "$_pk_lock"
            return 1
        fi
    else
        if ! { : > "$_pk_tmp"; } 2>/dev/null; then
            release_file_lock "$_pk_lock"
            return 1
        fi
    fi

    if ! backup_powerkeeper_state "$_pk_tmp"; then
        rm -f "$_pk_tmp" 2>/dev/null
        release_file_lock "$_pk_lock"
        return 1
    fi

    chmod 0600 "$_pk_tmp" 2>/dev/null || true
    _aot_sync "$_pk_tmp"
    _pk_mv_rc=0
    mv -f "$_pk_tmp" "$_pk_target_conf" 2>/dev/null || _pk_mv_rc=1
    if [ "$_pk_mv_rc" -eq 0 ]; then
        _aot_sync "$(dirname "$_pk_target_conf")"
    else
        rm -f "$_pk_tmp" 2>/dev/null
    fi
    release_file_lock "$_pk_lock"
    return "$_pk_mv_rc"
}

# Single source of truth for disarming PowerKeeper GMS firewall & DNS blocker.
# Used by both service.sh (boot apply) and cgi-bin/exec (WebUI manual toggle):
#   - guards on CN ROM or presence of PowerKeeper gms_control
#   - backs up stock state under lock before mutating
#   - sets gms_control=false
#   - sets com.google.android.gms -> noRestrict and com.android.vending -> miuiAuto
#   - flushes iptables/ip6tables gms_wall chain
# Pass "require-backup" as $2 to abort without mutating if backup fails.
disarm_powerkeeper_gms() {
    _dpk_conf="${1:-}"
    _dpk_mode="${2:-}"
    command -v content >/dev/null 2>&1 || return 1

    if [ -z "${ROM_REGION:-}" ] && command -v detect_rom_profile >/dev/null 2>&1; then
        detect_rom_profile
    fi

    _dpk_has_gms=$(content query --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
      --where "name='gms_control'" 2>/dev/null | grep -o 'value=' | head -n1)
    if [ "${ROM_REGION:-}" != "cn" ] && [ -z "$_dpk_has_gms" ]; then
        return 0
    fi

    if [ -n "$_dpk_conf" ]; then
        if ! ensure_powerkeeper_backup "$_dpk_conf"; then
            [ "$_dpk_mode" = "require-backup" ] && return 1
        fi
    elif [ "$_dpk_mode" = "require-backup" ]; then
        return 1
    fi

    _dpk_status=0
    content call --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
      --method PUT_misc --arg gms_control --extra value:s:false >/dev/null 2>&1 || _dpk_status=1

    # GMS needs noRestrict for uninterrupted FCM socket; Play Store uses miuiAuto
    # to avoid background connection loops on China networks.
    for _dpk_pair in "com.google.android.gms:noRestrict" "com.android.vending:miuiAuto"; do
        _dpk_pkg="${_dpk_pair%%:*}"
        _dpk_bg="${_dpk_pair#*:}"
        _dpk_row=$(content query --uri content://com.miui.powerkeeper.configure/userTable \
          --where "pkgName='${_dpk_pkg}' AND userId=0" 2>/dev/null)
        if printf '%s\n' "$_dpk_row" | grep -Fq "pkgName=${_dpk_pkg}"; then
            content update --uri content://com.miui.powerkeeper.configure/userTable \
              --bind "bgControl:s:${_dpk_bg}" --where "pkgName='${_dpk_pkg}' AND userId=0" >/dev/null 2>&1 || _dpk_status=1
        else
            content insert --uri content://com.miui.powerkeeper.configure/userTable \
              --bind pkgName:s:"${_dpk_pkg}" --bind userId:i:0 --bind "bgControl:s:${_dpk_bg}" >/dev/null 2>&1 || _dpk_status=1
        fi
    done

    iptables -w 2 -F gms_wall >/dev/null 2>&1 || iptables -F gms_wall >/dev/null 2>&1 || true
    ip6tables -w 2 -F gms_wall >/dev/null 2>&1 || ip6tables -F gms_wall >/dev/null 2>&1 || true
    return "$_dpk_status"
}

restore_powerkeeper_state() {
    _pk_conf="$1"
    [ -f "$_pk_conf" ] || return 1
    _pk_restore_status=0

    if grep -q '^powerkeeper_gms_control=' "$_pk_conf" 2>/dev/null; then
        _pk_gms_ctrl=$(awk -F= '$1 == "powerkeeper_gms_control" { print substr($0, index($0, "=") + 1); exit }' "$_pk_conf" 2>/dev/null | tr -d '\r')
        [ -z "$_pk_gms_ctrl" ] && _pk_gms_ctrl="true"
        content call --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
          --method PUT_misc --arg gms_control --extra value:s:"$_pk_gms_ctrl" >/dev/null 2>&1 || _pk_restore_status=1
    fi

    for _pk_pkg in com.google.android.gms com.android.vending; do
        _pk_existed=$(awk -F= -v key="powerkeeper_user:${_pk_pkg}:exists" \
          '$1 == key { print substr($0, index($0, "=") + 1); exit }' "$_pk_conf" 2>/dev/null | tr -d '\r')
        if [ "$_pk_existed" = "0" ]; then
            content delete --uri content://com.miui.powerkeeper.configure/userTable \
              --where "pkgName='${_pk_pkg}' AND userId=0" >/dev/null 2>&1 || _pk_restore_status=1
        elif [ "$_pk_existed" = "1" ]; then
            _pk_bg_control=$(awk -F= -v key="powerkeeper_user:${_pk_pkg}:bg_control" \
              '$1 == key { print substr($0, index($0, "=") + 1); exit }' "$_pk_conf" 2>/dev/null | tr -d '\r')
            if [ -z "$_pk_bg_control" ]; then
                _pk_restore_status=1
                continue
            fi

            _pk_row=$(content query --uri content://com.miui.powerkeeper.configure/userTable \
              --where "pkgName='${_pk_pkg}' AND userId=0" 2>/dev/null)
            _pk_query_status=$?
            if [ "$_pk_query_status" -ne 0 ] || [ -z "$_pk_row" ]; then
                _pk_restore_status=1
                continue
            fi
            if [ "$_pk_bg_control" = "NULL" ] || [ "$_pk_bg_control" = "null" ]; then
                _pk_binding="bgControl:n:"
            else
                _pk_binding="bgControl:s:${_pk_bg_control}"
            fi
            if printf '%s\n' "$_pk_row" | grep -Fq "pkgName=${_pk_pkg}"; then
                content update --uri content://com.miui.powerkeeper.configure/userTable \
                  --bind "$_pk_binding" --where "pkgName='${_pk_pkg}' AND userId=0" >/dev/null 2>&1 || _pk_restore_status=1
            else
                content insert --uri content://com.miui.powerkeeper.configure/userTable \
                  --bind pkgName:s:"$_pk_pkg" --bind userId:i:0 --bind "$_pk_binding" >/dev/null 2>&1 || _pk_restore_status=1
            fi
        fi
    done

    return "$_pk_restore_status"
}

# ==============================================================================
# Per-app FullScreenIntent AppOps
# ==============================================================================
# The ops granted to a package on the FSI list, by name:
#   USE_FULL_SCREEN_INTENT             AOSP; Settings > Apps > Special app access
#                                      > Full screen notifications
#   10020 OP_SHOW_WHEN_LOCKED          MIUI; App info > Other permissions
#   10021 OP_BACKGROUND_START_ACTIVITY MIUI, same screen. This is the op that
#                                      NotificationManagerServiceImpl.checkFullScreenIntent
#                                      passes to noteOpNoThrow before it nulls
#                                      Notification.fullScreenIntent.
# The numeric ops are declared in com.miui.internal.os.MiuiHooks inside
# miui-framework.jar (MIUI_OP_START 10000 .. MIUI_OP_END 10036).
#
# 10008 OP_AUTO_START is deliberately absent: checkFullScreenIntent never reads
# it, so granting it bought nothing for this feature while silently switching on
# an unrelated permission that users keep off on purpose.
FSI_APPOPS="USE_FULL_SCREEN_INTENT 10020 10021"

# Resolve the current mode of one AppOps operation for one package. Prints one of
# allow|ignore|deny|foreground|default, or "unknown" when the op cannot be read -
# callers treat "unknown" as "restore to default" rather than guessing a mode.
# Classify one "<something>: <mode>" line from `cmd appops get` output. Prints
# the mode, or nothing when the line carries none - an empty result is what the
# caller uses to fall through to the next source.
appop_line_mode() {
    case "$1" in
        *": allow"*)      echo "allow" ;;
        *": ignore"*)     echo "ignore" ;;
        *": deny"*)       echo "deny" ;;
        *": foreground"*) echo "foreground" ;;
        *": default"*)    echo "default" ;;
        *)                echo "" ;;
    esac
}

read_appop_mode() {
    _ra_pkg="$1"
    _ra_op="$2"
    _ra_user="${3:-0}"
    case "$_ra_pkg" in
        *:*)
            _ra_user="${_ra_pkg%%:*}"
            _ra_pkg="${_ra_pkg#*:}"
            ;;
    esac
    case "$_ra_user" in
        ""|*[!0-9]*) _ra_user="0" ;;
    esac
    _ra_mode="unknown"
    if [ -z "$_ra_pkg" ] || [ -z "$_ra_op" ]; then
        echo "$_ra_mode"
        return 1
    fi

    if [ "$_ra_user" = "0" ]; then
        _ra_out=$(cmd appops get "$_ra_pkg" "$_ra_op" 2>/dev/null)
    else
        _ra_out=$(cmd appops get --user "$_ra_user" "$_ra_pkg" "$_ra_op" 2>/dev/null)
    fi
    _ra_status=$?
    if [ "$_ra_status" -eq 0 ] && [ -n "$_ra_out" ]; then
        # Four sources, in falling order of precedence. Each is a line of the
        # form "<something>: <mode>", so appop_line_mode classifies all of them.
        #
        #   1. the package record  - what `cmd appops set <pkg> ...` writes, and
        #      therefore what a restore puts back;
        #   2. the uid record, printed as "Uid mode: <OP>: <mode>" - a different
        #      record, but on some packages it is the ONLY line the framework
        #      prints, and reading those as "unknown" is how a restore ends up
        #      writing "default" over a mode the user had set. Measured on
        #      OS3.0.307.0.WNVCNXM: 6 of 154 third-party packages print only this
        #      line for USE_FULL_SCREEN_INTENT - com.vkontakte.android among
        #      them. A restore then writes the uid value as the package mode,
        #      which is not the same record, but preserves the effective answer
        #      under either precedence rule and beats guessing;
        #   3. the op's stated default mode, when the framework prints one;
        #   4. "No operations." - nothing recorded at all, so it sits at default.
        #
        # The name in front of the first colon is compared exactly rather than by
        # regex: a MIUI op is printed wrapped, as "MIUIOP(10021): allow", so
        # anchoring on the bare number never matches.
        _ra_line=$(printf '%s\n' "$_ra_out" | awk -v op="$_ra_op" '
            {
                line = $0
                sub(/^[[:space:]]+/, "", line)
                if (index(line, "Uid mode:") == 1) next
                p = index(line, ":")
                if (p == 0) next
                name = substr(line, 1, p - 1)
                sub(/[[:space:]]+$/, "", name)
                if (name == op || name == "MIUIOP(" op ")") { print line; exit }
            }
        ')
        if [ -n "$_ra_line" ]; then
            # A package record exists and is authoritative. If its mode is one
            # this reader cannot classify, the answer is "unknown" - falling
            # through to the uid record here would restore a value the package
            # never had.
            _ra_mode=$(appop_line_mode "$_ra_line")
        else
            _ra_uid=$(printf '%s\n' "$_ra_out" | awk -v op="$_ra_op" '
                {
                    line = $0
                    sub(/^[[:space:]]+/, "", line)
                    if (index(line, "Uid mode:") != 1) next
                    if (index(line, op) == 0) next
                    print line; exit
                }
            ')
            _ra_mode=$(appop_line_mode "$_ra_uid")

            if [ -z "$_ra_mode" ]; then
                _ra_default=$(printf '%s\n' "$_ra_out" | awk '
                    /^[[:space:]]*Default mode[[:space:]]*:/ { print; exit }
                ')
                _ra_mode=$(appop_line_mode "$_ra_default")
            fi

            if [ -z "$_ra_mode" ]; then
                case "$_ra_out" in
                    *"No operations."*) _ra_mode="default" ;;
                esac
            fi
        fi

        [ -z "$_ra_mode" ] && _ra_mode="unknown"
    fi
    echo "$_ra_mode"
}

# Read one recorded FSI mode back out of a backup file, normalising anything
# missing or unrecognised to "default" - never to "ignore", which is a real mode
# meaning "denied" and is not where an untouched op sits.
saved_fsi_appop_mode() {
    _sf_conf="$1"
    _sf_pkg="$2"
    _sf_op="$3"
    _sf_mode=""
    if [ -n "$_sf_conf" ] && [ -f "$_sf_conf" ]; then
        _sf_mode=$(awk -F= -v key="fsi_appop:${_sf_pkg}:${_sf_op}" '
            $1 == key { print substr($0, index($0, "=") + 1); exit }
        ' "$_sf_conf" 2>/dev/null)
    fi
    case "$_sf_mode" in
        allow|ignore|deny|foreground|default) echo "$_sf_mode" ;;
        *) echo "default" ;;
    esac
}

# Record the pre-grant mode of every FSI op for a package, once. An existing
# record is never overwritten: after the first grant the live mode is the
# module's own "allow", so re-recording would erase the user's real setting.
backup_fsi_appops() {
    _bf_conf="$1"
    _bf_pkg="$2"
    if [ -z "$_bf_conf" ] || [ -z "$_bf_pkg" ]; then
        return 1
    fi
    _bf_lock="${_bf_conf}.lock"
    acquire_file_lock "$_bf_lock" 30 || return 1
    # Braces around the redirect: a failing `>` is reported by the shell before
    # a trailing 2>/dev/null on the command itself can suppress it.
    if [ ! -f "$_bf_conf" ]; then
        if ! { : > "$_bf_conf"; } 2>/dev/null; then
            release_file_lock "$_bf_lock"
            return 1
        fi
    fi

    for _bf_op in $FSI_APPOPS; do
        # Exact key comparison, not a regex: a package name is full of dots.
        awk -F= -v key="fsi_appop:${_bf_pkg}:${_bf_op}" '
            $1 == key { found = 1; exit } END { exit found ? 0 : 1 }
        ' "$_bf_conf" 2>/dev/null && continue
        _bf_mode=$(read_appop_mode "$_bf_pkg" "$_bf_op")
        if ! echo "fsi_appop:${_bf_pkg}:${_bf_op}=${_bf_mode}" >> "$_bf_conf" 2>/dev/null; then
            release_file_lock "$_bf_lock"
            return 1
        fi
    done
    chmod 0600 "$_bf_conf" 2>/dev/null || true
    _aot_sync "$_bf_conf"
    release_file_lock "$_bf_lock"
    return 0
}

# Drop a package's records once its previous state has been put back, so that a
# later re-add captures the restored state instead of the module's own grant.
forget_fsi_appops() {
    _ff_conf="$1"
    _ff_pkg="$2"
    if [ -z "$_ff_conf" ] || [ -z "$_ff_pkg" ]; then
        return 1
    fi
    [ -f "$_ff_conf" ] || return 0
    _ff_lock="${_ff_conf}.lock"
    acquire_file_lock "$_ff_lock" 30 || return 1

    _ff_tmp="${_ff_conf}.tmp.$$"
    # Drop this package's records by exact key prefix. grep would treat the dots
    # in a package name as wildcards and could take a neighbour's records with it.
    if awk -F= -v pfx="fsi_appop:${_ff_pkg}:" '
        index($1, pfx) == 1 { next } { print }
    ' "$_ff_conf" > "$_ff_tmp" 2>/dev/null; then
        chmod 0600 "$_ff_tmp" 2>/dev/null || true
        _aot_sync "$_ff_tmp"
        if mv -f "$_ff_tmp" "$_ff_conf" 2>/dev/null; then
            _aot_sync "$(dirname "$_ff_conf")"
        else
            rm -f "$_ff_tmp" 2>/dev/null
        fi
    else
        rm -f "$_ff_tmp" 2>/dev/null
    fi
    release_file_lock "$_ff_lock"
    return 0
}

# Grant the FSI ops, recording what they were beforehand.
#
# The grant is refused outright when the record could not be written. Granting
# with no record means a later removal has nothing to give back and falls to
# "default", which silently loses an ignore, deny or foreground the user had
# set - the very failure this whole change exists to stop. Refusing costs
# nothing the feature needs: vector 18's bypass makes checkFullScreenIntent
# return before it ever consults 10021, so a listed package keeps its
# full-screen call screen whether or not these ops were granted.
apply_fsi_appops() {
    _af_conf="$1"
    _af_raw_pkg="$2"
    _af_user="${3:-0}"
    _af_pkg="$_af_raw_pkg"
    case "$_af_pkg" in
        *:*)
            _af_user="${_af_pkg%%:*}"
            _af_pkg="${_af_pkg#*:}"
            ;;
    esac
    case "$_af_user" in
        ""|*[!0-9]*) _af_user="0" ;;
    esac
    [ -z "$_af_pkg" ] && return 1

    backup_fsi_appops "$_af_conf" "$_af_raw_pkg" || return 1
    for _af_op in $FSI_APPOPS; do
        if [ "$_af_user" = "0" ]; then
            cmd appops set "$_af_pkg" "$_af_op" allow 2>/dev/null || true
        else
            cmd appops set --user "$_af_user" "$_af_pkg" "$_af_op" allow 2>/dev/null || true
        fi
    done
    return 0
}

# Put every FSI op back to the mode recorded before the module granted it.
# Pass "keep" as the third argument to leave the records in place: uninstall
# needs them to survive into the staged restore conf, so that the boot-time pass
# can repeat the restoration for anything that could not be set while the module
# was being removed.
restore_fsi_appops() {
    _rf_conf="$1"
    _rf_raw_pkg="$2"
    _rf_keep="${3:-}"
    _rf_user="${4:-0}"
    _rf_pkg="$_rf_raw_pkg"
    case "$_rf_pkg" in
        *:*)
            _rf_user="${_rf_pkg%%:*}"
            _rf_pkg="${_rf_pkg#*:}"
            ;;
    esac
    case "$_rf_user" in
        ""|*[!0-9]*) _rf_user="0" ;;
    esac
    [ -z "$_rf_pkg" ] && return 1

    for _rf_op in $FSI_APPOPS; do
        _rf_mode=$(saved_fsi_appop_mode "$_rf_conf" "$_rf_raw_pkg" "$_rf_op")
        if [ "$_rf_user" = "0" ]; then
            cmd appops set "$_rf_pkg" "$_rf_op" "$_rf_mode" 2>/dev/null || true
        else
            cmd appops set --user "$_rf_user" "$_rf_pkg" "$_rf_op" "$_rf_mode" 2>/dev/null || true
        fi
    done
    [ "$_rf_keep" = "keep" ] || forget_fsi_appops "$_rf_conf" "$_rf_raw_pkg"
    return 0
}

# Returns a composite signature that uniquely identifies the OS, partition-level framework jars,
# and carrier/XMS hotfix sub-versions (e.g. 3.0.307.0.WOKCNXM.C11).
# Any change to system, system_ext, or OS build triggers a mismatch.
get_rom_fingerprint() {
    _fp="$(getprop ro.build.fingerprint)"
    _sys_fp="$(getprop ro.system.build.fingerprint)"
    _ext_fp="$(getprop ro.system_ext.build.fingerprint)"
    _inc="$(getprop ro.build.version.incremental)"
    _xms="$(getprop persist.sys.xms.version)"
    [ -z "$_xms" ] && _xms="$(getprop ro.mi.xms.version.incremental)"
    [ -z "$_fp" ] && _fp="$(getprop ro.bootimage.build.fingerprint)"
    [ -z "$_fp" ] && _fp="$_inc"

    echo "${_fp}|${_sys_fp}|${_ext_fp}|${_inc}|${_xms}"
}

# Returns a user-friendly version string for UI display and terminal logging.
# Formats: "OS3.0.307.0.WOKCNXM.C11" or "OS1.0.30.0.UNACNXM" or fallback to incremental.
get_rom_display_version() {
    _inc="$(getprop ro.build.version.incremental)"
    _xms="$(getprop persist.sys.xms.version)"
    [ -z "$_xms" ] && _xms="$(getprop ro.mi.xms.version.incremental)"

    if [ -n "$_inc" ] && [ -n "$_xms" ]; then
        case "$_inc" in
            *"."*"$_xms"*) echo "$_inc" ;;
            *) echo "${_inc}.${_xms}" ;;
        esac
    elif [ -n "$_inc" ]; then
        echo "$_inc"
    else
        echo "$(getprop ro.build.display.id)"
    fi
}

# Compares stored fingerprint against current running fingerprint with full backward
# compatibility. Matches if signatures are identical or if stored is in legacy single-string
# format matching base incremental version (from v1.0 - v1.2 releases).
is_fingerprint_match() {
    _stored="$(printf '%s' "$1" | tr -d '\r\n')"
    _current="$(printf '%s' "$2" | tr -d '\r\n')"
    [ -z "$_stored" ] || [ -z "$_current" ] && return 1
    [ "$_stored" = "$_current" ] && return 0

    # Legacy format fallback (stored has no "|" delimiter from module versions v1.0 - v1.2)
    case "$_stored" in
        *"|"*) ;;
        *)
            _inc="$(getprop ro.build.version.incremental | tr -d '\r\n')"
            [ -n "$_inc" ] && [ "$_stored" = "$_inc" ] && return 0
            case "$_current" in
                *"|"*)
                    _cur_inc="$(echo "$_current" | cut -d'|' -f4 | tr -d '\r\n')"
                    [ -n "$_cur_inc" ] && [ "$_stored" = "$_cur_inc" ] && return 0
                    ;;
            esac
            ;;
    esac

    # Backward fallback when current is single-string and stored is composite
    case "$_current" in
        *"|"*) ;;
        *)
            case "$_stored" in
                *"|"*)
                    _stored_inc="$(echo "$_stored" | cut -d'|' -f4 | tr -d '\r\n')"
                    [ -n "$_stored_inc" ] && [ "$_stored_inc" = "$_current" ] && return 0
                    ;;
            esac
            ;;
    esac

    return 1
}

# Fills ROM_SDK / ROM_OS / ROM_REGION / ROM_INCREMENTAL from the running build.
detect_rom_profile() {
    ROM_SDK="$(getprop ro.build.version.sdk)"
    [ -z "$ROM_SDK" ] && ROM_SDK=0
    ROM_INCREMENTAL="$(getprop ro.build.version.incremental)"

    ROM_OS="hyperos"
    [ "$ROM_SDK" -eq 33 ] && ROM_OS="miui14"

    ROM_REGION="global"
    _explicit_global=0
    case "$ROM_INCREMENTAL" in
        *CNXM*|*cnxm*) ROM_REGION="cn" ;;
        *MIXM*|*mixm*|*EUXM*|*euxm*|*INXM*|*inxm*|*IDXM*|*idxm*|*RUXM*|*ruxm*|*TRXM*|*trxm*|*TWXM*|*twxm*|*JPXM*|*jpxm*|*KRXM*|*krxm*)
            _explicit_global=1 ;;
    esac

    # Prefer immutable ROM build region over user-selectable ro.miui.region;
    # never let a Global user's Settings->Region=China override an explicit Global build.
    _build_region="$(getprop ro.miui.build.region | LC_ALL=C tr '[:upper:]' '[:lower:]')"
    [ -z "$_build_region" ] && _build_region="$(getprop ro.vendor.miui.region | LC_ALL=C tr '[:upper:]' '[:lower:]')"
    if [ "$_explicit_global" -eq 0 ]; then
        [ "$_build_region" = "cn" ] && ROM_REGION="cn"
        if [ "$ROM_REGION" != "cn" ] && [ -z "$_build_region" ]; then
            REGION_PROP="$(getprop ro.miui.region | LC_ALL=C tr '[:upper:]' '[:lower:]')"
            [ "$REGION_PROP" = "cn" ] && ROM_REGION="cn"
        fi
        # Xiaomi.eu / CN-base ported ROMs often omit *CNXM* and change ro.miui.region
        # while retaining CN DomesticPolicyManager inside miui-services.jar.
        if [ "$ROM_REGION" != "cn" ] && [ "$ROM_OS" = "hyperos" ]; then
            _mod_dev="$(getprop ro.product.mod_device | LC_ALL=C tr '[:upper:]' '[:lower:]')"
            case "$_mod_dev" in
                *_global*) ;;
                *)
                    _probe_miui="$(live_miui_services 2>/dev/null || true)"
                    if [ -n "$_probe_miui" ] && grep -aqm1 DomesticPolicyManager "$_probe_miui" 2>/dev/null; then
                        ROM_REGION="cn"
                    fi
                    ;;
            esac
        fi
    fi
}

# Prints a reason and returns 1 when the detected profile has no patcher.
rom_profile_supported() {
    if [ "$ROM_SDK" -lt 33 ]; then
        echo "Unsupported Android version (SDK $ROM_SDK < 33)."
        return 1
    fi
    if [ "$ROM_OS" = "hyperos" ] && [ "$ROM_REGION" = "global" ]; then
        echo "HyperOS Global patcher is not available (only HyperOS China is currently supported)."
        return 1
    fi
    return 0
}

# True while a jar does not carry our injected filter class. Framework dex
# entries are ZIP-stored uncompressed, so the class name is greppable; -m1 stops
# at the first hit instead of scanning the whole 30 MB jar.
is_stock_jar() {
    ! grep -aqm1 FcmWakeFilter "$1" 2>/dev/null
}

# Echoes the live miui-services.jar path across all known partition schemes
# (HyperOS keeps it in /system_ext, some dynamic partition layouts in /system/system_ext,
# older MIUI builds in /system, and select builds in /product).
live_miui_services() {
    for _p in /system_ext/framework/miui-services.jar \
             /system/system_ext/framework/miui-services.jar \
             /system/framework/miui-services.jar \
             /product/framework/miui-services.jar \
             /system/product/framework/miui-services.jar; do
        if [ -f "$_p" ]; then
            echo "$_p"
            return 0
        fi
    done
}


# True when a skip_mount-respecting metamodule (mountify) is active and will
# overlay-mount our system/ layout. When so, post-fs-data.sh hands the framework
# mount to it instead of doing the in-memory stealth self-mount: mountify's
# OverlayFS mounts carry a clean /mnt/vendor source and are read-only, so
# integrity checkers (banking / payment apps) no longer flag a module bind mount
# sitting over /system. Only mountify is keyed on here because it is the one
# metamodule verified to honour skip_mount in metamodule mode (its OTA guard).
# Prints the directory of the active metamodule, if any: the /data/adb/metamodule
# link KernelSU maintains, else an enabled module whose module.prop declares
# metamodule=1/true (the link can be missing on older managers / APatch).
active_metamodule_dir() {
    _amd=""
    if [ -L /data/adb/metamodule ]; then
        _amd="$(readlink -f /data/adb/metamodule 2>/dev/null)"
        if [ -n "$_amd" ] && { [ ! -d "$_amd" ] || [ -f "$_amd/disable" ] || [ -f "$_amd/remove" ]; }; then
            _amd=""
        fi
    fi
    if [ -z "$_amd" ]; then
        for _amp in /data/adb/modules/*/module.prop; do
            [ -f "$_amp" ] || continue
            grep -Eqi '^metamodule=(1|true)[[:space:]]*$' "$_amp" 2>/dev/null || continue
            _amd="${_amp%/module.prop}"
            [ -f "$_amd/disable" ] || [ -f "$_amd/remove" ] || break
            _amd=""
        done
    fi
    [ -n "$_amd" ] && printf '%s\n' "$_amd"
}

# Enabled modules other than this one that also ship services.jar or
# miui-services.jar. Under an overlay metamodule only one copy of a file can be
# on top, so a second module carrying the same jars (DisableApkVerification and
# similar framework patches) silently decides which framework boots.
framework_jar_conflicts() {
    _fjc=""
    for _fjm in /data/adb/modules/*; do
        [ -d "$_fjm" ] || continue
        _fjid="${_fjm##*/}"
        [ "$_fjid" = "fcm_notification_fix" ] && continue
        [ -f "$_fjm/disable" ] || [ -f "$_fjm/remove" ] && continue
        for _fjr in system/framework/services.jar \
                    system/system_ext/framework/miui-services.jar system_ext/framework/miui-services.jar \
                    system/product/framework/miui-services.jar product/framework/miui-services.jar \
                    system/framework/miui-services.jar; do
            if [ -f "$_fjm/$_fjr" ]; then
                _fjc="$_fjc $_fjid"
                break
            fi
        done
    done
    printf '%s\n' "${_fjc# }"
}

metamodule_will_mount() {
    METAMODULE_ID=""
    _mmp="$(active_metamodule_dir)"
    [ -n "$_mmp" ] || return 1
    [ -f "$_mmp/metamount.sh" ] || return 1
    [ -f "$_mmp/disable" ] && return 1
    [ -f "$_mmp/remove" ] && return 1
    METAMODULE_ID="$(basename "$_mmp")"

    # Hybrid Mount (hybrid_mount / hybrid-mount): mounts at KernelSU metamount /
    # APatch post-mount, after every post-fs-data.sh, honours skip_mount and maps
    # system/system_ext and system/product like mountify. Check both config dirs.
    case "$METAMODULE_ID" in
        *hybrid*)
            for _hm_cfg in /data/adb/hybrid_mount/config.toml /data/adb/hybrid-mount/config.toml; do
                [ -f "$_hm_cfg" ] || continue
                if awk '
                    {
                        line = $0
                        sub(/#.*/, "", line)
                    }
                    line ~ /^[[:space:]]*\[/ {
                        insec = (line ~ /^[[:space:]]*\[rules\.["'\'']?fcm_notification_fix["'\'']?\][[:space:]]*$/)
                        next
                    }
                    insec && line ~ /^[[:space:]]*(default_)?mode[[:space:]]*=[[:space:]]*["'\'']ignore["'\''][[:space:]]*$/ { found = 1 }
                    END { exit found ? 0 : 1 }
                ' "$_hm_cfg" 2>/dev/null; then
                    return 1
                fi
            done
            return 0
            ;;
        meta-overlayfs|meta_overlayfs)
            # KernelSU v2 official default metamodule: honours skip_mount and
            # overlays module/system/ over /system and top-level partitions.
            return 0
            ;;
    esac

    # NoMount (VFS path redirection, no mounts at all): its metamount.sh adds an
    # `nm rule add <virtual> <real>` for every file under a module's system/ tree,
    # skipping modules that carry skip_mount, and maps system/system_ext,
    # system/product the same way mountify does. It runs after every module's
    # post-fs-data.sh, so the firmware guard above still decides first. It has no
    # per-module config; only its own safe mode (/data/adb/nomount/disable) stops it.
    if [ "$METAMODULE_ID" = "nomount" ]; then
        [ -f /data/adb/nomount/disable ] && return 1
        return 0
    fi
    [ "$METAMODULE_ID" = "mountify" ] || return 1

    # mountify modes: 2 auto (mounts every module with system/), 1 manual (needs
    # us in modules.txt), 0/other disabled. Only delegate when it will mount us.
    _cfg="/data/adb/mountify/config.sh"
    _mode="$(sed -n 's/^[[:space:]]*mountify_mounts=\([0-9]\).*/\1/p' "$_cfg" 2>/dev/null | tail -n1)"
    [ -z "$_mode" ] && _mode=2
    case "$_mode" in
        2) return 0 ;;
        1) grep -Eq '^[[:space:]]*fcm_notification_fix([[:space:]]|$)' /data/adb/mountify/modules.txt 2>/dev/null && return 0
           return 1 ;;
        *) return 1 ;;
    esac
}

# True only when the live framework targets map 1:1 onto mountify's OverlayFS
# target scheme: module/system/<dir> -> /system/<dir> (single depth) or /<top>
# for top-level partition names (system_ext, product, ...). Paths nested under
# /system/<partition>/ (e.g. /system/system_ext/...) would land at the wrong
# mountpoint, so those layouts self-mount instead of delegating.
mountify_maps_cleanly() {
    [ "$1" = "/system/framework/services.jar" ] || return 1
    case "$2" in
        /system_ext/framework/miui-services.jar) return 0 ;;
        /product/framework/miui-services.jar) return 0 ;;
        /system/framework/miui-services.jar) return 0 ;;
        *) return 1 ;;
    esac
}

# Maps an absolute framework target to its path INSIDE the module's system/ tree,
# matching how mountify re-mounts it: module/system/<dir> is overlaid at
# /system/<dir>, while a top-level partition dir (system_ext, product, ...) is
# overlaid at /<dir>. So /system/framework/x -> framework/x, but
# /system_ext/framework/x -> system_ext/framework/x.
target_to_module_rel() {
    case "$1" in
        /system/*) printf '%s\n' "${1#/system/}" ;;
        /*) printf '%s\n' "${1#/}" ;;
    esac
}

# Pre-compiles system_server framework jars with dex2oat using full speed AOT
# so that the runtime never suffers from interpreter or JIT lag.
# Returns 0 on success, 1 on failure / missing dex2oat.
# Locates the dex2oat binary, or prints nothing when the device has none.
resolve_dex2oat() {
    if command -v dex2oat64 >/dev/null 2>&1; then
        command -v dex2oat64
    elif command -v dex2oat >/dev/null 2>&1; then
        command -v dex2oat
    elif [ -f "/apex/com.android.art/bin/dex2oat64" ]; then
        echo "/apex/com.android.art/bin/dex2oat64"
    elif [ -f "/system/bin/dex2oat64" ]; then
        echo "/system/bin/dex2oat64"
    elif [ -f "/apex/com.android.art/bin/dex2oat" ]; then
        echo "/apex/com.android.art/bin/dex2oat"
    elif [ -f "/apex/com.android.runtime/bin/dex2oat" ]; then
        echo "/apex/com.android.runtime/bin/dex2oat"
    elif [ -f "/system/bin/dex2oat" ]; then
        echo "/system/bin/dex2oat"
    fi
}

# Instruction set name dex2oat expects for this device.
resolve_isa() {
    _isa="$(getprop ro.bionic.arch)"
    if [ -z "$_isa" ]; then
        case "$(getprop ro.product.cpu.abi)" in
            arm64*|aarch64*) _isa="arm64" ;;
            armeabi*|armv7*) _isa="arm" ;;
            x86_64*)         _isa="x86_64" ;;
            x86*)            _isa="x86" ;;
            *)               _isa="arm64" ;;
        esac
    fi
    echo "$_isa"
}

# Runs ART's own verifier over the patched jars before anything can mount them.
#
# A bytecode injection that resolves a register or a type wrongly still produces a
# structurally valid DEX: the register index is in range and every reference links, so
# the patcher's own LinkageVerifier passes it. It fails only when ART verifies the class
# while starting system_server - at which point the device never finishes booting and
# there is no comfortable way to read the error off it. dex2oat reaches the same verdict
# at install time with --compiler-filter=verify --abort-on-hard-verifier-error, where the
# answer is still useful: the install can simply refuse.
#
# Unresolved references to classes outside the jar are soft failures and do not abort,
# so no class-loader context is needed here; type confusion of the kind a mis-resolved
# parameter register produces is a hard failure, which is exactly what we want to catch.
#
# Returns 0 when both jars verify, 2 when the device has no dex2oat at all - nothing can
# be asserted there, and the install proceeds as it did before this check existed - and 1
# on failure, with VERIFY_FAILED_JAR and VERIFY_FAILED_REASON set.
#
# Anything that goes wrong once dex2oat *is* available fails closed. A gate that reports a
# pass it never actually performed is worse than no gate, because the install then claims
# the jars were verified when they were not.
verify_patched_jars() {
    VERIFY_FAILED_JAR=""
    VERIFY_FAILED_REASON=""

    _vp_dex2oat="$(resolve_dex2oat)"
    [ -z "$_vp_dex2oat" ] && return 2
    _vp_isa="$(resolve_isa)"

    _vp_tmp="${TMPDIR:-/data/local/tmp}/fcm_verify.$$"
    if ! mkdir -p "$_vp_tmp" 2>/dev/null; then
        VERIFY_FAILED_JAR="$_vp_tmp"
        VERIFY_FAILED_REASON="cannot create the verifier workspace, so the jars were left unverified"
        return 1
    fi

    _vp_variant="$(getprop "dalvik.vm.isa.${_vp_isa}.variant" 2>/dev/null | tr -d '\r\n')"
    _vp_features="$(getprop "dalvik.vm.isa.${_vp_isa}.features" 2>/dev/null | tr -d '\r\n')"

    # Fallback multi-boot-image list only used if ART's default boot-image discovery fails.
    _vp_boot_image=""
    for _vp_base in \
        "/data/misc/apexdata/com.android.art/dalvik-cache" \
        "/system/framework" \
        "/apex/com.android.art/javalib"; do
        if [ -f "$_vp_base/$_vp_isa/boot.art" ]; then
            _vp_boot_image="$_vp_base/boot.art"
            if [ -f "$_vp_base/$_vp_isa/boot-framework-adservices.art" ]; then
                _vp_boot_image="${_vp_boot_image}:$_vp_base/boot-framework-adservices.art"
            fi
            break
        fi
    done

    _vp_zyg_pid="$(pidof zygote64 2>/dev/null || pidof zygote 2>/dev/null || echo 1)"
    _vp_zyg_pid="${_vp_zyg_pid%% *}"
    _vp_bcp="${BOOTCLASSPATH:-}"
    [ -z "$_vp_bcp" ] && _vp_bcp="$(cat "/proc/$_vp_zyg_pid/environ" 2>/dev/null | tr '\0' '\n' | grep '^BOOTCLASSPATH=' | cut -d= -f2-)"
    [ -z "$_vp_bcp" ] && _vp_bcp="$(cat /proc/1/environ 2>/dev/null | tr '\0' '\n' | grep '^BOOTCLASSPATH=' | cut -d= -f2-)"
    _vp_d2obcp="${DEX2OATBOOTCLASSPATH:-}"
    [ -z "$_vp_d2obcp" ] && _vp_d2obcp="$(cat "/proc/$_vp_zyg_pid/environ" 2>/dev/null | tr '\0' '\n' | grep '^DEX2OATBOOTCLASSPATH=' | cut -d= -f2-)"
    [ -z "$_vp_d2obcp" ] && _vp_d2obcp="$(cat /proc/1/environ 2>/dev/null | tr '\0' '\n' | grep '^DEX2OATBOOTCLASSPATH=' | cut -d= -f2-)"

    _vp_s1="${1:-}"
    _vp_d1="${2:-}"
    _vp_s2="${3:-}"
    _vp_d2="${4:-}"
    _vp_status=0

    _vp_check_one() {
        _vp_jar="$1"
        _vp_dst="$2"
        _vp_idx="$3"
        if [ -z "$_vp_jar" ] || [ ! -f "$_vp_jar" ]; then
            VERIFY_FAILED_JAR="${_vp_dst:-$_vp_jar}"
            VERIFY_FAILED_REASON="expected patched jar is missing: ${_vp_jar:-<empty>}"
            return 1
        fi

        # Omit --boot-image and -Xbootclasspath on primary invocation (matching artd)
        # so ART auto-loads all runtime boot images (e.g. boot.art + boot-framework-adservices.art).
        set -- "$_vp_dex2oat" \
            --instruction-set="$_vp_isa" \
            --dex-file="$_vp_jar" \
            --dex-location="$_vp_dst" \
            --oat-file="$_vp_tmp/verify_${_vp_idx}.oat" \
            --compiler-filter=verify \
            --abort-on-hard-verifier-error \
            --runtime-arg -Xmx512m
        [ -n "$_vp_variant" ] && set -- "$@" --instruction-set-variant="$_vp_variant"
        [ -n "$_vp_features" ] && set -- "$@" --instruction-set-features="$_vp_features"

        _vp_ok=0
        if (
            [ -n "$_vp_bcp" ] && export BOOTCLASSPATH="$_vp_bcp"
            [ -n "$_vp_d2obcp" ] && export DEX2OATBOOTCLASSPATH="$_vp_d2obcp"
            exec "$@"
        ) >"$_vp_tmp/log_${_vp_idx}" 2>&1; then
            _vp_ok=1
        elif [ -n "$_vp_boot_image" ] && ! grep -qiE 'hard|verif' "$_vp_tmp/log_${_vp_idx}" 2>/dev/null; then
            # Fallback for older ART builds that require explicit --boot-image
            set -- "$@" --boot-image="$_vp_boot_image"
            [ -n "$_vp_bcp" ] && set -- "$@" --runtime-arg "-Xbootclasspath:$_vp_bcp"
            if (
                [ -n "$_vp_bcp" ] && export BOOTCLASSPATH="$_vp_bcp"
                [ -n "$_vp_d2obcp" ] && export DEX2OATBOOTCLASSPATH="$_vp_d2obcp"
                exec "$@"
            ) >"$_vp_tmp/log_${_vp_idx}" 2>&1; then
                _vp_ok=1
            fi
        fi

        if [ "$_vp_ok" -ne 1 ]; then
            VERIFY_FAILED_JAR="$_vp_dst"
            VERIFY_FAILED_REASON="$(grep -m1 -iE 'hard|verif|reject|failure|cannot' "$_vp_tmp/log_${_vp_idx}" 2>/dev/null)"
            [ -z "$VERIFY_FAILED_REASON" ] && VERIFY_FAILED_REASON="$(tail -n 1 "$_vp_tmp/log_${_vp_idx}" 2>/dev/null)"
            return 1
        fi
        return 0
    }

    if ! _vp_check_one "$_vp_s1" "$_vp_d1" 1 || ! _vp_check_one "$_vp_s2" "$_vp_d2" 2; then
        _vp_status=1
    fi

    rm -rf "$_vp_tmp" 2>/dev/null
    return "$_vp_status"
}

# Root of the legacy dalvik-cache tree. Only tests override this.
DALVIK_CACHE_ROOT="${DALVIK_CACHE_ROOT:-/data/dalvik-cache}"
SYSTEM_OAT_ROOT_PREFIX="${SYSTEM_OAT_ROOT_PREFIX:-}"
AOT_CACHE_MANIFEST=".manifest"
AOT_SYS_MAP=".sysmap"

# Maps a live framework/APEX JAR path to its system-trusted OAT base path (without
# .odex/.vdex/.art suffix), matching ART's LocationIsTrusted() and SELinux
# coredomain->system_file:execute requirements on Android 12-17+.
# Usage: jar_to_system_oat_base <jar_path> <isa>
jar_to_system_oat_base() {
    _jso_jar="$1"
    _jso_isa="$2"
    case "$_jso_jar" in
        /apex/*)
            _jso_flat="$(printf '%s' "$_jso_jar" | sed 's|^/||; s|/|@|g')@classes"
            for _jso_part in /system /system_ext /product; do
                if [ -f "${SYSTEM_OAT_ROOT_PREFIX}${_jso_part}/framework/oat/${_jso_isa}/${_jso_flat}.odex" ]; then
                    printf '%s\n' "${_jso_part}/framework/oat/${_jso_isa}/${_jso_flat}"
                    return 0
                fi
            done
            printf '%s\n' "/system/framework/oat/${_jso_isa}/${_jso_flat}"
            ;;
        *)
            _jso_dir="${_jso_jar%/*}"
            _jso_base="${_jso_jar##*/}"
            printf '%s\n' "${_jso_dir}/oat/${_jso_isa}/${_jso_base%.jar}"
            ;;
    esac
}

# Removes legacy /data/dalvik-cache artifacts owned by this module (narrow
# pattern scope; never touches unrelated apps or odrefresh's apexdata tree).
purge_legacy_dalvik_cache() {
    rm -f "$DALVIK_CACHE_ROOT"/*/*@framework@services.jar@classes.* 2>/dev/null
    rm -f "$DALVIK_CACHE_ROOT"/*/*@framework@miui-services.jar@classes.* 2>/dev/null
    rm -f "$DALVIK_CACHE_ROOT"/*/*apprecovery* 2>/dev/null
    rm -f "$DALVIK_CACHE_ROOT"/*/apex@*@javalib@service-* 2>/dev/null
    return 0
}

# ── AOT cache survival ────────────────────────────────────────────────────────
# ART Service's BackgroundDexoptJob (periodic, charging + idle) ends with a
# cleanup pass that unlinks every artifact under /data/dalvik-cache it did not
# produce - which is every artifact compile_aot_cache writes. The running
# system_server keeps the mapped inodes, so nothing is felt until the next
# reboot, which then starts with no odex at all and system_server drops to JIT.
# Measured on goku / OS3.0.309.0.WNVCNXM: deleted between 02:25 and 02:31, two
# nights, two builds (biplobsd/fcm_notification_fix#24).
#
# The defence is to keep a second directory entry for every artifact under the
# module directory and to put the dalvik-cache name back at each boot, before
# zygote. A hard link shares the inode - no copy, no extra space; when the
# module directory is on another filesystem (classic KernelSU keeps modules in
# an ext4 image) ln fails with EXDEV and a copy is made instead. Nothing here
# outlives the module: the archive is a plain directory removed with it, and
# the dalvik-cache names are plain files that any wipe, cleanup or recovery
# removes as before. No mounts, no immutable flags.

# archive_aot_cache <cache_dir> <isa> <published file>...
# Rebuilds <cache_dir>/<isa> from the given dalvik-cache artifacts and writes a
# manifest of their names. A file that can be neither linked nor copied is left
# out of the manifest rather than recorded half-done. Sets AOT_ARCHIVED and
# AOT_ARCHIVE_EXPECTED to the counts and returns 1 when any artifact is missing
# from the archive - a partial archive still restores what it lists, but the
# caller must say so, because whatever is missing will not survive ART's cleanup.
#
# The replacement is staged: the new archive is built under <isa>.tmp.<pid>,
# the manifest is written last, and only then is the previous archive moved
# aside and the new one renamed into place. Files and directories are fsync'd
# before and after the renames where toybox provides fsync (it does on
# Android), so a power loss at any point leaves either the old archive or the
# new one intact - never neither. Without fsync the same holds for a process
# interruption; a power loss may then lose writes the kernel had not flushed.
# The one window between the two renames leaves <isa>.old, which
# restore_aot_cache recovers from.

# _aot_sync <path>...: flushes each path to disk when fsync (or sync) exists.
_aot_sync() {
    if command -v fsync >/dev/null 2>&1; then
        for _as_p in "$@"; do
            [ -e "$_as_p" ] && fsync "$_as_p" 2>/dev/null
        done
    elif command -v sync >/dev/null 2>&1; then
        sync 2>/dev/null || true
    fi
    return 0
}

archive_aot_cache() {
    _ac_root="$1"
    _ac_isa="$2"
    _ac_dir="$_ac_root/$_ac_isa"
    _ac_tmp="$_ac_root/$_ac_isa.tmp.$$"
    _ac_old="$_ac_root/$_ac_isa.old"
    shift 2
    AOT_ARCHIVED=0
    AOT_ARCHIVE_EXPECTED=0
    # Every recorded path counts, present or not: a publish that lost its vdex
    # must show up as a shortfall, not vanish from both sides of the tally.
    AOT_ARCHIVE_EXPECTED=$#
    rm -rf "$_ac_root/$_ac_isa".tmp.* 2>/dev/null
    mkdir -p "$_ac_tmp" 2>/dev/null || return 1
    : > "$_ac_tmp/$AOT_CACHE_MANIFEST.part" 2>/dev/null || { rm -rf "$_ac_tmp"; return 1; }
    for _ac_f in "$@"; do
        [ -s "$_ac_f" ] || continue
        _ac_name="${_ac_f##*/}"
        # Use hardlink+move ONLY when archiving from a transient .build.$$ dir
        # (AOT_ARCHIVE_LINK_MOVE=1 in archive-only mode, avoiding 115 MB flash
        # duplication). Live /data/dalvik-cache archives MUST always copy so
        # /data/adb relabeling never shares an inode with /data/dalvik-cache.
        if [ "${AOT_ARCHIVE_LINK_MOVE:-0}" = "1" ]; then
            ln -f "$_ac_f" "$_ac_tmp/$_ac_name" 2>/dev/null || cp -f "$_ac_f" "$_ac_tmp/$_ac_name" 2>/dev/null || continue
        else
            cp -f "$_ac_f" "$_ac_tmp/$_ac_name" 2>/dev/null || continue
        fi
        chmod 0644 "$_ac_tmp/$_ac_name" 2>/dev/null || true
        chown root:root "$_ac_tmp/$_ac_name" 2>/dev/null || true
        echo "$_ac_name" >> "$_ac_tmp/$AOT_CACHE_MANIFEST.part"
        AOT_ARCHIVED=$((AOT_ARCHIVED + 1))
    done
    # Optionally persist .sysmap (archive_name|system_oat_target) filtered strictly
    # to files that were actually archived above.
    if [ -n "${AOT_SYSMAP_CONTENT:-}" ]; then
        printf '%s\n' "$AOT_SYSMAP_CONTENT" | awk -F'|' '
            FNR == NR { archived[$0] = 1; next }
            NF >= 2 && ($1 in archived) { print $1 "|" $2 }
        ' "$_ac_tmp/$AOT_CACHE_MANIFEST.part" - > "$_ac_tmp/$AOT_SYS_MAP.part" 2>/dev/null || true
        if [ -s "$_ac_tmp/$AOT_SYS_MAP.part" ]; then
            _aot_sync "$_ac_tmp/$AOT_SYS_MAP.part"
            mv -f "$_ac_tmp/$AOT_SYS_MAP.part" "$_ac_tmp/$AOT_SYS_MAP" 2>/dev/null || rm -f "$_ac_tmp/$AOT_SYS_MAP.part" 2>/dev/null
        else
            rm -f "$_ac_tmp/$AOT_SYS_MAP.part" 2>/dev/null
        fi
    fi
    # The manifest appears only once every listed file is in place, and the
    # staged tree is flushed before anything is renamed over the old archive.
    _aot_sync "$_ac_tmp"/* "$_ac_tmp/$AOT_CACHE_MANIFEST.part" "$_ac_tmp/$AOT_SYS_MAP"
    mv -f "$_ac_tmp/$AOT_CACHE_MANIFEST.part" "$_ac_tmp/$AOT_CACHE_MANIFEST" 2>/dev/null || { rm -rf "$_ac_tmp"; return 1; }
    _aot_sync "$_ac_tmp"
    rm -rf "$_ac_old" 2>/dev/null
    if [ -d "$_ac_dir" ]; then
        mv "$_ac_dir" "$_ac_old" 2>/dev/null || { rm -rf "$_ac_tmp"; return 1; }
        _aot_sync "$_ac_root"
    fi
    if ! mv "$_ac_tmp" "$_ac_dir" 2>/dev/null; then
        # Put the previous archive back rather than leave nothing in place.
        [ -d "$_ac_old" ] && mv "$_ac_old" "$_ac_dir" 2>/dev/null
        _aot_sync "$_ac_root"
        rm -rf "$_ac_tmp" 2>/dev/null
        return 1
    fi
    _aot_sync "$_ac_root"
    rm -rf "$_ac_old" 2>/dev/null
    _aot_sync "$_ac_root"
    [ "$AOT_ARCHIVED" -eq "$AOT_ARCHIVE_EXPECTED" ]
}

# recover_aot_cache_dir <cache_dir> <isa>
# Cleans stale .tmp.* dirs, recovers <isa>.old if a previous swap crashed
# between renames, and drops leftover .old once a valid manifest is in place.
# Returns 0 when <cache_dir>/<isa>/.manifest is present and non-empty.
recover_aot_cache_dir() {
    _rad_root="$1"
    _rad_isa="$2"
    _rad_dir="$_rad_root/$_rad_isa"
    rm -rf "$_rad_root/$_rad_isa".tmp.* 2>/dev/null
    if [ ! -s "$_rad_dir/$AOT_CACHE_MANIFEST" ] && [ -s "$_rad_root/$_rad_isa.old/$AOT_CACHE_MANIFEST" ]; then
        # Recover the archive a crash left as .old. Should either step fail,
        # .old stays where it is: it is the only complete archive there is.
        if rm -rf "$_rad_dir" 2>/dev/null && mv "$_rad_root/$_rad_isa.old" "$_rad_dir" 2>/dev/null; then
            _aot_sync "$_rad_root"
        fi
    fi
    # A leftover .old is dropped only once a complete archive is in place.
    if [ -s "$_rad_dir/$AOT_CACHE_MANIFEST" ]; then
        rm -rf "$_rad_root/$_rad_isa.old" 2>/dev/null
        return 0
    fi
    return 1
}

# restore_aot_cache <cache_dir> <isa> [force]
# Puts back every manifest entry missing from /data/dalvik-cache/<isa>. Prints
# the number restored. Names that are present are left alone whatever their
# content: a re-patch or install writes both places at once, so a present
# name is either ours already or something newer that owns the slot.
# An archive interrupted between its two renames (see archive_aot_cache) is
# recovered from <isa>.old first; a stale staging directory is discarded.
restore_aot_cache() {
    _rc_dir="$1/$2"
    _rc_dst="$DALVIK_CACHE_ROOT/$2"
    _rc_force="${3:-}"
    _rc_n=0
    if ! recover_aot_cache_dir "$1" "$2"; then
        echo 0
        return 0
    fi
    mkdir -p "$_rc_dst" 2>/dev/null
    while IFS= read -r _rc_name; do
        [ -n "$_rc_name" ] || continue
        case "$_rc_name" in */*|.*) continue ;; esac
        _rc_src="$_rc_dir/$_rc_name"
        _rc_tgt="$_rc_dst/$_rc_name"
        [ -s "$_rc_src" ] || continue
        if [ -e "$_rc_tgt" ] && [ "$_rc_force" != "force" ]; then
            # Always re-enforce dalvikcache_data_file SELinux context and 0644/root:root
            # on existing manifest entries (defense-in-depth against relabeling).
            chmod 0644 "$_rc_tgt" 2>/dev/null || true
            chown root:root "$_rc_tgt" 2>/dev/null || true
            chcon u:object_r:dalvikcache_data_file:s0 "$_rc_tgt" 2>/dev/null || true
            continue
        fi
        # Always copy atomically (separate inode, never hardlink into /data/adb/modules).
        if cp -f "$_rc_src" "$_rc_tgt.tmp.$$" 2>/dev/null; then
            chmod 0644 "$_rc_tgt.tmp.$$" 2>/dev/null || true
            chown root:root "$_rc_tgt.tmp.$$" 2>/dev/null || true
            chcon u:object_r:dalvikcache_data_file:s0 "$_rc_tgt.tmp.$$" 2>/dev/null || true
            if ! mv -f "$_rc_tgt.tmp.$$" "$_rc_tgt" 2>/dev/null; then
                rm -f "$_rc_tgt.tmp.$$" 2>/dev/null
                continue
            fi
        else
            rm -f "$_rc_tgt.tmp.$$" 2>/dev/null
            continue
        fi
        chmod 0644 "$_rc_tgt" 2>/dev/null || true
        chown root:root "$_rc_tgt" 2>/dev/null || true
        chcon u:object_r:dalvikcache_data_file:s0 "$_rc_tgt" 2>/dev/null || true
        _rc_n=$((_rc_n + 1))
    done < "$_rc_dir/$AOT_CACHE_MANIFEST"
    echo "$_rc_n"
    return 0
}

# forget_aot_cache <cache_dir> <isa>
# Removes the archived artifacts and, by manifest name, their dalvik-cache
# entries. Used by the install-failure and uninstall paths.
forget_aot_cache() {
    _fc_dir="$1/$2"
    if [ -s "$_fc_dir/$AOT_CACHE_MANIFEST" ]; then
        while IFS= read -r _fc_name; do
            [ -n "$_fc_name" ] || continue
            case "$_fc_name" in */*|.*) continue ;; esac
            rm -f "$DALVIK_CACHE_ROOT/$2/$_fc_name" 2>/dev/null
        done < "$_fc_dir/$AOT_CACHE_MANIFEST"
    fi
    rm -rf "$_fc_dir" "$_fc_dir.old" "$_fc_dir".tmp.* "$1"/.build.* 2>/dev/null
    rmdir "$1" 2>/dev/null || true
    return 0
}

# stage_system_aot_overlay <moddir> <isa> [metamodule_id]
# Hardlinks archived AOT artifacts (.odex + .vdex + optional .art) into
# <moddir>/system/ using .sysmap so OverlayFS / NoMount serves them under
# system-trusted /system/.../oat/<isa>/ and /system_ext/.../oat/<isa>/ with
# u:object_r:system_file:s0 (enabling real r-xp AOT on Android 12-17+).
# Enforces half-pair protection: a JAR is staged ONLY if both .odex and .vdex
# exist and are non-empty. Prints the count of staged files.
stage_system_aot_overlay() {
    _so_moddir="$1"
    _so_isa="$2"
    _so_mm="${3:-}"
    _so_count=0

    if [ -z "$_so_moddir" ] || [ -z "$_so_isa" ]; then
        echo 0
        return 0
    fi
    if ! recover_aot_cache_dir "$_so_moddir/cache" "$_so_isa"; then
        echo 0
        return 0
    fi
    _so_cdir="$_so_moddir/cache/$_so_isa"
    _so_map="$_so_cdir/$AOT_SYS_MAP"
    if [ ! -s "$_so_map" ]; then
        echo 0
        return 0
    fi

    _so_groups="$(awk -F'|' '
        NF < 2 { next }
        {
            name = $1; tgt = $2
            if (name == "" || name ~ /\// || name ~ /^\./) next
            if (tgt == "" || index(tgt, "..") > 0) next
            if (tgt ~ /^\/system\/(system_ext|product)\//) next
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
    ' "$_so_map" 2>/dev/null)"

    if [ -z "$_so_groups" ]; then
        echo 0
        return 0
    fi

    _so_old_ifs="$IFS"
    IFS='
'
    for _so_row in $_so_groups; do
        IFS="$_so_old_ifs"
        [ -n "$_so_row" ] || continue
        _so_on=""; _so_ot=""; _so_vn=""; _so_vt=""; _so_an=""; _so_at=""
        IFS='|' read -r _so_on _so_ot _so_vn _so_vt _so_an _so_at <<EOF
$_so_row
EOF
        IFS="$_so_old_ifs"

        # Half-pair protection: both .odex and .vdex must exist and be non-empty
        [ -s "$_so_cdir/$_so_on" ] && [ -s "$_so_cdir/$_so_vn" ] || continue

        # NoMount redirects existing VFS paths only
        if [ "$_so_mm" = "nomount" ]; then
            [ -e "${SYSTEM_OAT_ROOT_PREFIX}${_so_ot}" ] && [ -e "${SYSTEM_OAT_ROOT_PREFIX}${_so_vt}" ] || continue
        fi

        _so_orel="$(target_to_module_rel "$_so_ot")"
        _so_vrel="$(target_to_module_rel "$_so_vt")"
        [ -n "$_so_orel" ] && [ -n "$_so_vrel" ] || continue

        mkdir -p "$_so_moddir/system/${_so_orel%/*}" "$_so_moddir/system/${_so_vrel%/*}" 2>/dev/null || continue
        if ! { ln -f "$_so_cdir/$_so_on" "$_so_moddir/system/$_so_orel" 2>/dev/null || \
               cp -f "$_so_cdir/$_so_on" "$_so_moddir/system/$_so_orel" 2>/dev/null; }; then
            continue
        fi
        if ! { ln -f "$_so_cdir/$_so_vn" "$_so_moddir/system/$_so_vrel" 2>/dev/null || \
               cp -f "$_so_cdir/$_so_vn" "$_so_moddir/system/$_so_vrel" 2>/dev/null; }; then
            rm -f "$_so_moddir/system/$_so_orel" 2>/dev/null
            continue
        fi
        chmod 0644 "$_so_moddir/system/$_so_orel" "$_so_moddir/system/$_so_vrel" 2>/dev/null || true
        chown 0:0 "$_so_moddir/system/$_so_orel" "$_so_moddir/system/$_so_vrel" 2>/dev/null || true
        chcon u:object_r:system_file:s0 "$_so_moddir/system/$_so_orel" "$_so_moddir/system/$_so_vrel" 2>/dev/null || true
        _so_count=$((_so_count + 2))

        if [ -n "$_so_an" ] && [ -n "$_so_at" ] && [ -s "$_so_cdir/$_so_an" ]; then
            if [ "$_so_mm" != "nomount" ] || [ -e "${SYSTEM_OAT_ROOT_PREFIX}${_so_at}" ]; then
                _so_arel="$(target_to_module_rel "$_so_at")"
                if [ -n "$_so_arel" ]; then
                    mkdir -p "$_so_moddir/system/${_so_arel%/*}" 2>/dev/null || true
                    if ln -f "$_so_cdir/$_so_an" "$_so_moddir/system/$_so_arel" 2>/dev/null || \
                       cp -f "$_so_cdir/$_so_an" "$_so_moddir/system/$_so_arel" 2>/dev/null; then
                        chmod 0644 "$_so_moddir/system/$_so_arel" 2>/dev/null || true
                        chown 0:0 "$_so_moddir/system/$_so_arel" 2>/dev/null || true
                        chcon u:object_r:system_file:s0 "$_so_moddir/system/$_so_arel" 2>/dev/null || true
                        _so_count=$((_so_count + 1))
                    fi
                fi
            fi
        fi
    done
    IFS="$_so_old_ifs"

    if [ "$_so_count" -gt 0 ] && [ -d "$_so_moddir/system" ]; then
        find "$_so_moddir/system" -type d -exec chmod 0755 {} \; 2>/dev/null || true
        find "$_so_moddir/system" -type d -exec chown 0:0 {} \; 2>/dev/null || true
        find "$_so_moddir/system" -type d -exec chcon u:object_r:system_file:s0 {} \; 2>/dev/null || true
    fi

    echo "$_so_count"
    return 0
}

# Usage: compile_aot_cache <staged_services> <target_services> <staged_miui> <target_miui> [cache_dir] [mode]
# With a cache_dir, every artifact published into /data/dalvik-cache is also
# archived there (see archive_aot_cache) so post-fs-data can put it back after
# ART's nightly cleanup removes it. When mode is "archive-only" (used by
# repatch.sh while stock system_server is still running), artifacts are built
# in a temporary staging directory under cache_dir and archived without
# touching live /data/dalvik-cache; post-fs-data.sh deploys them on next boot.
# Returns 0 when the compile itself succeeded; AOT_ARCHIVE_WARNING is non-empty
# if a live archive is incomplete; AOT_COMPILE_ERROR holds the last error on failure.
compile_aot_cache() {
    _staged_services="$1"
    _target_services="$2"
    _staged_miui="$3"
    _target_miui="$4"
    _cache_dir="${5:-}"
    _stage_only="${6:-}"
    _AOT_PUBLISHED=""
    _AOT_SYSMAP=""
    COMPILED_DOWNSTREAM_COUNT=0
    AOT_ARCHIVE_WARNING=""
    AOT_COMPILE_ERROR=""
    export AOT_COMPILE_ERROR

    _dex2oat="$(resolve_dex2oat)"
    if [ -z "$_dex2oat" ]; then
        AOT_COMPILE_ERROR="dex2oat binary not found"
        export AOT_COMPILE_ERROR
        return 1
    fi

    _arch="$(resolve_isa)"

    _sscp="${SYSTEMSERVERCLASSPATH:-}"
    if [ -z "$_sscp" ]; then
        _sspid="$(pidof system_server 2>/dev/null)"
        _sspid="${_sspid%% *}"
        [ -n "$_sspid" ] && _sscp="$(cat "/proc/$_sspid/environ" 2>/dev/null | tr '\0' '\n' | grep '^SYSTEMSERVERCLASSPATH=' | cut -d= -f2-)"
        [ -z "$_sscp" ] && _sscp="$(cat /proc/1/environ 2>/dev/null | tr '\0' '\n' | grep '^SYSTEMSERVERCLASSPATH=' | cut -d= -f2-)"
        if [ -z "$_sscp" ] && [ -f "/data/system/environ/classpath" ]; then
            _sscp="$(grep -m1 '^export SYSTEMSERVERCLASSPATH ' /data/system/environ/classpath 2>/dev/null | awk '{print $3}')"
        fi
    fi

    # Bail out cleanly when SYSTEMSERVERCLASSPATH cannot be resolved (e.g. TWRP/
    # Recovery): compiling with empty PCL[] produces AOT artifacts that ART
    # immediately rejects on boot.
    if [ -z "$_sscp" ]; then
        AOT_COMPILE_ERROR="SYSTEMSERVERCLASSPATH unavailable (recovery environment?)"
        export AOT_COMPILE_ERROR
        return 1
    fi

    # Align _target_services and _target_miui to the exact canonical paths in
    # SYSTEMSERVERCLASSPATH so /system_ext/... vs /system/system_ext/... aliases
    # produce the exact dalvik-cache filename and --dex-location ART expects.
    _svc_base="$(basename "$_target_services")"
    _miui_base="$(basename "$_target_miui")"
    _align_old_ifs="$IFS"
    IFS=:
    for _j in $_sscp; do
        IFS="$_align_old_ifs"
        [ -z "$_j" ] && continue
        _jb="$(basename "$_j")"
        if [ "$_jb" = "$_svc_base" ]; then
            _target_services="$_j"
        elif [ "$_jb" = "$_miui_base" ]; then
            _target_miui="$_j"
        fi
    done
    IFS="$_align_old_ifs"

    _is_live_publish=1
    if [ "$_stage_only" = "archive-only" ]; then
        if [ -z "$_cache_dir" ]; then
            AOT_COMPILE_ERROR="archive-only mode requires cache_dir"
            export AOT_COMPILE_ERROR
            return 1
        fi
        _out_dir="$_cache_dir/.build.$$"
        rm -rf "$_out_dir" 2>/dev/null
        if ! mkdir -p "$_out_dir" 2>/dev/null; then
            AOT_COMPILE_ERROR="failed to create AOT staging dir $_out_dir"
            export AOT_COMPILE_ERROR
            return 1
        fi
        _is_live_publish=0
    else
        _out_dir="$DALVIK_CACHE_ROOT/$_arch"
        mkdir -p "$_out_dir"
    fi

    _err_log="$_out_dir/.dex2oat.$$.err"

    # Remembers a published artifact (and its vdex) for the archive step.
    _aot_record() {
        _AOT_PUBLISHED="${_AOT_PUBLISHED}${_AOT_PUBLISHED:+
}$1
${1%.dex}.vdex"
    }
    _aot_record_single() {
        _AOT_PUBLISHED="${_AOT_PUBLISHED}${_AOT_PUBLISHED:+
}$1"
    }
    _aot_sysmap_add() {
        _AOT_SYSMAP="${_AOT_SYSMAP}${_AOT_SYSMAP:+
}$1|$2"
    }

    _services_oat="$_out_dir/$(echo "$_target_services" | sed 's|^/||; s|/|@|g')@classes.dex"
    _miui_oat="$_out_dir/$(echo "$_target_miui" | sed 's|^/||; s|/|@|g')@classes.dex"

    _services_tmp="$_out_dir/$(echo "$_target_services" | sed 's|^/||; s|/|@|g')@classes.tmp.$$.dex"
    _miui_tmp="$_out_dir/$(echo "$_target_miui" | sed 's|^/||; s|/|@|g')@classes.tmp.$$.dex"

    # Generates ClassLoaderContext, optionally substituting a target jar with its staged counterpart
    _get_clc() {
        _tgt="$1"
        _sub_tgt="${2:-}"
        _sub_rep="${3:-}"
        _res=""
        _clc_old_ifs="$IFS"
        IFS=:
        for _j in $_sscp; do
            IFS="$_clc_old_ifs"
            if [ "$_j" = "$_tgt" ] || [ "$(basename "$_j")" = "$(basename "$_tgt")" ]; then
                break
            fi
            _val="$_j"
            if [ -n "$_sub_tgt" ] && [ -n "$_sub_rep" ]; then
                if [ "$_j" = "$_sub_tgt" ] || [ "$(basename "$_j")" = "$(basename "$_sub_tgt")" ]; then
                    _val="$_sub_rep"
                fi
            fi
            if [ -n "$_res" ]; then
                _res="$_res:$_val"
            else
                _res="$_val"
            fi
        done
        IFS="$_clc_old_ifs"
        echo "PCL[$_res]"
    }

    # Cap dex2oat threads to 4 to avoid LMKD / thermal throttling during install or OTA repatch
    _threads="$(nproc 2>/dev/null | tr -cd '0-9')"
    [ -z "$_threads" ] && _threads=4
    [ "$_threads" -gt 4 ] 2>/dev/null && _threads=4
    [ "$_threads" -lt 1 ] 2>/dev/null && _threads=1

    # Match artd's ISA variant and features so ART accepts the compiled OAT
    # as executable (r-xp) instead of rejecting on ISA feature mismatch.
    _isa_variant="$(getprop "dalvik.vm.isa.${_arch}.variant" 2>/dev/null | tr -d '\r\n')"
    _isa_features="$(getprop "dalvik.vm.isa.${_arch}.features" 2>/dev/null | tr -d '\r\n')"

    # Fallback multi-boot-image list used ONLY if ART's default boot-image
    # auto-discovery fails. Primary invocation omits --boot-image (matching artd)
    # so Android 13-17+ automatically loads all runtime boot images (including
    # boot.art + boot-framework-adservices.art) with matching bootclasspath-checksums.
    _boot_image=""
    for _base in \
        "/data/misc/apexdata/com.android.art/dalvik-cache" \
        "/system/framework" \
        "/apex/com.android.art/javalib"; do
        if [ -f "$_base/$_arch/boot.art" ]; then
            _boot_image="$_base/boot.art"
            if [ -f "$_base/$_arch/boot-framework-adservices.art" ]; then
                _boot_image="${_boot_image}:$_base/boot-framework-adservices.art"
            fi
            break
        fi
    done

    _zyg_pid="$(pidof zygote64 2>/dev/null || pidof zygote 2>/dev/null || echo 1)"
    _zyg_pid="${_zyg_pid%% *}"
    _bcp="${BOOTCLASSPATH:-}"
    [ -z "$_bcp" ] && _bcp="$(cat "/proc/$_zyg_pid/environ" 2>/dev/null | tr '\0' '\n' | grep '^BOOTCLASSPATH=' | cut -d= -f2-)"
    [ -z "$_bcp" ] && _bcp="$(cat /proc/1/environ 2>/dev/null | tr '\0' '\n' | grep '^BOOTCLASSPATH=' | cut -d= -f2-)"
    _d2obcp="${DEX2OATBOOTCLASSPATH:-}"
    [ -z "$_d2obcp" ] && _d2obcp="$(cat "/proc/$_zyg_pid/environ" 2>/dev/null | tr '\0' '\n' | grep '^DEX2OATBOOTCLASSPATH=' | cut -d= -f2-)"
    [ -z "$_d2obcp" ] && _d2obcp="$(cat /proc/1/environ 2>/dev/null | tr '\0' '\n' | grep '^DEX2OATBOOTCLASSPATH=' | cut -d= -f2-)"

    _use_nice=0
    command -v nice >/dev/null 2>&1 && _use_nice=1

    # Runs dex2oat with safely-built argv (never breaks under custom IFS).
    # Primary path matches artd (no --boot-image / no -Xbootclasspath, letting
    # ART auto-discover all active boot images via BOOTCLASSPATH/DEX2OATBOOTCLASSPATH).
    # Falls back to explicit multi-boot-image only if primary fails; if an
    # optional app-image fails on an older ROM, retries once without --app-image-file.
    # Usage: _run_dex2oat_core <dex_file> <dex_location> <oat_file> <clc> [stored_clc] [app_image]
    _run_dex2oat_core() {
        _rd_file="$1"
        _rd_loc="$2"
        _rd_oat="$3"
        _rd_clc="$4"
        _rd_sclc="${5:-}"
        _rd_app_img="${6:-}"
        set -- "$_dex2oat" \
            --instruction-set="$_arch" \
            --dex-file="$_rd_file" \
            --dex-location="$_rd_loc" \
            --oat-file="$_rd_oat" \
            --compiler-filter=speed \
            --class-loader-context="$_rd_clc" \
            -j"$_threads" \
            --runtime-arg -Xmx512m \
            --generate-mini-debug-info
        [ -n "$_isa_variant" ] && set -- "$@" --instruction-set-variant="$_isa_variant"
        [ -n "$_isa_features" ] && set -- "$@" --instruction-set-features="$_isa_features"
        [ -n "$_rd_sclc" ] && set -- "$@" --stored-class-loader-context="$_rd_sclc"
        [ -n "$_rd_app_img" ] && set -- "$@" --app-image-file="$_rd_app_img"

        if (
            [ -n "$_bcp" ] && export BOOTCLASSPATH="$_bcp"
            [ -n "$_d2obcp" ] && export DEX2OATBOOTCLASSPATH="$_d2obcp"
            if [ "$_use_nice" -eq 1 ]; then
                exec nice -n 10 "$@"
            fi
            exec "$@"
        ) >"$_err_log" 2>&1; then
            return 0
        fi

        if [ -n "$_boot_image" ]; then
            set -- "$@" --boot-image="$_boot_image"
            [ -n "$_bcp" ] && set -- "$@" --runtime-arg "-Xbootclasspath:$_bcp"
            (
                [ -n "$_bcp" ] && export BOOTCLASSPATH="$_bcp"
                [ -n "$_d2obcp" ] && export DEX2OATBOOTCLASSPATH="$_d2obcp"
                if [ "$_use_nice" -eq 1 ]; then
                    exec nice -n 10 "$@"
                fi
                exec "$@"
            ) >"$_err_log" 2>&1
            return $?
        fi
        return 1
    }

    # Usage: _run_dex2oat <dex_file> <dex_location> <oat_file> <clc> [stored_clc] [app_image]
    _run_dex2oat() {
        _rd_ai="${6:-}"
        if _run_dex2oat_core "$1" "$2" "$3" "$4" "${5:-}" "$_rd_ai"; then
            return 0
        fi
        if [ -n "$_rd_ai" ]; then
            rm -f "$_rd_ai" 2>/dev/null
            _run_dex2oat_core "$1" "$2" "$3" "$4" "${5:-}" ""
            return $?
        fi
        return 1
    }

    # Isolated mount-namespace fallback for legacy ART without --stored-class-loader-context.
    # Aborts if mount propagation cannot be made rprivate, preventing namespace leaks.
    # Usage: _run_dex2oat_unshare <bind_miui:0|1> <dex_file> <dex_location> <oat_file> <clc> [app_image]
    _run_dex2oat_unshare() {
        command -v unshare >/dev/null 2>&1 || return 1
        _rdu_bind_miui="$1"
        _rdu_file="$2"
        _rdu_loc="$3"
        _rdu_oat="$4"
        _rdu_clc="$5"
        _rdu_ai="${6:-}"
        (
            [ -n "$_bcp" ] && export BOOTCLASSPATH="$_bcp"
            [ -n "$_d2obcp" ] && export DEX2OATBOOTCLASSPATH="$_d2obcp"
            unshare -m sh -c '
                _mk_rprivate() {
                    mount --make-rprivate / >/dev/null 2>&1 && return 0
                    for _bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox /system/bin/busybox /sbin/busybox; do
                        [ -x "$_bb" ] && "$_bb" mount --make-rprivate / >/dev/null 2>&1 && return 0
                    done
                    command -v busybox >/dev/null 2>&1 && busybox mount --make-rprivate / >/dev/null 2>&1 && return 0
                    return 1
                }
                _mk_rprivate || exit 1
                mount -o bind "$1" "$2" >/dev/null 2>&1 || exit 1
                if [ "$3" = "1" ]; then
                    mount -o bind "$4" "$5" >/dev/null 2>&1 || exit 1
                fi
                _d2o="$6"; _a="$7"; _df="$8"; _dl="$9"; _of="${10}"; _cl="${11}"; _th="${12}"; _bi="${13}"; _bc="${14}"; _iv="${15}"; _if="${16}"; _ai="${17}"
                _run_one() {
                    _opt_ai="$1"
                    set -- "$_d2o" \
                        --instruction-set="$_a" \
                        --dex-file="$_df" \
                        --dex-location="$_dl" \
                        --oat-file="$_of" \
                        --compiler-filter=speed \
                        --class-loader-context="$_cl" \
                        -j"$_th" \
                        --runtime-arg -Xmx512m \
                        --generate-mini-debug-info
                    [ -n "$_iv" ] && set -- "$@" --instruction-set-variant="$_iv"
                    [ -n "$_if" ] && set -- "$@" --instruction-set-features="$_if"
                    [ -n "$_opt_ai" ] && set -- "$@" --app-image-file="$_opt_ai"
                    if command -v nice >/dev/null 2>&1; then
                        nice -n 10 "$@" && return 0
                    else
                        "$@" && return 0
                    fi
                    if [ -n "$_bi" ]; then
                        set -- "$@" --boot-image="$_bi"
                        [ -n "$_bc" ] && set -- "$@" --runtime-arg "-Xbootclasspath:$_bc"
                        if command -v nice >/dev/null 2>&1; then
                            nice -n 10 "$@" && return 0
                        else
                            "$@" && return 0
                        fi
                    fi
                    return 1
                }
                if _run_one "$_ai"; then
                    exit 0
                fi
                if [ -n "$_ai" ]; then
                    rm -f "$_ai" 2>/dev/null
                    _run_one "" && exit 0
                fi
                exit 1
            ' _ \
                "$_staged_services" "$_target_services" "$_rdu_bind_miui" "$_staged_miui" "$_target_miui" \
                "$_dex2oat" "$_arch" "$_rdu_file" "$_rdu_loc" "$_rdu_oat" "$_rdu_clc" "$_threads" "$_boot_image" "$_bcp" "$_isa_variant" "$_isa_features" "$_rdu_ai"
        ) >"$_err_log" 2>&1
    }

    _services_clc="$(_get_clc "$_target_services")"
    _miui_compile_clc="$(_get_clc "$_target_miui" "$_target_services" "$_staged_services")"
    _miui_stored_clc="$(_get_clc "$_target_miui")"

    _services_sys_base="$(jar_to_system_oat_base "$_target_services" "$_arch")"
    _miui_sys_base="$(jar_to_system_oat_base "$_target_miui" "$_arch")"
    _services_app_img=""
    [ -f "${SYSTEM_OAT_ROOT_PREFIX}${_services_sys_base}.art" ] && _services_app_img="${_services_tmp%.dex}.art"
    _miui_app_img=""
    [ -f "${SYSTEM_OAT_ROOT_PREFIX}${_miui_sys_base}.art" ] && _miui_app_img="${_miui_tmp%.dex}.art"

    _cleanup_tmp() {
        rm -f "$_services_tmp" "${_services_tmp%.dex}.vdex" "${_services_tmp%.dex}.art" \
              "$_miui_tmp" "${_miui_tmp%.dex}.vdex" "${_miui_tmp%.dex}.art" "$_err_log" 2>/dev/null
        [ "$_is_live_publish" -eq 0 ] && rm -rf "$_out_dir" 2>/dev/null
    }

    _capture_aot_err() {
        _ce_msg=""
        if [ -s "$_err_log" ]; then
            _ce_msg="$(grep -v '^[[:space:]]*$' "$_err_log" 2>/dev/null | tail -n 1 | tr -d '\r' | cut -c1-200)"
        fi
        AOT_COMPILE_ERROR="${1}${_ce_msg:+: $_ce_msg}"
        export AOT_COMPILE_ERROR
    }

    _services_status=0
    _run_dex2oat "$_staged_services" "$_target_services" "$_services_tmp" "$_services_clc" "" "$_services_app_img" || _services_status=$?
    if [ "$_services_status" -ne 0 ]; then
        _capture_aot_err "services.jar dex2oat failed (rc=$_services_status)"
        _cleanup_tmp
        return 1
    fi

    _miui_status=0
    if ! _run_dex2oat "$_staged_miui" "$_target_miui" "$_miui_tmp" "$_miui_compile_clc" "$_miui_stored_clc" "$_miui_app_img"; then
        rm -f "${_miui_tmp%.dex}.art" 2>/dev/null
        _run_dex2oat_unshare 0 "$_staged_miui" "$_target_miui" "$_miui_tmp" "$_miui_stored_clc" "$_miui_app_img" || _miui_status=$?
    fi

    if [ "$_miui_status" -ne 0 ]; then
        _capture_aot_err "miui-services.jar dex2oat failed (rc=$_miui_status)"
        _cleanup_tmp
        return 1
    fi

    # Verify all 4 staged artifacts exist and are non-empty
    if [ ! -s "$_services_tmp" ] || [ ! -s "${_services_tmp%.dex}.vdex" ] || \
       [ ! -s "$_miui_tmp" ] || [ ! -s "${_miui_tmp%.dex}.vdex" ]; then
        AOT_COMPILE_ERROR="dex2oat produced missing or empty oat/vdex artifact"
        export AOT_COMPILE_ERROR
        _cleanup_tmp
        return 1
    fi

    # Atomically commit: purge only our exact destination artifacts in the
    # output tree we own (never a broad *services* glob that could touch
    # unrelated artifacts such as GoogleServicesFramework).
    rm -f "$_services_oat" "${_services_oat%.dex}.vdex" "${_services_oat%.dex}.art" \
          "$_miui_oat" "${_miui_oat%.dex}.vdex" "${_miui_oat%.dex}.art" 2>/dev/null

    # Move staged artifacts to definitive names
    if ! mv -f "$_services_tmp" "$_services_oat" 2>/dev/null || \
       ! mv -f "${_services_tmp%.dex}.vdex" "${_services_oat%.dex}.vdex" 2>/dev/null || \
       ! mv -f "$_miui_tmp" "$_miui_oat" 2>/dev/null || \
       ! mv -f "${_miui_tmp%.dex}.vdex" "${_miui_oat%.dex}.vdex" 2>/dev/null; then
        AOT_COMPILE_ERROR="failed to move compiled oat/vdex artifacts into $_out_dir"
        export AOT_COMPILE_ERROR
        _cleanup_tmp
        rm -f "$_services_oat" "${_services_oat%.dex}.vdex" "${_services_oat%.dex}.art" \
              "$_miui_oat" "${_miui_oat%.dex}.vdex" "${_miui_oat%.dex}.art" 2>/dev/null
        return 1
    fi

    chmod 0644 "$_services_oat" "${_services_oat%.dex}.vdex" "$_miui_oat" "${_miui_oat%.dex}.vdex" 2>/dev/null || true
    chown root:root "$_services_oat" "${_services_oat%.dex}.vdex" "$_miui_oat" "${_miui_oat%.dex}.vdex" 2>/dev/null || true
    if [ "$_is_live_publish" -eq 1 ]; then
        chcon u:object_r:dalvikcache_data_file:s0 "$_services_oat" "${_services_oat%.dex}.vdex" "$_miui_oat" "${_miui_oat%.dex}.vdex" 2>/dev/null || true
        restorecon -F "$_services_oat" "${_services_oat%.dex}.vdex" "$_miui_oat" "${_miui_oat%.dex}.vdex" 2>/dev/null || true
    fi
    _aot_record "$_services_oat"
    _aot_record "$_miui_oat"
    _sv_vdex="${_services_oat%.dex}.vdex"
    _mi_vdex="${_miui_oat%.dex}.vdex"
    _aot_sysmap_add "${_services_oat##*/}" "${_services_sys_base}.odex"
    _aot_sysmap_add "${_sv_vdex##*/}" "${_services_sys_base}.vdex"
    _aot_sysmap_add "${_miui_oat##*/}" "${_miui_sys_base}.odex"
    _aot_sysmap_add "${_mi_vdex##*/}" "${_miui_sys_base}.vdex"

    if [ -s "${_services_tmp%.dex}.art" ] && mv -f "${_services_tmp%.dex}.art" "${_services_oat%.dex}.art" 2>/dev/null; then
        _sv_art="${_services_oat%.dex}.art"
        chmod 0644 "$_sv_art" 2>/dev/null || true
        chown root:root "$_sv_art" 2>/dev/null || true
        if [ "$_is_live_publish" -eq 1 ]; then
            chcon u:object_r:dalvikcache_data_file:s0 "$_sv_art" 2>/dev/null || true
            restorecon -F "$_sv_art" 2>/dev/null || true
        fi
        _aot_record_single "$_sv_art"
        _aot_sysmap_add "${_sv_art##*/}" "${_services_sys_base}.art"
    else
        rm -f "${_services_tmp%.dex}.art" 2>/dev/null
    fi

    if [ -s "${_miui_tmp%.dex}.art" ] && mv -f "${_miui_tmp%.dex}.art" "${_miui_oat%.dex}.art" 2>/dev/null; then
        _mi_art="${_miui_oat%.dex}.art"
        chmod 0644 "$_mi_art" 2>/dev/null || true
        chown root:root "$_mi_art" 2>/dev/null || true
        if [ "$_is_live_publish" -eq 1 ]; then
            chcon u:object_r:dalvikcache_data_file:s0 "$_mi_art" 2>/dev/null || true
            restorecon -F "$_mi_art" 2>/dev/null || true
        fi
        _aot_record_single "$_mi_art"
        _aot_sysmap_add "${_mi_art##*/}" "${_miui_sys_base}.art"
    else
        rm -f "${_miui_tmp%.dex}.art" 2>/dev/null
    fi

    # ── Downstream SYSTEMSERVERCLASSPATH AOT Compilation ──
    # All jars subsequent to services.jar (including any between services.jar
    # and miui-services.jar, skipping miui-services.jar itself) suffer from
    # rejected factory .odex due to ClassLoaderContext checksum mismatches.
    if [ -n "$_sscp" ]; then
        _clc_compile=""
        _clc_stored=""
        _downstream_active=0
        _downstream_compiled=0
        _old_ifs="$IFS"
        IFS=:
        for _j in $_sscp; do
            IFS="$_old_ifs"
            _is_srv=0
            _is_miui=0
            if [ "$_j" = "$_target_services" ] || [ "$(basename "$_j")" = "$(basename "$_target_services")" ]; then
                _is_srv=1
            elif [ "$_j" = "$_target_miui" ] || [ "$(basename "$_j")" = "$(basename "$_target_miui")" ]; then
                _is_miui=1
            fi

            if [ "$_downstream_active" -eq 1 ] && [ "$_is_miui" -eq 0 ]; then
                if [ -f "$_j" ]; then
                    _oat_name="$(echo "$_j" | sed 's|^/||; s|/|@|g')@classes.dex"
                    _oat_target="$_out_dir/$_oat_name"
                    _oat_tmp="$_out_dir/${_oat_name%.dex}.tmp.$$.dex"
                    _down_sys_base="$(jar_to_system_oat_base "$_j" "$_arch")"
                    _down_app_img=""
                    [ -f "${SYSTEM_OAT_ROOT_PREFIX}${_down_sys_base}.art" ] && _down_app_img="${_oat_tmp%.dex}.art"

                    _down_status=0
                    _run_dex2oat "$_j" "$_j" "$_oat_tmp" "PCL[$_clc_compile]" "PCL[$_clc_stored]" "$_down_app_img" || _down_status=$?

                    if [ "$_down_status" -ne 0 ]; then
                        rm -f "${_oat_tmp%.dex}.art" 2>/dev/null
                        _run_dex2oat_unshare 1 "$_j" "$_j" "$_oat_tmp" "PCL[$_clc_stored]" "$_down_app_img" || true
                    fi

                    if [ -s "$_oat_tmp" ] && [ -s "${_oat_tmp%.dex}.vdex" ] && \
                       mv -f "$_oat_tmp" "$_oat_target" 2>/dev/null && \
                       mv -f "${_oat_tmp%.dex}.vdex" "${_oat_target%.dex}.vdex" 2>/dev/null; then
                        chmod 0644 "$_oat_target" "${_oat_target%.dex}.vdex" 2>/dev/null || true
                        chown root:root "$_oat_target" "${_oat_target%.dex}.vdex" 2>/dev/null || true
                        if [ "$_is_live_publish" -eq 1 ]; then
                            chcon u:object_r:dalvikcache_data_file:s0 "$_oat_target" "${_oat_target%.dex}.vdex" 2>/dev/null || true
                            restorecon -F "$_oat_target" "${_oat_target%.dex}.vdex" 2>/dev/null || true
                        fi
                        _aot_record "$_oat_target"
                        _dn_vdex="${_oat_target%.dex}.vdex"
                        _aot_sysmap_add "${_oat_target##*/}" "${_down_sys_base}.odex"
                        _aot_sysmap_add "${_dn_vdex##*/}" "${_down_sys_base}.vdex"
                        if [ -s "${_oat_tmp%.dex}.art" ] && mv -f "${_oat_tmp%.dex}.art" "${_oat_target%.dex}.art" 2>/dev/null; then
                            _dn_art="${_oat_target%.dex}.art"
                            chmod 0644 "$_dn_art" 2>/dev/null || true
                            chown root:root "$_dn_art" 2>/dev/null || true
                            if [ "$_is_live_publish" -eq 1 ]; then
                                chcon u:object_r:dalvikcache_data_file:s0 "$_dn_art" 2>/dev/null || true
                                restorecon -F "$_dn_art" 2>/dev/null || true
                            fi
                            _aot_record_single "$_dn_art"
                            _aot_sysmap_add "${_dn_art##*/}" "${_down_sys_base}.art"
                        else
                            rm -f "${_oat_tmp%.dex}.art" 2>/dev/null
                        fi
                        _downstream_compiled=$((_downstream_compiled + 1))
                    else
                        rm -f "$_oat_tmp" "${_oat_tmp%.dex}.vdex" "${_oat_tmp%.dex}.art" 2>/dev/null
                    fi
                fi
            fi

            # Accumulate CLC chains
            _compile_val="$_j"
            if [ "$_is_srv" -eq 1 ]; then
                _compile_val="$_staged_services"
                _downstream_active=1
            elif [ "$_is_miui" -eq 1 ]; then
                _compile_val="$_staged_miui"
                _downstream_active=1
            fi

            if [ -z "$_clc_compile" ]; then
                _clc_compile="$_compile_val"
                _clc_stored="$_j"
            else
                _clc_compile="${_clc_compile}:${_compile_val}"
                _clc_stored="${_clc_stored}:${_j}"
            fi
        done
        IFS="$_old_ifs"

        # ── Standalone System Server Jars AOT Compilation ──
        # Services loaded dynamically as children of system_server (e.g. wifi, connectivity, bluetooth)
        # require ClassLoaderContext format PCL[];PCL[SYSTEMSERVERCLASSPATH].
        _standalone="${STANDALONE_SYSTEMSERVER_JARS:-}"
        if [ -z "$_standalone" ]; then
            _sspid="$(pidof system_server 2>/dev/null)"
            _sspid="${_sspid%% *}"
            [ -n "$_sspid" ] && _standalone="$(cat "/proc/$_sspid/environ" 2>/dev/null | tr '\0' '\n' | grep '^STANDALONE_SYSTEMSERVER_JARS=' | cut -d= -f2-)"
            [ -z "$_standalone" ] && _standalone="$(cat /proc/1/environ 2>/dev/null | tr '\0' '\n' | grep '^STANDALONE_SYSTEMSERVER_JARS=' | cut -d= -f2-)"
            if [ -z "$_standalone" ] && [ -f "/data/system/environ/classpath" ]; then
                _standalone="$(grep -m1 '^export STANDALONE_SYSTEMSERVER_JARS ' /data/system/environ/classpath 2>/dev/null | awk '{print $3}')"
            fi
        fi

        if [ -n "$_standalone" ]; then
            IFS=:
            for _sjar in $_standalone; do
                IFS="$_old_ifs"
                if [ -f "$_sjar" ]; then
                    _soat_name="$(echo "$_sjar" | sed 's|^/||; s|/|@|g')@classes.dex"
                    _soat_target="$_out_dir/$_soat_name"
                    _soat_tmp="$_out_dir/${_soat_name%.dex}.tmp.$$.dex"
                    _st_sys_base="$(jar_to_system_oat_base "$_sjar" "$_arch")"
                    _st_app_img=""
                    [ -f "${SYSTEM_OAT_ROOT_PREFIX}${_st_sys_base}.art" ] && _st_app_img="${_soat_tmp%.dex}.art"

                    _s_status=0
                    _run_dex2oat "$_sjar" "$_sjar" "$_soat_tmp" "PCL[];PCL[$_clc_compile]" "PCL[];PCL[$_clc_stored]" "$_st_app_img" || _s_status=$?

                    if [ "$_s_status" -ne 0 ]; then
                        rm -f "${_soat_tmp%.dex}.art" 2>/dev/null
                        _run_dex2oat_unshare 1 "$_sjar" "$_sjar" "$_soat_tmp" "PCL[];PCL[$_clc_stored]" "$_st_app_img" || true
                    fi

                    if [ -s "$_soat_tmp" ] && [ -s "${_soat_tmp%.dex}.vdex" ] && \
                       mv -f "$_soat_tmp" "$_soat_target" 2>/dev/null && \
                       mv -f "${_soat_tmp%.dex}.vdex" "${_soat_target%.dex}.vdex" 2>/dev/null; then
                        chmod 0644 "$_soat_target" "${_soat_target%.dex}.vdex" 2>/dev/null || true
                        chown root:root "$_soat_target" "${_soat_target%.dex}.vdex" 2>/dev/null || true
                        if [ "$_is_live_publish" -eq 1 ]; then
                            chcon u:object_r:dalvikcache_data_file:s0 "$_soat_target" "${_soat_target%.dex}.vdex" 2>/dev/null || true
                            restorecon -F "$_soat_target" "${_soat_target%.dex}.vdex" 2>/dev/null || true
                        fi
                        _aot_record "$_soat_target"
                        _st_vdex="${_soat_target%.dex}.vdex"
                        _aot_sysmap_add "${_soat_target##*/}" "${_st_sys_base}.odex"
                        _aot_sysmap_add "${_st_vdex##*/}" "${_st_sys_base}.vdex"
                        if [ -s "${_soat_tmp%.dex}.art" ] && mv -f "${_soat_tmp%.dex}.art" "${_soat_target%.dex}.art" 2>/dev/null; then
                            _st_art="${_soat_target%.dex}.art"
                            chmod 0644 "$_st_art" 2>/dev/null || true
                            chown root:root "$_st_art" 2>/dev/null || true
                            if [ "$_is_live_publish" -eq 1 ]; then
                                chcon u:object_r:dalvikcache_data_file:s0 "$_st_art" 2>/dev/null || true
                                restorecon -F "$_st_art" 2>/dev/null || true
                            fi
                            _aot_record_single "$_st_art"
                            _aot_sysmap_add "${_st_art##*/}" "${_st_sys_base}.art"
                        else
                            rm -f "${_soat_tmp%.dex}.art" 2>/dev/null
                        fi
                        _downstream_compiled=$((_downstream_compiled + 1))
                    else
                        rm -f "$_soat_tmp" "${_soat_tmp%.dex}.vdex" "${_soat_tmp%.dex}.art" 2>/dev/null
                    fi
                fi
            done
            IFS="$_old_ifs"
        fi
        IFS="$_old_ifs"

        export COMPILED_DOWNSTREAM_COUNT="$_downstream_compiled"
    fi

    rm -f "$_err_log" 2>/dev/null

    # Archive what was published so post-fs-data can stage system-trusted OAT
    # overlays (or fall back to dalvik-cache restore on legacy setups).
    _archive_rc=0
    if [ -n "$_cache_dir" ]; then
        _link_move=0
        [ "$_is_live_publish" -eq 0 ] && _link_move=1
        _old_ifs="$IFS"
        IFS='
'
        # shellcheck disable=SC2086
        if ! AOT_ARCHIVE_LINK_MOVE="$_link_move" AOT_SYSMAP_CONTENT="$_AOT_SYSMAP" archive_aot_cache "$_cache_dir" "$_arch" $_AOT_PUBLISHED; then
            _archive_rc=1
            AOT_ARCHIVE_WARNING="archived ${AOT_ARCHIVED:-0} of ${AOT_ARCHIVE_EXPECTED:-0} artifacts under $_cache_dir/$_arch"
        fi
        AOT_ARCHIVE_LINK_MOVE=0
        AOT_SYSMAP_CONTENT=""
        IFS="$_old_ifs"
        export AOT_ARCHIVE_WARNING
    fi

    if [ "$_is_live_publish" -eq 0 ]; then
        rm -rf "$_out_dir" 2>/dev/null
        if [ "$_archive_rc" -ne 0 ]; then
            AOT_COMPILE_ERROR="AOT staging archive incomplete ($AOT_ARCHIVE_WARNING)"
            export AOT_COMPILE_ERROR
            return 1
        fi
    fi

    return 0
}

# Executes the patcher engine using dalvikvm or app_process fallback with safe CLASSPATH.
# Env vars are scoped to the child command so the caller's ANDROID_DATA/CLASSPATH stay clean.
# Usage: execute_patcher_engine <patcher_jar> <stage_dir> [patcher_args...]
execute_patcher_engine() {
    _patcher_jar="$1"
    _stage_dir="$2"
    shift 2

    [ -f "$_patcher_jar" ] || return 1

    # 1. Prefer dalvikvm
    if [ -x "/apex/com.android.art/bin/dalvikvm64" ]; then
        ANDROID_DATA="$_stage_dir" /apex/com.android.art/bin/dalvikvm64 -Xmx512m -cp "$_patcher_jar" com.hyperos.fcm.patcher.Main "$@"
        return $?
    elif [ -x "/apex/com.android.art/bin/dalvikvm" ]; then
        ANDROID_DATA="$_stage_dir" /apex/com.android.art/bin/dalvikvm -Xmx512m -cp "$_patcher_jar" com.hyperos.fcm.patcher.Main "$@"
        return $?
    elif [ -x "/system/bin/dalvikvm" ]; then
        ANDROID_DATA="$_stage_dir" /system/bin/dalvikvm -Xmx512m -cp "$_patcher_jar" com.hyperos.fcm.patcher.Main "$@"
        return $?
    fi

    # 2. Fallback to app_process with guaranteed CLASSPATH export (scoped to child)
    # Note: app_process MUST have CLASSPATH exported in environment to prevent ClassNotFoundException -> SIGABRT
    if [ -x "/system/bin/app_process64" ]; then
        ANDROID_DATA="$_stage_dir" CLASSPATH="$_patcher_jar" /system/bin/app_process64 /system/bin com.hyperos.fcm.patcher.Main "$@"
        return $?
    elif [ -x "/system/bin/app_process" ]; then
        ANDROID_DATA="$_stage_dir" CLASSPATH="$_patcher_jar" /system/bin/app_process /system/bin com.hyperos.fcm.patcher.Main "$@"
        return $?
    fi

    echo "ERROR: Neither dalvikvm nor app_process runtime found." >&2
    return 1
}

# ==============================================================================
# App notification permission
# ==============================================================================
# Since Android 13 the "Allow notifications" switch in an app's settings is the
# POST_NOTIFICATIONS runtime permission. Many HyperOS China installs leave it
# off for sideloaded apps, so FCM messages arrive but nothing is shown. These
# helpers read and set it for third-party apps only; system apps are never
# touched. Nothing runs on its own: the WebUI changes it only when the user
# presses a button, and boot only refreshes the counts on the module card.

NOTIF_PERM="android.permission.POST_NOTIFICATIONS"

# Lists active Android user IDs (one per line), always with user 0 first,
# deduplicated and sorted (e.g. 0, then 999 for HyperOS Dual Apps).
# Falls back to 0 when pm list users is unavailable.
list_active_users() {
    pm list users 2>/dev/null | awk '
        BEGIN { seen["0"] = 1; print "0" }
        /UserInfo\{[0-9]+:/ {
            s = $0
            sub(/.*UserInfo\{/, "", s)
            sub(/:.*/, "", s)
            if (s ~ /^[0-9]+$/ && !(s in seen)) {
                seen[s] = 1
                extra[++n] = s + 0
            }
        }
        END {
            for (i = 1; i <= n; i++) {
                for (j = i + 1; j <= n; j++) {
                    if (extra[j] < extra[i]) {
                        t = extra[i]; extra[i] = extra[j]; extra[j] = t
                    }
                }
            }
            for (i = 1; i <= n; i++) print extra[i]
        }
    '
}

# Prints "<package> on|off" for third-party apps of user 0 (or "<uid>:<package> on|off"
# when scanning a non-zero user such as Dual Apps 999) that can post notifications.
# Apps that never asked for the permission are left out.
# Usage: notif_scan [pkg | uid:pkg] [user]
notif_scan() {
    _ns_only="${1:-}"
    _ns_user="${2:-0}"
    case "$_ns_only" in
        *:*)
            _ns_user="${_ns_only%%:*}"
            _ns_only="${_ns_only#*:}"
            ;;
    esac
    case "$_ns_user" in
        ""|*[!0-9]*) _ns_user="0" ;;
    esac

    _ns_list=""
    if command -v mktemp >/dev/null 2>&1; then
        _ns_list="$(mktemp "${TMPDIR:-/data/local/tmp}/xnf_pkgs.XXXXXX" 2>/dev/null || true)"
    fi
    [ -z "$_ns_list" ] && _ns_list="${TMPDIR:-/data/local/tmp}/xnf_pkgs.$$.$(date +%s 2>/dev/null || echo 0)"
    pm list packages -3 --user "$_ns_user" 2>/dev/null | sed 's/^package://' | tr -d '\r' > "$_ns_list"
    if [ ! -s "$_ns_list" ]; then
        rm -f "$_ns_list"
        return 0
    fi
    # Only the "packages" section: the full dumpsys package is several MB and
    # takes seconds to read. Wrap with timeout when available to avoid hanging.
    if command -v timeout >/dev/null 2>&1; then
        timeout 15 dumpsys package "${_ns_only:-packages}" 2>/dev/null
    else
        dumpsys package "${_ns_only:-packages}" 2>/dev/null
    fi | awk -v perm="$NOTIF_PERM: granted=" -v only="$_ns_only" -v uid="$_ns_user" '
        FNR == NR { user[$1] = 1; next }
        /^[^[:space:]]/ { p = ""; u = ""; pkg_ind = 0; next }
        /^[[:space:]]+Package \[/ {
            pkg_ind = match($0, /[^[:space:]]/)
            p = $0; sub(/.*Package \[/, "", p); sub(/\].*/, "", p)
            u = ""
            next
        }
        pkg_ind > 0 {
            ind = match($0, /[^[:space:]]/)
            if (ind > 0 && ind <= pkg_ind) { p = ""; u = ""; pkg_ind = 0; next }
        }
        p != "" && /^[[:space:]]+User [0-9]+:/ {
            u = $0; sub(/.*User[[:space:]]+/, "", u); sub(/:.*/, "", u)
            next
        }
        p != "" && u == uid && (p in user) && index($0, perm) {
            state[p] = (index($0, "granted=true") ? "on" : "off")
        }
        END {
            for (k in state) {
                if (only == "" || k == only) {
                    if (uid == "0") print k, state[k]
                    else print uid ":" k, state[k]
                }
            }
        }
    ' "$_ns_list" - | sort
    rm -f "$_ns_list"
}

# Scans user 0 ("<pkg> on|off") plus any extra active users such as HyperOS Dual
# Apps user 999 ("<uid>:<pkg> on|off") in a single `dumpsys package packages` pass.
notif_scan_all() {
    _nsa_list=""
    if command -v mktemp >/dev/null 2>&1; then
        _nsa_list="$(mktemp "${TMPDIR:-/data/local/tmp}/xnf_pkgs_all.XXXXXX" 2>/dev/null || true)"
    fi
    [ -z "$_nsa_list" ] && _nsa_list="${TMPDIR:-/data/local/tmp}/xnf_pkgs_all.$$.$(date +%s 2>/dev/null || echo 0)"
    : > "$_nsa_list" 2>/dev/null || return 1
    for _nsa_u in $(list_active_users); do
        case "$_nsa_u" in ""|*[!0-9]*) continue ;; esac
        pm list packages -3 --user "$_nsa_u" 2>/dev/null | sed 's/^package://' | tr -d '\r' | \
            awk -v u="$_nsa_u" 'NF { print u, $1 }' >> "$_nsa_list"
    done
    if [ ! -s "$_nsa_list" ]; then
        rm -f "$_nsa_list"
        return 0
    fi
    if command -v timeout >/dev/null 2>&1; then
        timeout 15 dumpsys package packages 2>/dev/null
    else
        dumpsys package packages 2>/dev/null
    fi | awk -v perm="$NOTIF_PERM: granted=" '
        FNR == NR { user[$1 SUBSEP $2] = 1; next }
        /^[^[:space:]]/ { p = ""; u = ""; pkg_ind = 0; next }
        /^[[:space:]]+Package \[/ {
            pkg_ind = match($0, /[^[:space:]]/)
            p = $0; sub(/.*Package \[/, "", p); sub(/\].*/, "", p)
            u = ""
            next
        }
        pkg_ind > 0 {
            ind = match($0, /[^[:space:]]/)
            if (ind > 0 && ind <= pkg_ind) { p = ""; u = ""; pkg_ind = 0; next }
        }
        p != "" && /^[[:space:]]+User [0-9]+:/ {
            u = $0; sub(/.*User[[:space:]]+/, "", u); sub(/:.*/, "", u)
            next
        }
        p != "" && u != "" && ((u SUBSEP p) in user) && index($0, perm) {
            key = (u == "0" ? p : u ":" p)
            state[key] = (index($0, "granted=true") ? "on" : "off")
        }
        END { for (k in state) print k, state[k] }
    ' "$_nsa_list" - | sort
    rm -f "$_nsa_list"
}

# notif_set <package | uid:package> on|off [user]: the same change the app's
# settings switch makes. Accepts optional numeric user ID (default 0) or
# "<uid>:<package>" as the first argument for Dual Apps / multi-user support.
notif_set() {
    _nset_pkg="${1:-}"
    _nset_state="${2:-}"
    _nset_user="${3:-0}"
    case "$_nset_pkg" in
        *:*)
            _nset_user="${_nset_pkg%%:*}"
            _nset_pkg="${_nset_pkg#*:}"
            ;;
    esac
    [ -n "$_nset_pkg" ] || return 1
    case "$_nset_user" in
        ""|*[!0-9]*) return 1 ;;
    esac
    case "$_nset_state" in
        on)  pm grant --user "$_nset_user" "$_nset_pkg" "$NOTIF_PERM" >/dev/null 2>&1 || return 1 ;;
        off) pm revoke --user "$_nset_user" "$_nset_pkg" "$NOTIF_PERM" >/dev/null 2>&1 || return 1 ;;
        *)   return 1 ;;
    esac
    # Mark it as the user's own choice, as Settings does, so the system does not
    # ask again or reset it.
    pm set-permission-flags --user "$_nset_user" "$_nset_pkg" "$NOTIF_PERM" user-set >/dev/null 2>&1
    pm clear-permission-flags --user "$_nset_user" "$_nset_pkg" "$NOTIF_PERM" review-required >/dev/null 2>&1
    return 0
}

# ==============================================================================
# On-Demand System Diagnostics (Strictly Read-Only, Zero Background Overhead)
# ==============================================================================
# Prints key=value pairs describing live framework patch state, mount mode,
# metamodule/conflicts, ART AOT vs JIT status, GMS MCS/Doze/Greezer health,
# PowerKeeper firewall state, Dual Apps users, and boot-loop counter.
collect_diagnostics() {
    _cd_moddir="${1:-/data/adb/modules/fcm_notification_fix}"

    # 1. Live framework patch state
    _cd_live_srv="stock"
    if [ -f /system/framework/services.jar ] && ! is_stock_jar /system/framework/services.jar; then
        _cd_live_srv="patched"
    fi
    _cd_miui_path="$(live_miui_services 2>/dev/null || true)"
    if [ -z "$_cd_miui_path" ]; then
        _cd_live_miui="missing"
    elif ! is_stock_jar "$_cd_miui_path"; then
        _cd_live_miui="patched"
    else
        _cd_live_miui="stock"
    fi

    # 2. Metamodule, mount mode, and framework JAR conflicts
    _cd_mm_dir="$(active_metamodule_dir 2>/dev/null || true)"
    if [ -n "$_cd_mm_dir" ]; then
        _cd_mm="$(basename "$_cd_mm_dir")"
    else
        _cd_mm="none"
    fi

    _cd_mount_mode="stock"
    if [ "$_cd_live_srv" = "patched" ] || [ "$_cd_live_miui" = "patched" ]; then
        _cd_stealth=0
        if [ -r /proc/self/mountinfo ]; then
            if awk -v s="/system/framework/services.jar" -v m="$_cd_miui_path" '
                ($5 == s || (m != "" && $5 == m)) {
                    for (i = 6; i <= NF; i++) {
                        if ($i == "-") {
                            if ($(i+2) == "fcm_stage") found = 1
                            break
                        }
                    }
                }
                END { exit found ? 0 : 1 }
            ' /proc/self/mountinfo 2>/dev/null; then
                _cd_stealth=1
            fi
        fi
        if [ "$_cd_stealth" -eq 1 ]; then
            _cd_mount_mode="stealth"
        elif [ "$_cd_mm" != "none" ]; then
            _cd_mount_mode="metamodule"
        else
            _cd_mount_mode="stealth"
        fi
    fi

    _cd_conflicts="$(framework_jar_conflicts 2>/dev/null | tr -d '\r\n' || true)"

    # 3. ART AOT speed vs JIT status from system_server /proc/<pid>/maps
    # Strictly require executable mapping ($2 ~ /x/, i.e. r-xp), read pathname
    # from $6 (ignoring trailing "(deleted)"), and anchor on @ or / so unrelated
    # apex jars like service-adservices.jar never match.
    _cd_aot_status="unknown"
    _cd_aot_count=0
    _cd_maps="${DIAG_SS_MAPS:-}"
    if [ -z "$_cd_maps" ]; then
        _cd_sspid="$(pidof system_server 2>/dev/null || true)"
        _cd_sspid="${_cd_sspid%% *}"
        [ -n "$_cd_sspid" ] && _cd_maps="/proc/$_cd_sspid/maps"
    fi
    if [ -n "$_cd_maps" ] && [ -r "$_cd_maps" ]; then
        _cd_aot_count=$(awk '
            $2 ~ /x/ && NF >= 6 {
                path = $6
                if (path ~ /(@|\/)miui-services\.jar@classes\.(dex|odex|oat)$/ || path ~ /\/miui-services\.(odex|oat)$/) {
                    seen["miui-services"] = 1
                } else if (path ~ /(@|\/)services\.jar@classes\.(dex|odex|oat)$/ || path ~ /\/services\.(odex|oat)$/) {
                    seen["services"] = 1
                }
            }
            END {
                c = 0
                for (k in seen) c++
                print c
            }
        ' "$_cd_maps" 2>/dev/null | tr -cd '0-9' || true)
        _cd_aot_count="${_cd_aot_count:-0}"
        if [ "$_cd_aot_count" -ge 2 ]; then
            _cd_aot_status="aot"
        elif [ "$_cd_aot_count" -eq 1 ]; then
            _cd_aot_status="partial"
        else
            _cd_aot_status="jit"
        fi
    fi

    # 4. GMS MCS push socket connection state
    # Match explicit current-state fields first and stop immediately so
    # historical "Disconnected" entries in GcmService event logs never
    # overwrite an active connected state.
    _cd_mcs="unknown"
    _cd_gcm_dump="$(dumpsys activity service com.google.android.gms/.gcm.GcmService 2>/dev/null || true)"
    [ -z "$_cd_gcm_dump" ] && _cd_gcm_dump="$(dumpsys gcm 2>/dev/null || true)"
    if [ -n "$_cd_gcm_dump" ]; then
        _cd_mcs=$(printf '%s\n' "$_cd_gcm_dump" | LC_ALL=C awk '
            BEGIN { st = "unknown"; fallback = "unknown" }
            {
                l = tolower($0)
                if (l ~ /mcs connection:[[:space:]]*connected|connection state:[[:space:]]*connected|connstate=connected|mconnected=true|connected:[[:space:]]*true/) {
                    st = "connected"; exit
                }
                if (l ~ /mcs connection:[[:space:]]*(disconnected|not connected)|connection state:[[:space:]]*(disconnected|not_connected|not connected)|connstate=disconnected|mconnected=false|connected:[[:space:]]*false/) {
                    st = "disconnected"; exit
                }
                if (fallback == "unknown") {
                    if (l ~ /not connected|not_connected|disconnected/) fallback = "disconnected"
                    else if (l ~ /(^|[^a-z])connected([^a-z]|$)/) fallback = "connected"
                }
            }
            END { print (st != "unknown" ? st : fallback) }
        ')
    fi

    # 5. GMS Doze whitelist status
    _cd_doze="unknown"
    _cd_wl="$(cmd deviceidle whitelist 2>/dev/null || true)"
    if [ -n "$_cd_wl" ]; then
        if printf '%s\n' "$_cd_wl" | grep -Eq '^(system|system-exemption|user),com\.google\.android\.gms(,|$)'; then
            _cd_doze="whitelisted"
        else
            _cd_doze="restricted"
        fi
    fi

    # 6. GMS Greezer freezer status (ground-truth: cgroup.freeze + Frozen processes + per-UID blocks)
    _cd_greezer="unknown"
    _cd_gms_uids=$(pm list packages -U com.google.android.gms 2>/dev/null \
        | grep -E '^package:com\.google\.android\.gms ' \
        | grep -o 'uid:[0-9,]*' | cut -d: -f2 | tr ',' '\n' \
        | awk '/^[0-9]+$/ && !seen[$0]++ { out = out (out ? "," : "") $0 } END { print out }' || true)
    [ -z "$_cd_gms_uids" ] && _cd_gms_uids=$(stat -c %u /data/data/com.google.android.gms 2>/dev/null | tr -cd '0-9' || true)

    # 6a. Direct kernel cgroup freezer check across all active GMS UIDs (User 0 + Dual Apps 999)
    _cd_cg_frozen=0
    if [ -n "$_cd_gms_uids" ]; then
        _cd_old_ifs="$IFS"
        IFS=,
        for _cd_u in $_cd_gms_uids; do
            IFS="$_cd_old_ifs"
            case "$_cd_u" in ""|*[!0-9]*) continue ;; esac
            for _cd_fz in \
                "/sys/fs/cgroup/apps/uid_${_cd_u}/cgroup.freeze" \
                "/sys/fs/cgroup/uid_${_cd_u}/cgroup.freeze" \
                "/sys/fs/cgroup/apps/uid_${_cd_u}"/*/cgroup.freeze \
                "/sys/fs/cgroup/uid_${_cd_u}"/*/cgroup.freeze \
                "/dev/freezer/apps/uid_${_cd_u}/freezer.state"; do
                [ -r "$_cd_fz" ] || continue
                _cd_fval="$(cat "$_cd_fz" 2>/dev/null | tr -d ' \r\n')"
                if [ "$_cd_fval" = "1" ] || [ "$_cd_fval" = "FROZEN" ]; then
                    _cd_cg_frozen=1
                    break 2
                fi
            done
        done
        IFS="$_cd_old_ifs"
    fi

    if [ "$_cd_cg_frozen" -eq 1 ]; then
        _cd_greezer="monitored"
    else
        _cd_gms_pids=$(ps -A -o PID,NAME 2>/dev/null | awk '$2 ~ /^com\.google\.android\.gms($|[:.])/ && $1 ~ /^[0-9]+$/ { out = out (out ? "," : "") $1 } END { print out }' || true)
        [ -z "$_cd_gms_pids" ] && _cd_gms_pids=$(pidof com.google.android.gms com.google.android.gms.persistent com.google.android.gms.unstable 2>/dev/null | tr ' ' ',' || true)
        _cd_gz_dump="$(dumpsys greezer 2>/dev/null || true)"
        [ -z "$_cd_gz_dump" ] && _cd_gz_dump="$(cmd greezer list 2>/dev/null || true)"
        if [ -n "$_cd_gz_dump" ]; then
            _cd_greezer=$(printf '%s\n' "$_cd_gz_dump" | LC_ALL=C awk -v uids="$_cd_gms_uids" -v gpids="$_cd_gms_pids" '
                BEGIN {
                    st = "unknown"; sec = ""
                    in_hist = 0; in_gms = 0; blk_ind = 0; cur_uid = ""
                    active_frozen = 0; n_blk = 0
                    n_uids = split(uids, uid_arr, ",")
                    n_pids = split(gpids, pid_arr, ",")
                }
                function has_gms_uid(line,    i, u) {
                    for (i = 1; i <= n_uids; i++) {
                        u = uid_arr[i]
                        if (u != "" && match(line, "(^|[^0-9])" u "([^0-9]|$)")) return u
                    }
                    return ""
                }
                function has_gms_pid(line,    i, p) {
                    for (i = 1; i <= n_pids; i++) {
                        p = pid_arr[i]
                        if (p != "" && match(line, "(^|[^0-9])" p "([^0-9]|$)")) return 1
                    }
                    return 0
                }
                function has_active_nocontrol(line,    n_o, j, o) {
                    n_o = split(line, objs, "}")
                    for (j = 1; j <= n_o; j++) {
                        o = objs[j]
                        if (o ~ /(no_restrict_app|whiteapp|brightwhite_app)/ && index(o, "|end:") == 0) {
                            return 1
                        }
                    }
                    return 0
                }
                {
                    l = tolower($0)
                    # Ignore global HyperOS 3/4 feature toggle headers (e.g. mGmsLimitEnabled)
                    if (l ~ /mgmslimitenabled|gmslimitenabled|feature_enable/) next

                    # Live Frozen processes/pids list: check against live GMS PIDs
                    if (l ~ /frozen (processes|pids)[[:space:]]*:/) {
                        if (has_gms_pid(l)) active_frozen = 1
                        next
                    }

                    # Never treat historical Greezer History THAW or Events lines as active exemption
                    if (l ~ /^greezer history[[:space:]]*:/ || l ~ /^=+ *events *=+/) {
                        in_hist = 1
                        in_gms = 0
                        sec = ""
                        next
                    }

                    # HyperOS 4 per-package block format:
                    #   [com.google.android.gms] uid=10259
                    #     frozen=0s  bg=882s  live=882s  rate=0,00
                    #     latestNoControl: duration=150s reason=NO_RESTRICT_APP
                    #     noControl=[{"reason":"block:NO_RESTRICT_APP",...}]
                    if (l ~ /^[[:space:]]*\[[^]]+\]/) {
                        in_hist = 0
                        u_hit = ""
                        if (match(l, /uid=[0-9]+/)) {
                            u_hit = substr(l, RSTART + 4, RLENGTH - 4)
                        }
                        if (index(l, "[com.google.android.gms]") > 0 || has_gms_uid(l) != "") {
                            if (u_hit == "") {
                                u_hit = has_gms_uid(l)
                                if (u_hit == "") u_hit = "default"
                            }
                            in_gms = 1
                            cur_uid = u_hit
                            if (!(cur_uid in blk_seen)) {
                                blk_seen[cur_uid] = 1
                                n_blk++
                            }
                            blk_ind = match($0, /[^[:space:]]/)
                        } else {
                            in_gms = 0
                            cur_uid = ""
                        }
                    } else if (in_gms) {
                        if (l ~ /[^[:space:]]/) {
                            ind = match($0, /[^[:space:]]/)
                            if (ind > 0 && ind <= blk_ind) {
                                in_gms = 0
                                cur_uid = ""
                            }
                        }
                    }

                    if (in_gms) {
                        if (match(l, /(^|[^a-z0-9_])frozen=[^[:space:],;]+/)) {
                            fv = substr(l, RSTART, RLENGTH)
                            sub(/.*frozen=/, "", fv)
                            if (fv == "true" || fv ~ /[1-9]/) blk_frozen_nz[cur_uid] = 1
                            else if (fv == "false" || fv ~ /^0/) blk_frozen_z[cur_uid] = 1
                        }
                        if (l ~ /state=frozen|is_frozen=true/) blk_frozen_nz[cur_uid] = 1
                        if (l ~ /latestnocontrol:/) {
                            if (l ~ /(no_restrict_app|whiteapp|brightwhite_app|unmonitor|exempt|whitelist|allowlist)/) {
                                blk_exempt[cur_uid] = 1
                            }
                        } else if (l ~ /nocontrol=\[/) {
                            if (has_active_nocontrol(l)) {
                                blk_exempt[cur_uid] = 1
                            }
                        } else if (l ~ /(unmonitor|exempt|whitelist|allowlist|no_restrict_app|whiteapp|brightwhite_app)/ && index(l, "|end:") == 0) {
                            blk_exempt[cur_uid] = 1
                        }
                        next
                    }

                    if (in_hist) next

                    if (l ~ /(unmonitor|exempt|whitelist|allowlist)[^=]*:/) sec = "exempt"
                    else if (l ~ /(^|[[:space:]])(monitor|monitored|frozen|freezer|tracked)[^=]*:/) sec = "monitored"
                    else if (l ~ /^[a-z0-9_ .-]+:[[:space:]]*$/) sec = ""
                    matched = (index(l, "com.google.android.gms") > 0)
                    if (!matched && n_uids > 0) {
                        for (i = 1; i <= n_uids; i++) {
                            u = uid_arr[i]
                            if (u == "") continue
                            if (l ~ ("uid[=:[[:space:]]]+" u "([^0-9]|$)") || (sec != "" && match(l, "(^|[^0-9])" u "([^0-9]|$)"))) {
                                matched = 1
                                break
                            }
                        }
                    }
                    if (matched) {
                        if (l ~ /(unmonitor|exempt|not frozen|frozen=false|whiteapp|brightwhite_app|no_restrict_app)/ || sec == "exempt") st = "exempt"
                        else if (l ~ /frozen=true|state=frozen|is_frozen=true|(^|[^a-z])frozen([^a-z]|$)|monitored/ || sec == "monitored") st = "monitored"
                    }
                }
                END {
                    if (active_frozen) {
                        print "monitored"
                        exit
                    }
                    if (n_blk > 0) {
                        for (k in blk_seen) {
                            if (blk_frozen_nz[k]) {
                                print "monitored"
                                exit
                            }
                        }
                        # Every tracked GMS UID block in dumpsys greezer must individually
                        # be frozen=0 and actively exempt (prevents User 0 from masking
                        # an unprotected User 999 Dual Apps GMS instance).
                        all_ok = 1
                        checked = 0
                        for (k in blk_seen) {
                            checked++
                            if (!blk_exempt[k] || blk_frozen_nz[k]) {
                                all_ok = 0
                                break
                            }
                        }
                        if (checked > 0 && all_ok) print "exempt"
                        else print "unknown"
                        exit
                    }
                    print st
                }
            ')
        fi
    fi

    # 7. PowerKeeper gms_control & iptables gms_wall rule count
    _cd_pk_ctrl=""
    if command -v content >/dev/null 2>&1; then
        _cd_pk_ctrl=$(content query --uri content://com.miui.powerkeeper.configure/SimpleSettings/misc \
          --where "name='gms_control'" 2>/dev/null | LC_ALL=C grep -io 'value=[a-z]*' | head -n1 | cut -d= -f2 | LC_ALL=C tr '[:upper:]' '[:lower:]' || true)
    fi
    if [ -z "$_cd_pk_ctrl" ]; then
        _cd_glob="$(getprop ro.product.mod_device 2>/dev/null | grep -i 'global' || \
                    getprop ro.miui.customized.region 2>/dev/null | grep -i 'global' || \
                    getprop ro.build.characteristics 2>/dev/null | grep -i 'global' || true)"
        if [ -n "$_cd_glob" ]; then
            _cd_pk_ctrl="global_na"
        else
            _cd_pk_ctrl="unknown"
        fi
    fi

    _cd_wall="unknown"
    if command -v iptables >/dev/null 2>&1; then
        _cd_wall_rc=0
        _cd_wall_out="$(iptables -w 2 -S gms_wall 2>/dev/null)" || _cd_wall_rc=$?
        if [ "$_cd_wall_rc" -ne 0 ] || [ -z "$_cd_wall_out" ]; then
            _cd_wall_rc=0
            _cd_wall_out="$(iptables -S gms_wall 2>/dev/null)" || _cd_wall_rc=$?
        fi
        if [ "$_cd_wall_rc" -eq 0 ] && [ -n "$_cd_wall_out" ]; then
            _cd_wall=$(printf '%s\n' "$_cd_wall_out" | grep -c '^-A ' || true)
            _cd_wall="${_cd_wall:-0}"
        elif iptables -w 2 -S INPUT >/dev/null 2>&1 || iptables -S INPUT >/dev/null 2>&1; then
            _cd_wall=0
        fi
    fi

    # 8. Dual Apps / extra active users & boot-loop attempt counter
    _cd_dual=$(list_active_users | awk '$1 != "0" && $1 ~ /^[0-9]+$/ { out = out (out ? "," : "") $1 } END { print out }' || true)
    _cd_boot_att=$(cat "$_cd_moddir/boot_attempts" 2>/dev/null | tr -cd '0-9' || true)
    _cd_boot_att="${_cd_boot_att:-0}"

    printf 'live_services=%s\n' "$_cd_live_srv"
    printf 'live_miui=%s\n' "$_cd_live_miui"
    printf 'metamodule=%s\n' "$_cd_mm"
    printf 'mount_mode=%s\n' "$_cd_mount_mode"
    printf 'conflicts=%s\n' "$_cd_conflicts"
    printf 'aot_status=%s\n' "$_cd_aot_status"
    printf 'aot_odex_count=%s\n' "$_cd_aot_count"
    printf 'gms_mcs=%s\n' "$_cd_mcs"
    printf 'gms_doze=%s\n' "$_cd_doze"
    printf 'gms_greezer=%s\n' "$_cd_greezer"
    printf 'pk_gms_control=%s\n' "$_cd_pk_ctrl"
    printf 'gms_wall_rules=%s\n' "$_cd_wall"
    printf 'dual_users=%s\n' "$_cd_dual"
    printf 'boot_attempts=%s\n' "$_cd_boot_att"
}

notif_is_turkish() {
    case "$(getprop persist.sys.locale)$(getprop ro.product.locale)" in
        tr*) return 0 ;;
    esac
    return 1
}

# Puts "🔔 N on · 🔕 N off" in front of the module description, so the counts
# show on the module card in the root manager. Takes the scan output on stdin.
notif_update_description() {
    _nd_prop="$1/module.prop"
    [ -f "$_nd_prop" ] || return 1
    _nd_on=0
    _nd_off=0
    while read -r _nd_pkg _nd_state; do
        [ "$_nd_state" = "on" ] && _nd_on=$((_nd_on + 1))
        [ "$_nd_state" = "off" ] && _nd_off=$((_nd_off + 1))
    done
    # Empty/failed scan: keep existing description instead of overwriting with 0/0.
    [ $((_nd_on + _nd_off)) -eq 0 ] && return 0

    _nd_lock="${_nd_prop}.lock"
    acquire_file_lock "$_nd_lock" 30 || return 1

    _nd_base=$(grep '^description=' "$_nd_prop" | head -n1 | cut -d= -f2- | tr -d '\r')
    case "$_nd_base" in
        "🔔"*) _nd_base="${_nd_base#*— }" ;;
    esac
    if notif_is_turkish; then
        _nd_count="🔔 ${_nd_on} açık · 🔕 ${_nd_off} kapalı"
    else
        _nd_count="🔔 ${_nd_on} on · 🔕 ${_nd_off} off"
    fi
    _nd_tmp="${_nd_prop}.tmp.$$"
    # Passed through the environment: awk -v would turn backslashes into escapes.
    if XNF_DESC="${_nd_count} — ${_nd_base}" awk '/^description=/ && !done { print "description=" ENVIRON["XNF_DESC"]; done = 1; next } { print }' \
        "$_nd_prop" > "$_nd_tmp" && [ -s "$_nd_tmp" ]; then
        chmod 0644 "$_nd_tmp" 2>/dev/null || true
        mv -f "$_nd_tmp" "$_nd_prop" 2>/dev/null || rm -f "$_nd_tmp" 2>/dev/null
    else
        rm -f "$_nd_tmp" 2>/dev/null
    fi
    release_file_lock "$_nd_lock"
}
