#!/usr/bin/env bash
# Compiles android/standalone/ into assets/standalone-template.apk using Android SDK aapt2.
set -euo pipefail

repo_root=$(cd "$(dirname "$0")/../.." && pwd)
out=${1:?output path for standalone-template.apk}
sdk=${ANDROID_HOME:-/opt/android-sdk}
build_tools=${BUILD_TOOLS_BIN:-$(ls -d "$sdk"/build-tools/* | sort -V | tail -n 1)}
android_jar=${ANDROID_JAR:-$(ls "$sdk"/platforms/android-*/android.jar | sort -V | tail -n 1)}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

"$build_tools/aapt2" compile --dir "$repo_root/android/standalone/res" -o "$work/resources.zip"
mkdir -p "$(dirname "$out")"
"$build_tools/aapt2" link -o "$out" \
    --manifest "$repo_root/android/standalone/AndroidManifest.xml" \
    -I "$android_jar" \
    "$work/resources.zip"
