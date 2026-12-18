#!/bin/sh
# 本机（arm64 Linux）出包脚本。Android build-tools 只提供 x86_64 版 aapt2/zipalign，
# 因此这里用 qemu-user 运行，并通过 -Pandroid.aapt2FromMavenOverride 让 AGP 走包装脚本。
set -e

export JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-arm64}
export ANDROID_HOME=${ANDROID_HOME:-/root/workspace/sdk/android-sdk}
export GRADLE_USER_HOME=${GRADLE_USER_HOME:-/root/workspace/gradle-home}
export WXCODE_KEYSTORE=${WXCODE_KEYSTORE:-/root/workspace/keystore/wxcode.jks}
export WXCODE_KEYSTORE_PASSWORD=${WXCODE_KEYSTORE_PASSWORD:-wxcode123}
export WXCODE_KEY_ALIAS=${WXCODE_KEY_ALIAS:-wxcode}
export WXCODE_KEY_PASSWORD=${WXCODE_KEY_PASSWORD:-wxcode123}

GRADLE=${GRADLE:-/root/workspace/gradle-dl/gradle-8.13/bin/gradle}
AAPT2=${AAPT2:-/root/workspace/tools/aapt2bin/aapt2}

"$GRADLE" :app:assembleRelease --no-daemon --console=plain \
    "-Pandroid.aapt2FromMavenOverride=$AAPT2" "$@"

APK=app/build/outputs/apk/release/wxcode_2.2.0.apk
cp -f "$APK" /sdcard/Download/DSH-Go/ 2>/dev/null || true
echo "APK: $PWD/$APK"
ls -lh "$APK"
