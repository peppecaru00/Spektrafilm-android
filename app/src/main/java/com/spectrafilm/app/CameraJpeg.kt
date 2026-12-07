/*
 * Spektrafilm for Android — the camera's JPEG mode. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * A JPEG shot is a DNG first (single, burst, bracket or HR: the same file RAW mode keeps),
 * developed the way the editor would export it on first open, with the look picked in the
 * viewfinder (none: the editor's No look, [DigitalDevelop]), with HDR on ([CAMERA_HDR]) and chroma-only noise reduction sized by the
 * DNG's own NoiseProfile. That profile is the sensor's per-ISO calibrated noise model from
 * the HAL (SENSOR_NOISE_PROFILE), already divided by the frames a merge averaged
 * ([DngLevels.scale]), so a merged shot gets less smoothing than a single frame at the
 * same ISO. Luma noise is left as it is. The DNG never reaches the gallery: it is written to the
 * app's cache and deleted once its JPEG is in the camera album (moved there only if the develop fails).
 */
package com.spectrafilm.app

import android.content.ContentValues
import android.graphics.Bitmap
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import android.net.Uri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.nio.channels.FileChannel
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

/** HDR amount a camera shot gets: its JPEG, and its RAW on first open in the editor. */
internal const val CAMERA_HDR = 80f

/**
 * Chroma NR strength 0..100 for a shot with noise model [n]: it follows the relative noise two stops
 * under mid-grey of the rendered image (where chroma blotches show first), in raw terms
 * lowered by the BaselineExposure the render adds back.
 * shortcut: the 2%..50% → 0..80 mapping is a first calibration, by eye
 * against Lightroom's default colour NR (25); retune on device shots across ISO.
 */
internal fun jpegChromaNoise(n: DngNoise): Float {
    val pushed = n.baselineEv.coerceIn(0.0, 4.0)
    val x = 0.045 / 2.0.pow(pushed)
    val relative = sqrt((n.s * x + n.o).coerceAtLeast(0.0)) / x
    val chroma = (80 * log2(relative / 0.02) / log2(25.0)).coerceIn(0.0, 80.0)
    return chroma.toFloat()
}

internal object CameraJpeg {
    private val scope = CoroutineScope(SupervisorJob() + ProcessDispatchers.default)
    /** One full-resolution render at a time: shots taken meanwhile queue here. */
    private val lock = Mutex()
    private val options = ExportOptions(
        format = ExportFormat.JPEG, jpegQuality = 95, size = ExportSize.FULL, customLongEdge = 0, customName = "{name}",
    )

    /**
     * The shot's instant preview, as a stock camera does: [frame] (the viewfinder as seen) goes into
     * the camera album at once, so any gallery app can open it; [slot] gets its uri, and the
     * developed JPEG is later written over it in place ([develop]).
     */
    fun writePreview(context: Context, frame: Bitmap, slot: CompletableDeferred<Uri?>) {
        val app = context.applicationContext
        scope.launch(ProcessDispatchers.io) {
            slot.complete(runCatching { newCameraJpeg(app) { frame.compress(Bitmap.CompressFormat.JPEG, 90, it) } }
                .onFailure { Diag.w("camera jpeg: preview not saved: ${it.message}") }.getOrNull())
        }
    }

    /** A preview whose shot will not come: out of the gallery. */
    fun discard(context: Context, slot: Deferred<Uri?>) {
        val app = context.applicationContext
        scope.launch(ProcessDispatchers.io) {
            slot.await()?.let { runCatching { app.contentResolver.delete(it, null, null) } }
        }
    }

    /**
     * Develop [dng] (the camera's private file:// copy, or a gallery DNG) in the background;
     * [onDone] gets the JPEG and the DNG is deleted. The JPEG replaces the shot's gallery preview
     * ([preview]) in place, else it is a new file. On failure the preview goes and the DNG is
     * left for [onFailed].
     */
    fun develop(context: Context, dng: Uri, preview: Deferred<Uri?>?, onFailed: () -> Unit = {}, onDone: (Uri) -> Unit) {
        val app = context.applicationContext
        Diag.i("camera jpeg: queued $dng")
        scope.launch {
            runCatching { lock.withLock { render(app, dng, preview) } }
                .onSuccess(onDone)
                .onFailure {
                    Diag.w("camera jpeg failed, DNG kept: ${it.javaClass.simpleName}: ${it.message}")
                    preview?.let { p -> discard(app, p) }
                    onFailed()
                }
        }
    }

    /** A new, visible JPEG in the camera album, its bytes from [write]. */
    private fun newCameraJpeg(app: Context, write: (OutputStream) -> Unit): Uri {
        val resolver = app.contentResolver
        val name = "SPK_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, CameraRawController.CAMERA_RELATIVE_PATH)
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
        }) ?: error("MediaStore refused the preview")
        try {
            resolver.openOutputStream(uri)!!.use(write)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        return uri
    }

    private suspend fun render(app: Context, dng: Uri, preview: Deferred<Uri?>?): Uri {
        val io = ProcessDispatchers.io
        val source = resolveBatchSources(app, listOf(dng)).single()
        val noise = withContext(io) {
            runCatching {
                app.contentResolver.openFileDescriptor(dng, "r")?.use { fd ->
                    FileInputStream(fd.fileDescriptor).channel.use { ch ->
                        DngLevels.noise(ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size()))
                    }
                }
            }.getOrNull()
        }
        val chroma = noise?.let(::jpegChromaNoise) ?: 25f
        val engine = withContext(io) { EngineHolder.get(app) }
        val profiles = withContext(io) { runCatching { engine.listProfiles() }.getOrDefault(emptyList()) }
        val edit = ownEditFor(null, profiles, AppSettings.from(app)::applyDefaultsTo)
        val look = CameraLookTag.read(app, dng)
        look?.let { BuiltInPresets.apply(it, edit.state) }
        // RAW-stage only (decode): the film simulation itself runs exactly as the editor's.
        edit.state.apply {
            rawChromaNoise = chroma
            hdr = CAMERA_HDR
            // The camera metered the shot and HDR keyed it; a look's re-meter (center-weighted) would
            // expose for the window again and undo the lift. Its EV compensation still applies.
            autoExposure = false
        }
        Diag.i("camera jpeg: look=${look?.id} noise=$noise -> chroma=$chroma hdr=$CAMERA_HDR")
        // "No look" in the viewfinder: no film, the editor's plain digital develop ([DigitalDevelop]).
        if (look == null) edit.state.noFilm = true
        releaseGpuAfterFullResRender("before camera jpeg")
        val jpeg = try {
            exportBatchPhoto(app, engine, source, BatchEditSource.OwnEdits { edit }, options, keepGps = false, 0, 1) {}
        } finally {
            releaseGpuAfterFullResRender("camera jpeg")
        }
        // The gallery preview, if it made it in time (it is written within a frame of the shutter).
        val target = preview?.let { withTimeoutOrNull(5_000) { it.await() } }
        val result = withContext(io) {
            val replaced = target != null && runCatching {
                // In place: same item, so a gallery showing the preview refreshes to the full JPEG.
                app.contentResolver.openOutputStream(target, "wt")!!.use { out ->
                    app.contentResolver.openInputStream(jpeg)!!.use { it.copyTo(out) }
                }
                app.contentResolver.delete(jpeg, null, null)
            }.onFailure { Diag.w("camera jpeg: preview not replaced: ${it.message}") }.isSuccess
            if (!replaced) target?.let { runCatching { app.contentResolver.delete(it, null, null) } }
            // Otherwise into the camera's album next to the DNGs, not the editor's Pictures/Spektrafilm.
            if (!replaced && Build.VERSION.SDK_INT >= 30) runCatching {
                app.contentResolver.update(jpeg, ContentValues().apply {
                    put(MediaStore.Images.Media.RELATIVE_PATH, CameraRawController.CAMERA_RELATIVE_PATH)
                }, null, null)
            }.onFailure { Diag.w("camera jpeg: move to camera album failed: ${it.message}") }
            runCatching {
                if (dng.scheme == "file") check(File(dng.path!!).delete()) else app.contentResolver.delete(dng, null, null)
            }
                .onFailure { Diag.w("camera jpeg: DNG not deleted: ${it.message}") }
            if (replaced) target!! else jpeg
        }
        Diag.i("camera jpeg: ${source.name} -> $result")
        return result
    }
}
