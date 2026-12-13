#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -lt 1 ]; then
    echo "Usage: $0 <output-jniLibs-dir> [abi ...]" >&2
    exit 1
fi

OUT_DIR="$1"
shift
if [ "$#" -gt 0 ]; then
    ABIS=("$@")
else
    ABIS=("arm64-v8a" "armeabi-v7a")
fi

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CRATE_DIR="$ROOT_DIR/rust/snapflow-native"

export PATH="$HOME/.cargo/bin:/usr/lib/rustup/bin:$PATH"

find_ndk() {
    if [ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" ]; then
        printf '%s\n' "$ANDROID_NDK_HOME"
        return 0
    fi
    if [ -n "${ANDROID_NDK_LATEST_HOME:-}" ] && [ -d "$ANDROID_NDK_LATEST_HOME/toolchains/llvm/prebuilt" ]; then
        printf '%s\n' "$ANDROID_NDK_LATEST_HOME"
        return 0
    fi
    local sdk_dir="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
    if [ -d "$sdk_dir/ndk" ]; then
        local latest
        latest="$(find "$sdk_dir/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1 || true)"
        if [ -n "$latest" ] && [ -d "$latest/toolchains/llvm/prebuilt" ]; then
            printf '%s\n' "$latest"
            return 0
        fi
    fi
    return 1
}

NDK_DIR="$(find_ndk || true)"
if [ -z "$NDK_DIR" ]; then
    echo "Android NDK not found. Set ANDROID_NDK_HOME or install NDK under \$ANDROID_HOME/ndk." >&2
    exit 1
fi

HOST_OS="$(uname -s)"
HOST_ARCH="$(uname -m)"
case "$HOST_OS" in
    Linux)  HOST_TAG="linux-x86_64" ;;
    Darwin)
        if [ "$HOST_ARCH" = "arm64" ]; then
            HOST_TAG="darwin-arm64"
        else
            HOST_TAG="darwin-x86_64"
        fi
        ;;
    *)
        echo "Unsupported host OS for Rust Android build: $HOST_OS" >&2
        exit 1
        ;;
esac

LLVM_BIN="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG/bin"
if [ ! -d "$LLVM_BIN" ]; then
    LLVM_BIN="$(find "$NDK_DIR/toolchains/llvm/prebuilt" -mindepth 2 -maxdepth 2 -name bin -type d | head -n 1 || true)"
fi
if [ ! -d "$LLVM_BIN" ]; then
    echo "Android NDK LLVM bin directory not found under $NDK_DIR" >&2
    exit 1
fi

CARGO_HOME_DIR="${CARGO_HOME:-$HOME/.cargo}"
RUST_SYSROOT="$(rustc --print sysroot)"
ENCODED_RUSTFLAGS="-Clink-arg=-Wl,-z,max-page-size=16384"$'\x1f'"--remap-path-prefix=${ROOT_DIR}=/snapflow"$'\x1f'"--remap-path-prefix=${CARGO_HOME_DIR}=/cargo"$'\x1f'"--remap-path-prefix=${RUST_SYSROOT}=/rustc-sysroot"

for abi in "${ABIS[@]}"; do
    case "$abi" in
        arm64-v8a)
            TARGET="aarch64-linux-android"
            ENV_KEY="AARCH64_LINUX_ANDROID"
            LINKER="$LLVM_BIN/aarch64-linux-android30-clang"
            ;;
        armeabi-v7a)
            TARGET="armv7-linux-androideabi"
            ENV_KEY="ARMV7_LINUX_ANDROIDEABI"
            LINKER="$LLVM_BIN/armv7a-linux-androideabi30-clang"
            ;;
        x86_64)
            TARGET="x86_64-linux-android"
            ENV_KEY="X86_64_LINUX_ANDROID"
            LINKER="$LLVM_BIN/x86_64-linux-android30-clang"
            ;;
        x86)
            TARGET="i686-linux-android"
            ENV_KEY="I686_LINUX_ANDROID"
            LINKER="$LLVM_BIN/i686-linux-android30-clang"
            ;;
        *)
            echo "Unsupported Android ABI: $abi" >&2
            exit 1
            ;;
    esac

    if [ ! -x "$LINKER" ]; then
        echo "NDK clang linker not found: $LINKER" >&2
        exit 1
    fi

    echo "Building snapflow-native ($abi -> $TARGET) with NDK $(basename "$NDK_DIR")"
    export "CARGO_TARGET_${ENV_KEY}_LINKER=$LINKER"
    export CARGO_ENCODED_RUSTFLAGS="$ENCODED_RUSTFLAGS"

    cargo build --locked --manifest-path "$CRATE_DIR/Cargo.toml" --release --target "$TARGET"

    mkdir -p "$OUT_DIR/$abi"
    cp "$CRATE_DIR/target/$TARGET/release/libsnapflow_native.so" "$OUT_DIR/$abi/libsnapflow_native.so"
done
