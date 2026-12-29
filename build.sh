#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_DIR="${PROJECT_DIR}/android"
cd "${ANDROID_DIR}"

IS_WINDOWS=false
case "$(uname -s)" in
    MSYS*|MINGW*|CYGWIN*) IS_WINDOWS=true ;;
esac

java_major() {
    local bin="$1"
    local ver
    ver="$("${bin}" -version 2>&1 | sed -n 's/.*version "\([0-9][0-9]*\(\.[0-9][0-9]*\)*\)[^"]*".*/\1/p' | head -n 1)"
    case "${ver}" in
        1.*) printf '%s\n' "${ver#1.}" | cut -d. -f1 ;;
        [0-9]*) printf '%s\n' "${ver}" | cut -d. -f1 ;;
        *) printf '0\n' ;;
    esac
}

# AGP 8.5.2 requires JDK 17+ (auto-select an installed JDK 17/21 if JAVA_HOME points to an older JVM)
CURRENT_JAVA=""
if [ -n "${JAVA_HOME:-}" ]; then
    JAVA_HOME_UNIX="${JAVA_HOME}"
    if "${IS_WINDOWS}" && command -v cygpath >/dev/null 2>&1; then
        JAVA_HOME_UNIX="$(cygpath -u "${JAVA_HOME}")"
    fi
    if [ -x "${JAVA_HOME_UNIX}/bin/java" ]; then
        CURRENT_JAVA="${JAVA_HOME_UNIX}/bin/java"
    fi
elif command -v java >/dev/null 2>&1; then
    CURRENT_JAVA="$(command -v java)"
fi

CURRENT_MAJOR=0
if [ -n "${CURRENT_JAVA}" ]; then
    CURRENT_MAJOR="$(java_major "${CURRENT_JAVA}")"
fi

if [ "${CURRENT_MAJOR}" -lt 17 ]; then
    FOUND_JDK=""
    if "${IS_WINDOWS}"; then
        JDK_GLOBS=(
            "/c/Program Files/Eclipse Adoptium/jdk-21"*
            "/c/Program Files/Eclipse Adoptium/jdk-17"*
            "/c/Program Files/Java/jdk-21"*
            "/c/Program Files/Java/jdk-17"*
            "/c/Program Files/Microsoft/jdk-21"*
            "/c/Program Files/Microsoft/jdk-17"*
            "/c/Program Files/Android/Android Studio/jbr"
        )
    else
        JDK_GLOBS=(
            "/usr/lib/jvm/temurin-21"*
            "/usr/lib/jvm/java-21"*
            "/usr/lib/jvm/temurin-17"*
            "/usr/lib/jvm/java-17"*
        )
    fi

    for candidate in "${JDK_GLOBS[@]}"; do
        if [ -x "${candidate}/bin/java" ]; then
            ver="$(java_major "${candidate}/bin/java")"
            if [ "${ver}" -ge 17 ]; then
                FOUND_JDK="${candidate}"
                break
            fi
        fi
    done

    if [ -n "${FOUND_JDK}" ]; then
        export JAVA_HOME="${FOUND_JDK}"
        export PATH="${JAVA_HOME}/bin:${PATH}"
        echo "==> Auto-selected JDK $(java_major "${JAVA_HOME}/bin/java"): ${JAVA_HOME}"
    else
        echo "ERROR: AGP 8.5.2 requires JDK 17 or newer (detected Java ${CURRENT_MAJOR}). Set JAVA_HOME to a JDK 17+ installation." >&2
        exit 1
    fi
fi

# Auto-detect Android SDK if neither ANDROID_HOME nor android/local.properties is set
if [ -z "${ANDROID_HOME:-}" ] && [ -z "${ANDROID_SDK_ROOT:-}" ] && [ ! -f "${ANDROID_DIR}/local.properties" ]; then
    SDK_CANDIDATE=""
    if "${IS_WINDOWS}"; then
        if [ -n "${LOCALAPPDATA:-}" ] && command -v cygpath >/dev/null 2>&1; then
            SDK_CANDIDATE="$(cygpath -m "${LOCALAPPDATA}")/Android/Sdk"
        elif [ -d "${HOME}/AppData/Local/Android/Sdk" ]; then
            SDK_CANDIDATE="$(cygpath -m "${HOME}/AppData/Local/Android/Sdk")"
        fi
    elif [ -d "${HOME}/Android/Sdk" ]; then
        SDK_CANDIDATE="${HOME}/Android/Sdk"
    fi

    if [ -n "${SDK_CANDIDATE}" ] && [ -d "${SDK_CANDIDATE}" ]; then
        export ANDROID_HOME="${SDK_CANDIDATE}"
        export ANDROID_SDK_ROOT="${SDK_CANDIDATE}"
        echo "==> Auto-selected Android SDK: ${ANDROID_HOME}"
    fi
fi

GRADLE_EXTRA_ARGS=()
if "${IS_WINDOWS}"; then
    WIN_TRUST_OPTS="-Djavax.net.ssl.trustStoreType=Windows-ROOT -Djavax.net.ssl.trustStore=NONE"
    case "${GRADLE_OPTS:-}" in
        *javax.net.ssl.trustStoreType*) ;;
        *) export GRADLE_OPTS="${GRADLE_OPTS:+${GRADLE_OPTS} }${WIN_TRUST_OPTS}" ;;
    esac
    GRADLE_EXTRA_ARGS+=("-Dorg.gradle.jvmargs=-Xmx2g -Dfile.encoding=UTF-8 ${WIN_TRUST_OPTS}")
fi

if [ -x "./gradlew" ]; then
    GRADLE_CMD="./gradlew"
elif [ -x "${HOME}/.gradle/tools/gradle-8.9/bin/gradle" ]; then
    GRADLE_CMD="${HOME}/.gradle/tools/gradle-8.9/bin/gradle"
else
    GRADLE_CMD="gradle"
fi

echo "==> Running unit/integration tests, Android Lint, and building Release APK via Gradle..."
"${GRADLE_CMD}" --no-daemon ${GRADLE_EXTRA_ARGS[@]+"${GRADLE_EXTRA_ARGS[@]}"} testReleaseUnitTest lintRelease assembleRelease

cp app/build/outputs/apk/release/app-release.apk "${PROJECT_DIR}/AmbiHueSync.apk"
ls -lh "${PROJECT_DIR}/AmbiHueSync.apk"
