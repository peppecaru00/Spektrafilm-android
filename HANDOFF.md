# Handoff: RAW camera work, 2026-12-06 → 2026-12-07

Spektrafilm-android fork (`peppecaru00/Spektrafilm-android`), device: **OPPO Find X9 Ultra (CPH2841)**,
Snapdragon 8 Elite Gen 5, Qualcomm CamX/CHI HAL, Android 17.

| | |
|---|---|
| Last commit | `fc092483` on `main`, pushed to remote **`mine`** (never push to `origin` = upstream thetechgeekko) |
| Release | [v1.0.0-camera6](https://github.com/peppecaru00/Spektrafilm-android/releases/tag/v1.0.0-camera6) (APK signed with the committed public `debug.keystore`) |
| Previous releases | v1.0.0-camera … camera5 (2026-12-06) |
| Uncommitted | nothing except this file |

---

## 1. What was built (summary)

1. **HR button: full-resolution 50 MP RAW** on all four back lenses, combined with burst, HDR bracket,
   highlight protection and white balance.
2. **Burst / bracket merge fixes**: colour shift, purple ghosts and white squares in HDR brackets.
3. **GainMap parity fix**: the "mostly blue" HR image.
4. **Ultra-wide lens distortion correction**: RAW now gets the same correction as the viewfinder, stored in
   the DNG (Lightroom applies it) and applied by the app's own decoder.
5. Smaller editor work from the same period (in the same commit): stock recipes on film-stock change,
   Highlights sign flip, camera-scale Kelvin/tint for WB, BaselineExposure / noise-profile patching.
6. Measurements of what HR actually gains (detail, latitude), see §7.

---

## 2. HR (full-resolution) RAW capture

### 2.1 How the sensor mode is reached

Camera2 only lists the binned 12 MP RAW. The vendor HAL still streams the full-res mode when **all** of these hold:

| Piece | Value |
|---|---|
| ImageReader | `RAW10` (format 37) at the full size, **usage `0x100003`** (CPU read + RENDERSCRIPT bit; makes cameraserver skip its size rounding, otherwise "roundBufferDimensionNearest: No configurations") |
| Session | `SessionConfiguration` with **operation mode `0x8009`** (OPPO photo opmode) |
| Session parameter **and** every request | vendor key `com.oplus.engineercamera.agingtest.mode.select` = `byte[]{mode}` (created via reflection, `newRequestKey`) |
| Streams | RAW only (preview cannot run in the full-res mode). Preview session is closed for the shot and restarted afterwards. |

Without the mode-select key you only get a 12 MP image in the top-left corner of the 50 MP buffer.

### 2.2 Per-lens table (`HiResModes.kt`)

Camera ids: `0` = logical camera with physicals `[2,3,4,5]`; `2..5` can also be opened standalone.
Binned RAW sizes: cam 2 4080x3064, others 4096x3072.

| Lens | Physical id | HR size | Sensor mode | Layout | `ev` offset in table |
|---|---|---|---|---|---|
| 1x main (200 MP sensor, binned 2x2) | 2 | 8160x6128 | 12 | Bayer | 0.0 |
| 0.6x ultra-wide | 3 | 8192x6144 | 0 | Bayer | 0.98 |
| 3x (200 MP sensor) | 4 | 8192x6144 | 8 | **quad-Bayer → software remosaic** | 0.19 |
| periscope ~10x | 5 | 8192x6144 | 0 | Bayer | 0.67 |

Gated to `Build.MANUFACTURER == OPPO && MODEL == CPH2841`, SDK ≥ 29. `forLens()` resolves a logical
camera to its physical sensor by matching focal length (±0.05 mm).

Not reachable: 200 MP (mode 0 on cams 2/4) stalls the HAL; DCG (mode 7, via `com.oplus.is.from.extension=1`)
aborts the HAL on capture (`WaitPendingBuffer`). OPPO's Camera Unit SDK path to DCG is whitelist-gated (needs root).

### 2.3 Capture flow (`CameraRawController.kt`)

- `open()`: resolves `hiResMode` (StateFlow, drives the HR button) and `distortion` for the lens.
- `capture()`: if HR on, `n = burstFrames.coerceIn(1, MAX_HR_BURST = 6)` (normal `MAX_BURST = 12`), then `captureBurst(..., hr)`.
- `captureBurst()`: the 12 MP **probe** frame (for highlight protection / bracket metering) is skipped when
  `!protectHighlights || (n < 2 && !bracket)`. `shoot(exposures)` routes to `fireHiRes` or `fireBurst`.
- `fireHiRes(d, mode, exposures, focus, metered)`: closes the preview session, builds the HR session, fires
  the requests, **unpacks every RAW10 frame immediately into native buffers** (`RawUnpack.alloc` +
  `unpackRaw10`, so the ImageReader buffers go back to the HAL), restarts the preview, then runs
  `saveHiRes` on `mergeExecutor`. `closeInternal()` calls `hiResAbort` to cancel a capture in flight.
- `saveHiRes()`: quad → `remosaicQuad`; then either `mergeAndSave(...)` (n ≥ 2) or a single `writeDng(...)`
  with `BaselineExposure = log2(metered/shot) + mode.ev`.

### 2.4 Writing a 50 MP DNG (`DngResize.kt`, `writeDng`)

`DngCreator` writes only the size in the characteristics (12 MP). So:
1. DngCreator writes a **blank** 12 MP image to a temp file.
2. `DngResize.header(dng, factor…)` rewrites ImageWidth/Length, a single strip at the end,
   DefaultCropOrigin/Size, ActiveArea and the **OpcodeList2 GainMap rectangles**.
3. The 50 MP data is appended in chunks, converted to the header's byte order.
4. `DngLevels.scale(map, factor, noiseDivisor, baselineEv, readNoiseDivisor)` patches levels on the mmap.
5. `DngWarp.patch(map, distortion)` (see §5), then the file is copied into MediaStore (`DCIM/Spektrafilm`).

**Blue-image bug (fixed):** GainMap Top/Left are CFA offsets (0/1); scaling them ×2 broke the colour
parity. Fix: `if (k < 2) round((v - v%2) * f) + v%2 else round(v * f)`. Covered by `DngResizeTest` (expects `(1,0,4,8)`).

### 2.5 Native helpers (`lib/libraw`)

- `raw_unpack.h`: `unpackRaw10` (RAW10 → uint16), `remosaicQuad` (quad-Bayer → Bayer). Test: `raw_unpack_test.cpp`.
- `burst_merge_jni.cpp`: `nativeAlloc/nativeFree` (calloc + `NewDirectByteBuffer`), `SFMERGE` logcat line with the measured bracket gains.
- `RawUnpack.kt`: `alloc(bytes): ByteBuffer?`, `free(buf)`.

---

## 3. Burst / bracket merge (`burst_merge.h`)

The bracket mode: short frames at the highlight-protection exposure, long frames up to +2 EV
(`BRACKET_LONG_CAP_NS` = 1/20 s), merged with per-frame gains and inverse-variance weights.

Fixes made in this period:

| Symptom | Cause | Fix |
|---|---|---|
| Ghosts / purple areas in 6x HDR | alignment grey used a mean-capped value, so clipped colours aligned wrong | **per-sample cap** in `greyOf` |
| Colour shift between brackets (0.205 EV) | nominal exposure ratios ≠ real sensor ratios | **measured bracket gains**: median ratio on a coarse pyramid per group (`measuredGroup`), stored in `Result.gain`, logged as `SFMERGE` → now 0.008–0.02 EV |
| White squares at window edge (UW 4x HDR) | frames out of bounds at the border, or all dropped by the tile check while the long frames were clipped → white written | **border clamp** of aligned coordinates (step 2, keeps CFA phase) + **fallback** to the longest *unclipped* frame (`ok[f] = wTile>=1e-3 ? 1 : 2`; `if (anchor < 0 && fallback >= 0) merged = xs[fallback]`) |
| — | per-quad clip consistency | a quad is treated as clipped as a whole |

Measured: 8-frame bracket gives 2.2–2.6 EV less shadow noise than a single frame.

The purple line at the window edge in the 50 MP UW shot is **optical fringing** (present in a single unmerged
frame), not a merge bug. Defringe was offered, not built.

---

## 4. DNG levels (`DngLevels.kt`)

`scale(buf, factor, noiseDivisor, baselineEv = 0, readNoiseDivisor = noiseDivisor)`:
- scales black/white levels by `factor` (merges output at a higher bit depth, `1 shl shift`),
- NoiseProfile (S, O) pairs: S ÷ `noiseDivisor`, O ÷ `readNoiseDivisor` (bracket long frames lower read noise more),
- BaselineExposure (IFD0, tag 50730) += `baselineEv` (a highlight-protected burst is darker by that much).

---

## 5. Ultra-wide lens distortion

### 5.1 Findings
- `android.lens.distortion` is all zeros on every lens; no `distortionCorrection` key. The real calibration
  is a private `com.oplus.distortion.calibration` byte[3441] blob (format unknown).
- The HAL corrects YUV/preview but **not RAW**. DngCreator writes an OpcodeList3 `WarpRectilinear` with identity terms.
- LibRaw parses `rawopcodes[2]` (OpcodeList3) but never applies it.
- Only the **ultra-wide (cam 3)** differs from its preview (~230 px at the corners). Cams 2/4/5 are within 2 px → no correction.

### 5.2 Calibration method
- Debug-only `app/src/debug/.../SensorProbeActivity.kt`, calib mode:
  `adb shell am start -n com.spectrafilm.app/.SensorProbeActivity --ez calib true --es id N`
  → largest same-aspect YUV + RAW_SENSOR from **one** capture, files `files/calib_<id>_y_<w>x<h>_rs<stride>.bin`, `calib_<id>_raw_...`.
- Fit (scratch scripts, scipy, no OpenCV): grey RAW quad-mean at half res, gamma, local normalisation; YUV
  luma downscaled to the same grid; coarse zoom search, then block matching (NCC, subpixel parabola) and
  `least_squares` (soft-L1) on centre + k0..k3.

### 5.3 Model (DNG WarpRectilinear)
For each corrected pixel, the source is `src = c + d·(k0 + k1 r² + k2 r⁴ + k3 r⁶)` (+ tangential, 0 here),
with `c` relative (0..1), `r` normalised so the farthest corner is 1. Params, big-endian: `planes` (uint32),
per plane 6 doubles (kr0..kr3, kt0, kt1), then cx, cy.

**Shipping values (cam 3):** `cx 0.49335, cy 0.48725, k = [1.00372, -0.09318, 0.31744, -0.31606]`.
Residual: ≤ 1 px to r = 0.6, ~2.3 px at r 0.7, ~10 px at r 0.8–0.9 (no blocks measured past r ≈ 0.85).

**Important lesson:** the first fit (`k = [1.00511, -0.11178, 0.38439, -0.38175]`) made `r·f(r)` **fold
back** (slope < 0) beyond r ≈ 0.97. Lightroom refused the files and the gallery showed them black. The
shipping fit is constrained to slope ≥ 0.1 out to r = 1. `DngWarpTest.everyModelKeepsRisingToTheCorner`
enforces this for every table entry. A milder fit was tried and rejected (25 px off near the corners).

### 5.4 Code
- `LensDistortion.kt`: `data class LensDistortion(cx, cy, k)`, table `x9Ultra` (gated to CPH2841),
  `forLens(lensId, physicalIds, focal)`; `DngWarp.patch(dng, d)` finds IFD0 tag 51022 and overwrites
  every WarpRectilinear plane (kt = 0) + cx/cy.
- `CameraRawController`: `distortion` field set in `open()`; passed as `warp` through `fireBurst →
  mergeAndSave → writeDng` and `fireHiRes → saveHiRes → mergeAndSave/writeDng`; single shots use
  `saveDng(warp) { … }` (writes a temp `single.dng`, mmap-patches, copies to MediaStore).
- `lib/libraw/src/main/cpp/dng_warp.h`: `dngwarp::parse`, `isIdentity`, `Mapper`, `apply(img, w, h, ch, warp, threads)`,
  banded in place (B = 256 rows, ring of B + 2D + 1 original rows, D = max vertical shift + 2), bilinear, edge-clamped.
- `raw_decoder.cpp`: after `dcraw_process`, before `releaseRawStore`, if the source is a DNG whose
  ImageDescription starts with `Spektrafilm`, applies the warp to `imgdata.image` (4 channels); logs
  `sfraw: lens distortion corrected (WxH)`. Other DNGs keep their framing.

---

## 6. Other changes in the same commit (earlier sessions)

- **Film stock recipes** (`BuiltInPresets.recipeFor/applyRecipe`, `EditorSimulationPanel`): picking Portra 400,
  Gold 200, Ektar 100, CineStill 800T, Kodachrome 64 or Tri-X 400 brings its paper, grain, halation, contrast,
  filters and slide mode; a snackbar offers "Keep my settings". Built-in look groups are folded into the stocks
  (`builtInGroups = emptyMap()`).
- **Highlights sign** (`LocalTone.kt`): positive now brightens (Lightroom convention); negative recovers.
- **WB on the camera's scale** (`RawWhiteBalance.cameraNeutral / cameraKelvinTint`): Kelvin/tint ↔ camera neutral through the XYZ→camera matrix (used by the WB picker).
- Strings: `camera_hi_res` "Full-resolution RAW (%1$d MP)", `editor_sim_film_scope`, `editor_snack_reset_character`.

---

## 7. Measurements (HR vs binned)

Scene: phone facing a window.
- **1x:** real detail up to ~1.45× the 12 MP Nyquist (~20–25 MP effective); 0.6–0.8 stop cleaner deep shadows;
  no midtone or highlight gain. 50 MP noise is spatially correlated (0.35).
- **3x:** mostly remosaic jaggies; ~0.5 stop shadow gain.
- Highlights clip identically in both modes.

---

## 8. Open issues / next steps

1. **HR brightness offsets are wrong and ISO-dependent** (probably hidden digital gain in the binned mode).
   Measured vs table: 1x 0.02 (0.0), UW 0.01 (0.98!), 3x 0.13 (0.19), peri 1.57 at ISO 6400 (0.67).
   Proposed fix: measure the offset per shot against the 12 MP probe frame (median ratio, like the bracket gains)
   instead of the table. Not implemented.
2. Possible over-brightening of 12 MP high-ISO merges via BaselineExposure (unverified).
3. 3x HR remosaic quality is poor (jaggies); a better remosaic or dropping 3x HR.
4. Optional defringe for the UW purple fringe.
5. Distortion corners beyond r ≈ 0.85 are extrapolated; a calibration scene with texture in the corners would tighten it.
6. ~~16 failing unit tests~~ fixed (uncommitted): `AtomicJsonStore.write` no longer uses `AtomicFile.finishWrite`
   (which only logs a failed rename, so a save could be lost silently); it writes `<file>.new`, fsyncs, renames,
   and throws if the replace fails. `SettingsDataStoreTest` uses Okio storage (DataStore's file storage cannot
   rename over an existing file on a Windows host JVM). Full suite: 1390 tests, 0 failures.
7. A local copy of the user's old blue HR photo (11:43) exists in a scratch folder; a repaired copy was offered, not made.
8. Parked: ZSL ring buffer; DCG RAW (needs root).

---

## 9. Build, test, release

```powershell
# Paths are too long for the native build: use a subst drive
subst S: C:\Users\carus\Documents\Programmi\spektrafilm\Spektrafilm-android
```
- Debug: `cd S:\; .\gradlew.bat -q :app:assembleDebug`, install `adb install -r app/build/outputs/apk/debug/app-debug.apk` (in Git Bash prefix `MSYS_NO_PATHCONV=1`).
- Unit tests: `.\gradlew.bat -q :app:testDebugUnitTest` (1390 tests, all pass).
- Native host tests (in `lib/libraw/src/test/cpp`): `g++ -O2 -std=c++17 -I../../main/cpp <name>.cpp -pthread` for
  `burst_merge_test`, `burst_bracket_test`, `burst_bracket_colour_test`, `burst_bracket_edge_test`, `raw_unpack_test`, `dng_warp_test`; all print `ok`.
- Release: `.\gradlew.bat :app:assembleRelease "-Pandroid.injected.signing.store.file=S:\debug.keystore" "-Pandroid.injected.signing.store.password=android" "-Pandroid.injected.signing.key.alias=androiddebugkey" "-Pandroid.injected.signing.key.password=android"`, then `subst S: /D` (from PowerShell).
- Publish: `gh release create <tag> -R peppecaru00/Spektrafilm-android --target <full SHA> <apk>`.
- Useful logcat tags: `SFMERGE` (bracket gains), `sfraw` (decoder, distortion).
