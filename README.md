# Resolution Study

Native Android app (Kotlin, no third-party libraries, no permissions). Pick an image from **Gallery**
(Android photo picker, includes Google Photos) or **Files**, or share a photo to the app from Google
Photos. Then step the slider to halve its resolution each step, down to 1 × 1. Everything happens on the device.

## Get the APK

**GitHub Actions (same way as your other apps)**

1. Create a repository and push this folder to `main`.
2. Open the repository's Actions tab, run **Build APK** (it also runs on every push).
3. Download the `ResolutionStudy-debug-apk` artifact, unzip it, and install `app-debug.apk`
   (allow installs from your file manager or browser when Android asks).

**Android Studio**

Open this folder, let Gradle sync, then Build > Build APK(s). Requires JDK 17 and Android SDK 34.
Command line: `gradle assembleDebug` (Gradle 8.9 or newer), output in `app/build/outputs/apk/debug/`.

## How it works

- Step `k` gives each side `round(original / 2^k)`, rounded half up, never below 1. The sizes are
  always computed from the original size, so rounding never accumulates. The last step is the first
  one where both sides are 1, so a 1024 × 1024 image has steps 0 to 10 (1024, 512, ... 2, 1).
- Every preview is computed from the original pixel array. A reduced image is never resized again.
- **Area averaging** (default): each output pixel is the exact area-weighted mean of the source
  region it covers, including fractional edge coverage for non-integer ratios. Colour is weighted
  by alpha, so transparent PNGs average correctly. Values are averaged as stored (sRGB), with no
  gamma conversion.
- **Nearest neighbour**: each output pixel takes the source pixel containing the output pixel's centre.
- No sharpening, denoising, tone or contrast changes. JPEG EXIF orientation is applied so the image
  is upright; that is an exact rotate/flip of whole pixels, not a resample.
- The processed preview is drawn with nearest-neighbour scaling, so output pixels stay square.
- The original preview is a smaller display copy only; the full-resolution pixels are what get processed.

## Layout

Title bar on top, one control panel at the bottom, previews fill everything between with no scrolling.
Tall photos show the two previews side by side, wide photos stack them, whichever gives the larger image.

## Saving

- **Save actual** (**Save actual resolution**): a PNG at exactly the current output size (for example 32 × 24).
- **Save zoom** (**Save enlarged preview**): the same pixels enlarged by a whole-number factor (up to about 2048 px on
  the long edge) with nearest neighbour, so each output pixel is an exact square.

Files go wherever you choose in the system save dialog.

## Files

- `Resampler.kt` - step sequence, area averaging, nearest neighbour (pure Kotlin, no Android classes)
- `PixelView.kt` - fit-to-view bitmap view with crisp nearest-neighbour enlargement
- `MainActivity.kt` - interface, image loading, slider, background rendering with cancellation, saving
