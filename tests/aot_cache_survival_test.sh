#!/usr/bin/env bash
# ==============================================================================
# AOT cache survival tests
# ==============================================================================
# ART Service's nightly BackgroundDexoptJob unlinks every /data/dalvik-cache
# artifact it did not produce - the module's compiled odex included. These
# tests pin the defence in module/common.sh against a fake dalvik-cache tree:
#   - compile_aot_cache archives exactly what it published, with a manifest
#   - the archive uses separate inodes (cp -f, never hardlinks) to prevent SELinux poisoning
#   - after a "cleanup" every name comes back as a separate inode with 0644 + dalvikcache_data_file
#   - restore never touches a name that is present (unless "force" is passed), and is idempotent
#   - archive-only mode stages into cache without touching live dalvik-cache
#   - empty SYSTEMSERVERCLASSPATH fails cleanly with AOT_COMPILE_ERROR (recovery safety)
#   - forget removes both the archive and the dalvik-cache names it lists
#   - the archive is swapped atomically; an interrupted swap still restores
# ==============================================================================
set -u

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"; [ -n "${SHM:-}" ] && rm -rf "$SHM"' EXIT

export DALVIK_CACHE_ROOT="$WORK/dalvik-cache"
ISA="arm64"
DC="$DALVIK_CACHE_ROOT/$ISA"
mkdir -p "$DC" "$WORK/bin" "$WORK/mod"

# ── Stubs: the compile path needs a dex2oat, getprop and pidof ────────────────
export DEX2OAT_ARGS_LOG="$WORK/dex2oat.args"
: > "$DEX2OAT_ARGS_LOG"
cat > "$WORK/bin/dex2oat64" <<'STUB'
#!/usr/bin/env bash
# Writes the requested oat file, its vdex, and optional app-image (.art);
# content is the dex-location so a restored artifact can be checked.
[ -n "${DEX2OAT_ARGS_LOG:-}" ] && printf '%s\n' "$*" >> "$DEX2OAT_ARGS_LOG"
oat=""; loc=""; appimg=""
for a in "$@"; do
  case "$a" in
    --oat-file=*) oat="${a#--oat-file=}" ;;
    --dex-location=*) loc="${a#--dex-location=}" ;;
    --app-image-file=*) appimg="${a#--app-image-file=}" ;;
  esac
done
if [ -n "$appimg" ] && { [ "${FAIL_APP_IMAGE:-0}" = "1" ] || [ "${TEST_FAIL_APP_IMAGE:-0}" = "1" ]; }; then
  # An older dex2oat that rejects the flag can leave a half-written image
  # behind; the caller has to delete it before the retry.
  printf 'corrupt-art\n' > "$appimg"
  echo "Error: --app-image-file unsupported" >&2
  exit 1
fi
if [ -n "${FAIL_DEX2OAT_LOC:-}" ] && [ "$loc" = "$FAIL_DEX2OAT_LOC" ]; then
  [ -n "$oat" ] && printf 'partial\n' > "$oat"
  echo "Error: injected dex2oat failure" >&2
  exit 1
fi
[ -n "$oat" ] || exit 1
printf 'oat:%s\n' "$loc" > "$oat"
if [ -n "${EMPTY_VDEX_LOC:-}" ] && [ "$loc" = "$EMPTY_VDEX_LOC" ]; then
  : > "${oat%.dex}.vdex"
else
  printf 'vdex:%s\n' "$loc" > "${oat%.dex}.vdex"
fi
[ -n "$appimg" ] && printf 'art:%s\n' "$loc" > "$appimg"
exit 0
STUB
cat > "$WORK/bin/getprop" <<'STUB'
#!/usr/bin/env bash
case "${1:-}" in
  ro.bionic.arch) echo arm64 ;;
  dalvik.vm.isa.arm64.variant) echo "kryo385" ;;
  dalvik.vm.isa.arm64.features) echo "default,-sve" ;;
  *) echo "" ;;
esac
STUB
cat > "$WORK/bin/pidof" <<'STUB'
#!/usr/bin/env bash
exit 1
STUB
# chcon and restorecon log to SEPARATE files: a shared log cannot tell a
# missing chcon from a restorecon that happened to name the same path.
cat > "$WORK/bin/chcon" <<'STUB'
#!/usr/bin/env bash
[ -n "${CHCON_LOG:-}" ] && printf '%s\n' "$*" >> "$CHCON_LOG"
exit 0
STUB
cat > "$WORK/bin/restorecon" <<'STUB'
#!/usr/bin/env bash
[ -n "${RESTORECON_LOG:-}" ] && printf '%s\n' "$*" >> "$RESTORECON_LOG"
exit 0
STUB
chmod 0755 "$WORK/bin"/*
PATH="$WORK/bin:$PATH"
export PATH
# resolve_chcon prefers /system/bin/chcon; pin it to the stub so the result
# does not depend on the host the test runs on.
export XNF_CHCON_BIN="$WORK/bin/chcon"

# shellcheck source=/dev/null
. "$DIR/module/common.sh"

FAILURES=0
# check <what> <expected> <actual>: prints PASS/FAIL and counts the failures.
check() {
    local what="$1" expected="$2" actual="$3"
    if [ "$expected" = "$actual" ]; then
        printf '  [PASS] %s\n' "$what"
    else
        printf '  [FAIL] %s\n         expected %-12s got %s\n' "$what" "$expected" "$actual"
        FAILURES=$((FAILURES + 1))
    fi
}
# ino <path>: the inode number, or "none" when the path does not exist.
ino() { stat -c %i "$1" 2>/dev/null || echo "none"; }
# perm <path>: real octal mode via stat (or ls -ld fallback); never fakes 644 on error.
perm() {
    local p
    p="$(stat -c %a "$1" 2>/dev/null)"
    if [ -n "$p" ]; then
        echo "$p"
        return 0
    fi
    ls -ld "$1" 2>/dev/null | awk '{
        m = substr($1, 2, 9); v = 0
        for (i = 1; i <= 9; i++) {
            c = substr(m, i, 1)
            b = (c != "-" && c != "") ? 1 : 0
            v = v * 2 + b
        }
        printf "%o\n", v
    }'
}

# d2o_lines <dex-location>: every logged dex2oat invocation whose
# --dex-location is EXACTLY that path (a substring grep would let
# "miui-services.jar" or a CLC entry stand in for "services.jar").
d2o_lines() {
    awk -v want="--dex-location=$1" '{ for (i = 1; i <= NF; i++) if ($i == want) { print; next } }' "$DEX2OAT_ARGS_LOG"
}
# d2o_arg <dex-location> <flag>: value of --<flag>= in the FIRST invocation for
# that location (empty when absent).
d2o_arg() {
    d2o_lines "$1" | awk -v f="--$2=" 'NR == 1 { for (i = 1; i <= NF; i++) if (index($i, f) == 1) { print substr($i, length(f) + 1); exit } }'
}
# d2o_has <dex-location> <flag>: 1 when the first invocation carries --<flag>=.
d2o_has() {
    d2o_lines "$1" | awk -v f="--$2=" 'NR == 1 { for (i = 1; i <= NF; i++) if (index($i, f) == 1) { found = 1 } } END { print found ? 1 : 0 }'
}

echo "== AOT cache survival =="

# ── 1. compile_aot_cache publishes into dalvik-cache and archives the same set ─
mkdir -p "$WORK/fw/system/framework" "$WORK/fw/system_ext/framework" "$WORK/fw/apex/x/javalib"
STAGED_SVC="$WORK/mod/services.jar";      : > "$STAGED_SVC"
STAGED_MIUI="$WORK/mod/miui-services.jar"; : > "$STAGED_MIUI"
TARGET_SVC="$WORK/fw/system/framework/services.jar";          : > "$TARGET_SVC"
TARGET_MIUI="$WORK/fw/system_ext/framework/miui-services.jar"; : > "$TARGET_MIUI"
DOWNSTREAM="$WORK/fw/apex/x/javalib/service-x.jar";           : > "$DOWNSTREAM"
STANDALONE="$WORK/fw/apex/x/javalib/service-standalone.jar";  : > "$STANDALONE"
export SYSTEMSERVERCLASSPATH="$TARGET_SVC:$TARGET_MIUI:$DOWNSTREAM"
export STANDALONE_SYSTEMSERVER_JARS="$STANDALONE"
export BOOTCLASSPATH=""   # common.sh reads it unguarded; the device shell has no set -u

CACHE="$WORK/mod/cache"
export CHCON_LOG="$WORK/chcon_compile.log" RESTORECON_LOG="$WORK/restorecon_compile.log"
: > "$CHCON_LOG"; : > "$RESTORECON_LOG"
compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE"
check "compile_aot_cache succeeds against the stub" 0 "$?"
unset CHCON_LOG RESTORECON_LOG
check "compile_aot_cache leaves AOT_COMPILE_ERROR empty" "" "$AOT_COMPILE_ERROR"
check "downstream + standalone counted" 2 "$COMPILED_DOWNSTREAM_COUNT"

# name_of <jar path>: the dalvik-cache name ART derives from a jar location.
name_of() { echo "$1" | sed 's|^/||; s|/|@|g'; }
SVC_DEX="$DC/$(name_of "$TARGET_SVC")@classes.dex"
MIUI_DEX="$DC/$(name_of "$TARGET_MIUI")@classes.dex"
DOWN_DEX="$DC/$(name_of "$DOWNSTREAM")@classes.dex"
STAND_DEX="$DC/$(name_of "$STANDALONE")@classes.dex"

check "published artifacts in dalvik-cache" 8 "$(ls "$DC" | wc -l)"
check "manifest lists every published file" 8 "$(grep -c '' "$CACHE/$ISA/$AOT_CACHE_MANIFEST")"
check "manifest names match dalvik-cache" "$(ls "$DC" | sort)" "$(sort "$CACHE/$ISA/$AOT_CACHE_MANIFEST")"
check "archive uses separate inode (copy, never hardlink)" 1 "$([ "$(ino "$SVC_DEX")" != "$(ino "$CACHE/$ISA/$(basename "$SVC_DEX")")" ] && echo 1 || echo 0)"
check "downstream artifact archived as separate inode" 1 "$([ "$(ino "$DOWN_DEX")" != "$(ino "$CACHE/$ISA/$(basename "$DOWN_DEX")")" ] && echo 1 || echo 0)"
check "standalone artifact archived as separate inode" 1 "$([ "$(ino "$STAND_DEX")" != "$(ino "$CACHE/$ISA/$(basename "$STAND_DEX")")" ] && echo 1 || echo 0)"
check "archived artifact has 0644 permissions" "644" "$(perm "$CACHE/$ISA/$(basename "$SVC_DEX")")"
check "primary dex2oat omits single --boot-image flag (artd parity)" 0 "$(grep -Fc -- '--boot-image=' "$DEX2OAT_ARGS_LOG")"
check "primary dex2oat passes --instruction-set-variant=kryo385" 1 "$(grep -Fq -- '--instruction-set-variant=kryo385' "$DEX2OAT_ARGS_LOG" && echo 1 || echo 0)"
check "primary dex2oat passes --instruction-set-features=default,-sve" 1 "$(grep -Fq -- '--instruction-set-features=default,-sve' "$DEX2OAT_ARGS_LOG" && echo 1 || echo 0)"
# ClassLoaderContext: each jar sees exactly what precedes it on
# SYSTEMSERVERCLASSPATH; the compile context swaps in the staged (patched) jars,
# the stored context keeps the on-device paths ART will check at boot.
check "services.jar compiled from the staged jar" "$STAGED_SVC" "$(d2o_arg "$TARGET_SVC" dex-file)"
check "services.jar CLC is PCL[]" "PCL[]" "$(d2o_arg "$TARGET_SVC" class-loader-context)"
check "services.jar carries no stored CLC" 0 "$(d2o_has "$TARGET_SVC" stored-class-loader-context)"
check "miui-services.jar compile CLC uses the staged services.jar" "PCL[$STAGED_SVC]" "$(d2o_arg "$TARGET_MIUI" class-loader-context)"
check "miui-services.jar stored CLC uses the device services.jar" "PCL[$TARGET_SVC]" "$(d2o_arg "$TARGET_MIUI" stored-class-loader-context)"
check "downstream compile CLC uses both staged jars" "PCL[$STAGED_SVC:$STAGED_MIUI]" "$(d2o_arg "$DOWNSTREAM" class-loader-context)"
check "downstream stored CLC uses both device jars" "PCL[$TARGET_SVC:$TARGET_MIUI]" "$(d2o_arg "$DOWNSTREAM" stored-class-loader-context)"
check "standalone compile CLC is PCL[];PCL[<staged sscp>]" "PCL[];PCL[$STAGED_SVC:$STAGED_MIUI:$DOWNSTREAM]" "$(d2o_arg "$STANDALONE" class-loader-context)"
check "standalone stored CLC is PCL[];PCL[<device sscp>]" "PCL[];PCL[$TARGET_SVC:$TARGET_MIUI:$DOWNSTREAM]" "$(d2o_arg "$STANDALONE" stored-class-loader-context)"
# Live publish labels with chcon AND relabels with restorecon -F, separately.
check "live publish chcon'd services oat+vdex and miui oat+vdex" 1 \
    "$(grep -Fqx "u:object_r:dalvikcache_data_file:s0 $SVC_DEX ${SVC_DEX%.dex}.vdex $MIUI_DEX ${MIUI_DEX%.dex}.vdex" "$WORK/chcon_compile.log" && echo 1 || echo 0)"
check "live publish restorecon -F'd services oat+vdex and miui oat+vdex" 1 \
    "$(grep -Fqx -- "-F $SVC_DEX ${SVC_DEX%.dex}.vdex $MIUI_DEX ${MIUI_DEX%.dex}.vdex" "$WORK/restorecon_compile.log" && echo 1 || echo 0)"
check "live publish restorecon -F'd the downstream pair" 1 \
    "$(grep -Fqx -- "-F $DOWN_DEX ${DOWN_DEX%.dex}.vdex" "$WORK/restorecon_compile.log" && echo 1 || echo 0)"
check "restorecon never logged into the chcon log" 0 "$(grep -Fc -- '-F ' "$WORK/chcon_compile.log")"
check "no staging leftovers in dalvik-cache" 0 "$(ls -A "$DC" | grep -Fc '.tmp.')"

# ── 2. The nightly cleanup takes everything; restore puts it all back ────────
rm -f "$DC"/*
check "cleanup emptied dalvik-cache" 0 "$(ls "$DC" | wc -l)"

export CHCON_LOG="$WORK/chcon_restore.log"
: > "$CHCON_LOG"
check "restore reports every artifact" 8 "$(restore_aot_cache "$CACHE" "$ISA")"
check "dalvik-cache repopulated"       8 "$(ls "$DC" | wc -l)"
check "restored file is separate inode from archive (no hardlink)" 1 "$([ "$(ino "$SVC_DEX")" != "$(ino "$CACHE/$ISA/$(basename "$SVC_DEX")")" ] && echo 1 || echo 0)"
check "restored file has 0644 permissions" "644" "$(perm "$SVC_DEX")"
check "restore applied dalvikcache_data_file SELinux context" 1 "$(grep -Fqx "u:object_r:dalvikcache_data_file:s0 $SVC_DEX" "$CHCON_LOG" && echo 1 || echo 0)"
unset CHCON_LOG
check "restored content is what was compiled" "oat:$TARGET_MIUI" "$(cat "$MIUI_DEX")"
check "vdex restored alongside" "vdex:$TARGET_MIUI" "$(cat "${MIUI_DEX%.dex}.vdex")"

# ── 3. Idempotent, present name stays unless force is passed ─────────────────
check "second restore does nothing" 0 "$(restore_aot_cache "$CACHE" "$ISA")"
echo "someone else's" > "$DOWN_DEX.tmp" && mv -f "$DOWN_DEX.tmp" "$DOWN_DEX"
check "present name with foreign content stays" 0 "$(restore_aot_cache "$CACHE" "$ISA")"
check "foreign content untouched" "someone else's" "$(cat "$DOWN_DEX")"
check "restore with force overwrites all 8 present entries" 8 "$(restore_aot_cache "$CACHE" "$ISA" force)"
check "force restore replaced foreign content" "oat:$DOWNSTREAM" "$(cat "$DOWN_DEX")"

# ── 4. Partial loss: only the missing names come back ────────────────────────
rm -f "$SVC_DEX" "${SVC_DEX%.dex}.vdex"
check "partial restore counts only the missing pair" 2 "$(restore_aot_cache "$CACHE" "$ISA")"
check "dalvik-cache complete again" 8 "$(ls "$DC" | wc -l)"

# ── 5. Link-move archive: hardlink on one filesystem, copy across two ────────
# archive_aot_cache only tries `ln -f` when AOT_ARCHIVE_LINK_MOVE=1 (the
# archive-only build dir); the default always copies. Both branches of the
# `ln -f || cp -f` fallback are exercised here, the cross-FS one for real.
SAMEFS="$WORK/linkmove"
AOT_ARCHIVE_LINK_MOVE=1 archive_aot_cache "$SAMEFS" "$ISA" "$SVC_DEX" "${SVC_DEX%.dex}.vdex"
check "link-move archive on one filesystem succeeds" 0 "$?"
check "link-move on one filesystem shares the inode (ln -f taken)" "$(ino "$SVC_DEX")" "$(ino "$SAMEFS/$ISA/$(basename "$SVC_DEX")")"
AOT_ARCHIVE_LINK_MOVE=0 archive_aot_cache "$SAMEFS" "$ISA" "$SVC_DEX" "${SVC_DEX%.dex}.vdex"
check "default archive never hardlinks" 1 "$([ "$(ino "$SVC_DEX")" != "$(ino "$SAMEFS/$ISA/$(basename "$SVC_DEX")")" ] && echo 1 || echo 0)"
rm -rf "$SAMEFS"

SHM=""
if [ -d /dev/shm ] && [ -w /dev/shm ] && [ "$(stat -c %d /dev/shm)" != "$(stat -c %d "$WORK")" ]; then
    SHM="$(mktemp -d -p /dev/shm)"
    # Prove the premise: a hardlink really is refused across these two.
    check "cross-fs premise: ln is refused (EXDEV)" 1 "$(ln -f "$SVC_DEX" "$SHM/probe" 2>/dev/null && echo 0 || echo 1)"
    rm -f "$SHM/probe"
    AOT_ARCHIVE_LINK_MOVE=1 archive_aot_cache "$SHM/cache" "$ISA" "$SVC_DEX" "${SVC_DEX%.dex}.vdex"
    check "cross-fs link-move archive succeeds via the cp fallback" 0 "$?"
    check "cross-fs archive falls back to a copy" 2 "$(grep -c '' "$SHM/cache/$ISA/$AOT_CACHE_MANIFEST")"
    check "cross-fs AOT_ARCHIVED counts both files" 2 "$AOT_ARCHIVED"
    check "copy is a different inode" 1 "$([ "$(ino "$SVC_DEX")" != "$(ino "$SHM/cache/$ISA/$(basename "$SVC_DEX")")" ] && echo 1 || echo 0)"
    check "copied archive file has 0644 permissions" 644 "$(perm "$SHM/cache/$ISA/$(basename "$SVC_DEX")")"
    rm -f "$SVC_DEX" "${SVC_DEX%.dex}.vdex"
    check "cross-fs restore copies back" 2 "$(restore_aot_cache "$SHM/cache" "$ISA")"
    check "copied content intact" "oat:$TARGET_SVC" "$(cat "$SVC_DEX")"
    check "copied vdex intact" "vdex:$TARGET_SVC" "$(cat "${SVC_DEX%.dex}.vdex")"
elif [ "${CI:-}" = "true" ]; then
    check "cross-filesystem fallback needs /dev/shm on a second filesystem in CI" available missing
else
    echo "  [SKIP] cross-filesystem fallback: /dev/shm is missing, read-only or on the same filesystem as $WORK"
fi

# ── 6. A missing or empty manifest restores nothing, quietly ─────────────────
check "no manifest -> 0" 0 "$(restore_aot_cache "$WORK/nowhere" "$ISA")"

# ── 7. forget removes the archive and the names it listed ────────────────────
forget_aot_cache "$CACHE" "$ISA"
check "archive directory gone" 1 "$([ ! -d "$CACHE" ] && echo 1 || echo 0)"
check "dalvik-cache names gone" 0 "$(ls "$DC" | wc -l)"

# ── 8. compile without a cache dir archives nothing (old behaviour intact) ───
compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI"
check "compile without cache_dir returns 0" 0 "$?"
check "compile without cache_dir still publishes" 8 "$(ls "$DC" | wc -l)"
check "and creates no archive" 1 "$([ ! -d "$CACHE" ] && echo 1 || echo 0)"
check "no archive requested, no warning" "" "${AOT_ARCHIVE_WARNING:-}"
check "a complete archive returns 0 and raises no warning" "rc=0 warn=" "$(compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE" >/dev/null; echo "rc=$? warn=$AOT_ARCHIVE_WARNING")"
rm -rf "$CACHE"

# ── 8b. dex2oat failures fail closed and leave nothing half-published ────────
rm -f "$DC"/*
FAIL_DEX2OAT_LOC="$TARGET_SVC" compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE"
check "services.jar dex2oat failure returns 1" 1 "$?"
check "failure names services.jar and carries dex2oat's last line" \
    "services.jar dex2oat failed (rc=1): Error: injected dex2oat failure" "$AOT_COMPILE_ERROR"
check "failed compile publishes nothing (tmp + err log cleaned)" 0 "$(ls -A "$DC" | wc -l)"
check "failed compile creates no archive" 1 "$([ ! -d "$CACHE" ] && echo 1 || echo 0)"

EMPTY_VDEX_LOC="$TARGET_MIUI" compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE"
check "empty vdex from dex2oat returns 1" 1 "$?"
check "empty vdex is reported" "dex2oat produced missing or empty oat/vdex artifact" "$AOT_COMPILE_ERROR"
check "empty vdex publishes nothing" 0 "$(ls -A "$DC" | wc -l)"

# archive-only cannot run without a writable cache_dir
compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "" "archive-only"
check "archive-only without cache_dir returns 1" 1 "$?"
check "archive-only without cache_dir is reported" "archive-only mode requires cache_dir" "$AOT_COMPILE_ERROR"

# missing dex2oat (only meaningful when the host has none of its own)
if ! PATH="/usr/bin:/bin" command -v dex2oat64 >/dev/null 2>&1 && ! PATH="/usr/bin:/bin" command -v dex2oat >/dev/null 2>&1 \
   && [ ! -e /apex/com.android.art/bin/dex2oat64 ] && [ ! -e /system/bin/dex2oat64 ] \
   && [ ! -e /apex/com.android.art/bin/dex2oat ] && [ ! -e /apex/com.android.runtime/bin/dex2oat ] && [ ! -e /system/bin/dex2oat ]; then
    mkdir -p "$WORK/bin_nod2o"
    for t in getprop pidof chcon restorecon; do cp "$WORK/bin/$t" "$WORK/bin_nod2o/$t"; done
    _nod2o_out="$(PATH="$WORK/bin_nod2o:/usr/bin:/bin"; compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE" >/dev/null; echo "rc=$? err=$AOT_COMPILE_ERROR")"
    check "missing dex2oat fails with a clear error" "rc=1 err=dex2oat binary not found" "$_nod2o_out"
else
    echo "  [SKIP] missing-dex2oat case: this host provides a dex2oat of its own"
fi
rm -rf "$CACHE"

# ── 9. An archive that cannot be written is reported, and the compile stands ─
# Failing the compile would make the callers wipe a cache that works until the
# first cleanup; the right outcome is a working cache plus a loud warning that
# it will not survive the night.
BLOCKED="$WORK/blocked"
: > "$BLOCKED"                       # a file where the cache directory should go
compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$BLOCKED/cache"
check "compile still succeeds when the archive cannot be created" 0 "$?"
check "artifacts are still published" 8 "$(ls "$DC" | wc -l)"
check "warning names the shortfall" "archived 0 of 8 artifacts under $BLOCKED/cache/$ISA" "$AOT_ARCHIVE_WARNING"
check "nothing to restore from a failed archive" 0 "$(restore_aot_cache "$BLOCKED/cache" "$ISA")"

# ── 10. The archive is replaced atomically, and an interrupted swap recovers ─
# archive_aot_cache builds <isa>.tmp.<pid>, writes the manifest last, moves the
# old archive to <isa>.old and renames the new one into place. Whatever the
# interruption leaves behind, restore must find a usable archive.
compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE"
check "clean swap leaves no staging directory" 0 "$(ls -d "$CACHE/$ISA".tmp.* 2>/dev/null | wc -l)"
check "clean swap leaves no .old directory"    0 "$([ -d "$CACHE/$ISA.old" ] && echo 1 || echo 0)"
check "no partial manifest in the archive"     0 "$([ -e "$CACHE/$ISA/$AOT_CACHE_MANIFEST.part" ] && echo 1 || echo 0)"
# Rebuild over an existing archive: the previous inodes are replaced, nothing else is left.
OLD_INO="$(ino "$CACHE/$ISA/$(basename "$SVC_DEX")")"
compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE"
check "rebuild over an existing archive succeeds" 8 "$(grep -c '' "$CACHE/$ISA/$AOT_CACHE_MANIFEST")"
check "rebuild replaced the archived inode" 1 "$([ "$OLD_INO" != "$(ino "$CACHE/$ISA/$(basename "$SVC_DEX")")" ] && echo 1 || echo 0)"
check "rebuild leaves no .old directory" 0 "$([ -d "$CACHE/$ISA.old" ] && echo 1 || echo 0)"

# (a) interrupted while staging: a half-built .tmp next to an intact archive
mkdir -p "$CACHE/$ISA.tmp.999"
echo junk > "$CACHE/$ISA.tmp.999/$(basename "$SVC_DEX")"
rm -f "$DC"/*
check "stale staging dir is ignored, intact archive restores" 8 "$(restore_aot_cache "$CACHE" "$ISA")"
check "stale staging dir is discarded" 0 "$(ls -d "$CACHE/$ISA".tmp.* 2>/dev/null | wc -l)"
check "restored content came from the real archive" "oat:$TARGET_SVC" "$(cat "$SVC_DEX")"

# (b) interrupted between the two renames: only <isa>.old exists
mv "$CACHE/$ISA" "$CACHE/$ISA.old"
rm -f "$DC"/*
check "archive recovered from .old" 8 "$(restore_aot_cache "$CACHE" "$ISA")"
check ".old renamed back into place" 1 "$([ -s "$CACHE/$ISA/$AOT_CACHE_MANIFEST" ] && [ ! -d "$CACHE/$ISA.old" ] && echo 1 || echo 0)"
check "dalvik-cache complete after recovery" 8 "$(ls "$DC" | wc -l)"

# (c) a leftover .old next to a complete archive is simply dropped
mkdir -p "$CACHE/$ISA.old"; echo stale > "$CACHE/$ISA.old/$AOT_CACHE_MANIFEST"
check "complete archive wins over a leftover .old" 0 "$(restore_aot_cache "$CACHE" "$ISA")"
check "leftover .old removed" 0 "$([ -d "$CACHE/$ISA.old" ] && echo 1 || echo 0)"

# ── 11. Every recorded path counts towards the expected total ────────────────
# A publish that lost its vdex must show up as a shortfall; skipping missing
# paths on both sides of the tally would hide it.
archive_aot_cache "$CACHE" "$ISA" "$SVC_DEX" "${SVC_DEX%.dex}.vdex" "$DC/never-published@classes.vdex"
check "missing recorded path is a shortfall" 1 "$?"
check "expected counts every recorded path" 3 "$AOT_ARCHIVE_EXPECTED"
check "archived counts only what exists" 2 "$AOT_ARCHIVED"

# ── 12. Recovery keeps .old until a complete archive is in place ─────────────
compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE"
mv "$CACHE/$ISA" "$CACHE/$ISA.old"
mkdir -p "$CACHE/$ISA"                          # canonical exists but has no manifest
rm -f "$DC"/*
check "manifest-less canonical dir is replaced by .old" 8 "$(restore_aot_cache "$CACHE" "$ISA")"
check ".old consumed after successful recovery" 0 "$([ -d "$CACHE/$ISA.old" ] && echo 1 || echo 0)"
# An .old that is itself unusable is left alone rather than deleted on a guess.
rm -rf "$CACHE/$ISA"
mkdir -p "$CACHE/$ISA.old"; : > "$CACHE/$ISA.old/$AOT_CACHE_MANIFEST"
check "nothing restorable -> 0" 0 "$(restore_aot_cache "$CACHE" "$ISA")"
check "unusable .old is not deleted when nothing replaces it" 1 "$([ -d "$CACHE/$ISA.old" ] && echo 1 || echo 0)"
rm -rf "$CACHE"

# ── 13. SELinux label repair on already-present dalvik-cache files ───────────
# KernelSU install/restorecon can relabel hardlinked archive inodes under
# /data/adb/modules to adb_data_file, poisoning the live /data/dalvik-cache
# entries and forcing system_server to JIT. restore_aot_cache must re-enforce
# u:object_r:dalvikcache_data_file:s0 on EVERY manifest entry even when already
# present (and still return 0 restored, never overwriting file content).
compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE"
export CHCON_LOG="$WORK/chcon.log"
: > "$CHCON_LOG"
check "already-present dalvik-cache returns 0 restored" 0 "$(restore_aot_cache "$CACHE" "$ISA")"
check "chcon re-enforced dalvikcache_data_file on all 8 present entries" 8 "$(grep -Fc "u:object_r:dalvikcache_data_file:s0 $DC/" "$CHCON_LOG")"
check "chcon repaired services.jar oat label" 1 "$(grep -Fqx "u:object_r:dalvikcache_data_file:s0 $SVC_DEX" "$CHCON_LOG" && echo 1 || echo 0)"
check "chcon repaired miui-services.jar oat label" 1 "$(grep -Fqx "u:object_r:dalvikcache_data_file:s0 $MIUI_DEX" "$CHCON_LOG" && echo 1 || echo 0)"
unset CHCON_LOG
rm -rf "$CACHE"

# ── 14. archive-only mode (OTA repatch staging without touching live cache) ──
rm -f "$DC"/*
printf 'live-stock-oat\n' > "$SVC_DEX"
export CHCON_LOG="$WORK/chcon_archive_only.log" RESTORECON_LOG="$WORK/restorecon_archive_only.log"
: > "$CHCON_LOG"; : > "$RESTORECON_LOG"
compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE" "archive-only"
check "compile_aot_cache archive-only succeeds" 0 "$?"
unset CHCON_LOG RESTORECON_LOG
check "archive-only never chcon's the staging build" 0 "$(wc -l < "$WORK/chcon_archive_only.log" | tr -d ' ')"
check "archive-only never restorecon's the staging build" 0 "$(wc -l < "$WORK/restorecon_archive_only.log" | tr -d ' ')"
check "archive-only leaves the archive as the only link (no .build leftovers)" 1 "$(stat -c %h "$CACHE/$ISA/$(basename "$SVC_DEX")")"
check "archive-only archived all 8 entries" 8 "$(grep -c '' "$CACHE/$ISA/$AOT_CACHE_MANIFEST")"
check "archive-only did not overwrite live dalvik-cache" "live-stock-oat" "$(cat "$SVC_DEX")"
check "archive-only left no .build.* staging dir" 0 "$(ls -d "$CACHE"/.build.* 2>/dev/null | wc -l)"
check "restore force deploys staged OTA cache on next boot" 8 "$(restore_aot_cache "$CACHE" "$ISA" force)"
check "staged OTA content deployed after force restore" "oat:$TARGET_SVC" "$(cat "$SVC_DEX")"
rm -rf "$CACHE"

# ── 15. Empty SYSTEMSERVERCLASSPATH fails cleanly (TWRP / Recovery safety) ───
OLD_SSCP="$SYSTEMSERVERCLASSPATH"
export SYSTEMSERVERCLASSPATH=""
compile_aot_cache "$STAGED_SVC" "$TARGET_SVC" "$STAGED_MIUI" "$TARGET_MIUI" "$CACHE"
check "empty SYSTEMSERVERCLASSPATH fails closed (rc=1)" 1 "$?"
check "empty SYSTEMSERVERCLASSPATH sets AOT_COMPILE_ERROR" 1 "$([ -n "${AOT_COMPILE_ERROR:-}" ] && echo 1 || echo 0)"
export SYSTEMSERVERCLASSPATH="$OLD_SSCP"
rm -rf "$CACHE"

# ── 16. System-Trusted OAT: jar_to_system_oat_base ───────────────────────────
SYSROOT="$WORK/sysroot"
mkdir -p "$SYSROOT/system/framework/oat/$ISA" "$SYSROOT/system_ext/framework/oat/$ISA" "$SYSROOT/product/framework/oat/$ISA"
: > "$SYSROOT/system_ext/framework/oat/$ISA/apex@com.android.compos@javalib@service-compos.jar@classes.odex"
: > "$SYSROOT/product/framework/oat/$ISA/apex@com.android.prod@javalib@service-prod.jar@classes.odex"
export SYSTEM_OAT_ROOT_PREFIX="$SYSROOT"

check "jar_to_system_oat_base services.jar" "/system/framework/oat/$ISA/services" \
    "$(jar_to_system_oat_base /system/framework/services.jar "$ISA")"
check "jar_to_system_oat_base miui-services.jar" "/system_ext/framework/oat/$ISA/miui-services" \
    "$(jar_to_system_oat_base /system_ext/framework/miui-services.jar "$ISA")"
check "jar_to_system_oat_base finds APEX odex in /system_ext" \
    "/system_ext/framework/oat/$ISA/apex@com.android.compos@javalib@service-compos.jar@classes" \
    "$(jar_to_system_oat_base /apex/com.android.compos/javalib/service-compos.jar "$ISA")"
check "jar_to_system_oat_base finds APEX odex in /product" \
    "/product/framework/oat/$ISA/apex@com.android.prod@javalib@service-prod.jar@classes" \
    "$(jar_to_system_oat_base /apex/com.android.prod/javalib/service-prod.jar "$ISA")"
check "jar_to_system_oat_base defaults absent APEX odex to /system" \
    "/system/framework/oat/$ISA/apex@com.android.art@javalib@service-art.jar@classes" \
    "$(jar_to_system_oat_base /apex/com.android.art/javalib/service-art.jar "$ISA")"

# ── 17. .art app-image generation + fallback + .sysmap ───────────────────────
SYS_SVC="$SYSROOT/system/framework/services.jar"
SYS_MIUI="$SYSROOT/system_ext/framework/miui-services.jar"
: > "$SYS_SVC"; : > "$SYS_MIUI"
: > "$SYSROOT/system/framework/oat/$ISA/services.odex"
: > "$SYSROOT/system/framework/oat/$ISA/services.vdex"
: > "$SYSROOT/system/framework/oat/$ISA/services.art"
: > "$SYSROOT/system_ext/framework/oat/$ISA/miui-services.odex"
: > "$SYSROOT/system_ext/framework/oat/$ISA/miui-services.vdex"
# Use canonical /system/framework/services.jar & /system_ext/framework/miui-services.jar via fake sscp
# (compile_aot_cache only compiles _staged_services/_staged_miui for those two when they match basename)
OLD_SSCP2="$SYSTEMSERVERCLASSPATH"
OLD_STAND2="$STANDALONE_SYSTEMSERVER_JARS"
export SYSTEMSERVERCLASSPATH="/system/framework/services.jar:/system_ext/framework/miui-services.jar"
export STANDALONE_SYSTEMSERVER_JARS=""
: > "$DEX2OAT_ARGS_LOG"
MOD_OVL="$WORK/mod_ovl"
mkdir -p "$MOD_OVL"
compile_aot_cache "$STAGED_SVC" "/system/framework/services.jar" "$STAGED_MIUI" "/system_ext/framework/miui-services.jar" "$MOD_OVL/cache" "archive-only"
check "archive-only with stock .art succeeds" 0 "$?"
# Exact --dex-location match: "services.jar" as a substring also matches
# miui-services.jar and the CLC, which hid a services.jar that lost the flag.
check "services.jar invoked exactly once" 1 "$(d2o_lines /system/framework/services.jar | wc -l | tr -d ' ')"
check "dex2oat invoked with --app-image-file for services.jar (stock .art present)" 1 "$(d2o_has /system/framework/services.jar app-image-file)"
check "services.jar app image is written next to its staged oat" 1 \
    "$(case "$(d2o_arg /system/framework/services.jar app-image-file)" in "$MOD_OVL/cache/.build."*"/system@framework@services.jar@classes.tmp."*".art") echo 1 ;; *) echo 0 ;; esac)"
check "dex2oat omits --app-image-file for miui-services.jar (no stock .art)" 0 "$(d2o_has /system_ext/framework/miui-services.jar app-image-file)"
check "miui-services.jar was compiled at all" 1 "$(d2o_lines /system_ext/framework/miui-services.jar | wc -l | tr -d ' ')"
check ".manifest lists archived services.art" 1 "$(grep -Fqx 'system@framework@services.jar@classes.art' "$MOD_OVL/cache/$ISA/$AOT_CACHE_MANIFEST" && echo 1 || echo 0)"
check ".sysmap lists services.odex, services.vdex, services.art + miui-services.{odex,vdex} (5 lines)" 5 "$(wc -l < "$MOD_OVL/cache/$ISA/$AOT_SYS_MAP" | tr -d ' ')"
EXPECTED_SYSMAP="$(printf '%s\n' \
    "system@framework@services.jar@classes.art|/system/framework/oat/$ISA/services.art" \
    "system@framework@services.jar@classes.dex|/system/framework/oat/$ISA/services.odex" \
    "system@framework@services.jar@classes.vdex|/system/framework/oat/$ISA/services.vdex" \
    "system_ext@framework@miui-services.jar@classes.dex|/system_ext/framework/oat/$ISA/miui-services.odex" \
    "system_ext@framework@miui-services.jar@classes.vdex|/system_ext/framework/oat/$ISA/miui-services.vdex")"
check ".sysmap maps each archive name to its system oat target" "$EXPECTED_SYSMAP" "$(LC_ALL=C sort "$MOD_OVL/cache/$ISA/$AOT_SYS_MAP")"
check "archive-only removed its .build staging dir" 0 "$(ls -d "$MOD_OVL/cache"/.build.* 2>/dev/null | wc -l | tr -d ' ')"

# Fallback when dex2oat rejects --app-image-file (older ROMs): retries without .art and still succeeds
export FAIL_APP_IMAGE=1
: > "$DEX2OAT_ARGS_LOG"
MOD_NOART="$WORK/mod_noart"
mkdir -p "$MOD_NOART"
compile_aot_cache "$STAGED_SVC" "/system/framework/services.jar" "$STAGED_MIUI" "/system_ext/framework/miui-services.jar" "$MOD_NOART/cache" "archive-only"
check "compile_aot_cache falls back cleanly when FAIL_APP_IMAGE=1" 0 "$?"
check "services.jar was retried once (2 invocations)" 2 "$(d2o_lines /system/framework/services.jar | wc -l | tr -d ' ')"
check "first services.jar attempt carried --app-image-file" 1 "$(d2o_lines /system/framework/services.jar | sed -n 1p | grep -Fc -- '--app-image-file=')"
check "retry dropped --app-image-file" 0 "$(d2o_lines /system/framework/services.jar | sed -n 2p | grep -Fc -- '--app-image-file=')"
check "fallback .sysmap omits .art and keeps 4 odex/vdex entries" 4 "$(wc -l < "$MOD_NOART/cache/$ISA/$AOT_SYS_MAP" | tr -d ' ')"
# The stub leaves a corrupt .art before failing; it must be deleted, not archived.
check "fallback .sysmap has zero .art lines" 0 "$(grep -Fc '.art' "$MOD_NOART/cache/$ISA/$AOT_SYS_MAP")"
check "fallback manifest has zero .art entries" 0 "$(grep -Fc '.art' "$MOD_NOART/cache/$ISA/$AOT_CACHE_MANIFEST")"
check "no corrupt .art anywhere in the fallback cache" 0 "$(find "$MOD_NOART" -name '*.art' | wc -l | tr -d ' ')"
unset FAIL_APP_IMAGE

# ── 18. stage_system_aot_overlay (hybrid_mount, guards, nomount, .old recovery) ─
export CHCON_LOG="$WORK/chcon_sys_oat.log"
: > "$CHCON_LOG"
STAGED_N="$(stage_system_aot_overlay "$MOD_OVL" "$ISA" "hybrid_mount")"
unset CHCON_LOG
check "stage_system_aot_overlay (hybrid_mount) stages all 5 artifacts" 5 "$STAGED_N"
check "staged services.odex has 0644 permissions" "644" "$(perm "$MOD_OVL/system/framework/oat/$ISA/services.odex")"
check "staged services.art present" 1 "$([ -s "$MOD_OVL/system/framework/oat/$ISA/services.art" ] && echo 1 || echo 0)"
check "staged miui-services.odex under system/system_ext/..." 1 "$([ -s "$MOD_OVL/system/system_ext/framework/oat/$ISA/miui-services.odex" ] && echo 1 || echo 0)"
check "stage_system_aot_overlay labeled files u:object_r:system_file:s0" 1 "$(grep -Fq "u:object_r:system_file:s0 $MOD_OVL/system/framework/oat/$ISA/services.odex" "$WORK/chcon_sys_oat.log" && echo 1 || echo 0)"
check "stage_system_aot_overlay labeled the oat directory u:object_r:system_file:s0" 1 "$(grep -Fqx "u:object_r:system_file:s0 $MOD_OVL/system/framework/oat/$ISA" "$WORK/chcon_sys_oat.log" && echo 1 || echo 0)"
check "staged services.odex is a link to the archive (no copy)" "$(ino "$MOD_OVL/cache/$ISA/system@framework@services.jar@classes.dex")" "$(ino "$MOD_OVL/system/framework/oat/$ISA/services.odex")"

# Every guard below is tested on its own, with REAL archive names
# (system_ext@framework@miui-services.jar@classes.{dex,vdex} exist in the
# archive) and complete .odex/.vdex pairs, so the half-pair check cannot be
# what rejects them: only the guard under test stands between the line and
# a staged file.
MIUI_ARC_DEX="system_ext@framework@miui-services.jar@classes.dex"
MIUI_ARC_VDEX="system_ext@framework@miui-services.jar@classes.vdex"
check "guard fixture: the real miui-services archive pair exists" 1 \
    "$([ -s "$MOD_OVL/cache/$ISA/$MIUI_ARC_DEX" ] && [ -s "$MOD_OVL/cache/$ISA/$MIUI_ARC_VDEX" ] && echo 1 || echo 0)"

# 18a. Half-pair + traversal + /system/{system_ext,product} rejection, in
# hybrid_mount mode (no target-existence filter that could mask them).
MOD_GUARD="$WORK/mod_guard"
mkdir -p "$MOD_GUARD/cache/$ISA"
cp "$MOD_OVL/cache/$ISA"/* "$MOD_OVL/cache/$ISA/$AOT_CACHE_MANIFEST" "$MOD_OVL/cache/$ISA/$AOT_SYS_MAP" "$MOD_GUARD/cache/$ISA/"
# Remove services.vdex -> services.odex and services.art MUST NOT be staged
rm -f "$MOD_GUARD/cache/$ISA/system@framework@services.jar@classes.vdex"
# Make the forbidden targets exist on the fake system so nothing but the guard
# can refuse them.
mkdir -p "$SYSROOT/data" "$SYSROOT/system/system_ext/framework/oat/$ISA"
: > "$SYSROOT/data/evil.odex"; : > "$SYSROOT/data/evil.vdex"
: > "$SYSROOT/system/system_ext/framework/oat/$ISA/bad.odex"; : > "$SYSROOT/system/system_ext/framework/oat/$ISA/bad.vdex"
{
    printf '%s|/system/../data/evil.odex\n' "$MIUI_ARC_DEX"
    printf '%s|/system/../data/evil.vdex\n' "$MIUI_ARC_VDEX"
    printf '%s|/system/system_ext/framework/oat/%s/bad.odex\n' "$MIUI_ARC_DEX" "$ISA"
    printf '%s|/system/system_ext/framework/oat/%s/bad.vdex\n' "$MIUI_ARC_VDEX" "$ISA"
} >> "$MOD_GUARD/cache/$ISA/$AOT_SYS_MAP"
GUARD_N="$(stage_system_aot_overlay "$MOD_GUARD" "$ISA" "hybrid_mount")"
check "half-pair + traversal + /system/system_ext guards stage only the real miui-services pair (2)" 2 "$GUARD_N"
check "half-pair guard skipped services.odex and services.art" 0 "$([ -e "$MOD_GUARD/system/framework/oat/$ISA/services.odex" ] || [ -e "$MOD_GUARD/system/framework/oat/$ISA/services.art" ] && echo 1 || echo 0)"
check "traversal target was never created anywhere" 0 "$(find "$WORK" -path "$SYSROOT" -prune -o -name 'evil.*' -print | wc -l | tr -d ' ')"
check "/system/system_ext/ target was never created" 0 "$(find "$MOD_GUARD" -name 'bad.*' | wc -l | tr -d ' ')"
check "the real miui-services pair was staged" 1 "$([ -s "$MOD_GUARD/system/system_ext/framework/oat/$ISA/miui-services.odex" ] && [ -s "$MOD_GUARD/system/system_ext/framework/oat/$ISA/miui-services.vdex" ] && echo 1 || echo 0)"

# 18b. nomount serves existing VFS paths only: an existing /product pair is
# staged, a non-existent one is not.
MOD_NOMNT="$WORK/mod_nomount"
mkdir -p "$MOD_NOMNT/cache/$ISA"
cp "$MOD_GUARD/cache/$ISA"/* "$MOD_OVL/cache/$ISA/$AOT_CACHE_MANIFEST" "$MOD_NOMNT/cache/$ISA/"
grep -Fv -e 'evil.' -e 'bad.' "$MOD_GUARD/cache/$ISA/$AOT_SYS_MAP" > "$MOD_NOMNT/cache/$ISA/$AOT_SYS_MAP"
: > "$SYSROOT/product/framework/oat/$ISA/present.odex"; : > "$SYSROOT/product/framework/oat/$ISA/present.vdex"
{
    printf '%s|/product/framework/oat/%s/present.odex\n' "$MIUI_ARC_DEX" "$ISA"
    printf '%s|/product/framework/oat/%s/present.vdex\n' "$MIUI_ARC_VDEX" "$ISA"
    printf '%s|/product/framework/oat/%s/nonexistent.odex\n' "$MIUI_ARC_DEX" "$ISA"
    printf '%s|/product/framework/oat/%s/nonexistent.vdex\n' "$MIUI_ARC_VDEX" "$ISA"
} >> "$MOD_NOMNT/cache/$ISA/$AOT_SYS_MAP"
NOMNT_N="$(stage_system_aot_overlay "$MOD_NOMNT" "$ISA" "nomount")"
check "nomount stages the miui pair + the existing /product pair (4)" 4 "$NOMNT_N"
check "nomount staged the existing /product target" 1 "$([ -s "$MOD_NOMNT/system/product/framework/oat/$ISA/present.odex" ] && [ -s "$MOD_NOMNT/system/product/framework/oat/$ISA/present.vdex" ] && echo 1 || echo 0)"
check "nomount skipped non-existent /product target" 0 "$(find "$MOD_NOMNT" -name 'nonexistent.*' | wc -l | tr -d ' ')"
GUARD_HYB_N="$(stage_system_aot_overlay "$MOD_NOMNT" "$ISA" "hybrid_mount")"
check "the same map in hybrid_mount also stages the non-existent target (6)" 6 "$GUARD_HYB_N"
rm -f "$SYSROOT/data/evil."* "$SYSROOT/system/system_ext/framework/oat/$ISA/bad."*

# .old archive recovery during stage_system_aot_overlay
MOD_OLD="$WORK/mod_old_ovl"
mkdir -p "$MOD_OLD/cache/$ISA.old"
cp "$MOD_OVL/cache/$ISA"/* "$MOD_OVL/cache/$ISA/$AOT_CACHE_MANIFEST" "$MOD_OVL/cache/$ISA/$AOT_SYS_MAP" "$MOD_OLD/cache/$ISA.old/"
OLD_N="$(stage_system_aot_overlay "$MOD_OLD" "$ISA" "hybrid_mount")"
check "stage_system_aot_overlay recovers .old archive and stages all 5 files" 5 "$OLD_N"
check "stage_system_aot_overlay moved .old into canonical cache dir" 1 "$([ -s "$MOD_OLD/cache/$ISA/$AOT_CACHE_MANIFEST" ] && [ ! -d "$MOD_OLD/cache/$ISA.old" ] && echo 1 || echo 0)"

# ── 19. purge_legacy_dalvik_cache + manifest traversal guards ────────────────
rm -f "$DC"/*
printf 'x' > "$DC/system@framework@services.jar@classes.dex"
printf 'x' > "$DC/system_ext@framework@miui-services.jar@classes.vdex"
printf 'x' > "$DC/apex@com.android.wifi@javalib@service-wifi.jar@classes.dex"
printf 'x' > "$DC/system@priv-app@GoogleServicesFramework@GoogleServicesFramework.apk@classes.dex"
printf 'x' > "$DC/custom@extra@classes.dex"
printf 'keep' > "$WORK/outside.sentinel"
printf 'keep' > "$DC/.dotfile"
MOD_PURGE="$WORK/mod_purge"
mkdir -p "$MOD_PURGE/cache/$ISA"
printf '%s\n' \
    "custom@extra@classes.dex" \
    "../../outside.sentinel" \
    ".dotfile" > "$MOD_PURGE/cache/$ISA/$AOT_CACHE_MANIFEST"
purge_legacy_dalvik_cache "$MOD_PURGE/cache" "$ISA"
check "purge_legacy_dalvik_cache removed framework & APEX artifacts" 0 "$([ -e "$DC/system@framework@services.jar@classes.dex" ] || [ -e "$DC/system_ext@framework@miui-services.jar@classes.vdex" ] || [ -e "$DC/apex@com.android.wifi@javalib@service-wifi.jar@classes.dex" ] && echo 1 || echo 0)"
check "purge_legacy_dalvik_cache removed extra manifest entry" 0 "$([ -e "$DC/custom@extra@classes.dex" ] && echo 1 || echo 0)"
check "purge_legacy_dalvik_cache preserved GoogleServicesFramework artifact" 1 "$([ -f "$DC/system@priv-app@GoogleServicesFramework@GoogleServicesFramework.apk@classes.dex" ] && echo 1 || echo 0)"
check "purge_legacy_dalvik_cache ignored traversal & dotfile manifest entries" 1 "$([ -f "$WORK/outside.sentinel" ] && [ -f "$DC/.dotfile" ] && echo 1 || echo 0)"

# restore_aot_cache and forget_aot_cache ignore */* and .* manifest entries too
MOD_TRAV="$WORK/mod_trav"
mkdir -p "$MOD_TRAV/cache/$ISA"
printf 'evil' > "$MOD_TRAV/cache/$ISA/.dotfile"
printf '%s\n' "../../outside.sentinel" ".dotfile" > "$MOD_TRAV/cache/$ISA/$AOT_CACHE_MANIFEST"
check "restore_aot_cache ignores traversal & dotfile manifest entries" 0 "$(restore_aot_cache "$MOD_TRAV/cache" "$ISA" force)"
check "outside sentinel untouched by restore" "keep" "$(cat "$WORK/outside.sentinel")"
check "dotfile untouched by restore" "keep" "$(cat "$DC/.dotfile")"
forget_aot_cache "$MOD_TRAV/cache" "$ISA"
check "outside sentinel untouched by forget" "keep" "$(cat "$WORK/outside.sentinel")"
check "dotfile untouched by forget" "keep" "$(cat "$DC/.dotfile")"
rm -f "$DC/.dotfile" "$WORK/outside.sentinel"

# ── 20. SYSTEMSERVERCLASSPATH alias alignment ────────────────────────────────
# Caller passes /system/system_ext/framework/miui-services.jar while
# SYSTEMSERVERCLASSPATH holds the canonical /system_ext/framework/miui-services.jar.
: > "$DEX2OAT_ARGS_LOG"
MOD_ALIAS="$WORK/mod_alias"
mkdir -p "$MOD_ALIAS"
compile_aot_cache "$STAGED_SVC" "/system/framework/services.jar" "$STAGED_MIUI" "/system/system_ext/framework/miui-services.jar" "$MOD_ALIAS/cache" "archive-only"
check "alias-aligned compile succeeds" 0 "$?"
check "miui-services compiled with canonical SYSTEMSERVERCLASSPATH --dex-location" 1 "$(d2o_lines /system_ext/framework/miui-services.jar | wc -l | tr -d ' ')"
check "archive uses canonical system_ext@... filename" 1 "$([ -s "$MOD_ALIAS/cache/$ISA/system_ext@framework@miui-services.jar@classes.dex" ] && echo 1 || echo 0)"
check "archive does not use non-canonical system@system_ext@... filename" 0 "$([ -e "$MOD_ALIAS/cache/$ISA/system@system_ext@framework@miui-services.jar@classes.dex" ] && echo 1 || echo 0)"

export SYSTEMSERVERCLASSPATH="$OLD_SSCP2"
export STANDALONE_SYSTEMSERVER_JARS="$OLD_STAND2"
unset SYSTEM_OAT_ROOT_PREFIX

echo
if [ "$FAILURES" -eq 0 ]; then
    echo "AOT cache survival tests PASSED"
    exit 0
fi
echo "AOT cache survival tests FAILED ($FAILURES)"
exit 1
