# Aeri for Android

The desktop app (Rust) plus a thin Java glue, packaged as a native activity APK.

## Layout

- `app/src/main/java/aeri/` — the glue: `AeriActivity` (the native activity, the sign-in
  webview, the system file pickers, wake locks), `MediaService` (the playback's
  foreground service with a `MediaSession` and its notification) and
  `MediaButtonReceiver`.
- `app/src/main/AndroidManifest.xml`, `app/src/main/res/` — manifest, icon, theme.
- `app/src/main/jniLibs/` — where the Rust build drops `libytm_rs.so` (per ABI).
- `build-apk.sh` — packages everything into a signed APK without Gradle.
- `settings.gradle`, `build.gradle`, `gradle.properties` — a standard Gradle project
  (AGP 8.5.2) if you prefer `./gradlew assembleRelease`; point it at the same
  `jniLibs` directory.

## Building the whole thing

From the repository root (a Rust toolchain, a JDK with `javac`, and the Android SDK
with platform android-34, build-tools 34.0.0 and an NDK are needed):

```sh
# 1. The Rust side, into android/app/src/main/jniLibs/ (-P 26: AAudio needs API 26+)
export ANDROID_NDK_HOME=/path/to/ndk   # e.g. the sdk's ndk/26.3.11579264
cargo ndk -t arm64-v8a -P 26 -o android/app/src/main/jniLibs build --release

# 2. Package it.
./android/build-apk.sh Aeri.apk
```

`ANDROID_SDK_ROOT` points at the SDK for `build-apk.sh` (default
`/home/user/android-sdk` in this workspace). Add more ABIs by passing several `-t`
targets to `cargo ndk` and building each into `jniLibs/`.

## Notes

- Minimum Android 8.0 (API 26): the audio side uses AAudio through cpal, and the
  playback service needs `foregroundServiceType="mediaPlayback"`.
- The file pickers use the Storage Access Framework; the downloads folder picker and
  plain-path access use "All files access" (API 30+) or the legacy storage permission.
- Media controls (notification, lock screen) are provided by `aeri.MediaService`'s
  `MediaSession`; the desktop's tray, global hotkeys and external browser login are
  not part of the Android build.
