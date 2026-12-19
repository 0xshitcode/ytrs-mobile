# YTRS Mobile

> A native YouTube Music client for **Android** — the Android port of
> [Aeri](https://github.com/grapedjuice/ytm-rs) (`ytm-rs`), written in Rust
> ([egui](https://github.com/emilk/egui) / `eframe`, `rodio`, `rusqlite`).

[![Android](https://img.shields.io/badge/platform-Android%208.0%2B%20(arm64)-3ddc84?logo=android&logoColor=white)](releases)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-blue.svg)](LICENSE)
[![Build](https://github.com/0xshitcode/ytrs-mobile/actions/workflows/android.yml/badge.svg)](https://github.com/0xshitcode/ytrs-mobile/actions/workflows/android.yml)

**YTRS Mobile** brings the whole Aeri experience to Android: browse and search YouTube
Music, play with a real audio engine (background playback, media notification and lock
screen controls), manage your library and playlists, sign in to your Google account with
a built-in webview, download songs, read lyrics, and share links in and out of the app.

> **Beta.** This is the first Android release line (`0.4.2-beta.x`). It is usable daily,
> but expect rough edges — please report issues.

## Install

1. Download the latest **`ytrs-mobile-*-arm64-v8a.apk`** from
   [Releases](https://github.com/0xshitcode/ytrs-mobile/releases) (marked *Pre-release*).
2. Open it on your phone and allow installing unknown apps for your browser/file
   manager when asked.
3. Launch **YTRS Mobile**. For downloads to a folder, grant *All files access* when the
   app asks (Settings › Advanced, or on first download).

Requires **Android 8.0 (API 26)** or newer, **arm64-v8a** (the usual modern phone).
Your data lives in the app's private folder; upgrading between betas keeps it as long
as the APK signature matches (it will, within the same beta line).

## Features

- **Playback**: gapless queue, shuffle/repeat, seek, speed, real audio via AAudio;
  keeps playing with the screen off and in the background.
- **Media controls**: notification with play/pause/skip, lock screen and Bluetooth
  controls via Android's `MediaSession`.
- **Sign in**: the full Google sign-in inside the app (webview), cookies kept locally;
  Spotify sign-in for the transfer feature likewise.
- **Library**: playlists, albums, artists, moods, search, listening history, jams.
- **Downloads**: song/playlist downloads with concurrent transfers; pick the folder
  once (SAF / All files access) and it just works.
- **Lyrics**: synced and plain lyrics, karaoke mode.
- **Themes & fonts**: built-in themes, custom themes (import/export JSON).
- **Deep links**: `music.youtube.com` / `youtube.com` links and `ytm-rs://`, `aeri://`
  open the right place in the app.
- **Extras**: Chromecast/airplay-ish sink support where the platform allows, local
  relay, Discord rich presence, custom playlists export (M3U/JSON).

### What's different from the desktop app

| Desktop (Aeri) | Android (YTRS Mobile) |
| --- | --- |
| System tray icon | Media notification + `MediaService` |
| Global hotkeys | In-app shortcuts + notification/lock screen buttons |
| Sign-in window (wry) | In-app webview overlay |
| System file dialogs | Storage Access Framework pickers |
| Opens links in your browser | Opens links in the system browser / apps |

## Build from source

Prerequisites: Rust (stable), JDK 17+ (`javac`, `keytool`), Android SDK with
**platform android-34**, **build-tools 34.0.0** and **NDK 26.3.11579264**, and
`cargo-ndk` (`cargo install cargo-ndk`).

```sh
# 1. The Rust side — produces libytm_rs.so per ABI (-P 26: AAudio needs API 26+)
export ANDROID_NDK_HOME=/path/to/android-sdk/ndk/26.3.11579264
cargo ndk -t arm64-v8a -P 26 -o android/app/src/main/jniLibs build --release

# 2. Package and sign the APK
export ANDROID_SDK_ROOT=/path/to/android-sdk   # where build-apk.sh finds aapt2/d8/…
./android/build-apk.sh ytrs-mobile.apk
```

A standard Gradle project (AGP 8.5) lives in `android/` too (`./gradlew assembleRelease`),
pointed at the same `jniLibs` directory; `android/README.md` has the details.

### Continuous integration

GitHub Actions does the building and testing here:

- [`tests.yml`](.github/workflows/tests.yml) — `cargo test` + `cargo clippy -D warnings`
  on Windows, Linux and macOS, so the desktop app keeps working.
- [`android.yml`](.github/workflows/android.yml) — builds `libytm_rs.so` (arm64-v8a)
  and packages the signed APK on every push; pushing a `v*` tag publishes a **beta
  release** with the APK attached.

## Project layout

- `src/` — the whole client, desktop and Android (the `android` parts of `src/android.rs`,
  `src/pick.rs`, `src/hotkeys.rs`, `src/login.rs` and friends are what this port adds).
- `android/app/src/main/java/aeri/` — the Java glue: `AeriActivity` (native activity,
  sign-in webview, file pickers, wake locks), `MediaService` (foreground playback
  service with the `MediaSession`), `MediaButtonReceiver`.
- `android/app/src/main/AndroidManifest.xml`, `android/app/src/main/res/` — manifest,
  icons, theme.
- `vendor/souvlaki/src/platform/android/` — the media controls' Android backend.
- `android/build-apk.sh` — packages a signed APK without Gradle.

## Permissions

| Permission | Why |
| --- | --- |
| `INTERNET` | Music, images, sign-in |
| `WAKE_LOCK` | Background playback with the screen off |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | The playback service |
| `POST_NOTIFICATIONS` | The media notification |
| `MANAGE_EXTERNAL_STORAGE` / legacy storage | Downloads folder (plain paths) |
| `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE` | Finding Cast/AirPlay speakers |

## Credits & license

The app itself is **Aeri** (`ytm-rs`) by
[grapedjuice](https://github.com/grapedjuice) and contributors — this repository is the
Android port named **YTRS Mobile**. Built on [egui](https://github.com/emilk/egui),
[rodio](https://github.com/RustAudio/rodio), [symphonia](https://github.com/pdeljanov/Symphonia),
[souvlaki](https://github.com/Sinono3/souvlaki) (vendored), and many more.

Licensed under **GPL-3.0-only** — see [LICENSE](LICENSE). OpenSSL built into the binary
is covered by its [own license](linux/LICENSE-openssl.txt).
