# talktextasr

Puntea JNI dintre TalkText și [tinyasr](https://github.com/dkaraush/tinyasr) (recunoaștere vocală pe telefon, Apache 2.0).
Rezultatul compilat e deja în repo: `app/src/main/jniLibs/arm64-v8a/libtalktextasr.so`, așa că `build_local.py` nu are nevoie de Rust.

Recompilare (doar dacă se schimbă `src/lib.rs` sau versiunea tinyasr), cu Rust și Android NDK r27:

```
rustup target add aarch64-linux-android
set CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=<NDK>/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android33-clang
cargo build --release --target aarch64-linux-android
copy target/aarch64-linux-android/release/libtalktextasr.so ../../app/src/main/jniLibs/arm64-v8a/
```

Funcțiile native sunt folosite din `ro.talktext.LocalAsr`. tinyasr alege singur instrucțiunile procesorului (dotprod, i8mm) la rulare.
