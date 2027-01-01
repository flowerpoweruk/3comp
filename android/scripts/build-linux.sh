#!/usr/bin/env bash
# Builds the full ARM64 Android APK for 3comp (exalt flavor, with standalone-template.apk and on-device Clang kit) on Linux.
set -euo pipefail

repo=$(cd "$(dirname "$0")/../.." && pwd)
sdk=${ANDROID_HOME:-/opt/android-sdk}
ndk=${ANDROID_NDK_HOME:-$(ls -d "$sdk"/ndk/* | sort -V | tail -n 1)}
build_tools=${BUILD_TOOLS_BIN:-$(ls -d "$sdk"/build-tools/* | sort -V | tail -n 1)}
android_jar=${ANDROID_JAR:-$(ls "$sdk"/platforms/android-*/android.jar | sort -V | tail -n 1)}
out_dir=${1:-"$repo/build/android-linux"}
apk_name=${2:-"3comp-standalone-builder.apk"}
keystore=${3:-"$out_dir/signing/3comp-fork.p12"}

ndk_bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
test -x "$ndk_bin/aarch64-linux-android30-clang"
test -x "$build_tools/aapt2"
test -x "$build_tools/d8"
test -x "$build_tools/zipalign"
test -x "$build_tools/apksigner"
test -f "$android_jar"

mkdir -p "$out_dir"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/classes" "$work/dex" "$work/lib/arm64-v8a" "$work/assets/licenses"

target_dir=${CARGO_TARGET_DIR:-"$repo/target"}
export CARGO_TARGET_DIR="$target_dir"

echo "=== 1. Building libadrenotools ==="
cmake -S "$repo/android/third_party/libadrenotools" -B "$target_dir/adrenotools" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 -DANDROID_STL=c++_static \
    -DBUILD_SHARED_LIBS=ON -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384
cmake --build "$target_dir/adrenotools" --parallel "$(nproc)"
for library in libadrenotools.so libhook_impl.so libmain_hook.so libfile_redirect_hook.so libgsl_alloc_hook.so; do
    found=$(find "$target_dir/adrenotools" -type f -name "$library" | head -n 1)
    test -f "$found"
    "$ndk_bin/llvm-strip" -o "$work/lib/arm64-v8a/$library" "$found"
done

echo "=== 2. Building liblsfg_bridge ==="
cmake -S "$repo/android/third_party/lsfg" -B "$target_dir/lsfg-bridge" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384
cmake --build "$target_dir/lsfg-bridge" --parallel "$(nproc)"
"$ndk_bin/llvm-strip" -o "$work/lib/arm64-v8a/liblsfg_bridge.so" "$target_dir/lsfg-bridge/liblsfg_bridge.so"

echo "=== 3. Fetching and building libcia3ds ==="
python3 -I "$repo/android/cia3ds/fetch.py"
cmake -S "$repo/android/third_party/cia3ds" -B "$target_dir/cia3ds" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-30 -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384
cmake --build "$target_dir/cia3ds" --parallel "$(nproc)"
"$ndk_bin/llvm-strip" -o "$work/lib/arm64-v8a/libcia3ds.so" "$target_dir/cia3ds/libcia3ds.so"

echo "=== 4. Building libzakuro_android.so (Rust arm64-v8a release) ==="
rustup target add aarch64-linux-android
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$ndk_bin/aarch64-linux-android30-clang"
export CC_aarch64_linux_android="$ndk_bin/aarch64-linux-android30-clang"
export CXX_aarch64_linux_android="$ndk_bin/aarch64-linux-android30-clang++"
export AR_aarch64_linux_android="$ndk_bin/llvm-ar"
cargo_home=${CARGO_HOME:-"$HOME/.cargo"}
export CARGO_ENCODED_RUSTFLAGS=$(printf '%s\x1f%s\x1f%s\x1f%s\x1f%s' \
    "-C" "link-arg=-Wl,-z,max-page-size=16384" \
    "--remap-path-prefix=$cargo_home=/cargo" \
    "--remap-path-prefix=$repo=/src" \
    "--remap-path-prefix=$target_dir=/target")
(cd "$repo" && cargo build --release --locked --target aarch64-linux-android -p zakuro-android --lib --features zakuro-gpu/vulkan)
"$ndk_bin/llvm-strip" -o "$work/lib/arm64-v8a/libzakuro_android.so" "$target_dir/aarch64-linux-android/release/libzakuro_android.so"

echo "=== 5. Compiling Android resources, standalone template, Java & DEX ==="
"$build_tools/aapt2" compile --dir "$repo/android/exalt/res" -o "$work/resources.zip"
"$build_tools/aapt2" link -o "$work/unsigned.apk" --manifest "$repo/android/exalt/AndroidManifest.xml" -I "$android_jar" "$work/resources.zip"

"$build_tools/aapt2" compile --dir "$repo/android/standalone/res" -o "$work/standalone-resources.zip"
"$build_tools/aapt2" link -o "$work/assets/standalone-template.apk" --manifest "$repo/android/standalone/AndroidManifest.xml" -I "$android_jar" "$work/standalone-resources.zip"

mapfile -t sources < <(find "$repo/android/app/src/main/java" -name '*.java' | LC_ALL=C sort)
javac -nowarn -encoding UTF-8 --release 11 -classpath "$android_jar" -d "$work/classes" "${sources[@]}"
jar --create --file "$work/classes.jar" -C "$work/classes" .
"$build_tools/d8" --min-api 30 --lib "$android_jar" --output "$work/dex" "$work/classes.jar"

echo "=== 6. Gathering assets & on-device Clang compiler kit ==="
for license in ADRENOTOOLS LINKERNSBYPASS LSFG POCKET-NATIVE ZAKURO; do
    cp "$repo/android/app/src/main/assets/licenses/$license.txt" "$work/assets/licenses/$license.txt"
done
python3 -I "$repo/android/scripts/rust-licenses.py" "$repo" "$work/assets/licenses/RUST-CRATES.txt"
cp "$repo/crates/oras-mods/NOTICE" "$work/assets/licenses/ORAS-MODS-NOTICE.txt"
cp "$repo/crates/oras-mods/LICENSE-GPL-3.0.txt" "$work/assets/licenses/GPL-3.0.txt"
cp "$repo/crates/exalt-mods/NOTICE.md" "$work/assets/licenses/EXALT-MODS.txt"

python3 -I "$repo/android/exalt/clang-kit.py" "$ndk" "$work/kit" "$repo/build/clang-kit-cache"
cp "$work/kit/assets/clang-kit.zip" "$work/assets/clang-kit.zip"
cp "$work/kit/assets/licenses/LLVM.txt" "$work/assets/licenses/LLVM.txt"
cp "$work/kit/assets/licenses/CLANG-KIT-LIBRARIES.txt" "$work/assets/licenses/CLANG-KIT-LIBRARIES.txt"

mkdir -p "$work/assets/cart" "$work/assets/cheats" "$work/assets/compat"
cp "$repo/android/exalt/assets/cart/cart3ds.mesh" "$repo/android/exalt/assets/cart/body.png" "$work/assets/cart/"
cp "$repo/android/exalt/assets/licenses/3DS-CARTRIDGE-MODEL.txt" "$work/assets/licenses/"
cp "$repo/android/exalt/assets/licenses/CIA3DS.txt" "$work/assets/licenses/"
cp "$repo/android/exalt/THIRD_PARTY_NOTICES.md" "$work/assets/licenses/THIRD_PARTY_NOTICES.md"
for folder in picker fonts menu_music; do
    cp -r "$repo/android/exalt/assets/$folder" "$work/assets/$folder"
done
cp "$repo/android/exalt/assets/licenses/CAL-SANS-UI.txt" "$work/assets/licenses/"
cp "$repo/android/exalt/assets/licenses/MENU-MUSIC.txt" "$work/assets/licenses/"
cp "$repo/android/exalt/assets/cheats/3ds.json" "$work/assets/cheats/3ds.json"
cp "$repo/COMPATIBILITY.md" "$work/assets/compat/COMPATIBILITY.md"

echo "=== 7. Packaging, 16 KiB aligning, and signing APK ==="
jar --update --file "$work/unsigned.apk" --no-manifest --no-compress \
    -C "$work/dex" classes.dex -C "$work" lib -C "$work" assets
# Compiler kit binaries (~200 MB) compress well and install via extractNativeLibs=true
jar --update --file "$work/unsigned.apk" --no-manifest -C "$work/kit" lib

"$build_tools/zipalign" -P 16 -f 4 "$work/unsigned.apk" "$work/aligned.apk"

mkdir -p "$(dirname "$keystore")"
chmod 700 "$(dirname "$keystore")"
export KEYSTORE_PASS=${KEYSTORE_PASS:-3comp-fork-signing}
if [[ ! -f "$keystore" ]]; then
    keytool -genkeypair -storetype PKCS12 -keystore "$keystore" \
        -storepass:env KEYSTORE_PASS -keypass:env KEYSTORE_PASS \
        -alias 3comp-fork -keyalg RSA -keysize 4096 \
        -validity 10000 -dname 'CN=3comp Standalone Fork'
fi
out_apk="$out_dir/$apk_name"
"$build_tools/apksigner" sign --ks "$keystore" --ks-pass env:KEYSTORE_PASS \
    --ks-key-alias 3comp-fork --out "$out_apk" "$work/aligned.apk"

echo "=== 8. Verifying final APK ==="
"$build_tools/apksigner" verify --verbose --print-certs "$out_apk"
"$build_tools/zipalign" -c -P 16 4 "$out_apk"
"$build_tools/aapt" dump badging "$out_apk" | head -n 15
ls -lh "$out_apk"
(cd "$out_dir" && sha256sum "$apk_name" > "$apk_name.sha256")
echo "BUILT APK: $out_apk"
