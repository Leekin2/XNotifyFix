#!/usr/bin/env bash
# ==============================================================================
# HyperOS FCM Surgical Fix - Portable Flashable Module Builder
# Builds self-contained, lightweight on-device patching zip locally or in CI.
# ==============================================================================
set -eo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$DIR"

# Portable version-sort helper (falls back to plain sort on BSD/macOS if -V unsupported)
sort_versions() {
    if printf '1\n2\n' | sort -V >/dev/null 2>&1; then
        sort -V
    else
        sort
    fi
}

# Atomic verified download (fails on HTTP 4xx/5xx; never caches corrupt HTML)
download_jar() {
    local url="$1"
    local dst="$2"
    local tmp="${dst}.tmp.$$"
    rm -f "$tmp"
    curl -fsSL "$url" -o "$tmp"
    if [ ! -s "$tmp" ]; then
        rm -f "$tmp"
        echo "[!] ERROR: Downloaded file is empty: $url" >&2
        exit 1
    fi
    mv -f "$tmp" "$dst"
}

echo "================================================="
echo " Building HyperOS FCM On-The-Fly KernelSU Module "
echo "================================================="

# 1. Resolve Android SDK Tools
ANDROID_SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"

if [ ! -d "$ANDROID_SDK" ]; then
    echo "[!] ERROR: Android SDK directory not found at $ANDROID_SDK"
    echo "    Please set ANDROID_HOME or ANDROID_SDK_ROOT environment variable."
    exit 1
fi

D8_BIN=$( { find "$ANDROID_SDK/build-tools" \( -name d8 -o -name d8.bat \) -type f 2>/dev/null || true; } | sort_versions | tail -n 1)
ANDROID_JAR=$( { find "$ANDROID_SDK/platforms" -name android.jar -type f 2>/dev/null || true; } | sort_versions | tail -n 1)

if [ -z "$D8_BIN" ] || [ ! -f "$D8_BIN" ]; then
    echo "[!] ERROR: d8 tool not found in $ANDROID_SDK/build-tools"
    exit 1
fi

if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
    echo "[!] ERROR: android.jar not found in $ANDROID_SDK/platforms"
    exit 1
fi

echo "[*] Android SDK: $ANDROID_SDK"
echo "[*] Using D8: $D8_BIN"
echo "[*] Using Platform: $ANDROID_JAR"

# 2. Resolve Library Dependencies (smali-dexlib2 & guava)
DEPS_DIR="$DIR/.deps"
mkdir -p "$DEPS_DIR"

DEXLIB2_VER="3.0.9"
GUAVA_VER="33.4.0-jre"

# Check if SDK has smali jars, otherwise fetch from Maven Central
DEXLIB2_JAR=""
UTIL_JAR=""
GUAVA_JAR=""
if [ -d "$ANDROID_SDK/cmdline-tools" ]; then
    DEXLIB2_JAR=$( { find "$ANDROID_SDK/cmdline-tools" -name "smali-dexlib2-*.jar" -type f 2>/dev/null || true; } | head -n 1)
    UTIL_JAR=$( { find "$ANDROID_SDK/cmdline-tools" -name "smali-util-*.jar" -type f 2>/dev/null || true; } | head -n 1)
    GUAVA_JAR=$( { find "$ANDROID_SDK/cmdline-tools" -name "guava-*.jar" -type f 2>/dev/null || true; } | head -n 1)
fi

if [ -z "$DEXLIB2_JAR" ]; then
    DEXLIB2_JAR="$DEPS_DIR/smali-dexlib2-$DEXLIB2_VER.jar"
    if [ ! -f "$DEXLIB2_JAR" ]; then
        echo "[*] Downloading smali-dexlib2-$DEXLIB2_VER.jar from Google Maven..."
        download_jar "https://dl.google.com/dl/android/maven2/com/android/tools/smali/smali-dexlib2/$DEXLIB2_VER/smali-dexlib2-$DEXLIB2_VER.jar" "$DEXLIB2_JAR"
    fi
fi

if [ -z "$UTIL_JAR" ]; then
    UTIL_JAR="$DEPS_DIR/smali-util-$DEXLIB2_VER.jar"
    if [ ! -f "$UTIL_JAR" ]; then
        echo "[*] Downloading smali-util-$DEXLIB2_VER.jar from Google Maven..."
        download_jar "https://dl.google.com/dl/android/maven2/com/android/tools/smali/smali-util/$DEXLIB2_VER/smali-util-$DEXLIB2_VER.jar" "$UTIL_JAR"
    fi
fi

if [ -z "$GUAVA_JAR" ]; then
    GUAVA_JAR="$DEPS_DIR/guava-$GUAVA_VER.jar"
    if [ ! -f "$GUAVA_JAR" ]; then
        echo "[*] Downloading guava-$GUAVA_VER.jar from Maven Central..."
        download_jar "https://repo1.maven.org/maven2/com/google/guava/guava/$GUAVA_VER/guava-$GUAVA_VER.jar" "$GUAVA_JAR"
    fi
fi

CP_SEP=":"
case "$(uname -s 2>/dev/null || echo Linux)" in
    MINGW*|MSYS*|CYGWIN*) CP_SEP=";" ;;
esac
CP="${DEXLIB2_JAR}${CP_SEP}${UTIL_JAR}${CP_SEP}${GUAVA_JAR}"

BUILD_TMP="$(mktemp -d "${TMPDIR:-/tmp}/fcm_patcher_build.XXXXXX")"
mkdir -p "$DIR/module/tools"
mkdir -p "$DIR/out"

cleanup() {
    rm -rf "$BUILD_TMP"
}
trap cleanup EXIT

# 3. Compile Java Patcher Sources Recursively
echo "[1/4] Compiling Java bytecode patcher sources & FcmWakeFilter..."
find "$DIR/src" -name "*.java" > "$BUILD_TMP/sources.txt"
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

javac "${JAVAC_FLAGS[@]}" -cp "${CP}${CP_SEP}${ANDROID_JAR}" @"$BUILD_TMP/sources.txt" -d "$BUILD_TMP"

# 4. Dex with Android SDK d8
echo "[2/4] Dexing patcher engine & libraries into patcher.jar (d8)..."
CLASSES=()
while IFS= read -r _cls; do
    [ -n "$_cls" ] && CLASSES+=("$_cls")
done < <(find "$BUILD_TMP" -name "*.class" | sort)
"$D8_BIN" --min-api 26 --lib "$ANDROID_JAR" \
    "${CLASSES[@]}" \
    "$DEXLIB2_JAR" \
    "$UTIL_JAR" \
    "$GUAVA_JAR" \
    --output "$DIR/module/tools/patcher.jar"

PATCHER_SIZE=$(ls -lh "$DIR/module/tools/patcher.jar" | awk '{print $5}')
echo "  -> Compiled module/tools/patcher.jar ($PATCHER_SIZE)"

# 5. Normalize LF Line Endings on Module Scripts & Set Execution Permissions
for _sf in \
    "$DIR/module/customize.sh" \
    "$DIR/module/post-fs-data.sh" \
    "$DIR/module/service.sh" \
    "$DIR/module/uninstall.sh" \
    "$DIR/module/restore-on-boot.sh" \
    "$DIR/module/common.sh" \
    "$DIR/module/repatch.sh" \
    "$DIR/module/action.sh" \
    "$DIR/module/tools/patcher" \
    "$DIR/module/webroot/cgi-bin/exec" \
    "$DIR/module/module.prop"; do
    if [ -f "$_sf" ] && grep -q $'\r' "$_sf" 2>/dev/null; then
        echo "  -> Normalizing CRLF -> LF on ${_sf#$DIR/}"
        tr -d '\r' < "$_sf" > "${_sf}.lf.$$" && mv -f "${_sf}.lf.$$" "$_sf"
    fi
done

chmod +x "$DIR/module/customize.sh" 2>/dev/null || true
chmod +x "$DIR/module/post-fs-data.sh" 2>/dev/null || true
chmod +x "$DIR/module/service.sh" 2>/dev/null || true
chmod +x "$DIR/module/uninstall.sh" 2>/dev/null || true
chmod +x "$DIR/module/restore-on-boot.sh" 2>/dev/null || true
chmod +x "$DIR/module/common.sh" 2>/dev/null || true
chmod +x "$DIR/module/repatch.sh" 2>/dev/null || true
chmod +x "$DIR/module/action.sh" 2>/dev/null || true
chmod +x "$DIR/module/tools/patcher" 2>/dev/null || true
chmod +x "$DIR/module/webroot/cgi-bin/exec" 2>/dev/null || true

# 6. Package Flashable Module ZIP into out/
OUT_DIR="$DIR/out"
MODULE_VER=$(grep "^version=" "$DIR/module/module.prop" | cut -d= -f2 | tr -d '\r')
[ -z "$MODULE_VER" ] && MODULE_VER="dev"
ZIP_NAME="XNotifyFix-${MODULE_VER}.zip"
FINAL_ZIP="$OUT_DIR/$ZIP_NAME"
rm -f "$FINAL_ZIP" "$OUT_DIR/${ZIP_NAME}.sha256"

echo "[3/4] Packaging flashable KernelSU/Magisk module zip into out/$ZIP_NAME..."
cd "$DIR/module"
zip -r9 "$FINAL_ZIP" . \
    -x "*.DS_Store" "*__MACOSX*" "*.tmp" "*.tmp.*" "*.bak" "*.log" \
       "stock_settings.conf" "patch_report.json" "cache/*" "framework/*"
cd "$DIR"

ZIP_SIZE=$(ls -lh "$FINAL_ZIP" | awk '{print $5}')
echo "  -> Created: $FINAL_ZIP ($ZIP_SIZE)"

# 6b. Verify packaged ZIP integrity, Unix 0755 permissions, LF endings, and no stray artifacts
if command -v python3 >/dev/null 2>&1; then
    python3 - "$FINAL_ZIP" <<'PY'
import sys, zipfile
zp = sys.argv[1]
exec_scripts = {
    "customize.sh", "post-fs-data.sh", "service.sh", "uninstall.sh",
    "restore-on-boot.sh", "common.sh", "repatch.sh", "action.sh",
    "tools/patcher", "webroot/cgi-bin/exec",
}
lf_files = exec_scripts | {"module.prop"}
forbidden = {"stock_settings.conf", "patch_report.json"}
errs = []
with zipfile.ZipFile(zp, "r") as zf:
    bad_crc = zf.testzip()
    if bad_crc is not None:
        errs.append(f"CRC check failed on {bad_crc}")
    names = set()
    for info in zf.infolist():
        name = info.filename
        if name.endswith("/"):
            continue
        names.add(name)
        base = name.rsplit("/", 1)[-1]
        if base in forbidden or base.endswith((".tmp", ".bak", ".log")):
            errs.append(f"Stray artifact packaged: {name}")
        if name in exec_scripts:
            mode = (info.external_attr >> 16) & 0o777
            if info.create_system != 3 or (mode & 0o111) != 0o111:
                errs.append(f"Missing Unix +x on {name} (create_system={info.create_system}, mode={oct(mode)})")
        if name in lf_files:
            if b"\r\n" in zf.read(name):
                errs.append(f"CRLF detected in packaged {name}")
    missing = sorted(exec_scripts - names)
    if missing:
        errs.append(f"Missing required scripts in ZIP: {missing}")
if errs:
    for e in errs:
        print(f"[!] ZIP VERIFY FAILED: {e}", file=sys.stderr)
    sys.exit(1)
print(f"  -> Verified ZIP integrity, Unix 0755 permissions & LF endings ({len(names)} files)")
PY
fi

# 7. Generate SHA256 Checksum & Sidecar File
if command -v sha256sum >/dev/null 2>&1; then
    (cd "$OUT_DIR" && sha256sum "$ZIP_NAME" > "${ZIP_NAME}.sha256")
    echo "  -> SHA256: $(awk '{print $1}' "$OUT_DIR/${ZIP_NAME}.sha256")"
    echo "  -> Checksum file: $OUT_DIR/${ZIP_NAME}.sha256"
fi

echo "================================================="
echo " BUILD SUCCESSFUL!"
echo " Flashable Zip: $FINAL_ZIP ($ZIP_SIZE)"
echo " Flash on device via KernelSU Manager, APatch, or Magisk."
echo "================================================="
