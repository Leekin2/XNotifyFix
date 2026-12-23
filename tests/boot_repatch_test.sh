#!/usr/bin/env bash
set -u

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$(mktemp -d)"
BG_PIDS=""
cleanup() {
    for _p in $BG_PIDS; do kill "$_p" 2>/dev/null || true; done
    rm -rf "$WORK"
}
trap cleanup EXIT

PASS=0; FAIL=0; SKIP=0
check() {
    if [ "$2" = "$3" ]; then
        echo "  [PASS] $1"; PASS=$((PASS + 1))
    else
        echo "  [FAIL] $1 (expected: [$2], got: [$3])"; FAIL=$((FAIL + 1))
    fi
}
skip() { echo "  [SKIP] $1 ($2)"; SKIP=$((SKIP + 1)); }

IS_BB_ASH=0
[ "$(sh -c 'printf "%s" "${ASH_STANDALONE:-}"' 2>/dev/null)" = "1" ] && IS_BB_ASH=1

mkdir -p "$WORK/bin" "$WORK/tmp"
cat > "$WORK/bin/getprop" <<'STUB'
#!/usr/bin/env bash
case "${1:-}" in
  ro.build.fingerprint) echo "${TEST_FP_1:-a}" ;;
  ro.system.build.fingerprint) echo "${TEST_FP_2:-b}" ;;
  ro.system_ext.build.fingerprint) echo "${TEST_FP_3:-c}" ;;
  ro.build.version.incremental) echo "${TEST_FP_4:-d}" ;;
  ro.mi.xms.version.incremental) echo "${TEST_FP_5-}" ;;
  persist.sys.xms.version) echo "${TEST_FP_5_PERSIST-}" ;;
  ro.persistent_properties.ready) echo "${TEST_PERSIST_READY:-true}" ;;
  ro.bionic.arch) echo "arm64" ;;
  *) echo "" ;;
esac
STUB
printf '#!/usr/bin/env bash\nexit 0\n' > "$WORK/bin/fsync"
printf '#!/usr/bin/env bash\nexit 0\n' > "$WORK/bin/chcon"
chmod 0755 "$WORK/bin/getprop" "$WORK/bin/fsync" "$WORK/bin/chcon"

# ── A & B: repatch.sh aot & lock ──────────────────────────────────────────────
RP_MOD="$WORK/rp_mod"; RP_LIVE="$WORK/rp_live"; AOT_CALLS="$WORK/aot_calls"
mkdir -p "$RP_MOD/framework" "$RP_MOD/cache/arm64" "$RP_LIVE/system/framework" "$RP_LIVE/system_ext/framework"
printf 'FcmWakeFilter_svc' > "$RP_MOD/framework/services.jar"
printf 'FcmWakeFilter_miui' > "$RP_MOD/framework/miui-services.jar"
cp "$RP_MOD/framework/services.jar" "$RP_LIVE/system/framework/services.jar"
cp "$RP_MOD/framework/miui-services.jar" "$RP_LIVE/system_ext/framework/miui-services.jar"
printf 'a|b|c|d|C10\n' > "$RP_MOD/rom.fingerprint"

cp "$DIR/module/common.sh" "$RP_MOD/common.sh"
cat >> "$RP_MOD/common.sh" <<EOF
live_miui_services() { echo "$RP_LIVE/system_ext/framework/miui-services.jar"; }
compile_aot_cache() {
    _c=\$(cat "$AOT_CALLS" 2>/dev/null || echo 0)
    printf '%s\n' "\$((_c + 1))" > "$AOT_CALLS"
    AOT_COMPILE_ERROR="\${AOT_FAKE_ERR:-}"
    return "\${AOT_FAKE_RC:-0}"
}
EOF
sed -e "s|/system/framework/services.jar|$RP_LIVE/system/framework/services.jar|g" \
    -e "s|/data/local/tmp|$WORK/tmp|g" "$DIR/module/repatch.sh" > "$RP_MOD/repatch.sh"
chmod 0755 "$RP_MOD/repatch.sh"

run_rp() {
    ( PATH="$WORK/bin:$PATH"
      export PATH TEST_FP_5="${TEST_FP_5-C10}" AOT_FAKE_RC="${AOT_FAKE_RC:-0}" AOT_FAKE_ERR="${AOT_FAKE_ERR:-}"
      sh "$RP_MOD/repatch.sh" "$@" 2>/dev/null )
}
aot_count() { cat "$AOT_CALLS" 2>/dev/null || echo 0; }
reset_aot() {
    rm -f "$RP_MOD/.aot_rebuild" "$RP_MOD/replace_cache_once" "$RP_MOD/wipe_cache_once" "$RP_MOD/repatch_pending"
    rm -rf "$RP_MOD/.repatch.lock"
    printf '0\n' > "$AOT_CALLS"
}

echo "[A] repatch.sh aot"
reset_aot; touch "$RP_MOD/wipe_cache_once"
OUT="$(AOT_FAKE_RC=0 run_rp aot)"
check "A1: aot success outputs RESULT=OK" 1 "$(printf '%s\n' "$OUT" | grep -Fqx 'RESULT=OK' && echo 1 || echo 0)"
check "A1: .aot_rebuild records done <fp>" "done a|b|c|d|C10" "$(cat "$RP_MOD/.aot_rebuild" 2>/dev/null)"
check "A1: replace_cache_once created" 1 "$([ -f "$RP_MOD/replace_cache_once" ] && echo 1 || echo 0)"
check "A1: wipe_cache_once removed" 0 "$([ -f "$RP_MOD/wipe_cache_once" ] && echo 1 || echo 0)"
check "A1: .repatch.lock removed" 0 "$([ -d "$RP_MOD/.repatch.lock" ] && echo 1 || echo 0)"
AOT_FAKE_RC=0 run_rp aot >/dev/null
check "A1: second call skips compiler" 1 "$(aot_count)"

reset_aot
AOT_FAKE_RC=3 AOT_FAKE_ERR="low storage" run_rp aot >/dev/null
check "A2: rc=3 removes .aot_rebuild" 0 "$([ -f "$RP_MOD/.aot_rebuild" ] && echo 1 || echo 0)"
AOT_FAKE_RC=0 run_rp aot >/dev/null
check "A2: next call retries after rc=3" 2 "$(aot_count)"
check "A2: retry marks done <fp>" "done a|b|c|d|C10" "$(cat "$RP_MOD/.aot_rebuild" 2>/dev/null)"

reset_aot
AOT_FAKE_RC=1 run_rp aot >/dev/null
check "A3: rc=1 marks done <fp>" "done a|b|c|d|C10" "$(cat "$RP_MOD/.aot_rebuild" 2>/dev/null)"
AOT_FAKE_RC=0 run_rp aot >/dev/null
check "A3: next call skipped after rc=1" 1 "$(aot_count)"

reset_aot; touch "$RP_MOD/repatch_pending"
AOT_FAKE_RC=0 run_rp aot >/dev/null
check "A4: skipped when repatch_pending exists" 0 "$(aot_count)"
check "A4: no marker when repatch_pending exists" 0 "$([ -f "$RP_MOD/.aot_rebuild" ] && echo 1 || echo 0)"
rm -f "$RP_MOD/repatch_pending"
printf 'DIFFERENT_LIVE' > "$RP_LIVE/system/framework/services.jar"
AOT_FAKE_RC=0 run_rp aot >/dev/null
check "A4: skipped when live jar differs" 0 "$(aot_count)"
check "A4: no marker when live jar differs" 0 "$([ -f "$RP_MOD/.aot_rebuild" ] && echo 1 || echo 0)"
cp "$RP_MOD/framework/services.jar" "$RP_LIVE/system/framework/services.jar"

reset_aot
printf 'first a|b|c|d|C10\n' > "$RP_MOD/.aot_rebuild"
AOT_FAKE_RC=0 run_rp aot >/dev/null
check "A5: first <fp> retries once" 1 "$(aot_count)"
printf 'second a|b|c|d|C10\n' > "$RP_MOD/.aot_rebuild"
AOT_FAKE_RC=0 run_rp aot >/dev/null
check "A5: second <fp> does not retry" 1 "$(aot_count)"
printf 'done other|b|c|d|C9\n' > "$RP_MOD/.aot_rebuild"
AOT_FAKE_RC=0 run_rp aot >/dev/null
check "A5: different fp restarts compile" 2 "$(aot_count)"

CUR_BID="test-bid"
[ -r /proc/sys/kernel/random/boot_id ] && CUR_BID="$(tr -d '\r\n ' < /proc/sys/kernel/random/boot_id)"
printf 'sleep 30\n' > "$WORK/repatch_holder.sh"
sh "$WORK/repatch_holder.sh" >/dev/null 2>&1 &
HOLD_PID=$!; BG_PIDS="$BG_PIDS $HOLD_PID"
mkdir -p "$RP_MOD/.repatch.lock"
printf '%s\n' "$HOLD_PID" > "$RP_MOD/.repatch.lock/pid"
printf '%s\n' "$CUR_BID" > "$RP_MOD/.repatch.lock/boot_id"
: > "$RP_MOD/.repatch.lock/aot"
check "A6: live lock with aot marker is not running" 0 "$(run_rp status | grep -Fqx 'state=running' && echo 1 || echo 0)"
rm -f "$RP_MOD/.repatch.lock/aot"
check "A6: live repatch lock without aot marker is running" 1 "$(run_rp status | grep -Fqx 'state=running' && echo 1 || echo 0)"
kill "$HOLD_PID" 2>/dev/null || true; wait "$HOLD_PID" 2>/dev/null || true
rm -rf "$RP_MOD/.repatch.lock"

echo "[B] stale lock with unrelated live PID"
sleep 30 >/dev/null 2>&1 &
SLEEP_PID=$!; BG_PIDS="$BG_PIDS $SLEEP_PID"
mkdir -p "$RP_MOD/.repatch.lock"
printf '%s\n' "$SLEEP_PID" > "$RP_MOD/.repatch.lock/pid"
printf '%s\n' "$CUR_BID" > "$RP_MOD/.repatch.lock/boot_id"
check "B: unrelated live PID lock not reported running" 0 "$(run_rp status | grep -Fqx 'state=running' && echo 1 || echo 0)"
check "B: unrelated live PID lock is cleaned" 0 "$([ -d "$RP_MOD/.repatch.lock" ] && echo 1 || echo 0)"
kill "$SLEEP_PID" 2>/dev/null || true; wait "$SLEEP_PID" 2>/dev/null || true

# ── C: post-fs-data.sh ────────────────────────────────────────────────────────
echo "[C] post-fs-data.sh"
PFD_MOD="$WORK/pfd_mod"; PFD_SYS="$WORK/pfd_sys"; PFD_DC="$WORK/pfd_dc"
PFD_DEV="$WORK/pfd_dev"; PFD_DBX="$WORK/pfd_dropbox"; PFD_BIN="$WORK/pfd_bin"
PFD_MLOG="$WORK/pfd_mount.log"; PFD_ULOG="$WORK/pfd_umount.log"
mkdir -p "$PFD_MOD/framework" "$PFD_SYS/system/framework" "$PFD_SYS/system_ext/framework" \
         "$PFD_DC/arm64" "$PFD_DEV" "$PFD_DBX" "$PFD_BIN"
python3 -c 'import sys; [open(p,"wb").write(b"FcmWakeFilter"+b"X"*1050000) for p in sys.argv[1:]]' \
    "$PFD_MOD/framework/services.jar" "$PFD_MOD/framework/miui-services.jar"
printf 'stock-svc' > "$PFD_SYS/system/framework/services.jar"
printf 'stock-miui' > "$PFD_SYS/system_ext/framework/miui-services.jar"

sed -e "s|/system_ext/framework/miui-services.jar|$PFD_SYS/system_ext/framework/miui-services.jar|g" \
    -e "s|/data/adb|$WORK/pfd_adb|g" "$DIR/module/common.sh" > "$PFD_MOD/common.sh"
sed -e "s|/data/dalvik-cache|$PFD_DC|g" \
    -e "s|/system/framework/services.jar|$PFD_SYS/system/framework/services.jar|g" \
    -e "s|/system_ext/framework/miui-services.jar|$PFD_SYS/system_ext/framework/miui-services.jar|g" \
    -e "s|/dev/\.fcm_stage_|$PFD_DEV/.fcm_stage_|g" \
    -e "s|/data/system/dropbox|$PFD_DBX|g" \
    -e "s|/data/adb|$WORK/pfd_adb|g" \
    -e 's|^_atomic_write_file() {|_atomic_write_file() { [ "${TEST_FAIL_ATOMIC_WRITE:-0}" = "1" ] \&\& return 1;|' \
    "$DIR/module/post-fs-data.sh" > "$PFD_MOD/post-fs-data.sh"
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "$*" >> "$PFD_MLOG"\nexit 0\n' > "$PFD_BIN/mount"
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "$*" >> "$PFD_ULOG"\nexit 0\n' > "$PFD_BIN/umount"
chmod 0755 "$PFD_BIN/mount" "$PFD_BIN/umount" "$PFD_MOD/post-fs-data.sh"

set_mtime() { python3 -c 'import os,sys,time; t=time.time()+int(sys.argv[2]); os.utime(sys.argv[1],(t,t))' "$1" "$2"; }
run_pfd() {
    : > "$PFD_MLOG"; : > "$PFD_ULOG"; : > "$PFD_MOD/repatch.log"
    ( PATH="$PFD_BIN:$WORK/bin:$PATH"; DALVIK_CACHE_ROOT="$PFD_DC"
      export PATH DALVIK_CACHE_ROOT PFD_MLOG PFD_ULOG \
             TEST_FP_5="${TEST_FP_5-C10}" TEST_PERSIST_READY="${TEST_PERSIST_READY:-true}" \
             TEST_FAIL_ATOMIC_WRITE="${TEST_FAIL_ATOMIC_WRITE:-0}"
      sh "$PFD_MOD/post-fs-data.sh" >/dev/null 2>&1 )
}
reset_pfd() {
    rm -f "$PFD_MOD/boot_attempts" "$PFD_MOD/boot_unproven" "$PFD_MOD/disable" \
          "$PFD_MOD/repatch_pending" "$PFD_MOD/.fp_strict" "$PFD_DBX"/*
    printf 'a|b|c|d|C10\n' > "$PFD_MOD/rom.fingerprint"
}

if [ "$IS_BB_ASH" -eq 1 ]; then
    skip "C1-C4 mount-dependent post-fs-data tests" "BusyBox ASH_STANDALONE shadows mount/umount stubs"
else
    reset_pfd; printf '1\n' > "$PFD_MOD/boot_unproven"; set_mtime "$PFD_MOD/boot_unproven" -60
    : > "$PFD_DBX/system_server_crash@123.txt"
    run_pfd
    check "C1: newer crash promotes boot_unproven to counter 2" "2" "$(cat "$PFD_MOD/boot_attempts" 2>/dev/null)"
    check "C1: boot_unproven removed" 0 "$([ -f "$PFD_MOD/boot_unproven" ] && echo 1 || echo 0)"

    reset_pfd; printf '1\n' > "$PFD_MOD/boot_unproven"; run_pfd
    check "C2: no crash resets counter to 1" "1" "$(cat "$PFD_MOD/boot_attempts" 2>/dev/null)"
    check "C2: boot_unproven removed without crash" 0 "$([ -f "$PFD_MOD/boot_unproven" ] && echo 1 || echo 0)"

    reset_pfd; printf '1\n' > "$PFD_MOD/boot_unproven"
    : > "$PFD_DBX/system_server_crash@123.txt"; set_mtime "$PFD_DBX/system_server_crash@123.txt" -60
    run_pfd
    check "C2: older crash resets counter to 1" "1" "$(cat "$PFD_MOD/boot_attempts" 2>/dev/null)"
    check "C2: boot_unproven removed with older crash" 0 "$([ -f "$PFD_MOD/boot_unproven" ] && echo 1 || echo 0)"

    reset_pfd; TEST_FAIL_ATOMIC_WRITE=1 run_pfd
    check "C3: unwritable counter triggers rollback umount" 1 \
        "$(grep -Fq "$PFD_SYS/system/framework/services.jar" "$PFD_ULOG" && grep -Fq "$PFD_SYS/system_ext/framework/miui-services.jar" "$PFD_ULOG" && echo 1 || echo 0)"
    check "C3: unwritable counter logs reason" 1 "$(grep -Fq 'boot counter not writable' "$PFD_MOD/repatch.log" && echo 1 || echo 0)"
    check "C3: boot_attempts not created" 0 "$([ -f "$PFD_MOD/boot_attempts" ] && echo 1 || echo 0)"

    reset_pfd; TEST_FP_5="" TEST_PERSIST_READY="false" run_pfd
    check "C4: missing 5th field allowed without .fp_strict" 1 "$(grep -Fq -- '-o bind' "$PFD_MLOG" && [ ! -f "$PFD_MOD/repatch_pending" ] && echo 1 || echo 0)"
fi

reset_pfd; touch "$PFD_MOD/.fp_strict"
TEST_FP_5="" TEST_PERSIST_READY="false" run_pfd
check "C4: missing 5th field rejected with .fp_strict (repatch_pending set)" 1 "$([ -f "$PFD_MOD/repatch_pending" ] && echo 1 || echo 0)"
check "C4: missing 5th field rejected with .fp_strict (no mount)" 0 "$(grep -Fc -- '-o bind' "$PFD_MLOG" 2>/dev/null || true)"

# ── D: compile_aot_cache storage check ────────────────────────────────────────
echo "[D] compile_aot_cache low storage guard"
DF_BIN="$WORK/df_bin"; AOT_MOD="$WORK/aot_mod"
mkdir -p "$DF_BIN" "$AOT_MOD/cache"
printf '#!/usr/bin/env bash\necho "Filesystem 1024-blocks Used Available Capacity Mounted on"\necho "/dev/data 4194304 1000 ${FAKE_DF_AVAIL_KB:-102400} 50%% /data"\n' > "$DF_BIN/df"
printf '#!/usr/bin/env bash\nexit 1\n' > "$DF_BIN/dex2oat64"
chmod 0755 "$DF_BIN/df" "$DF_BIN/dex2oat64"

run_aot_df() {
    ( PATH="$DF_BIN:$WORK/bin:$PATH"
      SYSTEMSERVERCLASSPATH="/system/framework/services.jar:/system_ext/framework/miui-services.jar"
      FAKE_DF_AVAIL_KB="$1"; export PATH SYSTEMSERVERCLASSPATH FAKE_DF_AVAIL_KB
      . "$DIR/module/common.sh"; rc=0
      compile_aot_cache "$PFD_MOD/framework/services.jar" "/system/framework/services.jar" \
                        "$PFD_MOD/framework/miui-services.jar" "/system_ext/framework/miui-services.jar" \
                        "$AOT_MOD/cache" "archive-only" || rc=$?
      printf '%s|%s\n' "$rc" "${AOT_COMPILE_ERROR:-}" )
}
RES_LOW="$(run_aot_df 102400)"
check "D: 100 MB free returns rc=3" "3" "${RES_LOW%%|*}"
check "D: 100 MB free sets low storage error" 1 "$(printf '%s' "${RES_LOW#*|}" | grep -Fq 'low storage' && echo 1 || echo 0)"
RES_OK="$(run_aot_df 2097152)"
check "D: 2 GB free does not return rc=3" 1 "$([ "${RES_OK%%|*}" != "3" ] && echo 1 || echo 0)"
check "D: 2 GB free has no low storage error" 0 "$(printf '%s' "${RES_OK#*|}" | grep -Fq 'low storage' && echo 1 || echo 0)"

echo
echo "Summary: PASS=$PASS FAIL=$FAIL SKIP=$SKIP"
[ "$FAIL" -eq 0 ]
