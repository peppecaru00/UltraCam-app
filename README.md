<p align="center">
  <img src="icon/ultracam-icon-1024.png" width="160" alt="UltraCam icon: a red record button in clear glass">
</p>

<h1 align="center">UltraCam</h1>

<p align="center">
  <b>A cinema camera app (tuned for the OPPO Find X9 Ultra).</b><br>
  ProRes, hardware-accelerated APV 4:2:2, RAW video and open gate, developed from the sensor's own data while you film.
</p>

<p align="center">
  <a href="https://github.com/peppecaru00/UltraCam-app/releases/latest"><b>Download the APK</b></a><br>
  <sub>For the Find X9 Ultra (CPH2841). An early build: try it before you rely on it for a shoot.</sub>
</p>

<p align="center">
  <img src="docs/viewfinder.jpg" width="98%" alt="UltraCam recording in landscape, with focus, white balance, ISO, shutter and sound levels">
  <img src="docs/controls.jpg" width="49%" alt="Controls while recording: LUT, torch, false colour, peaking, grid, focus tracking and stabilizer">
  <img src="docs/luts.jpg" width="49%" alt="LUT menu while recording">
  <img src="docs/recording.jpg" width="98%" alt="UltraCam recording two people at a pool table in ProRes 4444">
  <img src="docs/frame-portrait.jpg" width="49%" alt="Frame from a ProRes 4444 clip: close-up of a person with a red cap and orange glasses">
  <img src="docs/frame-garage.jpg" width="49%" alt="Frame from a ProRes 4444 clip: a person in a red jacket in a dark garage">
</p>
<p align="center"><sub>Filmed with UltraCam in ProRes 4444 on the Find X9 Ultra. The interface is shown over frames from those clips, so the values on screen are examples.</sub></p>

The Find X9 Ultra has excellent cameras, and its stock app decides most of what happens to their picture. UltraCam takes the RAW data instead and does the rest itself: colour, noise reduction, stabilization, log curve and encoding. You choose how much of that you want, down to none at all.

> **Tuned for one phone: the OPPO Find X9 Ultra (CPH2841).** Sensor modes, noise, exposure and stabilization were measured on this phone, lens by lens. That's how UltraCam **unlocks dual conversion gain (DCG) for RAW and log video**, which Android doesn't offer to apps. [See how it works.](#how-ultracam-unlocks-dcg)

## Why use it instead of the stock camera?

This is about **video**. UltraCam doesn't take photos.

| | UltraCam | Stock camera |
|---|---|---|
| **ProRes** | 422 LT, 422, 422 HQ, 4444 and RAW | Not listed by OPPO |
| **APV 4:2:2 10-bit** | Yes, **hardware accelerated** by the phone's own APV encoder | Not listed by OPPO |
| **RAW video** | CinemaDNG, ProRes RAW and compressed UCRAW | Not listed by OPPO |
| **Open gate** | The full 4:3 sensor, on every lens | Not listed by OPPO |
| **Log** | O-Log2 and ARRI LogC3 | O-Log2 |
| **LUTs** | Import `.cube`, preview, and choose whether to burn them in | Import `.cube` and preview |
| **Dual conversion gain (DCG)** | A switch you control | No documented control |
| **Noise reduction** | Four levels, including off | No documented control |
| **Stabilization** | Off, OIS, Low, Mid, High | EIS/OIS |
| **Exposure tools** | False colour | Waveform and histogram, according to reviews |

"Not listed" means it isn't in [OPPO's specifications](https://www.oppo.com/en/smartphones/series-find-x/find-x9-ultra/specs/) or in the reviews checked in January 2027. A system update may change that.

**Stay with the stock app for** photos, 8K, Dolby Vision, slow motion above 120 fps, and zooming between lenses during a shot.

## Features

### Recording formats

| Format | Colour | Target bitrate at 4K 30 |
|---|---|---|
| H.264 | 8-bit | 150 Mb/s |
| HEVC | 8-bit or 10-bit | 180 Mb/s |
| APV (hardware accelerated) | 10-bit 4:2:2 | 600 Mb/s |
| ProRes 422 LT / 422 / 422 HQ | 10-bit 4:2:2 | 328 / 471 / 707 Mb/s |
| ProRes 4444 | 4:4:4, interpolated from RAW | 1061 Mb/s |
| ProRes RAW | Sensor data | Varies |
| UCRAW | Sensor data, lossless or smaller | Varies |
| CinemaDNG | Sensor data, uncompressed | Varies |

- **Sizes:** 1080p, 4K and open gate, plus a taller-than-4K format that keeps DCG.
- **Frame rates:** 24, 25, 30, 50 and 60 fps, and 120 fps on the 23 and 69 mm lenses. The heaviest formats stop at lower rates.
- **Curves:** O-Log2, LogC3 or Rec.709 for every 10-bit format.

**UCRAW** is UltraCam's own RAW format: one file with picture, sound and metadata. Lossless clips take roughly 30 to 70 % of the space of CinemaDNG. They play on the phone and turn into CinemaDNG there or on a computer. Dense packs them smaller again without losing anything, at up to 30 fps.

UCRAW and CinemaDNG clips also save how the phone moved, as a `.gcsv` log for [Gyroflow](https://gyroflow.xyz), and how much noise each picture has.

### Image quality

- **Dual conversion gain.** The sensor is read with a high and a low gain at once. In a dim-light test on the 23 mm lens it gave **1.35 stops less shadow noise at ISO 1600**, and 0.8 at ISO 3200. In log it stops helping at very high ISO, see [the current tests](#what-were-testing-now).
- **Noise reduction over several frames**, tuned to the measured noise of each sensor. Turn it off and the grain is yours.
- **Automatic exposure built for quality.** It uses as much real sensor gain as the highlights allow, and avoids flicker from lamps.
- **The ISO dial marks the values with the least noise in green.**
- **Gyroscope stabilization** in three strengths. Low costs no extra crop, Mid about 4 % and High about 11 %.

### Control

- Shutter, ISO, white balance in kelvin with tint, and focus, each automatic or manual
- Autofocus on the whole picture, the centre or a fixed spot
- Tracking of **eyes, faces or heads**, even from behind, on the phone's neural processor
- Tap to focus and measure light, hold to lock both
- False colour with a scale in stops that shows what each colour means and where highlights are lost
- Focus peaking, grid and torch
- Stereo level meters, and a choice of microphones: stereo, unprocessed, top or bottom

### LUTs

Load any `.cube` file and see your log picture through it. Each LUT is matched to the curve it is made for, **LogC3** or **O-Log2**, so the wrong one is never applied; when the file doesn't say, the app asks you once. Leave **Burn in** off to keep the log clip clean for grading, or turn it on to get a finished Rec.709 clip straight from the camera.

### Two modes

**NORMAL** is point and shoot: automatic settings, a clean picture and files that play everywhere. **PRO** opens everything above.

## How UltraCam unlocks DCG

With dual conversion gain, the sensor reads every pixel twice from the same exposure: once with high gain for clean shadows, once with low gain to hold the highlights. Merged, the two give one picture with more range. Both readings share the exposure, so there is no ghosting as with HDR from several shots.

The Find X9 Ultra's sensors can do this, but Android's camera interface has no setting for it and doesn't list it. UltraCam gets there in four steps:

1. **It picks the sensor mode itself.** OPPO's camera driver accepts a setting, `com.oplus.engineercamera.agingtest.mode.select`, that chooses directly how the sensor is read. UltraCam sends the number of the DCG mode measured for each lens: 27 for 23 mm, 23 for 69 mm, and 14 or 6 for 230 mm.
2. **It takes the merged RAW picture,** with 12 bits (14 on the 69 mm lens) instead of the usual 10.
3. **It corrects what the phone reports.** In these modes the white level Android gives is wrong, and the driver may quietly hold back sensor gain. UltraCam reads how much is missing and makes up for it in every frame.
4. **It develops the picture itself,** with noise values measured for DCG on each lens, into ProRes, APV, HEVC or H.264. Or it saves the RAW data as it is.

No root and no changes to the phone are needed. In PRO, a **DCG** switch turns it on and off wherever it makes a difference. The [lens table](#lenses) shows where it works.

These mode numbers belong to this phone and its current software. They don't carry over to other models, and a system update could change them. The idea came from [OP13-OCVM](https://github.com/ObyeBoss/OP13-OCVM), a project for the OnePlus 13.

## A gallery that understands your footage

Many players stutter on APV, can't open ProRes, and show log as a flat grey picture. UltraCam's own gallery is built for these files.

**Watch**
- Plays H.264, HEVC and APV (all hardware accelerated), all five kinds of ProRes, and UCRAW with its sound
- Shows log clips through Rec.709 or any of your LUTs, without changing the file
- Pinch up to 200 % or double tap to check focus, swipe to go to the next clip, drag the timeline to scrub

**Organize**
- All clips in one grid, each in its own shape, sorted by day; pinch for larger or smaller ones
- Hold to select several, then share, export or delete them together
- Codec, curve, size, frame rate, length and file size for every clip

**Export on the phone**
- Trim log and UCRAW clips and burn a LUT into them, at full or half size
- Develop UCRAW again with a new exposure, white balance or curve, or turn it into CinemaDNG
- Line up several exports: they go on in the background, show the time left and can be cancelled or repeated

CinemaDNG clips are listed too, but open in an editor on a computer.

## Liquid glass, drawn live

The interface is inspired by Apple's Liquid Glass and built from scratch for Android, with our own shaders and icons.

- **It bends the real picture.** Menus refract the live viewfinder, with a slight split of colours at the edge.
- **Its light comes from your scene.** The edge of the glass gets brighter and takes on colour from what lies next to it.
- **Choices are drops.** Drag one and it lifts off, stretches with your speed, magnifies what is below and settles with a little swing.
- **Everything moves on springs.** Menus grow out of the key you touched and flow back into it. Clips grow out of their place in the gallery.
- **It makes room for the picture.** Controls lie flat until you need them, and sink out of the way while you record in PRO. A red line around the screen shows that you're rolling.

## Lenses

| Lens | Open gate | DCG | 4K 120 |
|---|---|---|---|
| 14 mm | Yes | No | No |
| 23 mm | Yes | Up to 60 fps, not in open gate | Yes |
| 69 mm | Yes | Up to 60 fps, not in open gate | Yes |
| 230 mm | Yes | Up to 30 fps, also in open gate | No |
| Front | Yes | RAW only, up to 30 fps, not in open gate | No |

## Good to know

- **Made for one phone.** It is tuned for the Find X9 Ultra, model CPH2841. Other phones get fewer features, and nothing is tested there.
- **Heat matters.** The heaviest modes, such as 4K 60, 4K 120 and ProRes 4444, can drop frames, above all when the phone is hot.
- **ProRes has no hardware support on this phone.** UltraCam encodes it on the graphics chip and the processor. It is an independent implementation, not certified by Apple.
- **RAW clips stay raw.** They have no gyroscope stabilization or noise reduction. Both can be done later: the motion and the noise are saved with them.
- **Zoom across lenses** in NORMAL is still in development.

## Install it

Download the APK from the [latest release](https://github.com/peppecaru00/UltraCam-app/releases/latest) on your phone, open it, and allow your browser or file manager to install apps when Android asks. What changed in each version is in the [changelog](CHANGELOG.md).

## Build it

You need Android Studio with the SDK, NDK `28.2.13676358` and CMake `3.22.1`.

```sh
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

The app needs Android 13 or newer on a 64-bit ARM phone. Clips are saved in `DCIM/UltraCam`.

## UCRAW on a Windows PC

| Program | What it makes of a clip |
|---|---|
| [`tools/ucraw2mov`](tools/ucraw2mov), UCRAW converter | A log movie: O-Log2, LogC3, S-Log3, V-Log or DaVinci Intermediate, as ProRes, DNxHR, HEVC or H.264, with noise reduction if you like. Or a drive with the clips as CinemaDNG, which editors open without an export |
| [`tools/ucraw2dng`](tools/ucraw2dng) | A CinemaDNG folder |

Drop clips onto the `.exe`, or into the converter's window, which looks and works like the gallery of the app. It develops them with the same code as the phone and needs a graphics card with OpenCL and [FFmpeg](https://ffmpeg.org). Clips recorded as Fine or Small need FFmpeg 8 or newer in both programs.

The drive needs [WinFsp](https://winfsp.dev). It can only be read, and lasts until the converter is closed. Tested in DaVinci Resolve 21.

## Under the hood

Kotlin and Jetpack Compose for the interface, Camera2 for the sensor, C++ and OpenCL for developing RAW, and LiteRT on the Snapdragon's neural processor for finding heads. The head detector comes from [PINTO0309's YOLO models](https://github.com/PINTO0309/YOLO); [how it was converted](tools/heads/README.md).

## What we're testing now

*As of 1 January 2027.* UltraCam is tuned with measurements on a real phone, and the disappointing numbers belong here too.

### ISO, dynamic range and DCG: paused partway

Usable range in stops, filmed in O-Log2 with the ISO set by hand and noise reduction off. Each lens was tested in one dim room, on 23 mm with a bright window in view:

| ISO | 23 mm, DCG on | 23 mm, DCG off | 230 mm, DCG on |
|---|---|---|---|
| 400 | **13.4** | 10.9 | 12.1 |
| 800 | **12.4** | 10.9 | 11.7 |
| 1600 | **11.0** | 10.4 | 10.6 |
| 3200 | **10.2** | 10.1 | 11.7 |
| 6400 | 9.0 | **9.9** | 10.8 |
| 12,800 | 8.4 | **8.8** | 9.4 |

Bold marks the better setting on 23 mm. The 230 mm lens was filmed in a different scene, so don't compare it with the 23 mm.

What we learned:
- **DCG gives 2.5 stops more at ISO 400 on 23 mm, but is worse from ISO 6400 up.** In bright light the phone holds back sensor gain, and log with a manual ISO doesn't make up for that yet. We have an idea for a fix, still untested.
- **230 mm dips at ISO 1600.** Switching to the sensor's cleaner gain earlier should cut shadow noise, at the cost of some highlights. Not decided yet.

Still to film: 14, 69 and 230 mm without DCG, LogC3, and NORMAL against PRO under a lamp.

### 4K 60 without lost frames: better, not solved

A new way of passing frames to the graphics chip, filmed on 23 mm with Mid stabilization and the phone's high performance mode on:

| Frames lost | Before | Now |
|---|---|---|
| PRO, 5 s clips | 28 of 905 | **5 of 903** |
| NORMAL, 5 s clips | 3 of 901 | 3 of 894 |
| One 20 s clip each | 314 of 1197 | **79 of 1201** |

Long 4K 60 clips still lose frames as the phone heats up. A fair PRO comparison with high performance mode off is still to come.

### Needs eyes and hands

- ProRes 4444 clips of 40 seconds and more on a warm phone
- Long UCRAW Dense clips on a warm phone: 5 seconds of open gate at 30 fps kept every picture
- Motion logs in Gyroflow, which still needs a lens profile for each lens
- Eye and head tracking on people who walk, turn away and cross paths
- How steady each stabilizer level feels while walking, compared with the stock camera

## Help make it better

UltraCam began with one question: what can this phone's cameras really do when nothing holds them back? The answer keeps growing. The hardware APV encoder, dual gain in RAW and 4K 60 on every lens were all in the phone, but hidden from ordinary apps. **There is surely more to find, and you could be the one who finds it.**

You don't have to write code to help. Film something difficult and tell us where it breaks. If you do write code, these are good places to start:

- **Other phones:** measure their sensors and bring UltraCam to them
- **Open gate with DCG** on the 23 mm lens, which the sensor can do but the phone doesn't hand to apps
- **Zoom across lenses** without a visible jump
- **Speed:** fewer lost frames in the heaviest modes on a hot phone
- **Monitoring tools** such as a waveform or histogram
- **Real footage:** sample clips, comparisons and LUTs

Open an issue with an idea, a bug or a clip that went wrong, or send a pull request. Small ones count as much as big ones. If you've ever wished that your phone's camera would just get out of your way, come and build that camera with us.

## License

UltraCam's own code is under the [Mozilla Public License 2.0](LICENSE): use it, change it and build on it, but if you share it, your changes to these files stay open too. The head detection model is under the [MIT License](app/src/main/assets/heads.txt). Libraries, fonts and other third-party material keep their own licenses.

**Thanks to [matthew777777](https://github.com/matthew777777) and [Cinematic RAW Studio](https://github.com/matthew777777/CinematicRAWStudio-Spec).** UCRAW Dense uses their [encoder](https://github.com/matthew777777/CinematicRAWStudio-Encoder) and [decoder](https://github.com/matthew777777/CinematicRAWStudio-Decoder), under the [Apache License 2.0](app/src/main/cpp/craw/LICENSE); [what we took and changed](app/src/main/cpp/craw/NOTICE). Saving the motion and the noise with RAW clips was their idea too, in code of our own.

The converter's drive uses [WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos](https://github.com/winfsp/winfsp).

---

<sub>UltraCam is an independent project, not affiliated with OPPO, Apple or ARRI. Product names belong to their owners.</sub>
