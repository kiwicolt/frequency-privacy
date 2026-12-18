# HDRTube: YouTube HDR on the NVIDIA Shield TV (2019)

The Shield 2019 (Tegra X1+) has no hardware decoder for the codecs YouTube
uses for HDR (VP9 Profile 2 and AV1 10-bit), so the official app shows it SDR
only. HDRTube fetches the HDR streams itself, decodes them **on the CPU**
(dav1d for AV1, FFmpeg's ffvp9 for VP9), and draws the 10-bit frames to a
BT.2020 PQ (HDR10) surface with OpenGL ES 3.

The realistic target is **1080p HDR** at up to 60 fps. The default cap is
1080p; you can raise it in Settings and try 1440p if the benchmark allows.

## Install (sideload)

1. On the Shield: Settings → Device Preferences → About → click *Build* 7
   times to enable developer options, then turn on *Network debugging* (or
   *USB debugging*).
2. Also set Settings → Device Preferences → Display & Sound → Advanced
   display settings → **Match content dynamic range** to *On*. This lets the
   Shield switch the HDMI output to HDR10 when the app asks for it.
3. From a computer: `adb connect <shield-ip>` then
   `adb install -r app-release.apk`.
   Or put the APK somewhere reachable by URL and use the *Downloader* app.
4. HDRTube appears in the apps row.

## Using it

- **Search** (tick *HDR only* to add YouTube's HDR filter), the **HDR
  showcase** row, trending kiosks, or **Open URL** for a pasted YouTube link.
- In the player: D-pad / media keys work as usual. **Menu, Info, Red or Y**
  toggles a stats overlay showing codec, resolution, decoder, threads,
  dropped frames, buffer, and whether output is *HDR10 (PQ surface)* or
  *SDR tone-mapped*.
- If too many frames drop (over 12% in a 5 s window), the player steps down a
  resolution automatically (turn this off in Settings).

### Signing in (Subscriptions, Liked videos, playlists)

For users, signing in is: **Sign in → Sign in with Google**, then enter the
code shown on screen at google.com/device on a phone. Access is read-only,
through the official YouTube Data API.

That works out of the box when the build carries the app's own OAuth client,
which the publisher sets up once (users never see this):

1. At <https://console.cloud.google.com>, create a project and enable
   **YouTube Data API v3** (*APIs & Services → Library*).
2. *Google Auth Platform* → *Branding*: app name, support email, and links to
   a home page and privacy policy. *Audience*: **External**, then **Publish
   app** (apps left in "Testing" log users out after 7 days and only allow
   listed test users).
3. *Data access*: add the scope `.../auth/youtube.readonly`.
4. *Clients → Create client* → **TVs and Limited Input devices**.
5. In the GitHub repository: *Settings → Secrets and variables → Actions*, add
   `HDRTUBE_OAUTH_CLIENT_ID` and `HDRTUBE_OAUTH_CLIENT_SECRET`. The next CI
   build includes them. (For local builds, put the same two names in
   `~/.gradle/gradle.properties`.)

Until Google verifies the app (*Verification centre*; `youtube.readonly` is a
"sensitive" scope, so expect a privacy-policy review and a short demo video),
users see an "unverified app" warning (*Advanced → Go to HDRTube*) and sign-ins
are capped at 100 users. The 10,000-unit daily API quota is shared by all
users; a Subscriptions refresh costs about (subscriptions / 50) + 4 units, and
a quota increase can be requested in the console.

Builds without a built-in client fall back to asking for a client ID and
secret on the Sign in screen.

Once signed in, the top row gains **Subscriptions** (newest uploads from the
channels you follow; Shorts and not-yet-started premieres are hidden),
**Liked** and **Playlists**, and the app opens on Subscriptions.

What the official API can't give you: YouTube's personalised Home
recommendations, Watch Later and watch history. Quota is 10,000 units a day;
a Subscriptions refresh costs about (number of subscriptions / 50) + 4, so a
few hundred refreshes a day. Tokens are stored in the app's private storage;
*Account → Sign out* revokes them.

### Settings

| Setting | Default | Notes |
|---|---|---|
| Max resolution | 1080p | The CPU budget. 1440p is unlikely to hold 60 fps. |
| Codec preference | VP9 first | ffvp9 is usually faster than dav1d at the same resolution on ARM. Try AV1 if VP9 stutters. |
| Output | Auto | *HDR* forces a PQ surface, *SDR* tone-maps on the GPU. |
| Decoder threads | auto (one per core) | |
| AV1 film grain | on | Off saves CPU on AV1. |

### Diagnostics

*Diagnostics* in the main menu shows what the display reports (HDR types,
modes, EGL colour-space extensions) and runs a **decode benchmark** on
bundled 1080p60 10-bit VP9 and AV1 clips. 66 fps or more means 1080p60 should
play smoothly; 33 fps or more means 1080p30 is fine.

## How it works

```
YouTube InnerTube (visionOS client, via NewPipeExtractor)
  → adaptive formats incl. HDR itags (VP9.2 330–337, AV1 694–702)
  → generated DASH manifest → Media3 ExoPlayer
  → SoftHdrDecoder (async, frame-threaded) → libsoftdec.so (dav1d / ffvp9)
  → 16-bit YUV planes → HdrVideoView (GLES3, R16UI textures)
  → EGL window surface RGBA_1010102 + EGL_GL_COLORSPACE_BT2020_PQ_EXT
    + SMPTE 2086 / CTA 861.3 metadata → HDMI HDR10
```

HLG videos are converted to PQ in the shader. When the display cannot do
HDR, the shader tone-maps to SDR BT.709 instead.

## Caveats

- **Not tested on a real Shield.** The decoders, YouTube extraction, the
  Media3 pipeline and the shaders were checked off-device (bit-exact decode
  of real YouTube HDR streams; shader output compared with a reference on
  Mesa). Performance on the Tegra's four A57 cores, and whether its display
  composer actually switches HDMI to HDR10 for an EGL PQ surface, could
  only be checked on the device. The Diagnostics screen and the stats
  overlay are there to tell you.
- The Shield runs a 32-bit userspace, so the armeabi-v7a libraries are the
  ones used. Both decoders have hand-written NEON for 32-bit ARM, but expect
  1080p60 to be close to the limit.
- YouTube changes its internals often, and it sometimes asks clients to "sign
  in to confirm you're not a bot". If videos stop loading, an update to
  NewPipeExtractor is usually the fix.
- The signing key in `signing/` is committed on purpose so anyone can build
  an installable update. It is for personal sideloading only.
- Licence: GPLv3 (NewPipeExtractor is GPLv3; FFmpeg is built LGPL; dav1d is
  BSD).

## Building

Requirements: JDK 17, Android SDK with NDK 29.0.14206865 and CMake 3.22.1,
plus `meson`, `ninja` and `nasm` for the native libraries.

```
cd hdrtube
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew assembleRelease        # app/build/outputs/apk/release/app-release.apk
```

The first build clones dav1d 1.5.5 and FFmpeg n9.1 into `native/src` and
cross-compiles them (`native/build_native.sh`). `-Phdrtube.abis=arm64-v8a`
limits the ABIs. The GitHub Actions workflow `.github/workflows/hdrtube.yml`
builds the same APK and uploads it as an artifact.

Tests: `./gradlew testDebugUnitTest` (Robolectric pipeline test and host
decoder tests; the live YouTube tests need `-Dhdrtube.live=true`).
