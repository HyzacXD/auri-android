# Known differences from the iOS app

## Lane 3: pipeline, frames, export
- The DNG of a photo is a second file with the same base name (`XPAN_xxxxxxxx.jpg` + `.dng`); MediaStore has no paired resource like PhotoKit.
  Because a gallery shows both, HQ RAW saves one only with "Save RAW (DNG)" on; iOS always does.
- Ultra HDR is new. Its gain map is worked out from the brightness of the finished picture (`UltraHdr`), not taken from the camera or
  from RAW headroom, so it always fits crop, rotation and frame. The viewfinder and the Lab show the picture without it.
- Not ported because iOS never calls them: `applyLunaAi`, `applyFilmGrain`, the `statsOverride` parameter.
- Viewfinder scene statistics refresh at most every 100 ms.
- Photos above 16 MP run in strips; bloom and halation are then blurred at 1/8 size. Tested equal to the whole image within 1/255.
- Authentic Lighting measures large photos from 4x block averages, then Lanczos. iOS uses Lanczos alone.
- `CiOps.colorMatrix` clamps negatives in the halation highlight extraction.
- Frames use Roboto/system mono/serif for San Francisco, SF Mono and New York, with the iOS line heights.
- The routing document counts 251 filters; the catalogue has 253 (cubeMadrid 118, portraitLeica 29).

## Lane 5: alignment, burst merge, super-resolution
- Vision's registration requests are replaced by `Registrar` (own code). Its direction is known, so the inverse candidate of iOS is gone.
- The last sub-pixel step is least squares on smoothed crops instead of a parabola through absolute errors, which was up to 0.1 px off.
- Frames are read through one combined transform (one interpolation) instead of warp, then shift.
- Proxy brightening is applied to the small copies that are compared, not to full pictures.
- 2x output may be 8192 px long (iOS 8064), because common Android sensors are 4096 px wide.
- Bursts are held as mapped files of decoded pixels; iOS decodes lazily.

## Lane 7: virtual aperture

- Depth model: the ONNX export with half-precision weights; `scripts/depth_fp16_to_fp32_graph.py` rewrote its graph to compute in float32, because ONNX Runtime 1.20 cannot run a half-precision `SkipLayerNormalization` on the CPU. Mean error against full precision 0.06 %. The quantized file does not load in this runtime.
- Photos above 16 MP are analyzed at half size and composed in rows (`ApertureEngine.lens`).
- The viewfinder reads depth input and light probe back one frame later instead of waiting for the GPU.
- Faces and people come from ML Kit instead of Vision; `DEPTH16` takes the place of LiDAR.
- The subject's outline is settled differently from iOS, because white edges frayed and glowed: distances the network invents
  between two surfaces are ignored (`ap_steady`, `settleEdge`), pixels on the outline lose the subject's light before they are
  blurred (`ap_clean`), blur taps never mix two surfaces, and the half-size outline is rounded off (`ap_composite`).

Open, on the phone: time per depth estimate (1.7 s on the emulator), then decide on a smaller input for the viewfinder.

## Lane 6: Night and Long Exposure

- Night frames are aligned in tiles of 32 pixels after a common starting transform, and each spot counts by how well it matches the reference, judged against noise measured on the burst itself. Some brightness noise is left on purpose, as grain.
- The night network runs on the GPU (`night_conv.comp`, weights read from the ONNX file), with ONNX Runtime on the CPU as fallback.
  A GPU is used only after it reproduced the bundled reference, agreed with the CPU and beat it by 10 % (`GpuTrial`; again after a
  driver, system or app update). It starts with 16-bit arithmetic and falls back to 32-bit. If a tile fails, the CPU repeats it and
  finishes the photo. After two uses in a row in which the app died, the GPU is left alone.
- Frames are aligned and scaled in one interpolation, then decoded to linear light on the GPU.
- The short highlight exposure is brightened to match the brightened anchor, not only the plain one.
- The short night frame that rescues lamps is RAW when the others are, and is matched to their brightness; iOS blends in a finished picture. Lamp detail shows with AI denoise only, the classic denoiser smooths it.
- HQ aligns in tiles and judges by the noise of the burst, as Night does; iOS has one shift for the picture and fixed limits. In dim light it takes 6 frames.
- HQ RAW takes 3 to 6 frames by light, and darker ones when highlights burn out; iOS always 3 as metered.
- RAW HDR+ and Ultra Pixel measure the noise on the burst and use the phone's numbers only when that fails, with a reserve of a half; iOS believes the phone. The limits for each pixel follow the light around it in both frames, which keeps shadows from getting darker. Development after the merge still uses the phone's numbers.
- A long exposure leaves out frames that cannot be lined up; iOS adds them unmoved.
- RAW HDR+ takes at least three darker frames when highlights burn out, also in full sun.
- Long Exposure sums live in GPU buffers instead of memory (12 to 36 bytes per pixel).
- Long Exposure uses every viewfinder frame; iOS takes ten a second. The hand is followed by up to 80 patches, with rotation, and patches on moving things are outvoted; the search on copies of 1024 px is only the fallback.
- Its exposure works like shutter priority: the scene sets the slowest shutter, the lowest ISO comes first, and only then a faster shutter. Fixed values from the Pro dials win. iOS has fixed shutter or ISO values per scene and ignores the dials.
- Neon Trails and Light Painting join a light that is split between two frames, and nothing counts as a trail that measured noise could explain. Near-white light counts up to three times in the mean.
- Neon Trails, Silky Water and Moving Crowd take a normal photo first. Its fine detail is laid over what stood still, so the result has the photo's size.
- Night watches the viewfinder for 0.4 s: a calm hand gets up to 1/3 s, a tripod up to 1 s, moving people as little as 1/40 s. iOS goes by zoom and light only.
- After a RAW merge the noise reduction knows how many frames count at each spot, so moved things are not left noisier.
- **Zero shutter lag** (the bolt in the corner of the viewfinder) lets the phone answer with a picture from the moment of the press. It is there only where it changes the photo, and off after every start.
- Beyond an aligned frame's border its edge pixels repeat in all modes; iOS adds black there for Star Trails and Starry Sky.
- The classic denoiser runs in strips of 1024 rows; its 256x256 probe samples plainly where Core Graphics filters in an undocumented way.
- As on iOS the classic denoiser smooths detail of 2-3 px inside lamps.

Open, on the phone: speed of the night network for 12 MP (about 3 trillion multiplications) and whether 16-bit arithmetic passes there; the
emulator computes everything in 32 bits. A simulation with every operation rounded to 16 bits was off by at most 0.007 (limit 0.02).

## Lane 10: library, Lab, look library, settings

- Masters are JPEG 95 on every phone, not HEIC: HEIC encoders differ too much between phones and `ExifInterface` cannot write to HEIC.
  They take about twice the space. Files, folders and sidecar fields are otherwise those of iOS.
- A recipe field that cannot be read keeps its default instead of making the photo disappear.
- After three waiting saves a capture waits for the library, so that a burst cannot fill the memory with full-size pictures.
- The depth, people and face results of the last still are kept while its pixels stay the same. Otherwise every move of a Lab slider
  would run the depth network again.
- Deleting a custom look asks first. Deleting the active one selects Original.
- Wording: "Photos" is "your gallery", "Respect Silent Switch" is "Respect Silent Mode".
- Haptics only; the audio lane adds the sounds through `UiFeedback`.

## Lane 8 — camera engine

- **Lens stops come from the real focal lengths** (vivo X300 Pro: .6, 1, 2, 3.5), not from iOS's .5/1/2/3 or 5. Hidden lenses are opened directly; if a phone
  refuses that, the logical camera with the same zoom is used.
- **Teleconverter ids are recognised and hidden.** There is no setting for them yet: their picture is upside down and needs the accessory to be tested.
- **No zero-shutter-lag RAW ring.** Six waiting RAW frames would hold 150 MB all the time. RAW 1x HDR+ takes 1 to 5 frames after the press instead (count
  from `rawBurstFrameCount`), darker when highlights burn out, then one ordinary JPEG as the fallback and as the kept original.
- **RAW needs an unzoomed lens.** Camera2 RAW always shows the whole sensor. With digital zoom the ISP picture is used and a toast says so.
- **HQ RAW and RAW HDR+ merge in the RAW domain** instead of merging three developed pictures.
- **Night exposures travel with each request**, four ahead, so the viewfinder never switches to a slow shutter and there is nothing to restore. Without a manual
  sensor four automatic frames are merged.
- **Long Exposure uses its own session** with one larger stream. Phones under 7 GB RAM get at most 2560 px on the long side.
- **Memory:** RAW frames wait in mapped files that are already deleted. Queued photos may hold 1/12 of the RAM (150 to 700 MB) besides iOS's limits of 8 and 14.
- **Authentic Lighting keeps the phone's own tone curve.** iOS can switch to Apple's global curve. Android offers only a bare sRGB curve
  instead, which drops the maker's contrast and colours and looks washed out. Photos skip the slow HDR processing (`TONEMAP_MODE_FAST`).
- **White balance presets** are Camera2's own five modes; it has no colour temperature control.
- **Tap focus ends when the phone turns by 15 degrees.** Android does not report a changed scene as iOS does.
- **Front camera photos are mirrored like the viewfinder.** On Android JPEG and viewfinder differ otherwise.
- **No depth camera** takes the place of LiDAR; the aperture effect uses the depth network.
- **Leaving the app** starts a short foreground service only while photos are still being processed.
- **Full-resolution sensor mode** (Ultra Pixel, 40 MP and more) is written for phones that offer it to other apps, but no such device was available: untested. Since 1.1 Auri asks for it in turn through the maker's own switch (Xiaomi, MediaTek), Android's mode and large sizes in the normal list, once per camera and system version, and remembers the way that worked. Only the size of the photo is checked, not whether its detail is real.
- **Sizes a camera does not list** cannot be tried: Android quietly replaces them by a listed one at most 1920 pixels wide.
- **Ultra Pixel from RAW** is new; iOS merges finished pictures. Where a lens offers RAW (unzoomed, no full-resolution mode), six RAW frames are merged at twice the size in linear light, each pixel counting mostly for the colour it measured (`RawSuperRes`), then developed like HQ RAW. One JPEG is taken along as a fallback. A DNG saved with it is the first frame alone.
- **Placeholders** are new: a photo in processing shows in the Auri Library at once, with a progress ring, in memory only. The finished photo takes its place under the same id. The gallery gets finished photos only.
- **Ultra Pixel from RAW** removes more brightness noise than HQ RAW, mostly in dark areas: at twice the size the grain is wider, and the look lifts shadows.
- **Updates** are installed from within the app (`update/Updater.kt`), after an explanation and Android's own permission. The file is checked against GitHub's checksum and Auri's signature, lies in the cache, and goes at the next start.

## Lanes 9 and 11 — camera screen, intro, overlays, sound

- **Narrow phones** (below 380 dp, the X300 Pro is one): the LIGHT button shows only its sun, and the lens buttons shrink down to 24 dp. iOS never has less than
  375 pt. Camera controls keep their size when the system font is enlarged; all other screens follow it.
- **Zoom blur when switching lenses** is only a setting on iOS: nothing there ever turns the blur on. Same here.
- **The camera closes while Auri Lab is open** (memory); it stays open under the other pages.
- **The self-timer button also stops** a running night or long exposure, and the timer's number counts down. Dragging the lever by 18 dp is one second.
- **Saving a recipe** puts palette, colour, strength and Leica style back to neutral, because the recipe now holds them; iOS applies them twice.
- **Shutter speed, ISO and manual focus** are hidden on cameras without them; the flash button on cameras without a flash.
- **The status strip wraps** into a second line instead of squeezing its labels.
- **No depth camera**, so nothing takes the place of the LiDAR switch.
- **Intro and tour** are Android's own: a computed lens whose ring the user turns (`ui/intro`), then four steps, the look menu included, done in the real camera (`ui/camera/Tour.kt`). The iOS cutscene, its pictures and its sounds are gone.
- **RAW 1× HDR+** is only in Settings → Advanced; the engine button switches between the phone's own processing and Process Zero.
- **Updates:** the app reads `update.json` from GitHub at startup; iOS has no such check.
- **Sounds** use the media volume. With "Respect Silent Mode" they play only when the ringer is on. The chord under the name in the intro is the iOS formula.
- **The process owns the camera engine**, so photos in the queue survive closing the screen.

## Lane 12 — launch surfaces and release

- **Over the lock screen** the camera works in full, unlike the iOS extension, which only leads to the app. It shows no earlier photos; the Lab, looks,
  frames and settings ask for the unlock and then open in the app. It closes when it is left.
- **Camera Control and the Action button** become the system's camera shortcut (`STILL_IMAGE_CAMERA`), a Quick Settings tile and four launcher shortcuts.
- **No `IMAGE_CAPTURE`:** other apps cannot ask Auri for a single photo. iOS has no counterpart.
- **Long exposures** carry shutter speed and ISO only when the camera reports them; the lock screen camera was checked against a PIN on the emulator.

## Neural processors

- Night AI and the depth model run on the NPU of MediaTek Dimensity chips, and of Snapdragon chips in the Snapdragon build. On other phones Night AI tries Android's NNAPI. Each way counts only once a trial in a separate process showed right results and more speed than the processor. iOS leaves that choice to Core ML.
- The flip button is drawn for Auri: SF Symbols may only be used on Apple devices.

## Changing modes

- iOS covers the viewfinder with a title ("REAL DETAILS / With Iro."). Here the picture acts out the mode for up to a second: HQ goes from coarse to fine, Long Exposure draws trails from the lights in the scene, Night lifts the dark. Only a small label names the mode.

## Samsung, OPPO, OnePlus and realme

- Reported by other camera apps, not yet confirmed with Auri: these phones lock hidden cameras and may refuse or hang on forced processing settings. Auri therefore uses only listed cameras there, reaches other lenses through the zoom of the main camera, leaves processing of single photos to the phone, and goes on to another camera when a session shows no picture (`PhoneQuirks.kt`).
- On every phone, a camera that is still busy is asked again before Auri does without RAW, and a refused photo is taken once more with plain settings.

## Video mode (Android only)

iOS Auri has no video. Everything in `video/` is new; the reasons for the main choices:

- **One camera stream.** Viewfinder, focus tracking and file use the same frame, so the screen shows what is recorded.
- **Every frame.** Android keeps only the newest frame for a viewfinder. A GPU thread that does nothing else takes each one at once and lines them up, for videos and long exposures (`FrameIntake`). While nothing is recorded the video viewfinder works in half size for 4K.
- **60 frames a second** are offered whenever the encoder manages them, also when the camera does not list them, and requested. What the camera then delivers is measured; a lens that stays slower is remembered and falls back.
- **Noise.** Off unless chosen, and never while filming: `VideoCleaner` works on the finished file, on a GPU context of low priority, and makes room when a recording begins. Each frame is merged with the clean picture so far (`VideoDenoiser`): block search, then a blend that trusts the past only within the measured noise. The search runs in the clean picture, not in the last frame: errors of 0.05 pixel a frame would otherwise add up and undo half of the gain. One to three later frames are merged the same way from the other side, which helps where something was just uncovered.
- **The original stays until the clean copy is proven:** same number of frames, same length, same colours at three moments. Only then it takes over the name; sound is copied unchanged. A list on disk survives the end of the app, and after two failed attempts a video stays as recorded. Recordings that will be cleaned get 1.6 times the bits, so that noise is still noise and not blocks.
- **Shapes.** 4:3, 3:2, 1:1 and 4:5 come from the whole 4:3 sensor where the lens is fast enough (measured, as for 60 fps), else from 16:9; 2.39:1 and 65:24 from 16:9. The cut happens in the encoder, pixel by pixel (`VideoCut`), so the stabilisation still has the rest as reserve. Full 4:3 in 4K needs a phone with 8 GB.
- **LUTs** (`ViewLuts`) change only the screen: Rec.709, more contrast, the look, or an own .cube file. For each log curve Auri writes .cube files with the same conversion, calculated from the makers' formulas.
- **Stabilisation.** The maker's own up to 30 frames a second, else Auri's: gyroscope, corrected row by row, after Karpenko et al. (2011). Whether gyroscope and camera fit together is measured in the viewfinder; where they do not, the movement of the picture is used. A recorded frame waits up to 0.4 s, so the path knows what the hand does next. Optical stabilisation stays on beside it only if the camera reports how the lens moves.
- **Log.** From the 10-bit HLG stream where camera and encoder have one, else from 8 bits with a tone curve of our own that can be undone exactly, one stop darker for the highlights; without either, from the usual picture as it is. Makers place middle grey differently, so a log picture is compared with the usual one from just before the switch until two measurements agree, and the difference is taken out of screen and file. A vivo X300 Pro needs ×0.23. When the app starts in log on a camera that was never measured, the usual picture is shown for a moment first; until then another camera of the phone lends its value (`LightLevel`). Files carry BT.709 tags, as there is no tag for log. Looks rest in log and HLG.
- **Portrait.** No switch: blur has its f-stops and shapes as for photos, and the sliders for skin and surroundings work as soon as one is moved. The person mask of ML Kit and the hue of skin, not a skin network: the free ones have no clear licence.
- **When the phone cannot keep up**, blur and portrait pause. Frames come before both.
- **Front camera** films are saved as others see the person, not mirrored like the viewfinder.

## Detail and tones beyond iOS

First tried in the separate app Auri Preview.

- **RAW HDR+ and HQ RAW** add one longer frame for the shadows when the burst is darkened. HQ RAW with four or more frames is merged from the colours the frames measured, without demosaicing (Wronski et al. 2019). Tones follow a local Laplacian filter (Paris et al. 2011, Aubry et al. 2014), so darker shadows keep their texture.
- **HQ, HQ RAW, RAW HDR+ and Ultra Pixel** measure how soft the picture is and undo that ("Polyblur", Delbracio et al. 2021). iOS sharpens by a fixed amount.
- **Night** gets its local contrast back after the shadows are lifted.
- **Silky Water** fills in the movement between frames.
- **Long Exposure** adds every frame of the camera. How long the phone takes for one is learned for each scene and decides size and frame rate, up to 60 a second (`FramePace`). iOS uses what the viewfinder happens to draw.
- **Every look:** colour tables are read between four corners instead of eight, finished photos are dithered to 8 bits. Film grain belongs to the picture instead of its pixels and is strongest in the midtones; halation is added as light. The viewfinder still shows the simple grain.
- `-Pauri.preview` still builds the separate app (`com.auri.preview`) for experiments; it never finds updates.
