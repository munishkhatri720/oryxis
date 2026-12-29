# Oryxis Mobile (unofficial)

An Android client for Oryxis vaults. The interface is Kotlin and Compose;
the vault, the crypto and SSH are the desktop's own Rust crates, reached
through `crates/oryxis-mobile` (UniFFI). Not an official Oryxis release.

**State:** build proof. It keeps an encrypted vault, adds hosts and runs a
command on one over SSH. No terminal, sync or cloud backup yet, so do not
keep anything here that exists nowhere else.

## Build

Needs JDK 17 or newer, Rust, and the Android SDK (`ANDROID_HOME`):

```bash
sdkmanager "platforms;android-36" "build-tools;36.0.0" "ndk;28.2.13676358"
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk --locked
cd android && ./gradlew assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/`. Add
`-Poryxis.abis=arm64-v8a` to build for phones only.

## Test

```bash
cargo test -p oryxis-mobile            # the engine, against a real sshd
./gradlew connectedDebugAndroidTest    # the app, on a device or emulator
```

Licensed under AGPL-3.0-or-later, like the rest of the repository.
