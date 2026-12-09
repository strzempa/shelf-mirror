# Shelf Mirror

A free, open-source receiver for **AirPlay screen mirroring and audio** on Amazon Fire TV and
Android TV. Mirror your iPhone, iPad or Mac to the TV, or play music from any app. No ads, no
account and no time limits.

It is built on the protocol core of [UxPlay](https://github.com/FDH2/UxPlay). Video goes straight
to the TV's hardware H.264 decoder, and audio goes to AAudio.

> AirPlay, iPhone, iPad and Mac are trademarks of Apple Inc. This project is not affiliated with
> or endorsed by Apple or Amazon.

## What works

- Screen mirroring from iOS / iPadOS / macOS in portrait and landscape, up to 1080p60.
- Audio from music and video apps (ALAC, AAC-LC, AAC-ELD), with the sender's volume control.
- **Video links** (new, still being tested): the AirPlay button in YouTube, Safari and other video
  apps hands the video itself to the TV, so the phone can be locked. Play/pause and seeking work
  from the phone and from the remote (OK, left and right).
- **Turns the TV on**: when something starts playing while the TV is off, the Fire TV wakes and
  switches the TV on over HDMI-CEC (*Settings → Display & Sounds → HDMI CEC Device Control*).
- **PIN for new devices**: a device connecting for the first time must type a 4-digit code shown
  on the TV. Devices that did so once are remembered. This can be turned off in the app.
- **Updates** from GitHub Releases, offered in the app and installed through the system installer.
- The receiver starts with the device and stays reachable while the TV is off. It announces itself
  under the Fire TV's own name (*Settings → My Fire TV → About → Device Name*).
- It recovers by itself when the Wi-Fi address changes or the sender drops off.

**Not supported:**
- AirPlay 2 multi-room audio.
- DRM video (Netflix, Disney+, Apple TV+), which shows black, as it does on every non-Apple
  receiver.

Tested on a Fire TV Stick 4K (1st gen, Fire OS 7.7, 32-bit ARM). The APK also contains a 64-bit
ARM build for newer devices, which has not been tested on hardware yet. Reports are welcome.

## Install

1. On the Fire TV: *Settings → My Fire TV → Developer options → ADB debugging: ON* (and allow apps
   from unknown sources).
2. Download `ShelfMirror.apk` from [Releases](../../releases), then:
   ```bash
   adb connect <fire-tv-ip>:5555
   adb install -r ShelfMirror.apk
   ```
3. Open **Shelf Mirror** once from the apps list. After that it starts on its own at every boot.
4. Optional, for updates from the app: allow it to install apps, under *Settings → My Fire TV →
   Developer options → Install unknown apps*, or with
   `adb shell appops set dev.shelf.airplay REQUEST_INSTALL_PACKAGES allow`.

On the iPhone, open *Control Center → Screen Mirroring* and pick your TV.

## Build

You need the Android SDK (build-tools, a platform, the NDK 28), a JDK 17+, `git`, `make` and
`perl`. Gradle is not needed.

```bash
export ANDROID_HOME=~/Library/Android/sdk     # or wherever your SDK is
./scripts/fetch-deps.sh                       # UxPlay, OpenSSL, libplist, ALAC at pinned versions
./scripts/build-openssl.sh                    # once, a few minutes
./build.sh                                    # -> build/ShelfMirror.apk
```

- `ABIS=armeabi-v7a ./build.sh` builds for 32-bit ARM only.
- `VERSION_NAME=1.2.0 ./build.sh` sets the version. CI does this from the tag (`v1.2.0`), and
  the app compares it with the latest release to offer updates.
- `SKIP_NATIVE=1 ./build.sh` rebuilds only the Java side.
- Without a key, the first build creates a throw-away signing key in `local.keystore`. To sign
  with your own key, set `KEYSTORE`, `KEYSTORE_PASS` and `KEY_ALIAS` (in the environment or a
  `local.env` file). Keep using the same key, or Android refuses to update the installed app.

## How it is put together

- `native/airplay_jni.c` connects UxPlay to Android. It sends H.264 to `AMediaCodec`, rendering
  on the window's Surface, and replays the frames since the last keyframe when the decoder starts
  late. It reads the picture size from each SPS, because the decoder always reports 1920×1088. It
  sends ALAC / AAC audio to AAudio, and passes events to Java.
- `native/alac_glue.cpp` wraps Apple's ALAC decoder.
- In `app/`:
  - `AirPlayService` is a foreground service. It holds the multicast and Wi-Fi locks and restarts
    the server on a network change or wake.
  - `MirrorActivity` shows the picture full screen.
  - `VideoActivity` plays video links with Android's MediaPlayer. The receiver core serves the
    HLS playlists on localhost.
  - `PinActivity` shows the PIN for a new device. Paired devices are kept in
    `paired-devices.txt`.
  - `StatusActivity` is the app's tile, with the settings.
  - `Updater` checks GitHub Releases.
- `third_party/` is filled by `scripts/fetch-deps.sh` and is not committed.

Works well with [Shelf](https://github.com/strzempa/shelf), a tvOS-style launcher for Fire TV. When both are
installed, Shelf starts the receiver as soon as the Fire TV boots, instead of a minute later.

## Support

Shelf Mirror is free, with no ads, no account and no time limits. If it saved you from buying
a paid receiver, you can buy me a coffee:

[![Buy me a coffee on Ko-fi](https://img.shields.io/badge/Ko--fi-Buy%20me%20a%20coffee-FF5E5B?logo=ko-fi&logoColor=white)](https://ko-fi.com/strzempa)
[![Sponsor on GitHub](https://img.shields.io/badge/GitHub%20Sponsors-%E2%9D%A4-db61a2?logo=githubsponsors&logoColor=white)](https://github.com/sponsors/strzempa)

## License

GPL-3.0, because UxPlay is GPL-3.0; see [LICENSE](LICENSE). Third-party parts:
- [UxPlay](https://github.com/FDH2/UxPlay) (GPL-3.0), and the RPiPlay / shairplay code it
  includes.
- [libplist](https://github.com/libimobiledevice/libplist) (LGPL-2.1).
- [OpenSSL](https://www.openssl.org/) (Apache-2.0).
- [Apple ALAC](https://github.com/macosforge/alac) (Apache-2.0).
