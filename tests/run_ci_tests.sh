#!/usr/bin/env bash
# ==============================================================================
# Automated CI & Local Test Runner for XNotifyFix Bytecode Patcher
# Modes:
#   ./tests/run_ci_tests.sh [fixtures_dir]              Run unit + integration tests
#   ./tests/run_ci_tests.sh --unit-only                 Run fast unit, shell & static tests only
#   ./tests/run_ci_tests.sh --integration-only [dir]    Run ROM fixture integration tests only
# ==============================================================================
set -eo pipefail

sort_versions() {
    if printf '1\n2\n' | sort -V >/dev/null 2>&1; then
        sort -V
    else
        sort
    fi
}

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$DIR"

RUN_UNIT=1
RUN_INTEGRATION=1
FIXTURES_ARG=""

while [ $# -gt 0 ]; do
    case "$1" in
        --unit-only)
            RUN_UNIT=1
            RUN_INTEGRATION=0
            shift
            ;;
        --integration-only)
            RUN_UNIT=0
            RUN_INTEGRATION=1
            shift
            ;;
        -h|--help)
            sed -n '4,7p' "$DIR/tests/run_ci_tests.sh" | sed 's/^# \{0,1\}//'
            exit 0
            ;;
        --)
            shift
            if [ $# -gt 0 ]; then
                FIXTURES_ARG="$1"
                shift
            fi
            if [ $# -gt 0 ]; then
                echo "[!] ERROR: unexpected extra argument: $1" >&2
                exit 2
            fi
            ;;
        -*)
            echo "[!] ERROR: unknown option: $1" >&2
            echo "    Usage: $0 [--unit-only | --integration-only] [fixtures_dir]" >&2
            exit 2
            ;;
        *)
            FIXTURES_ARG="$1"
            shift
            ;;
    esac
done

echo "================================================="
echo " Starting XNotifyFix Automated Test Suite        "
echo "================================================="

# 0. Shell-side unit & static tests (no JDK, no ROM fixtures, no device)
if [ "$RUN_UNIT" -eq 1 ]; then
    echo "[0/4] Executing FSI AppOps backup/restore tests"
    if ! bash "$DIR/tests/fsi_appops_test.sh"; then
        echo "================================================="
        echo " FSI AppOps backup/restore tests FAILED ✗"
        echo "================================================="
        exit 1
    fi
    echo ""
    echo "[0/4] Executing AOT cache survival tests"
    if ! bash "$DIR/tests/aot_cache_survival_test.sh"; then
        echo "================================================="
        echo " AOT cache survival tests FAILED ✗"
        echo "================================================="
        exit 1
    fi
    echo ""
    echo "[0/4] Executing module helpers, metamodule, CGI & static tests"
    if ! bash "$DIR/tests/module_helpers_test.sh"; then
        echo "================================================="
        echo " Module helpers & static tests FAILED ✗"
        echo "================================================="
        exit 1
    fi
    echo ""
    echo "[0/4] Executing boot & repatch AOT tests"
    if ! bash "$DIR/tests/boot_repatch_test.sh"; then
        echo "================================================="
        echo " Boot & repatch AOT tests FAILED ✗"
        echo "================================================="
        exit 1
    fi
    echo ""
fi

# 1. Resolve Java / JDK Environment
if [ -n "${JAVA_HOME:-}" ]; then
    _jh="$JAVA_HOME"
    if command -v cygpath >/dev/null 2>&1; then
        _jh="$(cygpath -u "$JAVA_HOME" 2>/dev/null || printf '%s' "$JAVA_HOME")"
    fi
    if [ -x "$_jh/bin/javac" ] || [ -x "$_jh/bin/javac.exe" ]; then
        export PATH="$_jh/bin:$PATH"
    fi
    unset _jh
fi

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; then
    if [ -f "$HOME/.sdkman/bin/sdkman-init.sh" ]; then
        source "$HOME/.sdkman/bin/sdkman-init.sh" 2>/dev/null || true
    fi
    if [ -f "/usr/local/sdkman/bin/sdkman-init.sh" ]; then
        source "/usr/local/sdkman/bin/sdkman-init.sh" 2>/dev/null || true
    fi
fi

if ! command -v javac &>/dev/null; then
    for probe in /usr/local/sdkman/candidates/java/*/bin \
                 "$HOME"/.sdkman/candidates/java/*/bin \
                 /usr/lib/jvm/java-*-openjdk*/bin \
                 /usr/lib/jvm/default-java/bin; do
        if [ -x "$probe/javac" ]; then
            export PATH="$probe:$PATH"
            export JAVA_HOME="$(cd "$probe/.." && pwd)"
            break
        fi
    done
fi

if ! command -v javac &>/dev/null || ! command -v java &>/dev/null; then
    echo "[!] ERROR: JDK (javac/java) not found on PATH."
    echo "    Please ensure JDK 17+ is installed or set JAVA_HOME."
    exit 1
fi

DEPS_DIR=".deps"
mkdir -p "$DEPS_DIR"
DEXLIB2_VER="3.0.9"
GUAVA_VER="33.4.0-jre"

download_dep() {
    local url="$1"
    local dest="$2"
    if [ -f "$dest" ]; then
        local sz
        sz=$(stat -c%s "$dest" 2>/dev/null || stat -f%z "$dest" 2>/dev/null || echo 0)
        if [ "$sz" -lt 1000 ]; then
            rm -f "$dest"
        fi
    fi
    if [ ! -f "$dest" ]; then
        echo "[*] Downloading $(basename -- "$dest")..."
        local tmp="${dest}.tmp.$$"
        if ! curl -fsSL --retry 3 "$url" -o "$tmp"; then
            rm -f "$tmp"
            echo "[!] ERROR: download failed: $url" >&2
            return 1
        fi
        local tsz
        tsz=$(stat -c%s "$tmp" 2>/dev/null || stat -f%z "$tmp" 2>/dev/null || echo 0)
        if [ "$tsz" -lt 1000 ]; then
            rm -f "$tmp"
            echo "[!] ERROR: downloaded file is empty/truncated (${tsz} bytes): $url" >&2
            return 1
        fi
        if ! mv -f "$tmp" "$dest"; then
            rm -f "$tmp"
            return 1
        fi
    fi
}

download_dep "https://dl.google.com/dl/android/maven2/com/android/tools/smali/smali-dexlib2/$DEXLIB2_VER/smali-dexlib2-$DEXLIB2_VER.jar" "$DEPS_DIR/smali-dexlib2-$DEXLIB2_VER.jar"
download_dep "https://dl.google.com/dl/android/maven2/com/android/tools/smali/smali-util/$DEXLIB2_VER/smali-util-$DEXLIB2_VER.jar" "$DEPS_DIR/smali-util-$DEXLIB2_VER.jar"
download_dep "https://repo1.maven.org/maven2/com/google/guava/guava/$GUAVA_VER/guava-$GUAVA_VER.jar" "$DEPS_DIR/guava-$GUAVA_VER.jar"

CP_SEP=":"
case "$(uname -s 2>/dev/null)" in
    MINGW*|MSYS*|CYGWIN*)
        CP_SEP=";"
        export MSYS_NO_PATHCONV=1
        export MSYS2_ARG_CONV_EXCL="*"
        ;;
esac

CP="$DEPS_DIR/smali-dexlib2-$DEXLIB2_VER.jar${CP_SEP}$DEPS_DIR/smali-util-$DEXLIB2_VER.jar${CP_SEP}$DEPS_DIR/guava-$GUAVA_VER.jar"

# 2. Resolve Android Platform Jar
ANDROID_SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
ANDROID_JAR=$( { find "$ANDROID_SDK/platforms" -name android.jar -type f 2>/dev/null || true; } | sort_versions | tail -n 1 || true)

if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
    echo "[!] Warning: android.jar not found in SDK platforms. Using fallback stub compilation."
    download_dep "https://repo1.maven.org/maven2/com/google/android/android/4.1.1.4/android-4.1.1.4.jar" "$DEPS_DIR/android-stub.jar" \
        || echo "[!] Warning: android stub jar could not be downloaded."
    if [ -f "$DEPS_DIR/android-stub.jar" ]; then
        ANDROID_CP="$CP${CP_SEP}$DEPS_DIR/android-stub.jar"
    else
        ANDROID_CP="$CP"
    fi
else
    if [ "$CP_SEP" = ";" ] && command -v cygpath >/dev/null 2>&1; then
        ANDROID_JAR="$(cygpath -m "$ANDROID_JAR")"
    fi
    echo "[*] Using Android SDK Platform: $ANDROID_JAR"
    ANDROID_CP="$CP${CP_SEP}$ANDROID_JAR"
fi

# 3. Compile Java Sources & Test Runtime Stubs (relative paths for Linux + Git Bash portability)
BUILD_CLASSES="out/classes"
TEST_STUBS_CLASSES="out/test-stubs"
rm -rf "$BUILD_CLASSES" "$TEST_STUBS_CLASSES"
mkdir -p "$BUILD_CLASSES" "$TEST_STUBS_CLASSES"
find src tests/src -name "*.java" > out/sources.txt

echo "[1/4] Compiling Java bytecode patcher & test suite sources..."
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

javac "${JAVAC_FLAGS[@]}" -cp "$ANDROID_CP" @out/sources.txt -d "$BUILD_CLASSES"

if [ -d "tests/stubs" ]; then
    find tests/stubs -name "*.java" > out/stub_sources.txt
    if [ -s "out/stub_sources.txt" ]; then
        javac "${JAVAC_FLAGS[@]}" @out/stub_sources.txt -d "$TEST_STUBS_CLASSES"
    fi
fi

# 4. Run Java Unit Tests (no ROM fixtures or d8 required)
if [ "$RUN_UNIT" -eq 1 ]; then
    echo "[2/4] Executing DexUtils register resolution unit tests"
    if ! java -cp "$BUILD_CLASSES${CP_SEP}$ANDROID_CP" com.hyperos.fcm.patcher.test.DexUtilsRegisterTest; then
        echo "================================================="
        echo " DexUtils register resolution unit tests FAILED ✗"
        echo "================================================="
        exit 1
    fi
    echo ""
    echo "[2/4] Executing Patcher & FcmWakeFilter unit tests"
    if ! java -cp "$TEST_STUBS_CLASSES${CP_SEP}$BUILD_CLASSES${CP_SEP}$ANDROID_CP" com.hyperos.fcm.patcher.test.PatcherUnitTest; then
        echo "================================================="
        echo " Patcher & FcmWakeFilter unit tests FAILED ✗"
        echo "================================================="
        exit 1
    fi
    echo ""
fi

if [ "$RUN_INTEGRATION" -eq 0 ]; then
    echo "================================================="
    echo " ALL UNIT, SHELL & STATIC TESTS PASSED! ✓"
    echo "================================================="
    exit 0
fi

# 5. Ensure DEX patcher.jar is fresh and built with d8
PATCHER_JAR="$DIR/module/tools/patcher.jar"
NEEDS_BUILD=0
if [ ! -f "$PATCHER_JAR" ]; then
    NEEDS_BUILD=1
elif [ -n "$(find "$DIR/src" -name "*.java" -newer "$PATCHER_JAR" 2>/dev/null | head -n 1)" ]; then
    echo "[*] Patcher sources changed since $PATCHER_JAR was built; rebuilding..."
    NEEDS_BUILD=1
fi

if [ "$NEEDS_BUILD" -eq 1 ]; then
    D8_BIN=$( { find "$ANDROID_SDK/build-tools" \( -name d8 -o -name d8.bat \) -type f 2>/dev/null || true; } | sort_versions | tail -n 1 || true)
    if [ -z "$D8_BIN" ]; then
        D8_BIN="$(command -v d8 2>/dev/null || true)"
    fi
    if [ -n "$ANDROID_JAR" ] && [ -n "$D8_BIN" ]; then
        echo "[3/4] Building module/tools/patcher.jar via build.sh..."
        # build.sh must not inherit the MSYS path-conversion overrides exported above
        env -u MSYS_NO_PATHCONV -u MSYS2_ARG_CONV_EXCL bash "$DIR/build.sh"
    else
        echo "[!] ERROR: Android SDK platform and d8 are required to build DEX patcher.jar for integration tests."
        echo "    ANDROID_SDK=$ANDROID_SDK"
        exit 1
    fi
else
    echo "[3/4] Using up-to-date $PATCHER_JAR"
fi

# 6. Execute Integration Test Suite across ROM Fixtures
FIXTURES_DIR="${FIXTURES_ARG:-$DIR/tests/fixtures}"
mkdir -p -- "$FIXTURES_DIR"

echo "[4/4] Executing Patcher Integration Test Suite across: $FIXTURES_DIR"
STAGE_OUT="$(mktemp -d "${TMPDIR:-/tmp}/fcm_test_runs.XXXXXX")"

cleanup() {
    rm -rf -- "$STAGE_OUT"
}
trap cleanup EXIT

# Windows java.exe cannot resolve POSIX (/c/...) paths while MSYS path conversion is disabled
J_FIXTURES_DIR="$FIXTURES_DIR"
J_PATCHER_JAR="$PATCHER_JAR"
J_STAGE_OUT="$STAGE_OUT"
if [ "$CP_SEP" = ";" ] && command -v cygpath >/dev/null 2>&1; then
    J_FIXTURES_DIR="$(cygpath -m "$FIXTURES_DIR")"
    J_PATCHER_JAR="$(cygpath -m "$PATCHER_JAR")"
    J_STAGE_OUT="$(cygpath -m "$STAGE_OUT")"
fi

TEST_STATUS=0
java -cp "$BUILD_CLASSES${CP_SEP}$ANDROID_CP" com.hyperos.fcm.patcher.test.PatcherIntegrationTest \
    "$J_FIXTURES_DIR" \
    "$J_PATCHER_JAR" \
    "$J_STAGE_OUT" || TEST_STATUS=$?

echo "================================================="
if [ "$TEST_STATUS" -eq 0 ]; then
    echo " ALL TARGET FIXTURES PASSED TEST VALIDATION! ✓"
else
    echo " TEST SUITE FAILED! ✗"
fi
echo "================================================="

# 7. Generate GitHub Step Summary if running in GitHub Actions
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    TARGET_LABEL="$(basename -- "$FIXTURES_DIR")"
    if [ "$TARGET_LABEL" = "fixtures" ]; then
        TARGET_LABEL="All ROM Fixtures"
    fi
    cat <<EOF >> "$GITHUB_STEP_SUMMARY"
### 🧪 XNotifyFix Patcher Verification: \`$TARGET_LABEL\`
- **Result**: $([ "$TEST_STATUS" -eq 0 ] && echo "PASS ✓" || echo "FAIL ✗")
- **Target Path**: \`$FIXTURES_DIR\`
- **Verified**: V1 FCM Wake Filter (0x20), V2 Screen-OFF Greeze Thaw, V3 GMS Quick-Freeze, V4 AutoStart Bypass, V5 Group/Rate-Limit Mute Filter, V7 Anti-Mute Update, V8 Non-Regression, V9 Aurogon Shield, V14 PlaySound Bypass, V18 FullScreenIntent, V19 Alarm, V20 Keep Notifications On Clean, isGmsApp, 4-byte DEX alignment, and Stock-Aware Multi-DEX Linkage Integrity.
EOF
fi

exit "$TEST_STATUS"
