<h1 align="center">Auri for Android</h1>

<p align="center">
  A camera and photo lab with Leica, Hasselblad, XPan and film looks. The Android version of <a href="https://github.com/HyzacXD/xpan-leica-ios">Auri for iPhone</a>.<br>
  Android 10 or later · OpenGL ES 3.1 · no network permission
</p>

## Features

- **Formats:** XPan 65:24, 4:3, 3:2, 16:9 and 1:1.
- **HQ, HQ RAW and Ultra Pixel:** several frames merged for more detail.
- **Night:** a merged stack, cleaned by a neural network on the NPU, the GPU or the processor, whichever works on the phone.
- **Long Exposure and Double Exposure:** neon trails, silky water, light painting, star trails and more.
- **Virtual Aperture:** an ƒ-stop ruler with 15 bokeh styles and sunstars.
- **Authentic Lighting:** keeps natural light and shadow.
- **RAW:** Process Zero or RAW HDR+, with an optional DNG.
- **Auri Library:** every shot keeps an ungraded master, so its look, light, aperture, crop and frame can be changed at any time.
- **253 looks and 24 frames**, your own `.cube` files, and recipes.
- **Ways in:** launcher shortcuts for four modes, a Quick Settings tile, and the system's camera shortcut, over the lock screen too.

What a phone can do depends on what its maker lets other apps use: RAW, manual exposure, single lenses and the full sensor resolution may be missing.
Settings → System → "Camera & Iro Capabilities" shows what Auri found.

## Neural processors

Night AI and the depth behind Virtual Aperture can run on the phone's NPU. Auri tries it once in a separate process and only uses it if the results are right and faster.

| Way | Chips | What runs there |
| :--- | :--- | :--- |
| LiteRT with MediaTek's library | Dimensity, where LiteRT supports the chip | Night AI and depth |
| LiteRT with Qualcomm's library | Snapdragon, only when built with `-Pauri.snapdragon`: that adds Qualcomm's own runtime (about 65 MB, Qualcomm's licence) | Night AI and depth |
| Android's NNAPI | Any phone whose maker installed a driver for it, such as Exynos or Snapdragon | Night AI |

The first way that passes is used. Where none does, the GPU and the processor do the work.

None of this has been confirmed on a real phone yet.

## Build

You need JDK 17 and the Android SDK (platform 35).

```bash
source scripts/env.sh
gradle :app:assembleRelease -Pauri.phoneOnly   # app/build/outputs/apk/release
gradle :app:testDebugUnitTest
emu_test                           # instrumented tests, only ever on emulator-5554
```

Without the `auri.release*` Gradle properties (`StoreFile`, `StorePassword`, `KeyAlias`, `KeyPassword`) the release is signed with the debug key.

| Document | About |
| :--- | :--- |
| [docs/DEVIATIONS.md](docs/DEVIATIONS.md) | Where Android differs from iOS, and why |
| [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) | Third-party licences |
