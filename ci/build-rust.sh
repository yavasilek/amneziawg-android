#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK}"
export PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
cd rust
cargo test --locked
for pair in "${@:-aarch64-linux-android:arm64-v8a}"; do
    target=${pair%:*}
    abi=${pair#*:}
    var=${target//-/_}
    compiler=${target}24-clang
    export "CC_${var}=$compiler" "AR_${var}=llvm-ar" "CARGO_TARGET_${var^^}_LINKER=$compiler"
    export "CARGO_TARGET_${var^^}_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384"
    rustup target add "$target"
    cargo build --locked --release --target "$target"
    install -Dm644 "target/$target/release/libawg.so" "../android/src/main/jniLibs/$abi/libawg.so"
done
cd ..
bash gradlew -p android --no-daemon assembleRelease assembleDebug signingKit
