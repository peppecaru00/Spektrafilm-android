/*
 * Spektrafilm for Android — RAW camera (Camera2). GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Opens a back camera with three streams: the viewfinder (a SurfaceTexture the GL preview
 * draws), a small YUV stream for the live histogram, and RAW_SENSOR at full size for the
 * shot. The shot request turns off every optional processing block Camera2 exposes (noise
 * reduction, edge enhancement, hot-pixel correction, aberration and distortion correction),
 * and the DNG is written by the platform's DngCreator with the camera's own colour matrices,
 * so the editor gets the sensor data as raw as the device allows.
 *
 * Burst mode shoots [burstFrames] RAW frames at one locked exposure and focus and merges them
 * natively ([BurstMerge]: align, then a noise-aware average) into a single Bayer DNG: less
 * noise, more bits, still no demosaic, sharpening or spatial denoise.
 */
package com.spectrafilm.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import com.spectrafilm.libraw.BurstMerge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** A back camera that can shoot RAW, with its 35mm-equivalent zoom relative to the main one. */
data class RawLens(val id: String, val equivMm: Float, val zoomLabel: String)

/** The user's exposure/focus choices. A null value means Auto. */
data class ManualSettings(
    val iso: Int? = null,
    val exposureNs: Long? = null,
    /** Diopters (1/m); 0 = infinity. */
    val focusDiopters: Float? = null,
    val evSteps: Int = 0,
)

/** What the sensor is doing right now (from the latest capture result). */
data class LiveExposure(val iso: Int = 0, val exposureNs: Long = 0, val focusDiopters: Float = 0f)

/** Limits of the open camera, for the controls. */
data class CameraRanges(
    val iso: IntRange = 100..3200,
    val exposureNs: LongRange = 100_000L..250_000_000L,
    val minFocusDiopters: Float = 0f,
    val evSteps: IntRange = 0..0,
    val evStep: Float = 1f / 3f,
    val sensorOrientation: Int = 90,
    val previewSize: Size = Size(1440, 1080),
)

class CameraRawController(private val context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("spektra-camera").apply { start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var chars: CameraCharacteristics? = null
    private var lastResult: TotalCaptureResult? = null
    private var settings = ManualSettings()
    private var histogramTick = 0
    private var rawMinFrameNs = 0L
    /** Bumped by each open, so callbacks of a superseded open leave the current camera alone. */
    private var openGen = 0
    private val mergeExecutor = Executors.newSingleThreadExecutor()
    /** Readers whose frames a running merge still reads; closed when it finishes. */
    private val mergeHolds = java.util.Collections.synchronizedMap(HashMap<ImageReader, Boolean>())

    val ranges = MutableStateFlow(CameraRanges())
    val live = MutableStateFlow(LiveExposure())
    /**
     * Centre-weighted mean of linear luminance in the preview (valid while a look is on and
     * the preview runs the flat sRGB curve): the editor's auto-exposure meter, live.
     */
    val meter = MutableStateFlow(0.184f)
    /** 64 luma bins, normalised to the tallest. */
    val histogram = MutableStateFlow(FloatArray(64))
    val error = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow(false)
    val lastShot: StateFlow<Uri?> get() = _lastShot
    private val _lastShot = MutableStateFlow<Uri?>(null)

    /** The viewfinder's look, written into each DNG ([CameraLookTag]); null for none. */
    @Volatile var lookId: String? = null
        set(v) { if (field != v) { field = v; handler.post { repeat() } } }
    /** RAW frames merged into each shot; 1 shoots a single DNG. */
    @Volatile var burstFrames = 1
    /** A burst is being merged (after its frames are in). */
    val merging = MutableStateFlow(false)
    /** Device rotation in degrees (0/90/180/270), kept current by the screen, for the DNG's orientation. */
    @Volatile var deviceRotation = 0

    /** Faces the camera sees, in preview-buffer coordinates ([NRect]). */
    val faces = MutableStateFlow<List<NRect>>(emptyList())
    /** The tapped subject; null means faces (or the camera's own choice) drive focus. */
    val target = MutableStateFlow<NRect?>(null)
    /** The tapped subject is being followed (false: held at the tapped place). */
    val tracking = MutableStateFlow(false)
    private var faceMode = CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
    private var maxAfRegions = 0
    private var maxAeRegions = 0
    private var activeArray: android.graphics.Rect? = null
    /** The AF/AE region in the repeating request. */
    private var region: NRect? = null
    private var regionFrame = 0
    private var frame = 0
    private var tracker: PatchTracker? = null

    /** Back cameras that list RAW, main first, deduplicated by focal length. */
    fun rawLenses(): List<RawLens> {
        val found = manager.cameraIdList.mapNotNull { id ->
            val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return@mapNotNull null
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_BACK) return@mapNotNull null
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return@mapNotNull null
            if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW !in caps) return@mapNotNull null
            val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return@mapNotNull null
            val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return@mapNotNull null
            id to f * 43.27f / hypot(s.width, s.height)
        }.distinctBy { it.second.roundToInt() }
        if (found.isEmpty()) return emptyList()
        // "1x" is the lens closest to a 26mm-equivalent main camera.
        val main = found.minBy { abs(it.second - 26f) }.second
        return found.sortedBy { it.second }.map { (id, mm) ->
            val z = mm / main
            val label = if (abs(z - z.roundToInt()) < 0.05f) "${z.roundToInt()}x" else "%.1fx".format(Locale.US, z)
            RawLens(id, mm, label)
        }
    }

    /** Open [lensId] and stream into [texture]. Requires the CAMERA permission. */
    @SuppressLint("MissingPermission")
    fun open(lensId: String, texture: SurfaceTexture) = handler.post {
        closeInternal()
        error.value = null
        val gen = ++openGen
        try {
            val c = manager.getCameraCharacteristics(lensId)
            chars = c
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val raw = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxBy { it.width.toLong() * it.height }
            val aspect = raw.width.toFloat() / raw.height
            val preview = map.getOutputSizes(SurfaceTexture::class.java)
                .filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f && it.width <= 1920 }
                .maxByOrNull { it.width.toLong() * it.height }
                ?: Size(1440, 1080)
            // Same aspect as the preview, so tracking boxes line up with what is on screen.
            val yuv = map.getOutputSizes(ImageFormat.YUV_420_888)
                .filter { it.width <= 640 && abs(it.width.toFloat() / it.height - aspect) < 0.02f }.maxByOrNull { it.width.toLong() * it.height } ?: Size(320, 240)
            ranges.value = CameraRanges(
                iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { it.lower..it.upper } ?: 100..3200,
                exposureNs = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                    ?.let { it.lower..minOf(it.upper, 30_000_000_000L) } ?: 100_000L..250_000_000L,
                minFocusDiopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                evSteps = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { it.lower..it.upper } ?: 0..0,
                evStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: (1f / 3f),
                sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                previewSize = preview,
            )
            faceMode = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)?.maxOrNull()
                ?: CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
            maxAfRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            maxAeRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            activeArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            clearTarget()
            region = null
            texture.setDefaultBufferSize(preview.width, preview.height)
            val surface = Surface(texture).also { previewSurface = it }
            rawMinFrameNs = map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, raw)
            // Room for a whole burst: the frames stay open until they are merged.
            rawReader = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, MAX_BURST + 1)
            yuvReader = ImageReader.newInstance(yuv.width, yuv.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ r ->
                    r.acquireLatestImage()?.use { updateHistogram(it); track(it) }
                }, handler)
            }
            manager.openCamera(lensId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (gen != openGen) { d.close(); return }
                    device = d
                    @Suppress("DEPRECATION")
                    d.createCaptureSession(
                        listOf(surface, yuvReader!!.surface, rawReader!!.surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (gen != openGen) { s.close(); return }
                                session = s; repeat()
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) { error.value = "session" }
                        },
                        handler,
                    )
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); if (device == d) device = null }
                override fun onError(d: CameraDevice, e: Int) {
                    d.close()
                    if (device == d) { device = null; error.value = "camera $e" }
                }
            }, handler)
        } catch (t: Throwable) {
            error.value = t.message ?: t.javaClass.simpleName
        }
    }

    fun update(newSettings: ManualSettings) = handler.post { settings = newSettings; repeat() }

    /** Fill in exposure and focus: Auto, or the manual values (Camera2 runs AE all-or-nothing). */
    private fun CaptureRequest.Builder.applySettings() {
        val s = settings
        val now = live.value
        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        if (s.iso == null && s.exposureNs == null) {
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, s.evSteps)
        } else {
            // One manual value fixes the other at what auto-exposure was using.
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_SENSITIVITY, s.iso ?: now.iso.takeIf { it > 0 } ?: 100)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, s.exposureNs ?: now.exposureNs.takeIf { it > 0 } ?: 16_666_666L)
        }
        if (s.focusDiopters == null) {
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        } else {
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDiopters)
        }
        if (faceMode != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF) {
            set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, faceMode)
        }
        // Continuous AF and AE both weigh this region: the tapped subject or the main face.
        region?.let { r ->
            val m = arrayOf(meteringRect(r))
            if (maxAfRegions > 0 && s.focusDiopters == null) set(CaptureRequest.CONTROL_AF_REGIONS, m)
            if (maxAeRegions > 0 && s.iso == null && s.exposureNs == null) set(CaptureRequest.CONTROL_AE_REGIONS, m)
        }
    }

    /**
     * Plain sRGB tone curve instead of the camera's contrast S-curve, so the look's LUT gets
     * scene light the way the editor gets it from the RAW. The camera's curve under the film
     * look would add contrast twice. Preview only; the RAW is untouched by tonemapping anyway.
     */
    private fun CaptureRequest.Builder.flatTonemap() {
        val modes = chars?.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: return
        when {
            CameraMetadata.TONEMAP_MODE_PRESET_CURVE in modes -> {
                set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
                set(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_SRGB)
            }
            CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in modes -> {
                val pts = FloatArray(64 * 2)
                for (i in 0 until 64) {
                    val x = i / 63f
                    val y = if (x <= 0.0031308f) x * 12.92f else 1.055f * Math.pow(x.toDouble(), 1 / 2.4).toFloat() - 0.055f
                    pts[2 * i] = x; pts[2 * i + 1] = y
                }
                set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                set(CaptureRequest.TONEMAP_CURVE, android.hardware.camera2.params.TonemapCurve(pts, pts, pts))
            }
        }
    }

    /** The crop the preview shows, in sensor active-array pixels. */
    private fun crop(): android.graphics.Rect =
        lastResult?.get(CaptureResult.SCALER_CROP_REGION) ?: activeArray ?: android.graphics.Rect(0, 0, 4000, 3000)

    private fun meteringRect(r: NRect): android.hardware.camera2.params.MeteringRectangle {
        val c = crop()
        val x = (c.left + r.l * c.width()).roundToInt().coerceIn(c.left, c.right - 1)
        val y = (c.top + r.t * c.height()).roundToInt().coerceIn(c.top, c.bottom - 1)
        val w = (r.w * c.width()).roundToInt().coerceIn(1, c.right - x)
        val h = (r.h * c.height()).roundToInt().coerceIn(1, c.bottom - y)
        return android.hardware.camera2.params.MeteringRectangle(x, y, w, h,
            android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MAX)
    }

    /**
     * Tap at a preview-buffer point: focus and meter there and follow that subject. Tapping
     * the current subject again lets go (back to faces / the camera's choice).
     */
    fun focusAt(x: Float, y: Float) = handler.post {
        val current = target.value
        if (current != null && (x to y) in current) {
            clearTarget()
            setRegion(null, force = true)
            return@post
        }
        // Square in pixels: the buffer is wider than tall, so the box is taller in 0..1 units.
        val size = ranges.value.previewSize
        val box = NRect.around(x, y, TAP_BOX, TAP_BOX * size.width / size.height)
        target.value = box
        tracker = PatchTracker(box.cx, box.cy)
        tracking.value = true
        setRegion(box, force = true)
        // Restart the continuous AF scan so it moves to the new region at once.
        if (settings.focusDiopters == null) runCatching {
            val d = device ?: return@runCatching
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface!!)
            b.applySettings()
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            session?.capture(b.build(), null, handler)
        }
    }

    private fun clearTarget() {
        target.value = null
        tracker = null
        tracking.value = false
    }

    /** Put [r] in the repeating request; small moves wait a few frames so the request isn't rebuilt every frame. */
    private fun setRegion(r: NRect?, force: Boolean = false) {
        val old = region
        val moved = when {
            old == null || r == null -> old != r
            else -> abs(old.cx - r.cx) > 0.02f || abs(old.cy - r.cy) > 0.02f || abs(old.w - r.w) > old.w * 0.25f
        }
        if (!force && (!moved || frame - regionFrame < 4)) return
        region = r
        regionFrame = frame
        repeat()
    }

    /** Follow the tapped subject on one YUV frame. */
    private fun track(img: Image) {
        frame++
        val t = tracker ?: return
        val plane = img.planes[0]
        val alive = t.update(plane.buffer, plane.rowStride, img.width, img.height)
        if (!alive) {
            tracker = null
            tracking.value = false
            return
        }
        val box = target.value ?: return
        val moved = NRect.around(t.cx, t.cy, box.w, box.h)
        target.value = moved
        setRegion(moved)
    }

    /** Faces from a preview result, as buffer boxes; with no tapped subject the largest one leads AF/AE. */
    private fun readFaces(result: TotalCaptureResult) {
        if (faceMode == CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF) return
        val c = result.get(CaptureResult.SCALER_CROP_REGION) ?: activeArray ?: return
        val found = result.get(CaptureResult.STATISTICS_FACES).orEmpty().map { f ->
            val b = f.bounds
            NRect(
                ((b.left - c.left).toFloat() / c.width()).coerceIn(0f, 1f),
                ((b.top - c.top).toFloat() / c.height()).coerceIn(0f, 1f),
                ((b.right - c.left).toFloat() / c.width()).coerceIn(0f, 1f),
                ((b.bottom - c.top).toFloat() / c.height()).coerceIn(0f, 1f),
            )
        }.filter { it.w > 0f && it.h > 0f }
        if (found != faces.value) faces.value = found
        if (target.value == null) setRegion(found.maxByOrNull { it.w * it.h })
    }

    private fun repeat() {
        val d = device ?: return
        val s = session ?: return
        runCatching {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface!!)
            b.addTarget(yuvReader!!.surface)
            b.applySettings()
            if (lookId != null) b.flatTonemap()
            s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    lastResult = result
                    readFaces(result)
                    live.value = LiveExposure(
                        result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                        result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                        result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
                    )
                }
            }, handler)
        }.onFailure { error.value = it.message }
    }

    /** The still request: every optional processing block off, the RAW reader as target. */
    private fun stillRequest(d: CameraDevice, c: CameraCharacteristics, reader: ImageReader): CaptureRequest.Builder {
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(reader.surface)
        b.addTarget(previewSurface!!)
        b.applySettings()
        // Everything optional off: the RAW keeps only what the sensor itself recorded.
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        b.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF)
        b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_OFF)
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        if (Build.VERSION.SDK_INT >= 28) {
            b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_OFF)
        }
        // The lens-shading map is metadata, not processing: DngCreator stores it for the decoder.
        b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(c))
        return b
    }

    /** Shoot one RAW frame (or a merged burst) and save it as a DNG; [lastShot] updates when it is written. */
    fun capture() = handler.post {
        val d = device ?: return@post
        val s = session ?: return@post
        val c = chars ?: return@post
        val reader = rawReader ?: return@post
        busy.value = true
        val n = burstFrames.coerceIn(1, MAX_BURST)
        if (n > 1) {
            captureBurst(s, c, reader, stillRequest(d, c, reader), n)
            return@post
        }
        val b = stillRequest(d, c, reader)
        var image: Image? = null
        var result: TotalCaptureResult? = null
        fun finishIfReady() {
            val img = image ?: return
            val res = result ?: return
            image = null
            try {
                _lastShot.value = newDng(c, res).use { dng -> saveDng { dng.writeImage(it, img) } }
            } catch (t: Throwable) {
                error.value = "save: ${t.message}"
            } finally {
                img.close()
                busy.value = false
            }
        }
        reader.setOnImageAvailableListener({ r -> image = r.acquireNextImage(); finishIfReady() }, handler)
        runCatching {
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                    result = res; finishIfReady()
                }
                override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                    busy.value = false; error.value = "capture failed"
                }
            }, handler)
        }.onFailure { busy.value = false; error.value = it.message }
    }

    /**
     * [n] identical frames with exposure and focus locked at what the viewfinder uses now (so
     * every frame matches), then merged off the camera thread into one DNG.
     */
    private fun captureBurst(s: CameraCaptureSession, c: CameraCharacteristics, reader: ImageReader, b: CaptureRequest.Builder, n: Int) {
        val now = live.value
        val iso = settings.iso ?: now.iso.takeIf { it > 0 } ?: 100
        val exposure = settings.exposureNs ?: now.exposureNs.takeIf { it > 0 } ?: 16_666_666L
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposure, rawMinFrameNs))
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, settings.focusDiopters ?: now.focusDiopters)
        val request = b.build()

        val images = ArrayList<Image>(n)
        val results = HashMap<Long, TotalCaptureResult>()
        var failed = false
        fun abort(message: String) {
            if (failed) return
            failed = true
            images.forEach { it.close() }
            images.clear()
            busy.value = false
            error.value = message
        }
        fun finishIfReady() {
            if (failed || images.size < n || results.size < n) return
            reader.setOnImageAvailableListener(null, null)
            val frames = images.toList()
            val byTime = frames.map { results[it.timestamp] }
            if (byTime.any { it == null }) { abort("burst: unmatched frames"); return }
            images.clear()
            merging.value = true
            mergeHolds[reader] = false
            mergeExecutor.execute {
                try {
                    _lastShot.value = mergeAndSave(c, frames, byTime.requireNoNulls())
                } catch (t: Throwable) {
                    error.value = "merge: ${t.message}"
                } finally {
                    frames.forEach { it.close() }
                    // The camera closed meanwhile: its reader waited for this merge.
                    if (mergeHolds.remove(reader) == true) reader.close()
                    merging.value = false
                    busy.value = false
                }
            }
        }
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            if (failed) img.close() else { images.add(img); finishIfReady() }
        }, handler)
        runCatching {
            s.captureBurst(List(n) { request }, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                    res.get(CaptureResult.SENSOR_TIMESTAMP)?.let { results[it] = res }
                    finishIfReady()
                }
                override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                    abort("capture failed")
                }
            }, handler)
        }.onFailure { abort(it.message ?: "burst") }
    }

    /** Merge the burst natively, write the DNG with the reference frame's metadata, fix its levels. */
    private fun mergeAndSave(c: CameraCharacteristics, frames: List<Image>, results: List<TotalCaptureResult>): Uri {
        val w = frames[0].width
        val h = frames[0].height
        val first = results[0]
        val black = first.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
            ?: c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
                ?.let { p -> FloatArray(4) { p.getOffsetForIndex(it % 2, it / 2).toFloat() } }
            ?: FloatArray(4)
        val white = (first.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).coerceAtLeast(1)
        val noise = first.get(CaptureResult.SENSOR_NOISE_PROFILE)
        val noiseS = noise?.map { it.first }?.average()?.toFloat() ?: 1e-4f
        val noiseO = noise?.map { it.second }?.average()?.toFloat() ?: 1e-6f
        // Spend the spare bits of the 16-bit container on the merged precision.
        var shift = 0
        while (shift < 8 && white.toLong() shl (shift + 1) <= 0xFFFF) shift++
        val out = ByteBuffer.allocateDirect(w * h * 2).order(ByteOrder.nativeOrder())
        val merged = BurstMerge.merge(
            frames.map { it.planes[0].buffer }, IntArray(frames.size) { frames[it].planes[0].rowStride },
            w, h, black, white.toFloat(), noiseS, noiseO, shift, out,
        ) ?: error("merge rejected the frames")
        frames.forEach { it.close() }  // free the camera buffers before writing

        val tmp = File(context.cacheDir, "burst_merge.dng")
        try {
            newDng(c, results[merged.reference]).use { dng ->
                tmp.outputStream().buffered().use { dng.writeByteBuffer(it, Size(w, h), out, 0) }
            }
            RandomAccessFile(tmp, "rw").use { f ->
                val map = f.channel.map(FileChannel.MapMode.READ_WRITE, 0, f.length())
                if (!DngLevels.scale(map, 1 shl shift, merged.meanFrames.toDouble().coerceAtLeast(1.0))) {
                    error("merged DNG has no CFA image")
                }
                map.force()
            }
            return saveDng { o -> tmp.inputStream().use { it.copyTo(o) } }
        } finally {
            tmp.delete()
        }
    }

    private fun jpegOrientation(c: CameraCharacteristics): Int {
        val sensor = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        return (sensor + deviceRotation + 360) % 360
    }

    private fun exifOrientation(degrees: Int): Int = when (degrees) {
        90 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90
        180 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180
        270 -> androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270
        else -> androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
    }

    private fun newDng(c: CameraCharacteristics, result: TotalCaptureResult) = DngCreator(c, result).apply {
        setOrientation(exifOrientation(jpegOrientation(c)))
        lookId?.let { setDescription(CameraLookTag.describe(it)) }
    }

    /** A new DNG in the camera album, its bytes from [write]. */
    private fun saveDng(write: (OutputStream) -> Unit): Uri {
        val name = "SPK_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".dng"
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.RELATIVE_PATH, CAMERA_RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore refused the DNG")
            try {
                resolver.openOutputStream(uri)!!.use(write)
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            }
            resolver.update(uri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
                // Galleries order their timeline by this; the scan on publish finds no
                // DateTimeOriginal in DngCreator's EXIF, so set it with the publish.
                put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            }, null, null)
            return uri
        }
        // shortcut: before Android 10 the DNG goes to the app's own Pictures folder (no
        // gallery album without the legacy storage permission); upgrade if pre-Q users ask.
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir
        val file = File(dir, name)
        file.outputStream().use(write)
        return Uri.fromFile(file)
    }

    private fun updateHistogram(img: Image) {
        if (histogramTick++ % 4 != 0) return
        val plane = img.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val bins = IntArray(64)
        var y = 0
        while (y < img.height) {
            var x = 0
            val row = y * rowStride
            while (x < img.width) {
                bins[(buf.get(row + x).toInt() and 0xFF) shr 2]++
                x += 2
            }
            y += 2
        }
        val max = bins.max().coerceAtLeast(1).toFloat()
        histogram.value = FloatArray(64) { bins[it] / max }
        meter.value = centreWeightedLinear(buf, rowStride, img.width, img.height)
    }

    /** The engine's centre_weighted meter (Gaussian, sigma 0.2 of the long edge) on sRGB-coded luma. */
    private fun centreWeightedLinear(buf: java.nio.ByteBuffer, stride: Int, w: Int, h: Int): Float {
        val m = maxOf(w, h).toFloat()
        var acc = 0.0
        var wsum = 0.0
        var y = 0
        while (y < h) {
            val ny = (y.toFloat() / h - 0.5f) * h / m
            var x = 0
            while (x < w) {
                val nx = (x.toFloat() / w - 0.5f) * w / m
                val weight = kotlin.math.exp(-(nx * nx + ny * ny) / (2 * 0.2 * 0.2))
                acc += SRGB_DECODE[buf.get(y * stride + x).toInt() and 0xFF] * weight
                wsum += weight
                x += 8
            }
            y += 8
        }
        return (acc / wsum).toFloat().coerceAtLeast(1e-4f)
    }

    private fun closeInternal() {
        runCatching { session?.close() }
        runCatching { device?.close() }
        rawReader?.let { r ->
            // A merge still reading this reader's frames closes it when done.
            val held = synchronized(mergeHolds) { mergeHolds.containsKey(r).also { if (it) mergeHolds[r] = true } }
            if (!held) runCatching { r.close() }
        }
        runCatching { yuvReader?.close() }
        runCatching { previewSurface?.release() }
        session = null; device = null; rawReader = null; yuvReader = null; previewSurface = null
    }

    fun close() = handler.post { openGen++; closeInternal() }

    fun release() {
        handler.post { closeInternal(); thread.quitSafely() }
        mergeExecutor.shutdown()  // a merge in flight still finishes and saves
    }

    companion object {
        const val CAMERA_RELATIVE_PATH = "DCIM/Spektrafilm"
        /** Most frames one burst can merge (the RAW reader holds them all). */
        const val MAX_BURST = 12
        private val SRGB_DECODE = FloatArray(256) {
            val c = it / 255f
            if (c <= 0.04045f) c / 12.92f else Math.pow((c + 0.055) / 1.055, 2.4).toFloat()
        }
        /** The tapped focus box, as a share of the frame. */
        private const val TAP_BOX = 0.12f
    }
}
