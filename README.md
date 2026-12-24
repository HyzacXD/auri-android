<h1 align="center">Auri for Android</h1>

<p align="center">
  A camera and photo lab with Leica, Hasselblad, XPan and film looks. The Android version of <a href="https://github.com/HyzacXD/xpan-leica-ios">Auri for iPhone</a>.<br>
  Android 10 or later · OpenGL ES 3.1 · goes online only for updates
</p>

## Features

- **Formats:** XPan 65:24, 4:3, 3:2, 16:9 and 1:1.
- **HQ, HQ RAW and Ultra Pixel:** several frames merged for more detail. Ultra Pixel merges RAW frames into a photo of twice the width and height where the lens offers RAW.
- **Night:** a merged stack, cleaned by a neural network on the NPU, the GPU or the processor, whichever works on the phone.
- **Long Exposure and Double Exposure:** neon trails, silky water, light painting, star trails and more.
- **Video (beta):** up to 4K and 60 fps with your look, or as S-Log3, V-Log, Apple Log, LogC3 and HLG, in 10 bits where the phone allows it, in seven shapes from 65:24 to 4:5. With stabilisation, noise reduction after the recording, LUTs for the screen and for editing, focus tracking and portrait video.
- **Virtual Aperture:** an ƒ-stop ruler with 15 bokeh styles and sunstars.
- **Light:** Authentic Lighting keeps natural light and shadow; Ultra HDR lets highlights glow on HDR screens (Android 14 or later).
- **RAW:** Process Zero, HQ RAW, or RAW HDR+ for every photo (Settings → Advanced), with an optional DNG.
- **Auri Library:** every shot keeps an ungraded master, so its look, light, aperture, crop and frame can be changed at any time.
- **253 looks and 24 frames**, your own `.cube` files, and recipes.
- **Ways in:** launcher shortcuts for four modes, a Quick Settings tile, and the system's camera shortcut, over the lock screen too.

What a phone can do depends on what its maker lets other apps use: RAW, manual exposure, single lenses and the full sensor resolution may be missing.
Settings → System → "Camera & Iro Capabilities" shows what Auri found.

## Permissions

The camera, and the microphone for the sound of videos: Auri asks for it when you first open the video mode. Without it videos are silent. Sound is recorded only while a video is.

Work in the background, for which Android does not ask: photos and the noise reduction of videos are finished after you leave the app. A notification shows it meanwhile.

The hardware report lists how the last six recordings went (settings, frame rate, lost frames). The list stays on the phone unless you share it.

## Going online

Auri reads one public file from this repository, [`update.json`](update.json), when it opens, and says so if there is a newer version. It sends nothing about you, your phone or your photos; as with any download, GitHub sees the IP address. Settings → System → "Check for Updates" turns it off. "Update Channel" is Main unless you change it, which means finished versions only; Dev also offers betas and alphas. If you open the page of a new version, Auri reads its release notes from GitHub, and it downloads and installs the version only when you tap the button. Android asks you to allow that once; you can also download it from the release page yourself. Nothing else in the app uses the network, and the usage statistics that ML Kit would send are taken out.

If Auri crashes, it offers a report the next time it opens. The report stays on the phone unless you share it or open it as a GitHub issue.

## Neural processors

Night AI and the depth behind Virtual Aperture can run on the phone's NPU. Auri tries it once in a separate process and only uses it if the results are right and faster.

| Way | Chips | What runs there |
| :--- | :--- | :--- |
| LiteRT with MediaTek's library | Dimensity, where LiteRT supports the chip | Night AI and depth |
| LiteRT with Qualcomm's library | Snapdragon, in the `-snapdragon` download (built with `-Pauri.snapdragon`): it adds Qualcomm's own runtime (about 70 MB, [Qualcomm's licence](https://softwarecenter.qualcomm.com/api/download/software/licenses/ai_model_hub/v1/LICENSE.pdf)) | Night AI and depth |
| Android's NNAPI | Any phone whose maker installed a driver for it, such as Exynos or Snapdragon | Night AI |

The first way that passes is used. Where none does, the GPU and the processor do the work. Settings → Advanced → "Use Neural Chip (NPU)" turns the NPU off, for phones where it is weak.

Confirmed on a real phone so far: Night AI and depth on a Dimensity 9500. Snapdragon, Exynos and depth on the GPU are untested.

## Build

You need JDK 17 and the Android SDK (platform 35).

```bash
source scripts/env.sh
gradle :app:assembleRelease -Pauri.phoneOnly   # app/build/outputs/apk/release
gradle :app:testDebugUnitTest
emu_test <class>                   # instrumented tests of one class, only ever on emulator-5554
scripts/test_video.sh              # the video mode: rules, GPU, files, camera and screen
scripts/test_all.sh                # all of them on fresh emulators, about an hour
scripts/blur_bench.py              # Virtual Aperture's shaders on the computer, in seconds
```

Without the `auri.release*` Gradle properties (`StoreFile`, `StorePassword`, `KeyAlias`, `KeyPassword`) the release is signed with the debug key.

| Document | About |
| :--- | :--- |
| [docs/DEVIATIONS.md](docs/DEVIATIONS.md) | Where Android differs from iOS, and why |
| [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) | Third-party licences |
