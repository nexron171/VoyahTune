#!/bin/sh
set -eu

build_type=$1
ndk_version=$2
jni_dir=$3
shift 3

case "$build_type" in
    debug) cargo_profile=android-debug ;;
    release) cargo_profile=release ;;
    *) echo "Unsupported Android build type: $build_type" >&2; exit 1 ;;
esac

installer_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$installer_dir"
python3 scripts/build_versions.py --sync-installer > /dev/null
target_dir=${CARGO_TARGET_DIR:-"$installer_dir/target"}
case $(uname -s) in
    Darwin) host_tag=darwin-x86_64 ;;
    Linux) host_tag=linux-x86_64 ;;
    *) echo "Unsupported Android build host" >&2; exit 1 ;;
esac
tools="${ANDROID_HOME:?}/ndk/$ndk_version/toolchains/llvm/prebuilt/$host_tag/bin"

for abi in "$@"; do
    case "$abi" in
        arm64-v8a) rust_target=aarch64-linux-android; clang_target=aarch64-linux-android ;;
        x86_64) rust_target=x86_64-linux-android; clang_target=x86_64-linux-android ;;
        *) echo "Unsupported Android ABI: $abi" >&2; exit 1 ;;
    esac
    compiler="$tools/${clang_target}26-clang"
    if [ ! -x "$compiler" ]; then
        echo "Android NDK $ndk_version compiler missing: $compiler" >&2
        exit 1
    fi

    target_var=$(printf '%s' "$rust_target" | tr '-' '_')
    linker_var=$(printf 'CARGO_TARGET_%s_LINKER' "$target_var" | tr '[:lower:]' '[:upper:]')
    env "$linker_var=$compiler" "CC_$target_var=$compiler" "AR_$target_var=$tools/llvm-ar" \
        cargo build --locked --package voyahtune-installer-android --target "$rust_target" \
        --target-dir "$target_dir" --profile "$cargo_profile"

    library=libvoyahtune_installer_android.so
    mkdir -p "$jni_dir/$abi"
    source="$target_dir/$rust_target/$cargo_profile/$library"
    destination="$jni_dir/$abi/$library"
    if ! cmp -s "$source" "$destination"; then
        cp "$source" "$destination"
    fi
done
