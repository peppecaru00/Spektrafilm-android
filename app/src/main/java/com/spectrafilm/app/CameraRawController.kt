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
import android.content.ContentUris
import android.graphics.Bitmap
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
import com.spectrafilm.libraw.RawUnpack
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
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
import kotlin.math.log2
import kotlin.math.roundToInt

/**
 * A back camera that can shoot RAW, with its 35mm-equivalent zoom relative to the main one.
 * [logicalId] is set for a lens that only exists inside a logical multi-camera (Pixels hide
 * their ultra-wide and tele this way): it is opened through that camera.
 */
data class RawLens(val id: String, val equivMm: Float, val zoomLabel: String, val logicalId: String? = null)

/** The user's exposure/focus choices. A null value means Auto. */
data class ManualSettings(
    val iso: Int? = null,
    val exposureNs: Long? = null,
    /** Diopters (1/m); 0 = infinity. */
    val focusDiopters: Float? = null,
    val evSteps: Int = 0,
    /** White balance; null = auto. Tint is the editor's green multiplier (1 = on the locus). */
    val wbKelvin: Float? = null,
    val wbTint: Float? = null,
)

/** What the sensor is doing right now (from the latest capture result). */
data class LiveExposure(
    val iso: Int = 0, val exposureNs: Long = 0, val focusDiopters: Float = 0f,
    val wbKelvin: Float = 5500f, val wbTint: Float = 1f,
)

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
    /**
     * The histogram stream's frames are returned on their own thread: on the camera thread they
     * wait behind a capture() call, and the HAL, out of buffers for that stream, stalls every
     * request (a full second each) until they are, delaying the shot by seconds.
     */
    private val analysisThread = HandlerThread("spektra-analysis").apply { start() }
    private val analysisHandler = Handler(analysisThread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var chars: CameraCharacteristics? = null
    private var lastResult: TotalCaptureResult? = null
    /** XYZ -> camera matrix of the open lens, for Kelvin/tint <-> WB gains (null: no calibration). */
    private var camXyz: DoubleArray? = null
    /** The colour matrix auto WB last used; manual WB keeps it and only changes the gains. */
    private var awbTransform: android.hardware.camera2.params.ColorSpaceTransform? = null
    /** The hidden physical lens the streams go to, when the open camera is its logical parent. */
    private var physicalId: String? = null
    /** The camera id actually opened (the logical parent for a hidden lens). */
    private var openedId: String? = null
    /** The open lens's distortion the viewfinder is corrected for, written into its DNGs. */
    @Volatile private var distortion: LensDistortion? = null
    /** [NoiseCalibration] of the open lens: every DNG's NoiseProfile is divided by it. */
    @Volatile private var noiseCalibration = NoiseCalibration.NONE
    /** The HR capture in flight: aborts it (no preview restart) when the camera closes. */
    private var hiResAbort: (() -> Unit)? = null
    /**
     * Zero shutter lag: the viewfinder streams RAW too, and the newest [ZSL_FRAMES] frames wait
     * here (oldest first, camera thread) with their results, so a shot uses frames taken before
     * the press. A shot that needs other frames (darkened for highlights, bracket, HR) pauses
     * the stream ([zslPaused]) until it is done.
     */
    private val ring = ArrayDeque<Image>()
    private val ringResults = LinkedHashMap<Long, CaptureResult>()
    private var zslPaused = false
    private val ringListener = ImageReader.OnImageAvailableListener { r ->
        val img = r.acquireNextImage() ?: return@OnImageAvailableListener
        if (zslPaused) { img.close(); return@OnImageAvailableListener }
        ring.addLast(img)
        while (ring.size > ZSL_FRAMES) ring.removeFirst().close()
    }
    /** Hidden physical lens id -> the logical camera that opens it (from [rawLenses]). */
    private val lensParents = HashMap<String, String>()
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
    /** RAW frames merged into each shot; 1 shoots a single DNG, [BURST_AUTO] picks by the light ([autoBurstFrames]). */
    @Volatile var burstFrames = BURST_AUTO
    /** Frames the last shot took (Auto's pick). */
    val shotFrames = MutableStateFlow(1)
    /** Darken bursts for clipped highlights (even in full manual); off = shoot as set. */
    @Volatile var protectHighlights = true
    /** Bursts bracket: short frames for the highlights, long ones for the shadows. */
    @Volatile var bracketed = false
    /** Shoot the open lens's full-resolution sensor mode ([hiResMode]) instead of the binned RAW. */
    @Volatile var hiRes = false
    /** Before the first shot: the newest photo in the camera album, so the thumbnail is never empty. */
    fun loadLatestShot() = handler.post {
        if (_lastShot.value != null || Build.VERSION.SDK_INT < 29) return@post
        runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Images.Media._ID),
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?", arrayOf("$CAMERA_RELATIVE_PATH%"),
                "${MediaStore.Images.Media.DATE_ADDED} DESC",
            )?.use { c ->
                if (c.moveToFirst()) {
                    _lastShot.compareAndSet(null, ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)))
                }
            }
        }
    }

    /** JPEG-mode shots saved and still developing. */
    val developing = MutableStateFlow(0)
    /** Develop each shot into a JPEG ([CameraJpeg]) in place of keeping the DNG. */
    @Volatile var jpeg = false
    /** The open lens's full-resolution mode; null when it has none (then [hiRes] does nothing). */
    val hiResMode = MutableStateFlow<HiResMode?>(null)
    /** A burst is being merged (after its frames are in). */
    val merging = MutableStateFlow(false)
    /** EV the last burst was darkened to protect highlights (0 when none). */
    val underexposeEv = MutableStateFlow(0f)
    /** EV the last bracket's long frames were brightened by (0 when not bracketed). */
    val overexposeEv = MutableStateFlow(0f)
    /** Device rotation in degrees (0/90/180/270), kept current by the screen, for the DNG's orientation. */
    @Volatile var deviceRotation = 0

    /** Faces the camera sees, in preview-buffer coordinates ([NRect]). */
    val faces = MutableStateFlow<List<NRect>>(emptyList())
    /** The tapped subject; null means faces (or the camera's own choice) drive focus. */
    val target = MutableStateFlow<NRect?>(null)
    /** Single AF on the tapped box is still scanning (false once focus has locked). */
    val tracking = MutableStateFlow(false)
    private var faceMode = CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
    private var maxAfRegions = 0
    private var maxAeRegions = 0
    private var activeArray: android.graphics.Rect? = null
    /** The AF/AE region in the repeating request. */
    private var region: NRect? = null
    private var regionFrame = 0
    @Volatile private var frame = 0  // written on the analysis thread

    /**
     * Back cameras that list RAW, main first, deduplicated by focal length: the listed cameras,
     * then the physical lenses hidden inside logical multi-cameras (a listed id wins a tie).
     */
    fun rawLenses(): List<RawLens> {
        val listed = manager.cameraIdList.toList()
        val hidden: List<Pair<String, String?>> = if (Build.VERSION.SDK_INT < 28) emptyList() else listed.flatMap { id ->
            val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return@flatMap emptyList()
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_BACK) return@flatMap emptyList()
            c.physicalCameraIds.filter { it !in listed }.map { it to id }
        }.distinctBy { it.first }
        val found = (listed.map { it to (null as String?) } + hidden).mapNotNull { (id, parent) ->
            val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return@mapNotNull null
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_BACK) return@mapNotNull null
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return@mapNotNull null
            if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW !in caps) return@mapNotNull null
            val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return@mapNotNull null
            val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return@mapNotNull null
            Triple(id, f * 43.27f / hypot(s.width, s.height), parent)
        }.distinctBy { it.second.roundToInt() }
        lensParents.clear()
        found.forEach { (id, _, parent) -> if (parent != null) lensParents[id] = parent }
        if (found.isEmpty()) return emptyList()
        // "1x" is the lens closest to a 26mm-equivalent main camera.
        val main = found.minBy { abs(it.second - 26f) }.second
        return found.sortedBy { it.second }.map { (id, mm, parent) ->
            val z = mm / main
            val label = if (abs(z - z.roundToInt()) < 0.05f) "${z.roundToInt()}x" else "%.1fx".format(Locale.US, z)
            RawLens(id, mm, label, parent)
        }
    }

    /** Open [lensId] and stream into [texture]. Requires the CAMERA permission. */
    @SuppressLint("MissingPermission")
    fun open(lensId: String, texture: SurfaceTexture) = handler.post {
        closeInternal()
        error.value = null
        val gen = ++openGen
        try {
            // A hidden physical lens opens through its logical camera, every stream routed to it;
            // its own characteristics drive the sizes, the controls and the DNG.
            val parent = lensParents[lensId]
            physicalId = if (parent != null) lensId else null
            val c = manager.getCameraCharacteristics(lensId)
            chars = c
            val opened = parent ?: lensId
            openedId = opened
            val physicals = if (Build.VERSION.SDK_INT >= 28) manager.getCameraCharacteristics(opened).physicalCameraIds else emptySet()
            val focalOf = { id: String ->
                runCatching { manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() }.getOrNull()
            }
            hiResMode.value = HiResModes.forLens(lensId, physicals, focalOf)
            distortion = LensDistortion.forLens(lensId, physicals, focalOf)
            noiseCalibration = NoiseCalibration.forLens(lensId, physicals, focalOf)
            camXyz = cameraXyz(c)
            awbTransform = null
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: manager.getCameraCharacteristics(parent ?: lensId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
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
            previewSurface = Surface(texture)
            rawMinFrameNs = map.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, raw)
            // Room for a whole burst: the frames stay open until they are merged.
            // Room for a whole burst plus the few streamed frames still in flight when it starts.
            rawReader = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, MAX_BURST + 5).apply {
                setOnImageAvailableListener(ringListener, handler)
            }
            yuvReader = ImageReader.newInstance(yuv.width, yuv.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ r ->
                    r.acquireLatestImage()?.use { updateHistogram(it); frame++ }
                }, analysisHandler)
            }
            manager.openCamera(opened, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (gen != openGen) { d.close(); return }
                    device = d
                    startSession(d, gen)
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

    /** The viewfinder session: preview, histogram and RAW streams, routed to the hidden lens if any. */
    private fun startSession(d: CameraDevice, gen: Int) {
        val surfaces = listOf(previewSurface ?: return, yuvReader?.surface ?: return, rawReader?.surface ?: return)
        val physical = physicalId
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (gen != openGen) { s.close(); return }
                session = s; repeat()
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { error.value = "session" }
        }
        runCatching {
            if (physical != null && Build.VERSION.SDK_INT >= 28) {
                val outputs = surfaces.map {
                    android.hardware.camera2.params.OutputConfiguration(it).apply { setPhysicalCameraId(physical) }
                }
                @Suppress("DEPRECATION")
                d.createCaptureSessionByOutputConfigurations(outputs, callback, handler)
            } else {
                @Suppress("DEPRECATION")
                d.createCaptureSession(surfaces, callback, handler)
            }
        }.onFailure { error.value = it.message ?: "session" }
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
            // A tapped point is focused once and held (single AF); otherwise focus is continuous.
            set(CaptureRequest.CONTROL_AF_MODE,
                if (target.value != null) CaptureRequest.CONTROL_AF_MODE_AUTO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        } else {
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDiopters)
        }
        val m = camXyz
        if ((s.wbKelvin != null || s.wbTint != null) && m != null) {
            // One manual value fixes the other at what auto WB was using.
            val n = RawWhiteBalance.cameraNeutral(s.wbKelvin ?: now.wbKelvin, s.wbTint ?: now.wbTint, m)
            val g = floatArrayOf((1 / n[0]).toFloat(), 1f, (1 / n[2]).toFloat())
            val lo = g.min().coerceAtLeast(1e-3f)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            set(CaptureRequest.COLOR_CORRECTION_GAINS,
                android.hardware.camera2.params.RggbChannelVector(g[0] / lo, g[1] / lo, g[1] / lo, g[2] / lo))
            awbTransform?.let {
                set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it)
            }
        } else {
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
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
     * Tap at a preview-buffer point: meter there and focus once (single AF), holding that focus.
     * Tapping the box again lets go (back to continuous AF, faces / the camera's choice).
     */
    fun focusAt(x: Float, y: Float) = handler.post {
        val current = target.value
        if (current != null && (x to y) in current) {
            clearTarget()
            afTrigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)  // unlock the held focus
            setRegion(null, force = true)
            return@post
        }
        // Square in pixels: the buffer is wider than tall, so the box is taller in 0..1 units.
        val size = ranges.value.previewSize
        val box = NRect.around(x, y, TAP_BOX, TAP_BOX * size.width / size.height)
        target.value = box
        tracking.value = settings.focusDiopters == null  // focusing until the AF state settles
        setRegion(box, force = true)
        if (settings.focusDiopters == null) afTrigger(CaptureRequest.CONTROL_AF_TRIGGER_START)
    }

    /** One preview request carrying an AF trigger (start a single scan, or cancel a lock). */
    private fun afTrigger(trigger: Int) {
        runCatching {
            val d = device ?: return@runCatching
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(previewSurface!!)
            b.applySettings()
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
            session?.capture(b.build(), null, handler)
        }
    }

    private fun clearTarget() {
        target.value = null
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


    /** The part of [r] that belongs to the lens shot with: the physical lens's own result if routed. */
    private fun resultFor(r: TotalCaptureResult): CaptureResult {
        val id = physicalId ?: return r
        @Suppress("DEPRECATION")
        val physical = when {
            Build.VERSION.SDK_INT >= 31 -> r.physicalCameraTotalResults[id]
            Build.VERSION.SDK_INT >= 28 -> r.physicalCameraResults[id]
            else -> null
        }
        return physical ?: r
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
            val withRaw = !zslPaused && rawReader != null
            if (withRaw) {
                b.addTarget(rawReader!!.surface)
                // As the still request: the shading map goes into the DNG, the RAW stays unfixed.
                b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                b.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF)
            }
            b.applySettings()
            if (lookId != null) b.flatTonemap()
            s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    lastResult = result
                    if (withRaw) resultFor(result).let { lens ->
                        lens.get(CaptureResult.SENSOR_TIMESTAMP)?.let { ringResults[it] = lens }
                        while (ringResults.size > 4 * ZSL_FRAMES) ringResults.remove(ringResults.keys.first())
                    }
                    readFaces(result)
                    val lens = resultFor(result)
                    // The tapped box shows "focusing" until single AF settles.
                    if (tracking.value && target.value != null) {
                        val af = lens.get(CaptureResult.CONTROL_AF_STATE)
                        if (af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                            tracking.value = false
                        }
                    }
                    val prev = live.value
                    val wb = if (settings.wbKelvin == null && settings.wbTint == null) {
                        // Auto WB: remember its matrix, and read its gains back as Kelvin/tint.
                        lens.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { awbTransform = it }
                        val g = lens.get(CaptureResult.COLOR_CORRECTION_GAINS)
                        val m = camXyz
                        if (g != null && m != null) {
                            val green = (g.greenEven + g.greenOdd) / 2.0
                            RawWhiteBalance.cameraKelvinTint(doubleArrayOf(green / g.red, 1.0, green / g.blue), m)
                        } else null
                    } else {
                        (settings.wbKelvin ?: prev.wbKelvin) to (settings.wbTint ?: prev.wbTint)
                    } ?: (prev.wbKelvin to prev.wbTint)
                    live.value = LiveExposure(
                        lens.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                        lens.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                        lens.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
                        wb.first, wb.second,
                    )
                }
            }, handler)
        }.onFailure { error.value = it.message }
    }

    /** The still request: every optional processing block off, the RAW reader as target. */
    private fun stillRequest(d: CameraDevice, c: CameraCharacteristics, vararg targets: Surface): CaptureRequest.Builder {
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        targets.forEach { b.addTarget(it) }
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

    private var nextShot = 0  // main thread
    /** The shot being taken; a new one cannot start until the last is saved ([busy]). */
    @Volatile private var shotSeq = 0
    /** JPEG mode: each shot's instant preview in the gallery ([preview]), filled in once developed. */
    private val placeholders = java.util.concurrent.ConcurrentHashMap<Int, CompletableDeferred<Uri?>>()

    /**
     * Shoot one RAW frame (or a merged burst) and save it as a DNG; [lastShot] updates when it is
     * written. Returns the shot's id for its [preview].
     */
    fun capture(): Int {
        val id = ++nextShot
        if (jpeg) placeholders[id] = CompletableDeferred()
        handler.post { shoot(id) }
        return id
    }

    /** The viewfinder frame of shot [id]: into the gallery at once (JPEG mode), the developed JPEG replaces it. */
    fun preview(id: Int, frame: Bitmap) {
        placeholders[id]?.let { CameraJpeg.writePreview(context, frame, it) }
    }

    /** A shot that will not publish (or earlier ones that failed): its preview leaves the gallery. */
    private fun dropPlaceholders(upTo: Int) {
        placeholders.keys.filter { it <= upTo }.forEach { k -> placeholders.remove(k)?.let { CameraJpeg.discard(context, it) } }
    }

    private fun shoot(id: Int) {
        // A second tap queued before the first shot marked itself busy.
        if (busy.value) return placeholders.remove(id)?.let { CameraJpeg.discard(context, it) } ?: Unit
        dropPlaceholders(id - 1)
        shotSeq = id
        val d = device ?: return dropPlaceholders(id)
        val s = session ?: return dropPlaceholders(id)
        val c = chars ?: return dropPlaceholders(id)
        val reader = rawReader ?: return dropPlaceholders(id)
        val preview = previewSurface ?: return dropPlaceholders(id)
        busy.value = true
        val hr = if (hiRes) hiResMode.value else null
        val frames = if (burstFrames == BURST_AUTO) {
            autoBurstFrames(settings.iso ?: live.value.iso, settings.exposureNs ?: live.value.exposureNs)
        } else burstFrames
        val max = if (hr != null) MAX_HR_BURST else MAX_BURST
        val n = frames.coerceIn(1, max)
        shotFrames.value = n
        val autoMax = if (burstFrames == BURST_AUTO) max else n
        var clipped: Float? = null
        if (hr == null) {
            // The newest streamed frame meters the highlights at once (no probe frame to wait for).
            val white = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
            clipped = ring.lastOrNull()?.let { rawClippedFraction(it, white) }
            val needsOther = (bracketed && n >= 3) || (protectHighlights && highlightProtectionEv(clipped ?: 0f, n) > 0.0)
            if (clipped != null && !needsOther) takeFromRing(n)?.let {
                val ageMs = (android.os.SystemClock.elapsedRealtimeNanos() - it.last().first.timestamp) / 1_000_000
                android.util.Log.i("SpektraCam", "zsl shot frames=$n newestAgeMs=$ageMs clipped=$clipped")
                shootFromRing(c, it); return
            }
            android.util.Log.i("SpektraCam", "zsl skipped frames=$n ring=${ring.size} clipped=$clipped other=$needsOther")
        }
        pauseZsl()
        if (n > 1 || hr != null) {
            captureBurst(d, s, c, reader, stillRequest(d, c, reader.surface, preview), n, hr, autoMax, clipped)
            return
        }
        val b = stillRequest(d, c, reader.surface, preview)
        // Keyed by timestamp: a frame streamed before the pause may still arrive first.
        val images = HashMap<Long, Image>()
        var result: CaptureResult? = null
        fun finishIfReady() {
            val res = result ?: return
            val img = images.remove(res.get(CaptureResult.SENSOR_TIMESTAMP)) ?: return
            images.values.forEach { it.close() }
            images.clear()
            try {
                published(newDng(c, res).use { dng -> saveDng(distortion, noiseCalibration) { dng.writeImage(it, img) } })
            } catch (t: Throwable) {
                error.value = "save: ${t.message}"
            } finally {
                img.close()
                idle()
            }
        }
        reader.setOnImageAvailableListener({ r -> r.acquireNextImage()?.let { images[it.timestamp] = it }; finishIfReady() }, handler)
        runCatching {
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                    result = resultFor(res); finishIfReady()
                }
                override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                    idle(); error.value = "capture failed"
                }
            }, handler)
        }.onFailure { idle(); error.value = it.message }
    }

    /** The newest [n] streamed frames with their results (removed from the ring), or null if fewer. */
    private fun takeFromRing(n: Int): List<Pair<Image, CaptureResult>>? {
        val ready = ring.filter { ringResults.containsKey(it.timestamp) }
        if (ready.size < n) return null
        val picked = ready.takeLast(n)
        ring.removeAll(picked)
        return picked.map { it to ringResults.getValue(it.timestamp) }
    }

    private fun flushRing() {
        ring.forEach { runCatching { it.close() } }
        ring.clear()
        ringResults.clear()
    }

    /** RAW leaves the viewfinder stream until [idle]: the shot's own frames come through the reader. */
    private fun pauseZsl() {
        if (zslPaused) return
        zslPaused = true
        flushRing()
        repeat()
    }

    /** The shot is done: ready for the next, the RAW stream back on. */
    private fun idle() {
        busy.value = false
        handler.post {
            if (!zslPaused || busy.value) return@post  // a newer shot resumes it when it is done
            zslPaused = false
            flushRing()
            rawReader?.setOnImageAvailableListener(ringListener, handler)
            repeat()
        }
    }

    /** Save streamed [frames] (taken before the press): one as is, more merged like a burst. */
    private fun shootFromRing(c: CameraCharacteristics, frames: List<Pair<Image, CaptureResult>>) {
        underexposeEv.value = 0f
        overexposeEv.value = 0f
        if (frames.size == 1) {
            val (img, res) = frames[0]
            try {
                published(newDng(c, res).use { dng -> saveDng(distortion, noiseCalibration) { dng.writeImage(it, img) } })
            } catch (t: Throwable) {
                error.value = "save: ${t.message}"
            } finally {
                img.close()
                idle()
            }
            return
        }
        val w = frames[0].first.width
        val h = frames[0].first.height
        // Copied out so the reader's buffers go straight back to the stream.
        val bufs = ArrayList<ByteBuffer>(frames.size)
        try {
            for ((img, _) in frames) {
                val buf = RawUnpack.alloc(w.toLong() * h * 2) ?: error("out of memory")
                bufs.add(buf)
                val p = img.planes[0]
                val src = p.buffer.duplicate()
                for (y in 0 until h) {
                    src.limit(y * p.rowStride + w * 2)
                    src.position(y * p.rowStride)
                    buf.put(src)
                }
                buf.rewind()
            }
        } catch (t: Throwable) {
            bufs.forEach { RawUnpack.free(it) }
            error.value = "burst: ${t.message}"
            idle()
            return
        } finally {
            frames.forEach { it.first.close() }
        }
        val results = frames.map { it.second }
        val newest = results.last()
        val metered = (newest.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100).toDouble() * (newest.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 1L)
        val warp = distortion
        merging.value = true
        mergeExecutor.execute {
            var freed = false
            try {
                published(mergeAndSave(c, bufs, IntArray(bufs.size) { w * 2 }, w, h, results, metered, warp = warp) {
                    bufs.forEach { RawUnpack.free(it) }
                    freed = true
                })
            } catch (t: Throwable) {
                error.value = "merge: ${t.message}"
            } finally {
                if (!freed) bufs.forEach { RawUnpack.free(it) }
                merging.value = false
                idle()
            }
        }
    }

    /**
     * [n] identical frames with exposure and focus locked at what the viewfinder uses now (so
     * every frame matches), then merged off the camera thread into one DNG. In auto exposure
     * (unless [protectHighlights] is off) one RAW probe frame first meters the clipped highlights, and the burst is darkened for
     * them (ISO first, same light gathered, then shutter); the merge pays the noise back.
     * Auto ([autoMax] > [frames]) adds frames, up to [autoMax], until they buy the full darkening.
     */
    private fun captureBurst(
        d: CameraDevice, s: CameraCaptureSession, c: CameraCharacteristics, reader: ImageReader, b: CaptureRequest.Builder, frames: Int,
        /** Shoot the frames in this full-resolution mode (the metering probe stays binned). */
        hr: HiResMode? = null,
        autoMax: Int = frames,
        /** Clipped share already metered on a streamed frame: no probe frame then. */
        clipped: Float? = null,
    ) {
        var n = frames
        val now = live.value
        val iso0 = settings.iso ?: now.iso.takeIf { it > 0 } ?: 100
        val exposure0 = settings.exposureNs ?: now.exposureNs.takeIf { it > 0 } ?: 16_666_666L
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso0)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure0)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposure0, rawMinFrameNs))
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, settings.focusDiopters ?: now.focusDiopters)
        val metered = iso0.toDouble() * exposure0
        val focus = settings.focusDiopters ?: now.focusDiopters
        fun request(iso: Int, exposure: Long): CaptureRequest {
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposure, rawMinFrameNs))
            return b.build()
        }
        // A value set by hand stays while there is an auto one to move; in full manual both may.
        val bothFixed = settings.iso != null && settings.exposureNs != null
        val isoFixed = settings.iso != null && !bothFixed
        val exposureFixed = settings.exposureNs != null && !bothFixed
        val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        /** ISO and shutter [k] EV darker than metered: ISO first (same light gathered), then shutter. */
        fun darker(k: Double): Pair<Int, Long> {
            if (k <= 0) return iso0 to exposure0
            val target = metered / Math.pow(2.0, k)
            val isoMin = if (isoFixed) iso0 else c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.lower ?: iso0
            val expMin = if (exposureFixed) exposure0 else expRange?.lower ?: exposure0
            val iso = maxOf(isoMin, minOf(iso0, Math.round(target / exposure0).toInt()))
            return iso to maxOf(expMin, minOf(exposure0, Math.round(target / iso)))
        }
        fun shoot(exposures: List<Pair<Int, Long>>) {
            if (hr != null) fireHiRes(d, hr, exposures, focus, metered)
            else fireBurst(s, c, reader, exposures.map { request(it.first, it.second) }, metered)
        }
        val bracket = bracketed && n >= 3  // a short and a long group
        /** The frames to shoot (ISO, ns) once [clipped] of the frame is known to be blown. */
        fun plan(clipped: Float): List<Pair<Int, Long>> {
            if (bracket) {
                val plan = bracketPlan(clipped, n, protectHighlights, exposure0, minOf(BRACKET_LONG_CAP_NS, expRange?.upper ?: BRACKET_LONG_CAP_NS))
                val (isoS, expS) = darker(plan.shortEv)
                val expL = Math.round(exposure0 * Math.pow(2.0, plan.longEv))
                underexposeEv.value = log2(metered / (isoS.toDouble() * expS)).coerceAtLeast(0.0).toFloat()
                overexposeEv.value = log2(expL.toDouble() / exposure0).toFloat()
                // Short frames first: they take the press's shake, the long ones come steadier.
                return List(n) { if (it < plan.shortFrames) isoS to expS else iso0 to expL }
            }
            n = framesForHighlights(clipped, n, autoMax)
            shotFrames.value = n
            val (iso, exposure) = darker(highlightProtectionEv(clipped, n))
            underexposeEv.value = log2(metered / (iso.toDouble() * exposure)).coerceAtLeast(0.0).toFloat()
            overexposeEv.value = 0f
            return List(n) { iso to exposure }
        }
        if (!protectHighlights || (n < 2 && !bracket)) {  // one frame is never darkened
            shoot(plan(0f))
            return
        }
        if (hr == null && clipped != null) {
            shoot(plan(clipped))
            return
        }
        // The viewfinder session holds a lone RAW for ~2-3 s; the HR session returns one in ~150 ms, so meter there.
        if (hr != null) {
            fireHiRes(d, hr, emptyList(), focus, metered, probe = iso0 to exposure0, plan = ::plan)
            return
        }
        // The viewfinder is tone-mapped and hides highlights the RAW clips, so meter a RAW frame.
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            reader.setOnImageAvailableListener(null, null)
            val white = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
            val clipped = try { rawClippedFraction(img, white) } finally { img.close() }
            shoot(plan(clipped))
        }, handler)
        runCatching {
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                    reader.setOnImageAvailableListener(null, null)
                    idle(); error.value = "capture failed"
                }
            }, handler)
        }.onFailure { reader.setOnImageAvailableListener(null, null); idle(); error.value = it.message }
    }

    /**
     * XYZ -> camera of [c] as a DNG reader builds it (CameraCalibration x ColorMatrix), from the
     * D65-calibrated pair when there is one, as LibRaw picks it, so Kelvin reads alike here and
     * in the editor.
     */
    private fun cameraXyz(c: CameraCharacteristics): DoubleArray? {
        val d65 = CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65
        val second = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() == d65 ||
            c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) != d65
        val cm = c.get(if (second) CameraCharacteristics.SENSOR_COLOR_TRANSFORM2 else CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
            ?: c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) ?: return null
        val cc = c.get(if (second) CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2 else CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)
        fun at(t: android.hardware.camera2.params.ColorSpaceTransform, i: Int) = t.getElement(i % 3, i / 3).toDouble()
        val m = DoubleArray(9) { at(cm, it) }
        if (cc == null) return m
        return DoubleArray(9) { i -> (0 until 3).sumOf { k -> at(cc, i / 3 * 3 + k) * m[k * 3 + i % 3] } }
    }

    /** Share of a RAW_SENSOR frame's photosites at the white level (every 3rd row and column, all CFA colours). */
    private fun rawClippedFraction(img: Image, white: Int): Float {
        val plane = img.planes[0]
        return clippedFraction(plane.buffer.duplicate().order(ByteOrder.nativeOrder()), plane.rowStride, img.width, img.height, white, 3)
    }

    /** Share of 16-bit samples in [buf] at the white level, every [step]th (odd, so all CFA colours) row and column. */
    private fun clippedFraction(buf: ByteBuffer, rowStride: Int, width: Int, height: Int, white: Int, step: Int): Float {
        val limit = white * 98 / 100
        var clipped = 0
        var total = 0
        var y = 0
        while (y < height) {
            val row = y * rowStride
            var x = 0
            while (x < width) {
                if ((buf.getShort(row + 2 * x).toInt() and 0xFFFF) >= limit) clipped++
                total++
                x += step
            }
            y += step
        }
        return clipped.toFloat() / total.coerceAtLeast(1)
    }

    /** Shoot [requests] as one burst and merge it; [metered] (ISO x ns) is the normal exposure. */
    private fun fireBurst(s: CameraCaptureSession, c: CameraCharacteristics, reader: ImageReader, requests: List<CaptureRequest>, metered: Double) {
        val n = requests.size
        val warp = distortion
        // Keyed by timestamp: a frame streamed before the pause may still arrive among them.
        val images = HashMap<Long, Image>()
        val results = HashMap<Long, CaptureResult>()
        var failed = false
        fun abort(message: String) {
            if (failed) return
            failed = true
            images.values.forEach { it.close() }
            images.clear()
            idle()
            error.value = message
        }
        fun finishIfReady() {
            if (failed || results.size < n || !results.keys.all { it in images }) return
            reader.setOnImageAvailableListener(null, null)
            val order = results.keys.sorted()
            val frames = order.map { images.remove(it)!! }
            val byTime = order.map { results[it] }
            images.values.forEach { it.close() }
            images.clear()
            merging.value = true
            mergeHolds[reader] = false
            mergeExecutor.execute {
                try {
                    published(mergeAndSave(
                        c, frames.map { it.planes[0].buffer }, IntArray(frames.size) { frames[it].planes[0].rowStride },
                        frames[0].width, frames[0].height, byTime.requireNoNulls(), metered, warp = warp,
                    ) { frames.forEach { it.close() } })
                } catch (t: Throwable) {
                    error.value = "merge: ${t.message}"
                } finally {
                    frames.forEach { it.close() }
                    // The camera closed meanwhile: its reader waited for this merge.
                    if (mergeHolds.remove(reader) == true) reader.close()
                    merging.value = false
                    idle()
                }
            }
        }
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            if (failed) img.close() else { images[img.timestamp] = img; finishIfReady() }
        }, handler)
        runCatching {
            s.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                    val lens = resultFor(res)
                    lens.get(CaptureResult.SENSOR_TIMESTAMP)?.let { results[it] = lens }
                    finishIfReady()
                }
                override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                    abort("capture failed")
                }
            }, handler)
        }.onFailure { abort(it.message ?: "burst") }
    }

    /**
     * Merge the burst natively, write the DNG with the reference frame's metadata, fix its
     * levels. The merge is at the shortest frame's exposure; BaselineExposure brings it back
     * to [metered] (ISO x ns), and a bracket's longer frames are scaled down to it.
     */
    private fun mergeAndSave(
        c: CameraCharacteristics, frames: List<ByteBuffer>, rowStrides: IntArray, w: Int, h: Int,
        results: List<CaptureResult>, metered: Double, extraEv: Double = 0.0, warp: LensDistortion? = null,
        /** Frees the frames once merged, before the DNG is written. */
        release: () -> Unit,
    ): Uri {
        val first = results[0]
        val black = blackLevels(c, first)
        val white = (first.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).coerceAtLeast(1)
        val noise = first.get(CaptureResult.SENSOR_NOISE_PROFILE)
        val noiseS = noise?.map { it.first }?.average()?.toFloat() ?: 1e-4f
        val noiseO = noise?.map { it.second }?.average()?.toFloat() ?: 1e-6f
        // Spend the spare bits of the 16-bit container on the merged precision.
        var shift = 0
        while (shift < 8 && white.toLong() shl (shift + 1) <= 0xFFFF) shift++
        // Each frame's exposure as reported, in 1/100 EV above the shortest (so an equal burst's
        // jitter is no bracket): gains bring every frame down to the shortest.
        val exposure = results.map { (it.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100).toDouble() * (it.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 1L) }
        val shortest = exposure.min()
        val evAbove = exposure.map { Math.round(log2(it / shortest) * 100) / 100.0 }
        val gains = FloatArray(frames.size) { Math.pow(2.0, -evAbove[it]).toFloat() }
        val longest = evAbove.max()
        val refCandidates = evAbove.indices.filter { evAbove[it] == longest }.take(3).toIntArray()
        fun noiseOf(r: CaptureResult, second: Boolean, fallback: Float) =
            r.get(CaptureResult.SENSOR_NOISE_PROFILE)?.map { if (second) it.second else it.first }?.average()?.toFloat() ?: fallback
        // Native, like the frames: a full-resolution image would not fit the Java heap.
        val out = RawUnpack.alloc(w.toLong() * h * 2) ?: error("out of memory")
        try {
            val merged = BurstMerge.merge(
                frames, rowStrides,
                w, h, black, white.toFloat(), noiseS, noiseO, shift, out,
                gains, FloatArray(frames.size) { noiseOf(results[it], false, noiseS) },
                FloatArray(frames.size) { noiseOf(results[it], true, noiseO) }, refCandidates,
                FloatArray(frames.size * 4) { blackLevels(c, results[it / 4])[it % 4] },
            ) ?: error("merge rejected the frames")
            val baselineEv = log2(metered / shortest).coerceAtLeast(0.0) + extraEv
            // The DNG carries the reference's noise model; in the output (shortest exposure) its
            // frames' shot term scales by their gain, the read term by its square, over the frames
            // of its exposure that were merged.
            val g = gains[merged.reference].toDouble()
            val nEff = (merged.meanFrames.toDouble() * evAbove.count { it == longest } / frames.size).coerceAtLeast(1.0)
            release()  // free the frames before writing
            return writeDng(c, results[merged.reference], out, w, h, 1 shl shift, nEff / g, baselineEv, nEff / (g * g), warp)
        } finally {
            RawUnpack.free(out)
        }
    }

    /** Black level per CFA position (x&1)+2*(y&1): the frame's own, else the camera's. */
    private fun blackLevels(c: CameraCharacteristics, r: CaptureResult): FloatArray =
        r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
            ?: c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
                ?.let { p -> FloatArray(4) { p.getOffsetForIndex(it % 2, it / 2).toFloat() } }
            ?: FloatArray(4)

    /**
     * Save [data] (dense native-order 16-bit Bayer, [w] x [h]) as a DNG with [result]'s metadata,
     * its levels patched by [DngLevels]. DngCreator writes only the camera's own RAW size, so a
     * larger (full-resolution) image goes in by writing a blank one and re-pointing the header ([DngResize]).
     */
    private fun writeDng(
        c: CameraCharacteristics, result: CaptureResult, data: ByteBuffer, w: Int, h: Int,
        factor: Int, noiseDivisor: Double, baselineEv: Double, readNoiseDivisor: Double, warp: LensDistortion?,
    ): Uri {
        val tmp = File(context.cacheDir, "burst_merge.dng")
        try {
            val base = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)?.let { Size(it.width(), it.height()) }
            if (base == null || (base.width == w && base.height == h)) {
                newDng(c, result).use { dng ->
                    tmp.outputStream().buffered().use { dng.writeByteBuffer(it, Size(w, h), data, 0) }
                }
            } else {
                val blank = RawUnpack.alloc(base.width.toLong() * base.height * 2) ?: error("out of memory")
                try {
                    newDng(c, result).use { dng ->
                        tmp.outputStream().buffered().use { dng.writeByteBuffer(it, base, blank, 0) }
                    }
                } finally {
                    RawUnpack.free(blank)
                }
                val header = RandomAccessFile(tmp, "r").use { f ->
                    DngResize.header(f.channel.map(FileChannel.MapMode.READ_ONLY, 0, f.length()), w, h)
                } ?: error("unexpected DNG layout")
                RandomAccessFile(tmp, "rw").use { f ->
                    f.setLength(0)
                    val ch = f.channel
                    ch.write(header)
                    // The samples in the file's byte order, a chunk at a time (the image is ~100 MB).
                    val src = data.duplicate().order(ByteOrder.nativeOrder())
                    src.position(0); src.limit(w * h * 2)
                    val chunk = ByteBuffer.allocate(1 shl 22).order(header.order())
                    while (src.hasRemaining()) {
                        chunk.clear()
                        val shorts = minOf(chunk.capacity(), src.remaining()) / 2
                        val s = src.slice().order(ByteOrder.nativeOrder()).asShortBuffer()
                        s.limit(shorts)
                        chunk.asShortBuffer().put(s)
                        chunk.limit(shorts * 2)
                        src.position(src.position() + shorts * 2)
                        while (chunk.hasRemaining()) ch.write(chunk)
                    }
                }
            }
            RandomAccessFile(tmp, "rw").use { f ->
                val map = f.channel.map(FileChannel.MapMode.READ_WRITE, 0, f.length())
                val cal = noiseCalibration
                if (!DngLevels.scale(map, factor, noiseDivisor * cal.s, baselineEv, readNoiseDivisor * cal.o)) {
                    error("DNG has no CFA image")
                }
                warp?.let { DngWarp.patch(map, it) }
                map.force()
            }
            return saveDng { o -> tmp.inputStream().use { it.copyTo(o) } }
        } finally {
            tmp.delete()
        }
    }

    /**
     * Shoot [exposures] (ISO, ns) in the lens's full-resolution sensor mode [mode]: the viewfinder
     * session makes way for one with only a RAW10 reader of that size, under OPPO's photo operating
     * mode and the mode-select session key; focus and white balance stay where the viewfinder
     * had them. Each frame is unpacked to native 16-bit as it arrives, the viewfinder comes back
     * once all are in, and they are remosaiced (quad-Bayer), merged and saved off the camera thread.
     */
    @SuppressLint("NewApi")  // HiResModes only offers a mode from API 29
    private fun fireHiRes(
        d: CameraDevice, mode: HiResMode, planned: List<Pair<Int, Long>>, focus: Float, metered: Double,
        /** Shoot one frame at this (ISO, ns) first, measure its clipping and let [plan] pick the frames; it is not kept. */
        probe: Pair<Int, Long>? = null,
        plan: ((Float) -> List<Pair<Int, Long>>)? = null,
    ) {
        val gen = openGen
        var exposures = planned
        var n = exposures.size
        var probing = probe != null
        val w = mode.width
        val h = mode.height
        val c = runCatching { manager.getCameraCharacteristics(mode.physicalId) }.getOrNull() ?: chars!!
        val warp = distortion
        val routed = openedId != mode.physicalId
        // The HR session has no stream for auto WB to run on: carry the viewfinder's over.
        val last = lastResult?.let { resultFor(it) }
        val wbGains = last?.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val wbTransform = last?.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        val reader = ImageReader.newInstance(w, h, ImageFormat.RAW10, 2, HiResModes.READER_USAGE)
        val frames = ArrayList<ByteBuffer>(n)
        val times = ArrayList<Long>(n)
        val results = HashMap<Long, CaptureResult>()
        var hrSession: CameraCaptureSession? = null
        var done = false
        fun finish(restart: Boolean) {
            hiResAbort = null
            reader.setOnImageAvailableListener(null, null)
            runCatching { hrSession?.close() }
            runCatching { reader.close() }
            if (restart && gen == openGen && device == d) startSession(d, gen)
        }
        fun abort(message: String?, restart: Boolean = true) {
            if (done) return
            done = true
            frames.forEach { RawUnpack.free(it) }
            frames.clear()
            finish(restart)
            idle()
            if (message != null) error.value = message
        }
        hiResAbort = { abort(null, restart = false) }
        fun finishIfReady() {
            if (done || frames.size < n || results.size < n) return
            val byTime = times.map { results[it] }
            if (byTime.any { it == null }) { abort("HR: unmatched frames"); return }
            done = true
            finish(restart = true)
            merging.value = true
            mergeExecutor.execute {
                try {
                    published(saveHiRes(c, mode, frames, byTime.requireNoNulls(), metered, warp))
                } catch (t: Throwable) {
                    error.value = "HR: ${t.message}"
                } finally {
                    frames.forEach { RawUnpack.free(it) }
                    merging.value = false
                    idle()
                }
            }
        }
        val modeKey = newRequestKey(HiResModes.MODE_SELECT_KEY, ByteArray::class.java)
        val modeValue = byteArrayOf(mode.sensorMode.toByte())
        fun request(iso: Int, exposure: Long) = stillRequest(d, c, reader.surface).apply {
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
            if (get(CaptureRequest.CONTROL_AWB_MODE) != CaptureRequest.CONTROL_AWB_MODE_OFF && wbGains != null) {
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                set(CaptureRequest.COLOR_CORRECTION_GAINS, wbGains)
                wbTransform?.let {
                    set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                    set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it)
                }
            }
            set(modeKey, modeValue)
        }.build()
        fun fireFrames(s: CameraCaptureSession) {
            runCatching {
                s.captureBurst(exposures.map { (iso, exposure) -> request(iso, exposure) }, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                        @Suppress("DEPRECATION")
                        val lens: CaptureResult = if (!routed) res else when {
                            Build.VERSION.SDK_INT >= 31 -> res.physicalCameraTotalResults[mode.physicalId]
                            else -> res.physicalCameraResults[mode.physicalId]
                        } ?: res
                        lens.get(CaptureResult.SENSOR_TIMESTAMP)?.let { results[it] = lens }
                        finishIfReady()
                    }
                    override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                        abort("HR capture failed")
                    }
                }, handler)
            }.onFailure { abort("HR: ${it.message}") }
        }
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                if (done) return@setOnImageAvailableListener
                val buf = RawUnpack.alloc(w.toLong() * h * 2)
                if (buf == null) { abort("HR: out of memory"); return@setOnImageAvailableListener }
                val p = img.planes[0]
                if (!RawUnpack.unpackRaw10(p.buffer, p.rowStride, w, h, buf)) {
                    RawUnpack.free(buf); abort("HR: unexpected frame"); return@setOnImageAvailableListener
                }
                if (probing) {
                    probing = false
                    val white = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
                    val clipped = try { clippedFraction(buf, w * 2, w, h, white, 5) } finally { RawUnpack.free(buf) }
                    exposures = plan!!(clipped)
                    n = exposures.size
                    hrSession?.let { fireFrames(it) } ?: abort("HR: session gone")
                    return@setOnImageAvailableListener
                }
                frames.add(buf)
                times.add(img.timestamp)
            } finally {
                img.close()
            }
            finishIfReady()
        }, handler)
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (done) { s.close(); return }
                hrSession = s
                if (probe == null) { fireFrames(s); return }
                runCatching {
                    s.capture(request(probe.first, probe.second), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                            abort("HR capture failed")
                        }
                    }, handler)
                }.onFailure { abort("HR: ${it.message}") }
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { abort("HR session refused") }
        }
        runCatching {
            val out = android.hardware.camera2.params.OutputConfiguration(reader.surface).apply {
                if (routed) setPhysicalCameraId(mode.physicalId)
            }
            val config = android.hardware.camera2.params.SessionConfiguration(
                HiResModes.OPERATING_MODE, listOf(out), { handler.post(it) }, callback,
            )
            config.sessionParameters = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply { set(modeKey, modeValue) }.build()
            d.createCaptureSession(config)
        }.onFailure { abort("HR: ${it.message}") }
    }

    /** Remosaic (quad-Bayer), merge (a burst) and save full-resolution frames; [frames] stay the caller's to free. */
    private fun saveHiRes(
        c: CameraCharacteristics, mode: HiResMode, frames: MutableList<ByteBuffer>, results: List<CaptureResult>, metered: Double, warp: LensDistortion?,
    ): Uri {
        val w = mode.width
        val h = mode.height
        if (mode.quad) {
            val cfa = when (c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> intArrayOf(0, 1, 1, 2)
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> intArrayOf(1, 0, 2, 1)
                CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> intArrayOf(1, 2, 0, 1)
                else -> intArrayOf(2, 1, 1, 0)
            }
            for (i in frames.indices) {
                val g = results[i].get(CaptureResult.COLOR_CORRECTION_GAINS)
                val gain = if (g == null) floatArrayOf(1f, 1f, 1f) else floatArrayOf(g.red, (g.greenEven + g.greenOdd) / 2, g.blue)
                val dst = RawUnpack.alloc(w.toLong() * h * 2) ?: error("out of memory")
                val white = (c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
                val ok = RawUnpack.remosaicQuad(frames[i], w, h, cfa, gain, blackLevels(c, results[i]), white, dst)
                RawUnpack.free(frames[i])
                frames[i] = dst
                if (!ok) error("remosaic failed")
            }
        }
        if (frames.size > 1) {
            return mergeAndSave(c, frames, IntArray(frames.size) { w * 2 }, w, h, results, metered, mode.ev, warp) {}
        }
        val r = results[0]
        val shot = (r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100).toDouble() * (r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 1L)
        return writeDng(c, r, frames[0], w, h, 1, 1.0, log2(metered / shot).coerceAtLeast(0.0) + mode.ev, 1.0, warp)
    }

    /** A vendor request key by name (the public constructor is hidden before API 31). */
    private fun <T> newRequestKey(name: String, type: Class<T>): CaptureRequest.Key<T> {
        @Suppress("UNCHECKED_CAST")
        return CaptureRequest.Key::class.java.getDeclaredConstructor(String::class.java, Class::class.java)
            .apply { isAccessible = true }.newInstance(name, type) as CaptureRequest.Key<T>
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

    /** JPEG mode's DNGs: private, until developed (or rescued to the gallery). */
    private val pendingDir get() = File(context.cacheDir, "jpeg_pending")

    /** A saved DNG becomes the thumbnail's shot; a JPEG-mode one only once developed. */
    private fun published(dng: Uri) {
        val file = dng.path?.let(::File)?.takeIf { dng.scheme == "file" && it.parentFile == pendingDir }
        if (file == null) { _lastShot.value = dng; return }
        developing.update { it + 1 }
        CameraJpeg.develop(context, dng, placeholders.remove(shotSeq), onFailed = {
            developing.update { it - 1 }
            // Never lose the shot: the DNG goes to the album as in RAW mode.
            runCatching { _lastShot.value = galleryDng(file.name) { o -> file.inputStream().use { it.copyTo(o) } } }
                .onSuccess { file.delete() }
                .onFailure { error.value = "JPEG failed; DNG left in app cache" }
        }) { developing.update { n -> n - 1 }; _lastShot.value = it }
    }

    private fun newDng(c: CameraCharacteristics, result: CaptureResult) = DngCreator(c, result).apply {
        setOrientation(exifOrientation(jpegOrientation(c)))
        // Always ours-marked: the decoder honours BaselineExposure only on Spektrafilm DNGs.
        setDescription(lookId?.let { CameraLookTag.describe(it) } ?: "Spektrafilm")
    }

    /** A new DNG, its bytes from [write]: in the camera album, or (JPEG mode) the private [pendingDir]. */
    private fun saveDng(warp: LensDistortion? = null, noiseCalibration: NoiseCalibration = NoiseCalibration.NONE, write: (OutputStream) -> Unit): Uri {
        if (warp != null || noiseCalibration != NoiseCalibration.NONE) {
            // The lens correction and noise calibration go into the written file, so it passes through a patched copy.
            val tmp = File(context.cacheDir, "single.dng")
            try {
                tmp.outputStream().buffered().use(write)
                RandomAccessFile(tmp, "rw").use { f ->
                    val map = f.channel.map(FileChannel.MapMode.READ_WRITE, 0, f.length())
                    warp?.let { DngWarp.patch(map, it) }
                    if (noiseCalibration != NoiseCalibration.NONE) DngLevels.scale(map, 1, noiseCalibration.s, readNoiseDivisor = noiseCalibration.o)
                    map.force()
                }
                return saveDng { o -> tmp.inputStream().use { it.copyTo(o) } }
            } finally {
                tmp.delete()
            }
        }
        val name = "SPK_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".dng"
        if (jpeg) {
            // Two shots in one second must not share a file while both wait to develop.
            val file = generateSequence(1) { it + 1 }
                .map { File(pendingDir.apply { mkdirs() }, if (it == 1) name else name.replace(".dng", "_$it.dng")) }
                .first { !it.exists() }
            file.outputStream().use(write)
            return Uri.fromFile(file)
        }
        return galleryDng(name, write)
    }

    /** A new DNG named [name] in the camera album, its bytes from [write]. */
    private fun galleryDng(name: String, write: (OutputStream) -> Unit): Uri {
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
                val v = buf.get(row + x).toInt() and 0xFF
                bins[v shr 2]++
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
        hiResAbort?.invoke()
        flushRing()
        zslPaused = false  // the next session streams again
        runCatching { session?.close() }
        runCatching { device?.close() }
        rawReader?.let { r ->
            // A merge still reading this reader's frames closes it when done.
            val held = synchronized(mergeHolds) { mergeHolds.containsKey(r).also { if (it) mergeHolds[r] = true } }
            if (!held) runCatching { r.close() }
        }
        // Closed on the analysis thread, after any histogram still reading its frame: closing it
        // here freed the frame's buffer under that read ("buffer is inaccessible" crash).
        yuvReader?.let { r -> r.setOnImageAvailableListener(null, null); analysisHandler.post { runCatching { r.close() } } }
        runCatching { previewSurface?.release() }
        session = null; device = null; rawReader = null; yuvReader = null; previewSurface = null
    }

    fun close() = handler.post { openGen++; closeInternal() }

    fun release() {
        handler.post { closeInternal(); thread.quitSafely(); analysisThread.quitSafely() }
        mergeExecutor.shutdown()  // a merge in flight still finishes and saves
    }

    companion object {
        const val CAMERA_RELATIVE_PATH = "DCIM/Spektrafilm"
        /** Most frames one burst can merge (the RAW reader holds them all). */
        const val MAX_BURST = 12
        /** Most full-resolution frames per shot: each is ~100 MB of native memory until merged. */
        const val MAX_HR_BURST = 6
        /** Streamed RAW frames kept for zero shutter lag (~25 MB each at 12.5 MP). */
        const val ZSL_FRAMES = 8
        /** [burstFrames] value: choose the count from the light. */
        const val BURST_AUTO = 0
        private val SRGB_DECODE = FloatArray(256) {
            val c = it / 255f
            if (c <= 0.04045f) c / 12.92f else Math.pow((c + 0.055) / 1.055, 2.4).toFloat()
        }
        /** The tapped focus box, as a share of the frame. */
        private const val TAP_BOX = 0.12f
    }
}

/**
 * EV to darken a burst of [frames] by when [clipped] of the frame is blown: 1 EV once it
 * clips, +0.5 EV per doubling, capped at what averaging the frames pays back in shadow
 * noise (half a stop per doubling, about 1 EV for 2 frames, 2 for 8) and at 3 EV. Steps of 1/3.
 */
internal fun highlightProtectionEv(clipped: Float, frames: Int): Double {
    if (frames < 2 || clipped < 0.001f) return 0.0
    val need = 1 + 0.5 * log2(clipped / 0.001)
    val budget = minOf(3.0, 0.5 * log2(frames.toDouble()) + 0.5)
    return Math.floor(minOf(need, budget) * 3 + 1e-6) / 3
}

/** A bracket: short frames [shortEv] under the metered exposure, the rest [longEv] over it. */
internal data class BracketPlan(val shortEv: Double, val longEv: Double, val shortFrames: Int)

/** Longest shutter a bracket's long frames use handheld. */
internal const val BRACKET_LONG_CAP_NS = 50_000_000L

/**
 * Short frames darkened for [clipped] of the frame blown (none below 0.05%, then 1.5 EV and
 * 0.75 EV per doubling, up to 4 EV; off when [protect] is off), long ones up to 2 EV brighter by
 * shutter alone, capped at [longCapNs] and so the two stay within 6 EV (the 16-bit output keeps
 * the long frames' precision). A third of the frames, at least one, are short.
 */
internal fun bracketPlan(clipped: Float, frames: Int, protect: Boolean, exposureNs: Long, longCapNs: Long): BracketPlan {
    val shortEv = if (!protect || clipped < 0.0005f) 0.0
        else Math.floor((1.5 + 0.75 * log2(clipped / 0.001)).coerceIn(1.0, 4.0) * 3 + 1e-6) / 3
    val longNs = minOf(exposureNs * 4.0, maxOf(exposureNs.toDouble(), longCapNs.toDouble()))
    val longEv = minOf(log2(longNs / exposureNs), 6 - shortEv).coerceAtLeast(0.0)
    return BracketPlan(shortEv, longEv, (frames / 3).coerceAtLeast(1))
}

/**
 * Auto burst: more frames the less light (higher [iso]), within ~2 s of shutter in all.
 * shortcut: thresholds from the 2026-12-08 merge test (8 frames = ~1.7 EV cleaner at ISO
 * 2500-12800), not tuned per lens; refine with a per-lens noise target if needed.
 */
internal fun autoBurstFrames(iso: Int, exposureNs: Long): Int {
    val n = when {
        iso < 400 -> 3
        iso < 1600 -> 4
        iso < 3200 -> 6
        iso < 6400 -> 8
        else -> 12
    }
    return n.coerceAtMost(maxOf(3, (2_000_000_000L / exposureNs.coerceAtLeast(1)).toInt()))
}

/** The fewest frames from [frames] up to [max] that buy the darkening [max] frames would for [clipped]. */
internal fun framesForHighlights(clipped: Float, frames: Int, max: Int): Int {
    val full = highlightProtectionEv(clipped, max)
    return (frames..max).firstOrNull { highlightProtectionEv(clipped, it) >= full } ?: frames
}
