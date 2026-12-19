# HDRTube: YouTube in HDR on the NVIDIA Shield TV (2019)

The 2019 Shield TV and Shield TV Pro can't play YouTube in HDR. The official
YouTube app only ever shows them the standard (SDR) version of a video.
HDRTube is a free, sideloaded app that plays YouTube HDR videos on the Shield
in real HDR10, up to **1080p at 60 frames per second**.

**Download:** <https://github.com/kiwicolt/frequency-privacy/releases/download/hdrtube-latest/HDRTube.apk>

## Why the official app can't do HDR

YouTube sends HDR video in two formats: **VP9 Profile 2** and **AV1**, both
10-bit. The Shield's video chip (the Tegra X1+) can decode VP9, but only the
8-bit kind, and it can't decode AV1 at all. With no chip to decode the HDR
streams, the YouTube app asks for the SDR version instead.

## How HDRTube does it

1. **It fetches the HDR streams itself.** HDRTube asks YouTube for a video's
   list of formats and picks the HDR ones, the same streams YouTube sends to
   devices that do support HDR.
2. **It decodes the video on the processor rather than the video chip.** The
   Shield has four ARM Cortex-A57 cores. HDRTube runs FFmpeg's VP9 decoder
   (and dav1d for AV1) spread across all four. The Shield runs a 32-bit
   version of Android, which would make the decoder slower, so HDRTube starts
   the decoder as a separate 64-bit program.
3. **It sped up the slowest part of the decoder.** Profiling on a Shield
   showed the decoder spent most of its time waiting for memory in one step
   (motion compensation for 10-bit video). HDRTube's build of FFmpeg loads
   that data ahead of time, which made decoding about 18% faster with
   exactly the same output. A test clip went from 85 to 100 frames a second;
   60 is needed.
4. **It hands the frames to the display as HDR10.** Each frame is converted
   to 10-bit colour by the graphics chip and passed straight to the Shield's
   display hardware, tagged as HDR10 (BT.2020 colour, PQ brightness) with the
   video's HDR metadata. The Shield then switches the TV into HDR mode, just
   as it does for Netflix or Plex.
5. **It copes with demanding scenes.** If the processor falls slightly
   behind, playback slows by up to 9% for a few seconds (the sound is
   adjusted so the pitch doesn't change) rather than skipping frames. If it
   falls well behind, the resolution drops one step and goes back up later.

## Limitations

- **1080p is the maximum.** Software decoding is hard work: in demanding
  scenes at 1080p60 the four cores are about three-quarters busy. 1440p is nearly twice the
  work and 4K is four times, which no Shield can do in software. If
  1080p60 can't keep up (rare), the app drops to 720p.
- **HDR10 only.** HLG videos are converted to HDR10. YouTube doesn't use
  Dolby Vision, so there's nothing to miss there.
- **Tested on the Shield TV Pro 2019** with a 4K HDR TV. The standard 2019
  Shield has the same processor and should behave the same. Older Shields
  (2015 and 2017) have a slower version of the processor, so 1080p60 may not
  keep up and the app will drop to 720p more often.
- **It works the processor hard.** All four cores are busy during HDR
  playback, so the Shield uses more power than with the official app.
- **It's a player, not a full YouTube replacement.** There are no comments
  or personalised recommendations.
- **YouTube changes things often.** If videos stop loading, an update is
  usually needed: download the APK again.
- This app isn't made or endorsed by Google, YouTube or NVIDIA.

## Installing on the Shield

1. On the Shield, go to **Settings → Device Preferences → Display & Sound →
   Advanced display settings** and turn **Match content dynamic range** on.
   This lets the Shield switch your TV into HDR when a video needs it.
2. Install the **Downloader** app (by AFTVnews) from the Play Store.
3. In Downloader, enter the download link above. When it asks, allow
   Downloader to install apps, then install HDRTube.
4. HDRTube appears in your apps row.

To update, download and install the APK again. Your settings and
subscriptions are kept.

## Using it

- **Search**: tick *HDR only* to show only HDR videos. There's also an **HDR
  showcase** row and YouTube's trending lists. **Open URL / ID** plays a link.
- **Hold OK on a video** (or press Menu) to see more from that channel or to
  subscribe to it.
- **In the player**: the remote works as you'd expect. **Menu** or **Info**
  shows a stats panel with the resolution, codec, dropped frames and whether
  the output is HDR10.

### Your subscriptions and playlists

You don't need to sign in to Google. Open **Add subscriptions** (or **My
subscriptions**). The TV shows a QR code and a web address. Open it on your
phone or computer (on the same Wi-Fi) and either:

- upload your **Google Takeout** export. The page explains how to get it;
  choose only *subscriptions* and *playlists*. Your **Watch later** list comes
  along too; or
- upload a **NewPipe** or **FreeTube** subscriptions export; or
- paste channel links or @handles, and public playlist links.

Everything is stored on the TV. **Subscriptions** then shows the newest
uploads from your channels (Shorts are left out), and **Playlists** shows your
imported playlists. You can remove channels and playlists from the same
screen.

Liked videos and watch history can't be imported this way.

#### Optional: Google sign-in

The app can also sign in with Google (read-only) to show your live
subscriptions, liked videos and playlists. This only appears in builds made
with their own Google API client, and Google allows an unreviewed app only
100 users, so the public download doesn't include it. See *Building* below if
you want it for yourself.

### Settings

| Setting | Default | What it does |
|---|---|---|
| Maximum HDR resolution | 1080p | Higher is unlikely to play smoothly. |
| Codec | Automatic | VP9 on the Shield (it's faster there than AV1). |
| Video output | Automatic | HDR when the TV supports it, otherwise the HDR video is converted to SDR. |
| HDR output buffers | 10-bit | How frames are handed to the display. *Half-float* is the older method, if 10-bit misbehaves on your TV. |
| Decoder threads | Automatic | One per core. |
| AV1 film grain | On | Turning it off saves a little processor time on AV1 videos. |
| Auto-lower resolution | On | Drops a step when the processor can't keep up. |
| Stats overlay | Off | Also toggled in the player with Menu or Info. |

**Diagnostics** shows what your TV reports about HDR, and runs a decoding
speed test on two built-in 1080p60 HDR clips. 66 frames a second or more
means 1080p60 will play smoothly.

## Building

You need JDK 17 and the Android SDK with NDK 29.0.14206865 and CMake 3.22.1,
plus `meson`, `ninja` and `nasm`.

```
cd hdrtube
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew assembleRelease        # app/build/outputs/apk/release/app-release.apk
```

The first build downloads dav1d 1.5.5 and FFmpeg n9.1 and compiles them for
Android (`native/build_native.sh`), applying the patches in
`native/patches/`. The GitHub Actions workflow builds the same APK and
publishes it to the *hdrtube-latest* release.

Tests: `./gradlew testDebugUnitTest`. Tests that contact YouTube need
`-Dhdrtube.live=true`.

**Google sign-in for your own build:** create a Google Cloud project, enable
the *YouTube Data API v3*, set up the OAuth consent screen with the
`youtube.readonly` scope, and create an OAuth client of type *TVs and Limited
Input devices*. Put its ID and secret in `HDRTUBE_OAUTH_CLIENT_ID` and
`HDRTUBE_OAUTH_CLIENT_SECRET` (GitHub Actions secrets, or
`~/.gradle/gradle.properties` for local builds). This costs nothing.

The signing key in `signing/` is public on purpose, so anyone's build can
update anyone else's install.

## Licence

GPLv3. HDRTube uses NewPipeExtractor (GPLv3), FFmpeg (LGPL) and dav1d (BSD).
