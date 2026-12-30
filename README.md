<div align="center">

<img src="assets/logo.png" width="120" alt="MassDroid logo" />

# MassDroid

**Native Android client for [Music Assistant](https://music-assistant.io/), the open-source music server that integrates all your music sources and players.**

[![Release](https://img.shields.io/github/v/release/sfortis/massdroid_native?logo=github)](https://github.com/sfortis/massdroid_native/releases/latest)
[![Build](https://img.shields.io/github/actions/workflow/status/sfortis/massdroid_native/build.yml?branch=dev&label=build&logo=github-actions)](https://github.com/sfortis/massdroid_native/actions/workflows/build.yml)
[![License](https://img.shields.io/github/license/sfortis/massdroid_native)](LICENSE)
![Android](https://img.shields.io/badge/Android-8%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-2.0-7F52FF?logo=kotlin&logoColor=white)
[![Downloads](https://img.shields.io/github/downloads/sfortis/massdroid_native/total?logo=github)](https://github.com/sfortis/massdroid_native/releases)

<br/>

<a href="https://apps.obtainium.imranr.dev/redirect.html?r=obtainium://add/https://github.com/sfortis/massdroid_native"><img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="58" /></a>&nbsp;&nbsp;<a href="https://f-droid.org/packages/net.asksakis.massdroidv2/"><img src="https://fdroid.gitlab.io/artwork/badge/get-it-on.png" alt="Get it on F-Droid" height="58" /></a>&nbsp;&nbsp;<a href="https://www.buymeacoffee.com/sfortis" target="_blank"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me A Coffee" height="58" /></a>

_This app is an unofficial third-party client and is not affiliated with the Music Assistant project._

</div>

---

MassDroid is a full-featured Music Assistant companion app built around music exploration and discovery. It gives you complete remote control over all your MA players while also learning from your listening habits to surface personalized recommendations, generating Smart Mix playlists and genre radio stations entirely on-device, enriching your library with metadata from MusicBrainz, and helping you discover similar artists across all your music providers. Small footprint, with no ads, no trackers, and no cloud dependencies.

## Contents

- [What's New](#whats-new-)
- [Screenshots](#screenshots)
- [Core Features](#core-features)
- [Exploration & Discovery](#exploration--discovery)
- [Follow Me](#follow-me)
- [Party Mode](#party-mode)
- [Sendspin & Acoustic Calibration](#sendspin--acoustic-calibration)
- [Android Auto](#android-auto)
- [Recommendation Engine](#recommendation-engine)
- [How It Works](#how-it-works)
- [Requirements](#requirements)
- [Installation](#installation)
  - [Stable release](#stable-release)
  - [F-Droid build](#f-droid-build)
  - [Google Play (testing)](#google-play-testing)
  - [Dev build](#dev-build-latest-features-may-be-unstable)
- [Verifying a download](#verifying-a-download)
- [Configuration](#configuration)
- [Permissions](#permissions)
- [Tech Stack](#tech-stack)
- [Documentation](#documentation)
- [License](#license)
- [Support](#support)

## What's New ![NEW](https://img.shields.io/badge/-NEW-brightgreen)

### Added
- AI Smart Mix (optional): a language model builds your mix, through your own OpenAI, OpenRouter or compatible account. Turn it on in Settings.
- Describe your mix: type or say what you want to hear, and save the result as a playlist. Hold the button to speak right away.
- Describe your mix can use your own music, such as a playlist, your recently added tracks or what you played yesterday, and can search the web for new releases when you allow it.
- Describe your mix follows how long you want it to play, and can build on the track that is playing.
- Search by voice, with the microphone in the search field.
- Android TV: search across your library and your music providers, by keyboard or by voice. (#97)
- Android TV: albums open their own page with their tracks. (#97)
- Android TV: a like button on the playing screen, with links to the artist and the album.

### Improved
- Home shows more of your server's rows, such as radio stations, audiobooks and podcasts. (#99)
- Android TV: the remote's play, pause, next and previous keys control the selected player.

### Fixed
- Descriptions of artists and albums no longer show stray character codes.

## Screenshots

### Phone

<p align="center">
  <img src="screenshots/home.png" width="240" />&nbsp;&nbsp;
  <img src="screenshots/nowplaying.png" width="240" />&nbsp;&nbsp;
  <img src="screenshots/library.png" width="240" />
</p>
<p align="center">
  <img src="screenshots/players.png" width="240" />&nbsp;&nbsp;
  <img src="screenshots/search.png" width="240" />&nbsp;&nbsp;
  <img src="screenshots/signin.png" width="240" />
</p>
<p align="center">
  <img src="screenshots/party-mode.gif" width="240" alt="The Party screen with the disco ball, the guest QR code and the party player" />
</p>

### Android TV

<p align="center">
  <img src="screenshots/atv_home.png" width="440" />&nbsp;&nbsp;
  <img src="screenshots/atv_nowplaying.png" width="440" />
</p>

### Android Auto

<p align="center">
  <img src="screenshots/androidauto_nowplaying.png" width="440" />
</p>

## Core Features

- **Discover Home** : Dynamic recommendation sections with recently played, top picks, genre radio, and Smart Mix
- **Library Browsing** : Artists, Albums, Tracks, Playlists, Radio, Audiobooks, and Browse with search, sort, grid/list views, and provider filtering. Genre-based search finds artists, albums, and tracks by genre once your library has been enriched.
- **Artist & Album Detail** : Rich detail views with descriptions, genres, similar artists, and now-playing indicators
- **AI Smart Mix** : Optional. A language model picks and orders the tracks of Smart Mix, or builds a mix from a request you type or say, through your own OpenAI, OpenRouter or OpenAI-compatible account. It is off until you turn it on, and it falls back to the built-in Smart Mix when the model cannot be reached. The [privacy policy](docs/privacy.md) lists what is sent.
- **Player Controls** : Play, pause, skip, seek, volume, shuffle, repeat across all MA players
- **Now Playing** : Full-screen player with album art, seek bar, favorite toggle, synced/plain lyrics, tap-to-seek on synced lyric lines, timing adjustment, and artist blocking
- **Audiobooks & Podcasts** : Dedicated library sections with chapter and episode lists, chapter-aware transport, 30-second skip back/forward, and H:M:S timing
- **Queue Management** : View, drag-to-reorder, transfer between players, and manage the playback queue with action sheets
- **Favorites** : Mark artists, albums, tracks, and playlists as favorites, filter library by favorites
- **Phone as Speaker** : Sendspin protocol turns your phone into a Music Assistant player, solo or grouped with other MA players in tight sync. Audio streams as Opus, FLAC, or PCM over WebSocket, decoded and played through your phone speaker, headphones, or Bluetooth device. Smart mode picks the format from the network you are on. A built-in acoustic calibration measures real Bluetooth latency via microphone so grouped playback stays in sync even on wireless speakers. A streaming status sheet shows live sync graph, output latency, network mode, and a static delay control.
- **Party Mode** : With Music Assistant's Party plugin, a Party screen in the player options shows the QR code guests scan to add songs to the queue, with the party player and a disco ball background. The queue marks guest and boosted songs.
- **Follow Me** : Room detection with auto-transfer, per-room playlists, volume, and scheduling. Uses BLE fingerprinting by default, with optional Wi-Fi BSSID or SSID matching for distinct locations.
- **Artist Blocking** : Block any artist from all recommendations, radio stations, and Smart Mix results
- **Media Session** : Android media notification with playback controls
- **Player Settings** : Rename players, set icons, configure crossfade, volume normalization, streaming codec, and the output channels a speaker plays. Setting one speaker to left and another to right turns a group into a stereo pair, and a sync sheet lines every member of a group up by ear.
- **Android TV** : Full client for Shield and Google TV: the same Discover Home as the phone with Smart Mix and Genre Radio, library browsing, search across your providers by keyboard or by voice, control of any player from a mini player always at hand, the remote's play, pause, next and previous keys for the selected player, and the TV as a synced speaker. A launcher or button mapper can open Search listening by starting `net.asksakis.massdroidv2.tv.ui.TvMainActivity` with the boolean extra `net.asksakis.massdroidv2.tv.VOICE_SEARCH`.
- **Diagnostics** : A settings screen with the app and server versions, the logs the app keeps on disk, and the battery setting that decides whether it may work in the background, which is what a problem report needs. A separate connection view shows a live latency graph with roundtrip stats.
- **mTLS Support** : Client certificate authentication for secure remote access
- **MiniPlayer** : Persistent mini player bar across all screens
- **NFC Tags** : Write an album, a playlist or a speaker onto an NFC tag and leave it where you listen. Tapping the phone on it starts that music on that speaker, moves what is already playing into that room, or resumes what the speaker holds, and can set the volume first. The whole instruction lives on the tag, so a tag written on one phone works on any other phone that has the app.
- **Home Screen Widget** : Album art, track, selected player and transport buttons on the home screen, resizable from a 4x1 row to a 4x2 card. Buttons reconnect on their own when the app is closed.

## Exploration & Discovery

MassDroid enriches your library with metadata from MusicBrainz, surfaces similar artists, builds Smart Mix queues, and generates genre radio stations from your local listening history.

See [Recommendation Engine](docs/recommendations.md) for details.

## Follow Me

Walk between rooms and your music follows you. MassDroid uses BLE fingerprinting, optional Wi-Fi location hints, and motion-gated scans to detect where playback should move.

See [Follow Me](docs/follow-me.md) for setup guidance, room detection tips, tools, and troubleshooting.

## Party Mode

See the Party screen in [Screenshots](#screenshots).

Party mode lets your guests add songs to the queue from their own phones. To set it up:

1. In Music Assistant, open Settings → Plugins → Add a plugin, add the Party plugin, and turn on Enable Guest Access via QR Code.
2. If your guests are not on your Wi-Fi, for example passengers on mobile data in the car, turn on Remote Access in the Music Assistant settings. The QR code then opens through app.music-assistant.io and works from anywhere, as long as no External URL is set in Music Assistant (see the note below). Without Remote Access or a public External URL, guests must be on the same network as your Music Assistant server. Remote Access usually works without a Nabu Casa subscription, but Music Assistant notes that on some networks, such as some mobile carriers, a subscription with WebRTC Connections turned on helps.
3. In MassDroid, open Now Playing, tap the three-dot Player options menu, and choose Party under More. Guests scan the QR code with their phone camera, and they need no app.
4. Songs your guests add show a Guest badge in the queue, and boosted songs show Boosted.

If an External URL is set in Music Assistant, the QR code always uses it, even with Remote Access turned on. When that address sits behind a login page or a client certificate, guests from outside cannot open it. Clear the External URL to let the QR code use Remote Access instead.

## Sendspin & Acoustic Calibration

Sendspin turns your phone into a Music Assistant player. Acoustic calibration measures real output-route latency, including Bluetooth latency, so grouped playback stays aligned.

See [Sendspin & Acoustic Calibration](docs/sendspin.md) for calibration steps, sync behavior, and privacy notes.

## Android Auto

MassDroid supports Android Auto through a Media3 media library session with browse categories, queue playback, now-playing metadata, and player controls. Debug or sideloaded builds may require Android Auto's Unknown sources developer setting.

See [Android Auto](docs/android-auto.md) for setup notes, common quirks, and testing tips.

## Recommendation Engine

MassDroid learns from local listening history to power Smart Mix, genre radio, similar artists, and recommendation insights. Recommendation data stays on-device in a local Room database, unless you turn on AI Smart Mix, which sends part of it to the AI provider you choose.

See [Recommendation Engine](docs/recommendations.md) for the scoring model and discovery features.

## How It Works

MassDroid communicates with your Music Assistant server over a persistent WebSocket connection. All player state, library data, queue changes, and favorites are synced in real time through server-pushed events. The app never polls; updates appear instantly as they happen on the server or from other clients.

When Sendspin is enabled, the phone registers as a Music Assistant player. Audio is streamed as Opus, FLAC, or PCM over a second WebSocket, decoded on-device, and played through the phone speaker, headphones, or a Bluetooth device. In Smart mode the app picks the format from the network you are on.

## Requirements

- Android 8.0+ (API 26)
- A running [Music Assistant](https://music-assistant.io/) server (v2.x)
- Bluetooth support for Follow Me (room detection)

## Installation

### Stable release

Download the latest signed APK from [GitHub Releases](https://github.com/sfortis/massdroid_native/releases/latest), or use the Obtainium badge at the top of this page for automatic updates.

### F-Droid build

MassDroid is on F-Droid for the phone
([net.asksakis.massdroidv2](https://f-droid.org/packages/net.asksakis.massdroidv2/)) and for
Android TV ([net.asksakis.massdroidv2.tv](https://f-droid.org/packages/net.asksakis.massdroidv2.tv/)).
F-Droid publishes the same signed files as the release page, `massdroid-vX.Y.Z_fdroid.apk` and
`massdroid-vX.Y.Z_tv_fdroid.apk`, once its own build of the release matches them. These builds
have no in-app updater; F-Droid updates them. Outside F-Droid, install the regular
`massdroid-vX.Y.Z.apk` or `massdroid-vX.Y.Z_tv.apk` instead.

If your app stopped offering updates, you are probably on the F-Droid build: from v2.26.0 to
v2.38.1 the in-app updater installed it by mistake. Install the regular APK over it once. Both
builds have the same package and signing key, so your settings are kept, and the app updates
itself again from then on.

### Google Play (testing)

MassDroid is in closed testing on Google Play for phones, Android TV and Android Automotive.
To join:

1. Join the [massdroid-testers](https://groups.google.com/g/massdroid-testers) group with the Google account you use on the Play Store.
2. Open the [testing page](https://play.google.com/apps/testing/net.asksakis.massdroidv2) on that account, accept the invite, and install MassDroid from the Play Store.

The same two steps cover all three apps on that account. On the phone and in the car, the Play
version installs over the GitHub or F-Droid one and keeps your settings; going back from Play to
a GitHub APK in the car needs an uninstall. On Android TV the Play version is a separate app, so
remove the GitHub or F-Droid TV app after you install it from Play; its settings do not carry
over. Google needs at least 12 testers for two weeks before the app can go
public, so every tester helps.

### Dev build (latest features, may be unstable)

The most recent debug build is always available at the [dev-latest release](https://github.com/sfortis/massdroid_native/releases/tag/dev-latest).

> Debug and release builds can be installed side by side (different package IDs). Debug builds are not signed with the release key, so you cannot upgrade from debug to release or vice versa.

## Verifying a download

Every release APK is signed with the same key, whether you took it from the Releases
page, from Obtainium, or the Android TV build. To check a file before you install it:

```
apksigner verify --print-certs massdroid-v2.33.0.apk
```

The certificate fingerprint must be:

```
SHA-256  DC:75:3B:B1:44:8A:83:7F:4F:C3:73:1A:47:7B:3E:2B:3F:1C:81:B6:11:EE:C7:84:DF:DC:95:0D:58:16:DD:F1
```

A different fingerprint means the file was not built by this project. The key has not
changed since v2.31.0, so an APK that will not install over your current one because of
a signature mismatch did not come from here.

## Configuration

See [Configuration](docs/configuration.md) for server connection setup, mTLS notes, and how metadata enrichment works.

## Permissions

See [Permissions](docs/permissions.md) for the runtime permission list and why each permission is used.

## Tech Stack

- Kotlin, Jetpack Compose, Material 3
- MVVM, Hilt, Coroutines/Flow
- OkHttp WebSocket, kotlinx.serialization
- Media3 / MediaSession
- Room (local recommendation database)

## Documentation

- [Public docs index](docs/README.md)
- [Follow Me](docs/follow-me.md)
- [Sendspin & Acoustic Calibration](docs/sendspin.md)
- [Android Auto](docs/android-auto.md)
- [Recommendation Engine](docs/recommendations.md)
- [Configuration](docs/configuration.md)
- [Permissions](docs/permissions.md)

## License

This project is licensed under the MIT License. See [LICENSE](LICENSE) for details.

## Support

If you find MassDroid useful, you can support its development:

<a href="https://www.buymeacoffee.com/sfortis" target="_blank"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me A Coffee" height="50" /></a>
