# Moonlight Android

[![AppVeyor Build Status](https://ci.appveyor.com/api/projects/status/232a8tadrrn8jv0k/branch/master?svg=true)](https://ci.appveyor.com/project/cgutman/moonlight-android/branch/master)
[![Translation Status](https://hosted.weblate.org/widgets/moonlight/-/moonlight-android/svg-badge.svg)](https://hosted.weblate.org/projects/moonlight/moonlight-android/)

[Moonlight for Android](https://moonlight-stream.org) is an open source client for NVIDIA GameStream and [Sunshine](https://github.com/LizardByte/Sunshine).

Moonlight for Android will allow you to stream your full collection of games from your Windows PC to your Android device,
whether in your own home or over the internet.

Moonlight also has a [PC client](https://github.com/moonlight-stream/moonlight-qt) and [iOS/tvOS client](https://github.com/moonlight-stream/moonlight-ios).

You can follow development on our [Discord server](https://moonlight-stream.org/discord) and help translate Moonlight into your language on [Weblate](https://hosted.weblate.org/projects/moonlight/moonlight-android/).

## Custom Fork Features

This fork adds multi-monitor session management, portrait/touch improvements, and direct USB streaming support for pairing with the custom Sunshine host:

- **Session & Display Mode Shortcuts:** Mode apps (`Tela Existente`, `Nova Tela Virtual`, `Expandir Tela`, `Apenas Dispositivo`, `Steam Big Picture`) launch directly with their configured display mode without a popup, while `Sessão Existente` lists active host sessions to join (`join_session`).
- **Device & Bluetooth Microphone (Off by default):** Optional `Use device microphone` and `Use Bluetooth microphone` settings stream 48 kHz mono PCM to Sunshine (TCP `48016`, also forwarded over ADB) to expose a separate input-only `<Device>-Microfone-Sunshine` source on the host without changing the system default mic.
- **Native Multi-Touch & Dynamic Orientation:** Defaults `touchscreenTrackpad` to `false` for direct multi-touch input (`trySendTouchEvent`) and automatically adapts stream dimensions and Activity orientation to portrait when held vertically in virtual display modes.
- **Hybrid USB Connection (USB Tethering + ADB Tunnel):** Prioritizes direct UDP over active USB Tethering interfaces, or automatically connects via `127.0.0.1` ADB reverse tunnel (`PC via Cabo USB`) with a local UDP↔TCP bridge (`48015`) while preserving saved manual/LAN addresses.
- **Wi-Fi & Tailscale Stability:** Automatically detects Tailscale CGNAT (`100.64.0.0/10`) to use `packetSize=1024` (avoiding WireGuard 1280 MTU fragmentation) while promoting LAN mDNS IPs (`packetSize=1392`) over Tailscale. If 5 GHz Wi-Fi streams on a Linux host with a MediaTek `mt7921e` adapter freeze and drop after ~10–17 s, see the TDLS troubleshooting section in [`Sunshine/README.md`](https://github.com/jonas-oliveira-coder/Sunshine#troubleshooting-wi-fi-disconnects-linux--mediatek-mt7921--packet-size).
- **Automated Builds:** Download the latest APK from [GitHub Actions](https://github.com/jonas-oliveira-coder/moonlight-android/actions) or [Releases](https://github.com/jonas-oliveira-coder/moonlight-android/releases).

## Downloads
* [Google Play Store](https://play.google.com/store/apps/details?id=com.limelight)
* [Amazon App Store](https://www.amazon.com/gp/product/B00JK4MFN2)
* [F-Droid](https://f-droid.org/packages/com.limelight)
* [APK](https://github.com/moonlight-stream/moonlight-android/releases)

## Building
* Install Android Studio and the Android NDK
* Run ‘git submodule update --init --recursive’ from within moonlight-android/
* In moonlight-android/, create a file called ‘local.properties’. Add an ‘ndk.dir=’ property to the local.properties file and set it equal to your NDK directory.
* Build the APK using Android Studio or gradle

## Authors

* [Cameron Gutman](https://github.com/cgutman)  
* [Diego Waxemberg](https://github.com/dwaxemberg)  
* [Aaron Neyer](https://github.com/Aaronneyer)  
* [Andrew Hennessy](https://github.com/yetanothername)

Moonlight is the work of students at [Case Western](http://case.edu) and was
started as a project at [MHacks](http://mhacks.org).
