#!/usr/bin/env bash
# ==============================================================================
# HyperOS FCM Surgical Fix - Portable Flashable Module Builder
# Builds self-contained, lightweight on-device patching zip locally or in CI.
# Supported hosts: Linux, macOS, Windows (MSYS2 / Git Bash / Cygwin).
# ==============================================================================
set -eo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$DIR"

# Callers such as tests/run_ci_tests.sh may export MSYS path-conversion
# overrides; this script converts every path handed to native Windows tools
# explicitly (see to_native), so drop the overrides to keep behaviour uniform.
unset MSYS_NO_PATHCONV MSYS2_ARG_CONV_EXCL 2>/dev/null || true

IS_WINDOWS=0
CP_SEP=":"
case "$(uname -s 2>/dev/null || echo Linux)" in
    MINGW*|MSYS*|CYGWIN*) IS_WINDOWS=1; CP_SEP=";" ;;
esac

# Convert a POSIX path into a form native (Windows) JDK/SDK tools understand.
# No-op on Linux/macOS or when cygpath is unavailable.
to_native() {
    if [ "$IS_WINDOWS" = "1" ] && command -v cygpath >/dev/null 2>&1; then
        cygpath -m "$1"
    else
        printf '%s\n' "$1"
    fi
}

# Portable version-sort helper (falls back to plain sort on BSD/macOS if -V unsupported)
sort_versions() {
    if printf '1\n2\n' | sort -V >/dev/null 2>&1; then
        sort -V
    else
        sort
    fi
}

# Portable SHA-256 (GNU coreutils, macOS/BSD shasum, or openssl).
sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum -- "$1" | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 -- "$1" | awk '{print $1}'
    elif command -v openssl >/dev/null 2>&1; then
        openssl dgst -sha256 -r "$1" | awk '{print $1}'
    else
        return 1
    fi
}

# True if the file starts with the ZIP local-header magic "PK\x03\x04".
is_zip_file() {
    [ -s "$1" ] || return 1
    local magic
    magic=$(head -c 4 -- "$1" 2>/dev/null | od -An -tx1 2>/dev/null | tr -d ' \n') || return 1
    [ "$magic" = "504b0304" ]
}

# Verify a dependency JAR: ZIP magic + (if a hashing tool exists) pinned SHA-256.
verify_jar() {
    local file="$1" want="$2" got
    is_zip_file "$file" || return 1
    if [ -n "$want" ]; then
        if got=$(sha256_of "$file"); then
            [ "$got" = "$want" ] || return 1
        else
            echo "[!] WARNING: no SHA-256 tool found; skipping hash check of ${file##*/}" >&2
        fi
    fi
    return 0
}

# Atomic verified download (fails on HTTP 4xx/5xx; never caches corrupt HTML or
# truncated/tampered archives). The temp file is always removed on failure.
download_jar() {
    local url="$1" dst="$2" want="$3"
    local tmp="${dst}.tmp.$$"
    rm -f "$tmp"
    if ! curl -fsSL --proto '=https' --tlsv1.2 --retry 3 --connect-timeout 20 --max-time 300 \
            -o "$tmp" -- "$url"; then
        rm -f "$tmp"
        echo "[!] ERROR: Download failed: $url" >&2
        exit 1
    fi
    if ! verify_jar "$tmp" "$want"; then
        rm -f "$tmp"
        echo "[!] ERROR: Downloaded file is empty, not a JAR, or fails SHA-256 pin: $url" >&2
        exit 1
    fi
    mv -f "$tmp" "$dst"
}

# Resolve a pinned dependency inside .deps/: reuse a valid cached copy,
# otherwise (re)download and verify it.
ensure_dep() {
    local url="$1" dst="$2" want="$3"
    if [ -f "$dst" ] && ! verify_jar "$dst" "$want"; then
        echo "[!] Cached ${dst##*/} is corrupt or does not match its SHA-256 pin; re-downloading" >&2
        rm -f "$dst"
    fi
    if [ ! -f "$dst" ]; then
        echo "[*] Downloading ${dst##*/}..."
        download_jar "$url" "$dst" "$want"
    fi
}

echo "================================================="
echo " Building HyperOS FCM On-The-Fly KernelSU Module "
echo "================================================="

for _tool in javac zip curl; do
    if ! command -v "$_tool" >/dev/null 2>&1; then
        echo "[!] ERROR: required tool '$_tool' not found in PATH" >&2
        exit 1
    fi
done

# 1. Resolve Android SDK Tools
ANDROID_SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
if [ "$IS_WINDOWS" = "1" ] && command -v cygpath >/dev/null 2>&1; then
    # ANDROID_HOME is usually a native C:\... path on Windows; find needs POSIX.
    ANDROID_SDK="$(cygpath -u "$ANDROID_SDK")"
fi

if [ ! -d "$ANDROID_SDK" ]; then
    echo "[!] ERROR: Android SDK directory not found at $ANDROID_SDK"
    echo "    Please set ANDROID_HOME or ANDROID_SDK_ROOT environment variable."
    exit 1
fi

D8_BIN=$( { find "$ANDROID_SDK/build-tools" \( -name d8 -o -name d8.bat \) -type f 2>/dev/null || true; } | sort_versions | tail -n 1)
if [ -z "$D8_BIN" ] || [ ! -f "$D8_BIN" ]; then
    # Fall back to a d8 on PATH (e.g. CI images that only expose build-tools via PATH).
    D8_BIN="$(command -v d8 2>/dev/null || command -v d8.bat 2>/dev/null || true)"
fi
ANDROID_JAR=$( { find "$ANDROID_SDK/platforms" -name android.jar -type f 2>/dev/null || true; } | sort_versions | tail -n 1)

if [ -z "$D8_BIN" ] || [ ! -f "$D8_BIN" ]; then
    echo "[!] ERROR: d8 tool not found in $ANDROID_SDK/build-tools or PATH"
    exit 1
fi

if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
    echo "[!] ERROR: android.jar not found in $ANDROID_SDK/platforms"
    exit 1
fi

echo "[*] Android SDK: $ANDROID_SDK"
echo "[*] Using D8: $D8_BIN"
echo "[*] Using Platform: $ANDROID_JAR"

# 2. Resolve Library Dependencies (smali-dexlib2, smali-util & guava)
# All three are pinned to exact versions + SHA-256 so the produced patcher.jar
# is reproducible. The SDK cmdline-tools copies are only used as a complete,
# version-matched set (never a random guava-*.jar mixed with Maven jars).
DEPS_DIR="$DIR/.deps"
mkdir -p "$DEPS_DIR"

DEXLIB2_VER="3.0.9"
GUAVA_VER="33.4.0-jre"
DEXLIB2_SHA256="8b547506f62f91d74b70f4beb4989b99e1ff61fc50b2525e9796ca35f0a351dc"
UTIL_SHA256="4673762894ba4156081fc5c642f74d6e78aef8b1a9c7702d691e3171d8cc1153"
GUAVA_SHA256="b918c98a7e44dbe94ebd9fe3e40cddaadb5a93e6a78eb6008b42df237241e538"

DEXLIB2_JAR=""
UTIL_JAR=""
GUAVA_JAR=""
if [ -d "$ANDROID_SDK/cmdline-tools" ]; then
    _sdk_dexlib2=$( { find "$ANDROID_SDK/cmdline-tools" -name "smali-dexlib2-${DEXLIB2_VER}.jar" -type f 2>/dev/null || true; } | sort_versions | tail -n 1)
    _sdk_util=$( { find "$ANDROID_SDK/cmdline-tools" -name "smali-util-${DEXLIB2_VER}.jar" -type f 2>/dev/null || true; } | sort_versions | tail -n 1)
    _sdk_guava=$( { find "$ANDROID_SDK/cmdline-tools" -name "guava-${GUAVA_VER}.jar" -type f 2>/dev/null || true; } | sort_versions | tail -n 1)
    if [ -n "$_sdk_dexlib2" ] && [ -n "$_sdk_util" ] && [ -n "$_sdk_guava" ] \
        && is_zip_file "$_sdk_dexlib2" && is_zip_file "$_sdk_util" && is_zip_file "$_sdk_guava"; then
        DEXLIB2_JAR="$_sdk_dexlib2"
        UTIL_JAR="$_sdk_util"
        GUAVA_JAR="$_sdk_guava"
        echo "[*] Using version-matched smali/guava jars from SDK cmdline-tools"
    fi
fi

if [ -z "$DEXLIB2_JAR" ]; then
    DEXLIB2_JAR="$DEPS_DIR/smali-dexlib2-$DEXLIB2_VER.jar"
    UTIL_JAR="$DEPS_DIR/smali-util-$DEXLIB2_VER.jar"
    GUAVA_JAR="$DEPS_DIR/guava-$GUAVA_VER.jar"
    ensure_dep "https://dl.google.com/dl/android/maven2/com/android/tools/smali/smali-dexlib2/$DEXLIB2_VER/smali-dexlib2-$DEXLIB2_VER.jar" "$DEXLIB2_JAR" "$DEXLIB2_SHA256"
    ensure_dep "https://dl.google.com/dl/android/maven2/com/android/tools/smali/smali-util/$DEXLIB2_VER/smali-util-$DEXLIB2_VER.jar" "$UTIL_JAR" "$UTIL_SHA256"
    ensure_dep "https://repo1.maven.org/maven2/com/google/guava/guava/$GUAVA_VER/guava-$GUAVA_VER.jar" "$GUAVA_JAR" "$GUAVA_SHA256"
fi

BUILD_TMP="$(mktemp -d "${TMPDIR:-/tmp}/fcm_patcher_build.XXXXXX")"
mkdir -p "$DIR/module/tools"
mkdir -p "$DIR/out"

cleanup() {
    rm -rf "$BUILD_TMP"
}
trap cleanup EXIT

N_DEXLIB2_JAR="$(to_native "$DEXLIB2_JAR")"
N_UTIL_JAR="$(to_native "$UTIL_JAR")"
N_GUAVA_JAR="$(to_native "$GUAVA_JAR")"
N_ANDROID_JAR="$(to_native "$ANDROID_JAR")"
N_BUILD_TMP="$(to_native "$BUILD_TMP")"
CP="${N_DEXLIB2_JAR}${CP_SEP}${N_UTIL_JAR}${CP_SEP}${N_GUAVA_JAR}"

# 3. Compile Java Patcher Sources Recursively
echo "[1/4] Compiling Java bytecode patcher sources & FcmWakeFilter..."
# Relative paths (we are cd'ed into $DIR) avoid POSIX /c/... paths that a native
# javac.exe cannot resolve; every argfile entry is double-quoted so directories
# containing spaces survive javac's argfile tokenizer.
: > "$BUILD_TMP/sources.txt"
_src_count=0
while IFS= read -r _src; do
    [ -n "$_src" ] || continue
    case "$_src" in
        *'"'*|*'\'*) echo "[!] ERROR: unsupported character in source path: $_src" >&2; exit 1 ;;
    esac
    printf '"%s"\n' "$_src" >> "$BUILD_TMP/sources.txt"
    _src_count=$((_src_count + 1))
done < <(find src -name "*.java" -type f | LC_ALL=C sort)
if [ "$_src_count" -eq 0 ]; then
    echo "[!] ERROR: no Java sources found under $DIR/src" >&2
    exit 1
fi

JAVAC_FLAGS=()
if javac --help 2>&1 | grep -q -- "--release"; then
    if javac --release 8 -version &>/dev/null; then
        JAVAC_FLAGS=("--release" "8" "-Xlint:-options")
    elif javac --release 11 -version &>/dev/null; then
        JAVAC_FLAGS=("--release" "11")
    elif javac --release 17 -version &>/dev/null; then
        JAVAC_FLAGS=("--release" "17")
    fi
fi
if [ ${#JAVAC_FLAGS[@]} -eq 0 ]; then
    if javac -source 8 -target 8 -version &>/dev/null; then
        JAVAC_FLAGS=("-source" "8" "-target" "8" "-Xlint:-options")
    fi
fi

mkdir -p "$BUILD_TMP/classes"
javac "${JAVAC_FLAGS[@]}" -encoding UTF-8 -cp "${CP}${CP_SEP}${N_ANDROID_JAR}" \
    @"${N_BUILD_TMP}/sources.txt" -d "${N_BUILD_TMP}/classes"

# 4. Dex with Android SDK d8
echo "[2/4] Dexing patcher engine & libraries into patcher.jar (d8)..."
# Bundle the compiled classes into one JAR so d8 receives a handful of
# arguments (d8.bat runs through cmd.exe, which caps command lines at 8191 chars).
(cd "$BUILD_TMP/classes" && find . -name "*.class" -type f | LC_ALL=C sort | sed 's|^\./||' | zip -q -X -@ "$BUILD_TMP/classes.jar")
if ! is_zip_file "$BUILD_TMP/classes.jar"; then
    echo "[!] ERROR: failed to bundle compiled classes" >&2
    exit 1
fi
PATCHER_OUT="$BUILD_TMP/patcher.jar"
"$D8_BIN" --min-api 26 --lib "$N_ANDROID_JAR" \
    "${N_BUILD_TMP}/classes.jar" \
    "$N_DEXLIB2_JAR" \
    "$N_UTIL_JAR" \
    "$N_GUAVA_JAR" \
    --output "$(to_native "$PATCHER_OUT")"
if ! is_zip_file "$PATCHER_OUT"; then
    echo "[!] ERROR: d8 did not produce a valid patcher.jar" >&2
    exit 1
fi
mv -f "$PATCHER_OUT" "$DIR/module/tools/patcher.jar"

PATCHER_SIZE=$(ls -lh "$DIR/module/tools/patcher.jar" | awk '{print $5}')
echo "  -> Compiled module/tools/patcher.jar ($PATCHER_SIZE)"

# 5. Normalize LF Line Endings on Module Text Files & Set Execution Permissions
EXEC_SCRIPTS=(
    "module/customize.sh"
    "module/post-fs-data.sh"
    "module/service.sh"
    "module/uninstall.sh"
    "module/restore-on-boot.sh"
    "module/common.sh"
    "module/repatch.sh"
    "module/action.sh"
    "module/tools/patcher"
    "module/webroot/cgi-bin/exec"
)
LF_FILES=("${EXEC_SCRIPTS[@]}" "module/module.prop")
while IFS= read -r _wf; do
    [ -n "$_wf" ] && LF_FILES+=("$_wf")
done < <(find module/webroot -type f \( -name "*.js" -o -name "*.css" -o -name "*.html" -o -name "*.json" \) | LC_ALL=C sort)

for _sf in "${LF_FILES[@]}"; do
    if [ -f "$_sf" ] && grep -q $'\r' "$_sf" 2>/dev/null; then
        echo "  -> Normalizing CRLF -> LF on $_sf"
        _lf_tmp="${_sf}.lf.$$"
        if ! tr -d '\r' < "$_sf" > "$_lf_tmp"; then
            rm -f "$_lf_tmp"
            echo "[!] ERROR: failed to normalize line endings of $_sf" >&2
            exit 1
        fi
        if ! mv -f "$_lf_tmp" "$_sf"; then
            rm -f "$_lf_tmp"
            echo "[!] ERROR: failed to replace $_sf" >&2
            exit 1
        fi
    fi
done

for _sf in "${EXEC_SCRIPTS[@]}"; do
    if [ ! -f "$_sf" ]; then
        echo "[!] ERROR: required module script missing: $_sf" >&2
        exit 1
    fi
    # Explicit 0755 (not +x) so restrictive umasks (0027/0077) still yield a
    # world-executable script; failures are fatal instead of being swallowed.
    chmod 0755 "$_sf"
done

# 6. Package Flashable Module ZIP into out/
OUT_DIR="$DIR/out"
MODULE_VER=$(grep -m1 "^version=" "$DIR/module/module.prop" 2>/dev/null | cut -d= -f2- | tr -d '\r' || true)
[ -z "$MODULE_VER" ] && MODULE_VER="dev"
case "$MODULE_VER" in
    *[!A-Za-z0-9._+-]*) echo "[!] ERROR: unsafe module version string: $MODULE_VER" >&2; exit 1 ;;
esac
ZIP_NAME="XNotifyFix-${MODULE_VER}.zip"
FINAL_ZIP="$OUT_DIR/$ZIP_NAME"
rm -f "$FINAL_ZIP" "$OUT_DIR/${ZIP_NAME}.sha256"

echo "[3/4] Packaging flashable KernelSU/Magisk module zip into out/$ZIP_NAME..."
cd "$DIR/module"
zip -r9 "$FINAL_ZIP" . \
    -x "*.DS_Store" "*__MACOSX*" "*.tmp" "*.tmp.*" "*.lf.*" "*.bak" "*.log" "*.orig" "*.swp" "*~" \
       "stock_settings.conf" "patch_report.json" "cache/*" "framework/*" "stock/*"
cd "$DIR"

ZIP_SIZE=$(ls -lh "$FINAL_ZIP" | awk '{print $5}')
echo "  -> Created: $FINAL_ZIP ($ZIP_SIZE)"

# 6b. Verify packaged ZIP integrity, Unix 0755 permissions, LF endings, and no stray artifacts
PYTHON_BIN=""
for _py in python3 python; do
    if command -v "$_py" >/dev/null 2>&1 && "$_py" -c 'import sys; sys.exit(0 if sys.version_info >= (3, 6) else 1)' >/dev/null 2>&1; then
        PYTHON_BIN="$_py"
        break
    fi
done

if [ -n "$PYTHON_BIN" ]; then
    "$PYTHON_BIN" - "$(to_native "$FINAL_ZIP")" <<'PY'
import sys, zipfile
zp = sys.argv[1]
exec_scripts = {
    "customize.sh", "post-fs-data.sh", "service.sh", "uninstall.sh",
    "restore-on-boot.sh", "common.sh", "repatch.sh", "action.sh",
    "tools/patcher", "webroot/cgi-bin/exec",
}
required = exec_scripts | {"module.prop", "tools/patcher.jar"}
text_exts = (".sh", ".prop", ".js", ".css", ".html", ".json", ".conf", ".txt", ".md")
forbidden_names = {"stock_settings.conf", "patch_report.json", ".DS_Store"}
forbidden_suffixes = (".tmp", ".bak", ".log", ".orig", ".swp", "~")
forbidden_infixes = (".tmp.", ".lf.")
forbidden_prefixes = ("cache/", "framework/", "stock/", "__MACOSX/")
errs = []
with zipfile.ZipFile(zp, "r") as zf:
    bad_crc = zf.testzip()
    if bad_crc is not None:
        errs.append(f"CRC check failed on {bad_crc}")
    names = set()
    for info in zf.infolist():
        name = info.filename
        if name.endswith("/"):
            if name.startswith(forbidden_prefixes):
                errs.append(f"Stray directory packaged: {name}")
            continue
        names.add(name)
        base = name.rsplit("/", 1)[-1]
        if (base in forbidden_names or base.endswith(forbidden_suffixes)
                or any(i in base for i in forbidden_infixes)
                or name.startswith(forbidden_prefixes) or "/__MACOSX/" in name):
            errs.append(f"Stray artifact packaged: {name}")
        if name in exec_scripts:
            mode = (info.external_attr >> 16) & 0o777
            if info.create_system != 3 or (mode & 0o755) != 0o755:
                errs.append(f"Missing Unix 0755 on {name} (create_system={info.create_system}, mode={oct(mode)})")
        if name in exec_scripts or name.endswith(text_exts):
            data = zf.read(name)
            if b"\r" in data:
                errs.append(f"CR/CRLF detected in packaged {name}")
            if name in exec_scripts and data and not data.endswith(b"\n"):
                errs.append(f"Missing trailing LF in packaged {name}")
    missing = sorted(required - names)
    if missing:
        errs.append(f"Missing required files in ZIP: {missing}")
    if "tools/patcher.jar" in names:
        jar = zf.read("tools/patcher.jar")
        if len(jar) < 4 or jar[:4] != b"PK\x03\x04":
            errs.append("tools/patcher.jar is not a valid JAR")
if errs:
    for e in errs:
        print(f"[!] ZIP VERIFY FAILED: {e}", file=sys.stderr)
    sys.exit(1)
print(f"  -> Verified ZIP integrity, Unix 0755 permissions & LF endings ({len(names)} files)")
PY
else
    if [ -n "${CI:-}" ] && [ "${CI}" != "false" ]; then
        echo "[!] ERROR: python3/python not found; cannot verify the packaged ZIP in CI" >&2
        exit 1
    fi
    echo "[!] WARNING: python3/python not found; skipping packaged ZIP verification (permissions, LF, stray files)" >&2
fi

# 7. Generate SHA256 Checksum & Sidecar File
if ZIP_SHA=$(sha256_of "$FINAL_ZIP"); then
    printf '%s  %s\n' "$ZIP_SHA" "$ZIP_NAME" > "$OUT_DIR/${ZIP_NAME}.sha256"
    echo "  -> SHA256: $ZIP_SHA"
    echo "  -> Checksum file: $OUT_DIR/${ZIP_NAME}.sha256"
else
    echo "[!] WARNING: no SHA-256 tool (sha256sum/shasum/openssl) found; checksum sidecar not generated" >&2
fi

echo "================================================="
echo " BUILD SUCCESSFUL!"
echo " Flashable Zip: $FINAL_ZIP ($ZIP_SIZE)"
echo " Flash on device via KernelSU Manager, APatch, or Magisk."
echo "================================================="
