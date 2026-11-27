#!/usr/bin/env bash
#
# Builds the WebRTC stack NetherNet runs on: app/src/main/jniLibs/arm64-v8a/libdatachannel-java.so.
#
# Geyser's dev.opencollab:libdatachannel-java-arch-detect artifact carries natives for Linux, macOS and
# Windows only, so Android has to be built here. The binding's Java half stays in the jar Geyser bundles;
# only the shared library is missing, and it has to come from the same commit as that jar (the JNI table is
# generated from the Java classes, so a mismatch fails at load time).
#
# TLS is mbedTLS rather than OpenSSL: libdatachannel supports both, and mbedTLS is plain CMake, while
# OpenSSL's Android build needs a make binary that the Windows development machine does not have.
# Note that upstream's own Android build (Docker image ghcr.io/pschichtel/cross-build/android) uses OpenSSL.
#
# Usage: scripts/build-libdatachannel-android.sh [output .so path]
# Needs: NDK 27 (ANDROID_NDK_ROOT), CMake 3.21+, Ninja, git, JDK 17 + JDK 21, network access.
#
# Verified on Windows (Git Bash + NDK r27d) and reproducible on Linux CI runners.

set -euo pipefail

# The commit the libdatachannel-java 0.24.6.0-20261127.134949-15 artifact was built from. Bump it together
# with Geyser's libs.versions.toml, or the JNI bindings will not match the classes in the jar.
LDS_COMMIT="3075809d248e2a2abb9ab804f02f32ab6302ccc5"
LDS_VERSION="0.24.6.0"
LDC_VERSION="0.24.6"
MBEDTLS_VERSION="3.6.8"
ANDROID_ABI="arm64-v8a"
ANDROID_API="21"

output="${1:-app/src/main/jniLibs/${ANDROID_ABI}/libdatachannel-java.so}"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
work="${root}/.build-native"
ndk="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-}}"

if [ -z "${ndk}" ]; then
    echo "ANDROID_NDK_ROOT is not set" >&2
    exit 1
fi
# The NDK toolchain file wants a Windows path on Windows and a plain path elsewhere
ndk_cmake="$(cygpath -m "${ndk}" 2>/dev/null || echo "${ndk}")"

cmake_bin="${CMAKE:-cmake}"
ninja_bin="${NINJA:-ninja}"

mkdir -p "${work}"
cd "${work}"

# --- mbedTLS ---------------------------------------------------------------------------------------
if [ ! -f "${work}/prefix/lib/libmbedtls.a" ]; then
    if [ ! -d "${work}/mbedtls-${MBEDTLS_VERSION}" ]; then
        echo "==> downloading mbedTLS ${MBEDTLS_VERSION}"
        curl -L --retry 3 -o "mbedtls-${MBEDTLS_VERSION}.tar.bz2" \
            "https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-${MBEDTLS_VERSION}/mbedtls-${MBEDTLS_VERSION}.tar.bz2"
        tar xjf "mbedtls-${MBEDTLS_VERSION}.tar.bz2"
    fi
    # libdatachannel needs DTLS-SRTP, which mbedTLS ships disabled by default
    sed -i.bak 's|^//#define MBEDTLS_SSL_DTLS_SRTP|#define MBEDTLS_SSL_DTLS_SRTP|' \
        "mbedtls-${MBEDTLS_VERSION}/include/mbedtls/mbedtls_config.h"

    echo "==> building mbedTLS for ${ANDROID_ABI}"
    "${cmake_bin}" -S "mbedtls-${MBEDTLS_VERSION}" -B build/mbedtls -G Ninja \
        -DCMAKE_MAKE_PROGRAM="${ninja_bin}" \
        -DCMAKE_TOOLCHAIN_FILE="${ndk_cmake}/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="${ANDROID_ABI}" -DANDROID_PLATFORM="android-${ANDROID_API}" \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_INSTALL_PREFIX="${work}/prefix" \
        -DENABLE_TESTING=OFF -DENABLE_PROGRAMS=OFF \
        -DUSE_SHARED_MBEDTLS_LIBRARY=OFF -DUSE_STATIC_MBEDTLS_LIBRARY=ON
    "${cmake_bin}" --build build/mbedtls --target install --parallel 8
fi

# --- the binding, at the commit matching the artifact Geyser bundles ---------------------------------
if [ ! -d "${work}/libdatachannel-java" ]; then
    echo "==> cloning libdatachannel-java ${LDS_COMMIT}"
    git clone https://github.com/opencollab-incubator/libdatachannel-java.git
fi
cd libdatachannel-java
git fetch --depth 1 origin "${LDS_COMMIT}" 2>/dev/null || true
git checkout -q "${LDS_COMMIT}"
git submodule update --init --recursive --depth 1

# The JNI table in jni/generated is produced from the Java sources by the build, not checked in
echo "==> generating JNI bindings"
if [ ! -f jni/generated/jni-c-to-java.c ]; then
    JAVA_HOME="${JAVA_HOME:-}" ./gradlew --no-daemon compileJava
fi

echo "==> building libdatachannel-java for ${ANDROID_ABI}"
prefix_ms="$(cygpath -m "${work}/prefix" 2>/dev/null || echo "${work}/prefix")"
"${cmake_bin}" -S jni -B build/android-${ANDROID_ABI} -G Ninja \
    -DCMAKE_MAKE_PROGRAM="${ninja_bin}" \
    -DCMAKE_TOOLCHAIN_FILE="${ndk_cmake}/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="${ANDROID_ABI}" -DANDROID_PLATFORM="android-${ANDROID_API}" -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release -DPROJECT_VERSION="${LDS_VERSION}" \
    -DUSE_MBEDTLS=ON -DCMAKE_PREFIX_PATH="${prefix_ms}" \
    -DMbedTLS_INCLUDE_DIR="${prefix_ms}/include" \
    -DMbedTLS_LIBRARY="${prefix_ms}/lib/libmbedtls.a" \
    -DMbedCrypto_LIBRARY="${prefix_ms}/lib/libmbedcrypto.a" \
    -DMbedX509_LIBRARY="${prefix_ms}/lib/libmbedx509.a"
"${cmake_bin}" --build build/android-${ANDROID_ABI} --target datachannel-java --parallel 8

mkdir -p "$(dirname "${root}/${output}")"
cp "build/android-${ANDROID_ABI}/libdatachannel-java.so" "${root}/${output}"
echo "==> wrote ${root}/${output}"
echo "    libdatachannel ${LDC_VERSION}, binding ${LDS_VERSION} @ ${LDS_COMMIT}, mbedTLS ${MBEDTLS_VERSION}, ${ANDROID_ABI}"
