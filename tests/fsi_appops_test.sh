#!/usr/bin/env bash
# ==============================================================================
# FSI AppOps backup / restore round-trip tests
# ==============================================================================
# Exercises the helpers in module/common.sh against a stub `cmd appops`, so the
# state machine that records, grants, re-grants and gives back per-app modes is
# covered without a device. What it pins:
#   - the pre-grant mode is recorded once and survives a second grant
#   - removal gives back exactly what was recorded, never a hardcoded ignore
#   - a missing record falls back to default, never to ignore
#   - a package whose only record is the uid one is read, not written off
#   - "Default mode:" and "No operations." are real fall-through sources
#   - Dual Apps (`999:pkg`) is read and written with `--user 999` only
#   - a failed `cmd appops set` during restore keeps the record
#   - a grant is refused outright when its record cannot be written
#   - NUL bytes / a missing final LF in the conf do not corrupt records
#   - 10008 OP_AUTO_START is never written
# ==============================================================================
set -u

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# ── Stub `cmd appops`, backed by a flat file of "<user> <pkg> <op> <mode>" ────
# Every field is compared exactly (awk ==), never as a regex: package names are
# full of dots and a regex stub would let a neighbour's record leak through.
mkdir -p "$WORK/bin"
export APPOPS_DB="$WORK/appops.db"
export APPOPS_LOG="$WORK/appops.log"
export APPOPS_FAIL_SET="$WORK/appops.fail_set"   # "<user> <pkg> <op>" per line
: > "$APPOPS_DB"
: > "$APPOPS_LOG"
: > "$APPOPS_FAIL_SET"

cat > "$WORK/bin/cmd" <<'STUB'
#!/usr/bin/env bash
# Only `appops get|set [--user N] <pkg> <op> [mode]` is modelled; anything else
# succeeds silently.
[ "${1:-}" = "appops" ] || exit 0
printf '%s\n' "$*" >> "$APPOPS_LOG"
action="${2:-}"
shift 2
user=0
if [ "${1:-}" = "--user" ]; then
    user="${2:-}"
    shift 2
fi
pkg="${1:-}"; op="${2:-}"; mode="${3:-}"
case "$user" in ""|*[!0-9]*) echo "Error: invalid user" >&2; exit 2 ;; esac
case "$action" in
  set)
    if awk -v u="$user" -v p="$pkg" -v o="$op" '
        $1 == u && $2 == p && $3 == o { found = 1 } END { exit found ? 0 : 1 }
    ' "$APPOPS_FAIL_SET"; then
        echo "Error: injected set failure" >&2
        exit 1
    fi
    awk -v u="$user" -v p="$pkg" -v o="$op" '
        !($1 == u && $2 == p && $3 == o) { print }
    ' "$APPOPS_DB" > "$APPOPS_DB.tmp"
    mv -f "$APPOPS_DB.tmp" "$APPOPS_DB"
    printf '%s %s %s %s\n' "$user" "$pkg" "$op" "$mode" >> "$APPOPS_DB"
    ;;
  get)
    mode=$(awk -v u="$user" -v p="$pkg" -v o="$op" '
        $1 == u && $2 == p && $3 == o { m = $4 } END { print m }
    ' "$APPOPS_DB")
    # Output shapes, all observed on real devices:
    #
    #  a) uid line + package line - the common case. The uid line is printed
    #     first and is NOT the record `appops set <pkg>` writes, so the reader
    #     has to prefer the package line. Given a deliberately different mode
    #     here so a reader that grabs the uid line fails the round trip.
    #  b) uid line ONLY ("uidonly:<mode>") - no package record exists. Measured
    #     at 6 of 154 third-party packages for USE_FULL_SCREEN_INTENT on
    #     OS3.0.307.0.WNVCNXM.
    #  c) uid line ONLY, MIUI op wrapped ("uidmiui:<mode>"):
    #     "Uid mode: MIUIOP(10021): <mode>".
    #  d) the op's stated default only ("defmode:<mode>"): "Default mode: <mode>".
    #  e) nothing recorded at all - "No operations." and NOTHING else. No uid
    #     line here: a stub that prints one makes the two fall-through sources
    #     above dead code.
    case "$mode" in
      uidonly:*)
        echo "Uid mode: $op: ${mode#uidonly:}"
        ;;
      uidmiui:*)
        echo "Uid mode: MIUIOP($op): ${mode#uidmiui:}"
        ;;
      defmode:*)
        echo "Default mode: ${mode#defmode:}"
        ;;
      "")
        echo "No operations."
        ;;
      *)
        echo "Uid mode: $op: foreground"
        # A numeric MIUI op is printed wrapped: "MIUIOP(10021): allow". Reading
        # it as a bare number is how the real device came back "unknown".
        case "$op" in
          [0-9]*) echo "  MIUIOP($op): $mode; time=+1d2h3m4s5ms ago" ;;
          *)      echo "  $op: $mode" ;;
        esac
        ;;
    esac
    ;;
esac
exit 0
STUB
chmod 0755 "$WORK/bin/cmd"
PATH="$WORK/bin:$PATH"
export PATH

# common.sh is a /system/bin/sh script; bash runs it as a POSIX-compatible subset.
# shellcheck source=/dev/null
. "$DIR/module/common.sh"

CONF="$WORK/stock_settings.conf"
: > "$CONF"
PKG="com.example.voip"
OTHER="com.example.voip.helper"   # shares a dot-prefix with PKG on purpose
FRESH="com.example.fresh"         # never touched by `cmd appops set` in setup

FAILURES=0
check() {
    local what="$1" expected="$2" actual="$3"
    if [ "$expected" = "$actual" ]; then
        printf '  [PASS] %s\n' "$what"
    else
        printf '  [FAIL] %s\n         expected %-12s got %s\n' "$what" "$expected" "$actual"
        FAILURES=$((FAILURES + 1))
    fi
}
live()  { read_appop_mode "$1" "$2"; }
saved() { saved_fsi_appop_mode "$CONF" "$1" "$2"; }
# The record as written. saved() normalises anything unrecognised to "default",
# so it cannot show whether "unknown" was stored in the first place.
raw()   { awk -F= -v k="fsi_appop:$1:$2" '$1 == k { print $2; exit }' "$CONF"; }
# Exact-prefix record count (no regex: dots in package names are literal).
nrec()  { awk -F= -v p="fsi_appop:$1:" 'index($1, p) == 1 { n++ } END { print n + 0 }' "$CONF"; }
# Mode stored for <user> <pkg> <op> in the stub DB (empty when none).
db()    { awk -v u="$1" -v p="$2" -v o="$3" '$1 == u && $2 == p && $3 == o { m = $4 } END { print m }' "$APPOPS_DB"; }

echo "== FSI AppOps backup / restore =="

# ── 1. Grant records the pre-grant modes and sets every op to allow ───────────
cmd appops set "$PKG" USE_FULL_SCREEN_INTENT default
cmd appops set "$PKG" 10020 allow
cmd appops set "$PKG" 10021 ignore

apply_fsi_appops "$CONF" "$PKG"
check "apply_fsi_appops returns 0" 0 "$?"

check "recorded USE_FULL_SCREEN_INTENT" default "$(saved "$PKG" USE_FULL_SCREEN_INTENT)"
check "recorded 10020"                  allow   "$(saved "$PKG" 10020)"
check "recorded 10021"                  ignore  "$(saved "$PKG" 10021)"
check "granted USE_FULL_SCREEN_INTENT"  allow   "$(live "$PKG" USE_FULL_SCREEN_INTENT)"
check "granted 10020"                   allow   "$(live "$PKG" 10020)"
check "granted 10021"                   allow   "$(live "$PKG" 10021)"

# ── 2. OP_AUTO_START is never written ────────────────────────────────────────
check "10008 OP_AUTO_START untouched (db)"  0 "$(awk '$3 == "10008"' "$APPOPS_DB" | wc -l | tr -d ' ')"
check "10008 OP_AUTO_START never set (log)" 0 "$(grep -F -c ' 10008' "$APPOPS_LOG")"

# ── 3. A second grant must not overwrite the record with the module's own allow ─
apply_fsi_appops "$CONF" "$PKG"
check "record survives a second grant" ignore "$(saved "$PKG" 10021)"
check "second grant adds no duplicate records" 3 "$(nrec "$PKG")"

# ── 4. Removal gives back what was recorded, and forgets it ──────────────────
restore_fsi_appops "$CONF" "$PKG"
check "restore_fsi_appops returns 0" 0 "$?"
check "restored USE_FULL_SCREEN_INTENT" default "$(live "$PKG" USE_FULL_SCREEN_INTENT)"
check "restored 10020"                  allow   "$(live "$PKG" 10020)"
check "restored 10021"                  ignore  "$(live "$PKG" 10021)"
check "records dropped after restore"   0       "$(nrec "$PKG")"

# ── 5. Re-adding after a restore captures the restored state, not "allow" ────
apply_fsi_appops "$CONF" "$PKG"
check "re-add records the restored mode" ignore "$(saved "$PKG" 10021)"

# ── 6. "keep" leaves the records in place for the staged uninstall restore ───
restore_fsi_appops "$CONF" "$PKG" keep
check "records kept for staged restore" 3 "$(nrec "$PKG")"
forget_fsi_appops "$CONF" "$PKG"
check "forget drops the kept records" 0 "$(nrec "$PKG")"

# ── 7. A package with no record at all falls back to default, never ignore ───
cmd appops set "$OTHER" 10021 allow
restore_fsi_appops "$CONF" "$OTHER"
check "unrecorded op falls back to default" default "$(live "$OTHER" 10021)"

# ── 8. MIUI's extra mode "ask" is given back. `cmd appops get` and `set` share
# one name table (AppOpsManager.MODE_NAMES), so what is printed is also accepted.
# A mode the reader cannot classify is recorded as unknown and restored as
# default: writing back a mode the setter may reject would leave the module's own
# allow standing, which is worse than the neutral value.
: > "$CONF"
cmd appops set "$OTHER" 10021 ask
apply_fsi_appops "$CONF" "$OTHER"
check "MIUI ask mode is recorded" ask "$(raw "$OTHER" 10021)"
restore_fsi_appops "$CONF" "$OTHER"
check "MIUI ask mode is given back" ask "$(live "$OTHER" 10021)"
: > "$CONF"
cmd appops set "$OTHER" 10021 sometimes
apply_fsi_appops "$CONF" "$OTHER"
check "unclassifiable mode is recorded as unknown" unknown "$(raw "$OTHER" 10021)"
restore_fsi_appops "$CONF" "$OTHER"
check "unknown restores as default, not ignore" default "$(live "$OTHER" 10021)"

# ── 9. A package whose only record is the uid one must not read as unknown ───
# On a real device some packages print nothing but "Uid mode: <OP>: <mode>".
# Reading those as unknown is how a removal writes "default" over a mode the
# user had set; the uid value is the only evidence of it there is.
: > "$CONF"
cmd appops set "$OTHER" USE_FULL_SCREEN_INTENT uidonly:ignore
check "uid-only package reads its uid mode" ignore "$(live "$OTHER" USE_FULL_SCREEN_INTENT)"
apply_fsi_appops "$CONF" "$OTHER"
check "uid-only mode is recorded, not unknown" ignore "$(raw "$OTHER" USE_FULL_SCREEN_INTENT)"
restore_fsi_appops "$CONF" "$OTHER"
check "uid-only package is restored to its uid mode" ignore "$(live "$OTHER" USE_FULL_SCREEN_INTENT)"

# A MIUI op on the uid line is printed wrapped as well.
cmd appops set "$OTHER" 10021 uidmiui:deny
check "uid-only MIUIOP(10021) line is read" deny "$(live "$OTHER" 10021)"

# The package line still wins when both are printed - the uid line carries
# "foreground" in the stub precisely to catch a reader that prefers it.
: > "$CONF"
cmd appops set "$OTHER" USE_FULL_SCREEN_INTENT deny
check "package line wins over the uid line" deny "$(live "$OTHER" USE_FULL_SCREEN_INTENT)"

# ── 10. "Default mode:" and "No operations." are real fall-through sources ────
# Neither output carries a uid line, so only the dedicated branches in
# read_appop_mode can produce these answers.
check "FRESH package prints exactly 'No operations.'" "No operations." "$(cmd appops get "$FRESH" 10021)"
check "'No operations.' reads as default" default "$(live "$FRESH" 10021)"
cmd appops set "$FRESH" 10020 defmode:ignore
check "'Default mode: ignore' reads as ignore" ignore "$(live "$FRESH" 10020)"
cmd appops set "$FRESH" USE_FULL_SCREEN_INTENT defmode:sometimes
check "unclassifiable 'Default mode:' reads as unknown" unknown "$(live "$FRESH" USE_FULL_SCREEN_INTENT)"
: > "$CONF"
apply_fsi_appops "$CONF" "$FRESH"
check "'Default mode:' value is what gets recorded" ignore  "$(raw "$FRESH" 10020)"
check "'No operations.' records default"             default "$(raw "$FRESH" 10021)"
restore_fsi_appops "$CONF" "$FRESH"
check "'Default mode:' value is given back"          ignore  "$(live "$FRESH" 10020)"
check "'No operations.' op is restored to default"   default "$(db 0 "$FRESH" 10021)"

# ── 11. Dual Apps: "999:pkg" is read and written for user 999 only ────────────
: > "$CONF"
: > "$APPOPS_LOG"
cmd appops set "$PKG" 10021 deny                       # user 0
cmd appops set --user 999 "$PKG" 10021 ignore          # Dual Apps clone
cmd appops set --user 999 "$PKG" 10020 foreground
check "stub keeps users apart" "deny/ignore" "$(db 0 "$PKG" 10021)/$(db 999 "$PKG" 10021)"
check "read_appop_mode 999:pkg reads user 999" ignore "$(live "999:$PKG" 10021)"
check "read_appop_mode 3rd-arg user reads user 999" foreground "$(read_appop_mode "$PKG" 10020 999)"
: > "$APPOPS_LOG"
apply_fsi_appops "$CONF" "999:$PKG"
check "apply 999:pkg returns 0" 0 "$?"
check "Dual Apps record keyed by 999:pkg" ignore "$(raw "999:$PKG" 10021)"
check "Dual Apps 10020 recorded"          foreground "$(raw "999:$PKG" 10020)"
check "no user-0 record written for a Dual Apps grant" 0 "$(nrec "$PKG")"
check "user 999 granted allow" allow "$(db 999 "$PKG" 10021)"
check "user 0 untouched by a Dual Apps grant" deny "$(db 0 "$PKG" 10021)"
check "Dual Apps grant issued 3 sets" 3 "$(grep -F -c 'appops set' "$APPOPS_LOG")"
check "Dual Apps backup issued 3 gets" 3 "$(grep -F -c 'appops get' "$APPOPS_LOG")"
check "every Dual Apps set passed --user 999" 0 \
    "$(grep -F 'appops set' "$APPOPS_LOG" | grep -F -v -c -- '--user 999 ')"
check "every Dual Apps get passed --user 999" 0 \
    "$(grep -F 'appops get' "$APPOPS_LOG" | grep -F -v -c -- '--user 999 ')"
apply_fsi_appops "$CONF" "$PKG"
check "user-0 record coexists with the Dual Apps one" deny "$(raw "$PKG" 10021)"
restore_fsi_appops "$CONF" "999:$PKG"
check "Dual Apps 10021 restored"   ignore     "$(db 999 "$PKG" 10021)"
check "Dual Apps 10020 restored"   foreground "$(db 999 "$PKG" 10020)"
check "Dual Apps records dropped"  0 "$(nrec "999:$PKG")"
check "user-0 records survive a Dual Apps restore" 3 "$(nrec "$PKG")"
check "user 0 still granted after a Dual Apps restore" allow "$(db 0 "$PKG" 10021)"
restore_fsi_appops "$CONF" "$PKG"
check "user 0 restored independently" deny "$(db 0 "$PKG" 10021)"

# ── 12. A failed `cmd appops set` during restore keeps the record ────────────
: > "$CONF"
cmd appops set "$OTHER" 10021 ignore
apply_fsi_appops "$CONF" "$OTHER"
printf '0 %s 10021\n' "$OTHER" > "$APPOPS_FAIL_SET"
if restore_fsi_appops "$CONF" "$OTHER"; then _rc=0; else _rc=1; fi
check "restore reports a failed set" 1 "$_rc"
check "records kept when a set failed" 3 "$(nrec "$OTHER")"
check "kept record is still the pre-grant mode" ignore "$(raw "$OTHER" 10021)"
: > "$APPOPS_FAIL_SET"
restore_fsi_appops "$CONF" "$OTHER"
check "retry after the failure gives back the recorded mode" ignore "$(live "$OTHER" 10021)"
check "records dropped after the successful retry" 0 "$(nrec "$OTHER")"

# ── 13. A grant whose record cannot be written must not happen at all ────────
# Granting with no record is how a later removal ends up guessing.
# 13a: the conf directory does not exist (refused before the lock).
UNWRITABLE="$WORK/nodir/stock_settings.conf"
cmd appops set "$OTHER" 10021 ignore
if apply_fsi_appops "$UNWRITABLE" "$OTHER"; then
    check "grant refused when the conf dir is missing" "refused" "granted"
else
    check "grant refused when the conf dir is missing" "refused" "refused"
fi
check "op untouched after a refused grant" ignore "$(live "$OTHER" 10021)"

# 13b: the lock IS acquired but the temp record cannot be written. The temp
# path is "<conf>.tmp.<pid of this shell>"; a directory squatting on it makes
# the write fail after acquire_file_lock succeeded.
LCONF="$WORK/locked/stock_settings.conf"
mkdir -p "$WORK/locked"
printf 'keep_me=1\n' > "$LCONF"
_resolve_self_pid
mkdir -p "${LCONF}.tmp.${_SELF_PID}"
if apply_fsi_appops "$LCONF" "$OTHER"; then
    check "grant refused when the record write fails under the lock" "refused" "granted"
else
    check "grant refused when the record write fails under the lock" "refused" "refused"
fi
check "op untouched after a write failure under the lock" ignore "$(live "$OTHER" 10021)"
check "lock released after a write failure" absent "$([ -e "${LCONF}.lock" ] && echo present || echo absent)"
check "conf untouched after a write failure" "keep_me=1" "$(cat "$LCONF")"
rmdir "${LCONF}.tmp.${_SELF_PID}"
apply_fsi_appops "$LCONF" "$OTHER"
check "grant succeeds once the write path is clear" allow "$(live "$OTHER" 10021)"
restore_fsi_appops "$LCONF" "$OTHER"

# ── 14. NUL bytes and a missing final LF do not corrupt the records ──────────
printf 'stock_a=1\000\nstock_b=2' > "$CONF"
cmd appops set "$OTHER" 10021 deny
apply_fsi_appops "$CONF" "$OTHER"
check "no NUL bytes left in the conf" 0 "$(tr -cd '\000' < "$CONF" | wc -c | tr -d ' ')"
check "unterminated last line kept intact" "stock_b=2" "$(grep -F -x 'stock_b=2' "$CONF")"
check "NUL-carrying line kept" "stock_a=1" "$(grep -F -x 'stock_a=1' "$CONF")"
check "records land on their own lines" deny "$(raw "$OTHER" 10021)"
check "three records after a NUL / no-LF conf" 3 "$(nrec "$OTHER")"
restore_fsi_appops "$CONF" "$OTHER"
check "unrelated keys survive restore" 2 "$(grep -F -c 'stock_' "$CONF")"

# ── 15. Forgetting one package must not take a dot-prefixed neighbour's records ─
: > "$CONF"
apply_fsi_appops "$CONF" "$PKG"
apply_fsi_appops "$CONF" "$OTHER"
apply_fsi_appops "$CONF" "999:$PKG"
forget_fsi_appops "$CONF" "$PKG"
check "neighbour's records survive"        3 "$(nrec "$OTHER")"
check "Dual Apps records survive"          3 "$(nrec "999:$PKG")"
check "own records removed"                0 "$(nrec "$PKG")"

# ── 16. Invalid package names are refused before any appops call ─────────────
: > "$APPOPS_LOG"
if apply_fsi_appops "$CONF" "-oops"; then _rc=0; else _rc=1; fi
check "option-like package name refused" 1 "$_rc"
check "no appops call for a refused name" 0 "$(wc -l < "$APPOPS_LOG" | tr -d ' ')"

echo
if [ "$FAILURES" -eq 0 ]; then
    echo "FSI AppOps round-trip tests PASSED"
    exit 0
fi
echo "FSI AppOps round-trip tests FAILED ($FAILURES)"
exit 1
