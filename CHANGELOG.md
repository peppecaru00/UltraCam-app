# Changelog

The APK of each version is on the [releases page](https://github.com/peppecaru00/UltraCam-app/releases), and its exact source is under the tag of the same name. `main` also contains the zoom across lenses, which isn't finished and isn't in any release.

## 0.1.4 (2027-01-02)

**New**
- Clearer glass: menus pour out of the key you touch and flow back into it.
- A new player: play, timeline and sound are in one bar that grows while you hold it. Pinch to zoom up to 200 %, double tap for 100 %, swipe for the next clip.
- The gallery shows every clip whole, with rounded corners. Pinch for one to four columns; the size is kept.
- UCRAW Dense: smaller RAW clips without losing anything, at up to 30 fps. It uses the encoder and decoder of [Cinematic RAW Studio](https://github.com/matthew777777/CinematicRAWStudio-Spec).
- RAW clips save how the phone moved and how much noise each picture has.
- [UCRAW converter](tools/ucraw2mov) for Windows: turns UCRAW into log movies, or shows the clips as CinemaDNG on a drive.

**Changed**
- Moving glass bends the picture below it and splits its colours at the edge.
- The glass in the LUT menu glides in step with its row, and long LUT names are shortened in the middle.

**Good to know**
- Older versions can't open UCRAW Dense clips.

## 0.1.3 (2027-01-01)

**New**
- A scale for false colour: a slim bar shows what each colour means, in stops above or below middle grey. Its mark for lost highlights moves with the lens, ISO, DCG and white balance.

## 0.1.2 (2027-01-01)

**New**
- LUTs match their log curve: one made for LogC3 is only used on LogC3, and one for O-Log2 only on O-Log2. LUTs for the log of other cameras can't be added any more.

**Fixed**
- False colour marked some areas as red and yellow although nothing was lost.
- A menu opened while another one was closing could come out of the wrong key.
- A menu that is closing no longer takes taps.
- The red line around the screen while recording has smoother corners.

## 0.1.1 (2027-01-01)

**Fixed**
- The front camera's viewfinder works like a mirror. Before, it tilted the wrong way, and touches and face marks landed on the wrong side.

## 0.1 (2027-01-01)

The first public build.
