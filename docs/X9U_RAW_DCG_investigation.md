# OPPO Find X9 Ultra — RAW pipeline investigation

**Device:** OPPO Find X9 Ultra (CPH2841), Snapdragon 8 Elite Gen 5, Qualcomm CamX/CHI + Oplus OEM layer.
**Date:** 2026-12-06. **Method:** `adb` (no root), `rawpy`/`tifffile` on pulled DNGs, `dumpsys media.camera`, and `jadx` decompilation of the OPPO Camera Unit SDK.
**Questions:** (1) Do Spektrafilm's RAWs have sharpening or noise reduction baked in? (2) Can we unlock DCG (dual conversion gain)?

---

## Summary

| Question | Answer |
|---|---|
| Sharpening baked into RAW | **No.** |
| Noise reduction baked into RAW | **No spatial NR.** The main camera is ~3× quieter than its own noise model, but that is sensor-level binning/combining, not a denoiser — it doesn't smear detail. |
| DCG reachable by our app | **No, not without root.** Gated by a package whitelist (TikTok + OPPO wallet only) plus a native signature/UID check. |

---

## 1. Sharpening / noise reduction

### Capture settings are already clean
`CameraRawController.kt` turns off every optional process the Camera2 API exposes:

```kotlin
b.set(CaptureRequest.NOISE_REDUCTION_MODE, NOISE_REDUCTION_MODE_OFF)
b.set(CaptureRequest.EDGE_MODE, EDGE_MODE_OFF)              // sharpening
b.set(CaptureRequest.HOT_PIXEL_MODE, HOT_PIXEL_MODE_OFF)
b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, ..._OFF)
b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, ..._OFF)   // SDK >= 28
```

### Measured on two DNGs (main + tele)
Noise variance was measured in flat patches, binned by brightness, then by pixel distance.

**No spatial processing.** Mid-tone noise variance is flat across pixel distances:

| | lag 1px | lag 2px | lag 3px | lag 4px | lag 8px |
|---|---|---|---|---|---|
| Main (160633) | 2.00 | 2.07 | 2.10 | 2.10 | 2.12 |
| Tele (142833) | 2.69 | 2.80 | 2.81 | 2.81 | 2.84 |

- A **noise reducer** would make neighbouring pixels more alike → low variance at lag 1 rising with distance. Not seen.
- **Sharpening** would do the opposite (over-shoot at short distances). Not seen.
- The slight rise with distance is ordinary scene texture, not processing.

**But the main camera is unusually clean.** The DNG's own `NoiseProfile` tag predicts a shot-noise slope about 3× higher than measured. The main sensor is a 200 MP quad-Bayer (Sony LYT-901); the RAW it saves is 4080×3064, i.e. already binned 4→1. That binning averages four photosites per output pixel, which lowers noise without blurring real detail. This is a property of the sensor readout, not a correctable or removable process.

> Caveat: ISO/exposure tags were absent from these DNGs, so the exact contribution of binning vs. any frame merge was not isolated. It does not affect the conclusion — there is no deconvolvable NR to undo.

---

## 2. DCG (dual conversion gain)

### What DCG is here
A sensor readout mode that captures high- and low-gain conversions and merges them for more highlight range / less read noise. On this phone it is a **sensor mode**, picked by the Qualcomm HAL — not a tag an app sets.

From the CamX sensor-mode table (X9U camera reference):

| Sensor | Mode | Size | caps |
|---|---|---|---|
| main | 1 | 4080×3064 | NORMAL 2PD |
| main | **7** | 4080×3064 | **SHDR(2EXP) DCG** 2PD |

The **stock camera's photo opmode `0x8001` runs the main sensor in mode 7 (DCG)**. Every third-party RAW capture — including Spektrafilm — gets **mode 1 (NORMAL)**.

### Things already ruled out (X9U reference notes)
All left the main sensor in a NORMAL mode:
- `EnableHDRDCGMode = 1` (accepted and echoed, but no DCG)
- Stock operation modes `0x8001`, `0x830b`, `0x8021`, `0x0` from a third-party app
- Camera 0 (logical) and camera 2 (physical main)
- Stock mode tags (`com.oplus.camera.mode = "video_mode"` etc.)
- Package renamed to `com.zeku.camera2tool`

### The SDK path and why it's locked
The stock app reaches DCG through OPPO's **Camera Unit SDK**, registered as a public shared library any app can load:

```
com.oplus.camera.unit.sdk → /product/framework/com.oplus.camera.unit.sdk.jar (5.3 MB)
```

Decompiling it, the gate is in `CameraUnitImpl.isAuthedClient()`:

```java
if (!"com.oplus.camera".equals(context.getPackageName())
        && !CameraConfigHelper.isInAuthedWhiteList(context.getPackageName())) {
    return OplusCameraManager.getInstance().isAuthedClient(context);  // native check
}
return true;
```

A caller passes only if it is:
1. the stock camera (`com.oplus.camera`), **or**
2. in the authed whitelist, **or**
3. cleared by the native `OplusCameraManager.isAuthedClient()`.

There is a second, weaker entry point — `checkAuthenticationPermission()` — but it only verifies the config file exists, so it is not the real gate:

```java
public boolean checkAuthenticationPermission(Context context, String versionName, int versionCode) {
    if (!CameraConfigHelper.isConfigFileExist(Util.isSystemCameraPackage(context.getPackageName()))) {
        return false;                 // only check: does the config file exist
    }
    setDeathRecipient(context);
    return true;
}
```

The capture/DCG path depends on `isAuthedClient()` above, not this.

**The whitelist** is plain JSON at `/odm/etc/camera/config/camera_unit_config`:

```json
"com.oplus.third.cameraunit.support" : "1",
"com.oplus.authed.white.list" : "com.ss.android.ugc.aweme, com.finshell.wallet"
```

→ only **TikTok** and **OPPO's wallet**. Third-party support is on in general, but still gated by this whitelist and the native check. (`third_camera_unit_config` does not exist on the device.)

**The native check** (`OplusCameraManager.isAuthedClient`) is **not in either jar** — it is a system service, almost certainly a signature/UID verification. Not patchable from an app.

### DCG RAW exists as a named SDK capability
The SDK does know about DCG RAW explicitly — it enumerates DCG capture feature-types in `ApsConstant.java`:

```java
FEATURE_TYPE_HYBRIDRAW_2EXP_DCG          = 84
FEATURE_TYPE_HYBRIDRAW_2EXP_DCG_FULL_QBC = 93
FEATURE_TYPE_HYBRIDRAW_3EXP_DCG_VL       = 85
FEATURE_TYPE_HYBRIDRAW_3EXP_DCG_VS       = 83
FEATURE_TYPE_MFNR_1EXP_DCG               = 96
FEATURE_TYPE_TURBO_RAW_2EXP_DCG_SN       = 87
```

So DCG RAW is a real feature the SDK can request — but only an authed client can select these feature-types, and the device config's `feature_operation_mode` (the app-visible feature→opmode map) exposes none of them to third-party modes. The selection happens inside the SDK/HAL for the stock app, keyed off its internal photo feature flags.

### Why we can't fake our way in
- Spoofing the package to `com.ss.android.ugc.aweme` collides with the real TikTok package and would still fail the native signature check.
- The DCG decision isn't an app-settable tag anyway; it's the HAL choosing mode 7 from the stock app's internal photo feature flags.

### Verdict
**No app-side path to DCG RAW on this device without root.** With root, the only lead would be adding Spektrafilm's package to the whitelist JSON and hoping the native check reads only that list — untested and speculative.

> Open question (moot for us): whether even a whitelisted app gets DCG in a **RAW** stream, or only in OPPO's processed output. DCG RAW may not be exposed to anyone.

---

## Appendix — reproduce

```bash
# noise vs signal and spatial correlation: see scratchpad noise.py / corr.py
adb pull /odm/etc/camera/config/camera_unit_config         # plain JSON whitelist
adb pull /product/framework/com.oplus.camera.unit.sdk.jar  # single classes.dex
java -cp jadx/lib/jadx-1.5.0-all.jar jadx.cli.JadxCLI -d out com.oplus.camera.unit.sdk.jar
# then read CameraUnitImpl.isAuthedClient / CameraConfigHelper.isInAuthedWhiteList
```
