package com.spectrafilm.app

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.File
import java.util.concurrent.Executor

/**
 * Debug probe for vendor sensor modes (X9U 50 MP RAW10 / DCG). Extras: id (camera to open),
 * phys (physical id to route to), w, h, fmt (ImageFormat, default RAW10), op (session
 * operating mode, default 0x8009), tags ("name=b:1,..." vendor request keys), list (dump cameras),
 * yuv (add a 1920x1440 YUV preview that runs first), mode (repeat|both|preview|still), sess (session parameters, same format as tags), usage (ImageReader consumer usage; with VIDEO_ENCODE cameraserver skips its size rounding),
 * pixelMode (sensor pixel mode for the output and request: 1 = MAXIMUM_RESOLUTION).
 * Logs under tag SFPROBE and writes the frame to files/probe_<w>x<h>.bin.
 */
class SensorProbeActivity : Activity() {
    private val thread = HandlerThread("probe").apply { start() }
    private val handler = Handler(thread.looper)
    private val exec = Executor { handler.post(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val x = intent
        if (x.getBooleanExtra("calib", false)) {
            handler.post { runCatching { calibrate(x.getStringExtra("id") ?: "2") }.onFailure { log("FAILED $it"); finish() } }
            return
        }
        handler.post { runCatching { probe(x.getStringExtra("id") ?: "0", x.getStringExtra("phys"),
            x.getIntExtra("w", 8160), x.getIntExtra("h", 6128), x.getIntExtra("fmt", ImageFormat.RAW10),
            x.getIntExtra("op", 0x8009), x.getStringExtra("tags").orEmpty(), x.getBooleanExtra("list", false), x.getIntExtra("pixelMode", -1), x.getLongExtra("usage", -1L), x.getStringExtra("sess").orEmpty(), x.getBooleanExtra("yuv", false), x.getStringExtra("mode").orEmpty(), x.getIntExtra("raws", 1))
        }.onFailure { log("FAILED ${it}"); finish() } }
    }

    private fun log(s: String) = Log.i("SFPROBE", s)

    @SuppressLint("MissingPermission")
    private fun probe(id: String, phys: String?, w: Int, h: Int, fmt: Int, op: Int, tags: String, list: Boolean, pixelMode: Int, usage: Long, sess: String, yuv: Boolean, mode: String, raws: Int = 1) {
        val m = getSystemService(CameraManager::class.java)
        if (list) {
            for (cid in m.cameraIdList) {
                val c = m.getCameraCharacteristics(cid)
                log("cam $cid facing=${c.get(CameraCharacteristics.LENS_FACING)} physical=${c.physicalCameraIds}")
                for (p in listOf(cid) + c.physicalCameraIds) {
                    val pc = m.getCameraCharacteristics(p)
                    val map = pc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    log("  $p focal=${pc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList()} array=${pc.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)}" +
                        " RAW_SENSOR=${map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList()} RAW10=${map?.getOutputSizes(ImageFormat.RAW10)?.toList()}")
                }
            }
            val tableKey = CameraCharacteristics.Key::class.java.getDeclaredConstructor(String::class.java, Class::class.java)
                .apply { isAccessible = true }.newInstance("org.quic.camera2.sensormode.info.SensorModeTable", IntArray::class.java) as CameraCharacteristics.Key<IntArray>
            for (cid in m.cameraIdList) log("modes $cid: ${runCatching { m.getCameraCharacteristics(cid).get(tableKey)?.toList() }.getOrElse { it.toString() }}")
            val c2 = m.getCameraCharacteristics(if (id == "0") "2" else id)
            log("session keys: ${c2.availableSessionKeys.map { it.name }}")
            val rx = Regex("(?i)sensor|mode|dcg|hdr|oplus|quad|bin|size|raw|stagger|exp|gain|lcg|hcg|frame|rdi")
            c2.availableSessionKeys.map { it.name }.chunked(6).forEach { log("session keys: $it") }
            c2.availableCaptureRequestKeys.map { it.name }.filter { rx.containsMatchIn(it) && !it.startsWith("android.") }
                .chunked(8).forEach { log("request keys: $it") }
            c2.availableCaptureResultKeys.map { it.name }.filter { rx.containsMatchIn(it) && !it.startsWith("android.") }
                .chunked(8).forEach { log("result keys: $it") }
            for (k in c2.keys.filter { rx.containsMatchIn(it.name) && !it.name.startsWith("android.") }) {
                val v = runCatching { c2.get(k).let { v -> when (v) { is IntArray -> v.toList().take(64); is ByteArray -> v.toList().take(64); is LongArray -> v.toList().take(64); is FloatArray -> v.toList().take(64); else -> v } } }.getOrElse { it.toString() }
                log("char ${k.name} = $v")
            }
            finish(); return
        }
        val reader = if (usage < 0) ImageReader.newInstance(w, h, fmt, 2) else ImageReader.newInstance(w, h, fmt, 2, usage)
        // raws=2: a second identical RAW output, in case the HAL routes the other DCG branch there.
        val reader2 = if (raws < 2) null else if (usage < 0) ImageReader.newInstance(w, h, fmt, 2) else ImageReader.newInstance(w, h, fmt, 2, usage)
        val c = m.getCameraCharacteristics(id)
        val keys = c.availableCaptureRequestKeys.associateBy { it.name }
        m.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                log("opened $id, configuring op=0x${op.toString(16)} fmt=$fmt ${w}x$h phys=$phys pixelMode=$pixelMode usage=0x${usage.toString(16)}")
                // mode=saveyuv: after the preview has run, save one processed frame (Y plane) and stop.
                var wantYuv = false
                val yuvReader = ImageReader.newInstance(1920, 1440, ImageFormat.YUV_420_888, 3)
                yuvReader.setOnImageAvailableListener({ r ->
                    val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    if (!wantYuv) { img.close(); return@setOnImageAvailableListener }
                    wantYuv = false
                    val pl = img.planes[0]
                    val bytes = ByteArray(pl.buffer.remaining()).also { pl.buffer.get(it) }
                    val f = File(getExternalFilesDir(null), "probe_y_${img.width}x${img.height}_rs${pl.rowStride}.bin")
                    f.writeBytes(bytes)
                    log("yuv frame ${img.width}x${img.height} rowStride=${pl.rowStride} -> $f")
                    img.close(); d.close(); finish()
                }, handler)
                val out = OutputConfiguration(reader.surface).apply { if (phys != null) setPhysicalCameraId(phys); if (pixelMode >= 0) addSensorPixelModeUsed(pixelMode) }
                fun applyTags(b: CaptureRequest.Builder, spec: String) {
                    for (t in spec.split(',').filter { it.contains('=') }) {
                        val (k, v) = t.split('=')
                        val value = castLike(v)
                        @Suppress("UNCHECKED_CAST")
                        val key = (keys[k] ?: newKey(k, value.javaClass)) as CaptureRequest.Key<Any>
                        runCatching { b.set(key, value) }.onFailure { log("tag $k: $it") }
                    }
                }
                val sessionParams = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply { applyTags(this, sess) }.build()
                val outs = listOf(out) + listOfNotNull(reader2?.let { OutputConfiguration(it.surface) }) + (if (yuv) listOf(OutputConfiguration(yuvReader.surface)) else emptyList())
                val cfg = SessionConfiguration(op, outs, exec, object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        log("configured")
                        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(reader.surface)
                            reader2?.let { addTarget(it.surface) }
                            if (pixelMode >= 0) set(CaptureRequest.SENSOR_PIXEL_MODE, pixelMode)
                        }
                        applyTags(b, tags)
                        var pending = raws.coerceIn(1, 2)
                        for ((i, rd) in listOfNotNull(reader, reader2).withIndex()) rd.setOnImageAvailableListener({ r ->
                            val img = r.acquireNextImage()
                            val pl = img.planes[0]
                            val buf = pl.buffer
                            val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                            val tag = if (i == 0) "" else "B"
                            val f = File(getExternalFilesDir(null), "probe${tag}_${img.width}x${img.height}_f${img.format}_rs${pl.rowStride}.bin")
                            f.writeBytes(bytes)
                            log("frame$tag ${img.width}x${img.height} fmt=${img.format} rowStride=${pl.rowStride} ts=${img.timestamp} bytes=${bytes.size} -> $f")
                            img.close()
                            if (--pending == 0) { s.close(); d.close(); finish() }
                        }, handler)
                        if (yuv) {
                            val pv = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(yuvReader.surface); applyTags(this, tags) }
                            s.setRepeatingRequest(pv.build(), null, handler)
                            Thread.sleep(1500)
                            log("preview ran 1.5 s, capturing (mode=$mode)")
                            if (mode == "saveyuv") { wantYuv = true; return }
                            if (mode == "repeat") {
                                // The OEM layer aborts in WaitPendingBuffer on a RAW-only still request;
                                // asking for RAW in the repeating request keeps its buffer accounting happy.
                                s.stopRepeating(); Thread.sleep(200)
                                val rr = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(yuvReader.surface); addTarget(reader.surface); applyTags(this, tags)
                                }
                                s.setRepeatingRequest(rr.build(), null, handler)
                                return
                            }
                            if (mode == "both") b.addTarget(yuvReader.surface)
                            if (mode == "preview") {
                                val pr = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(yuvReader.surface); addTarget(reader.surface); applyTags(this, tags)
                                }
                                s.capture(pr.build(), null, handler)
                                return
                            }
                        }
                        s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                                log("result iso=${res.get(CaptureResult.SENSOR_SENSITIVITY)} exp=${res.get(CaptureResult.SENSOR_EXPOSURE_TIME)} white=${res.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)} black=${res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.toList()}")
                                res.keys.filter { it.name.contains("sensor_mode", true) || it.name.contains("dcg", true) || it.name.contains("SensorMode", true) }
                                    .forEach { k -> log("  ${k.name}=${res.get(k).let { v -> if (v is IntArray) v.toList() else v }}") }
                            }
                            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: android.hardware.camera2.CaptureFailure) {
                                log("capture failed reason=${f.reason}"); d.close(); finish()
                            }
                        }, handler)
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { log("configure FAILED"); d.close(); finish() }
                })
                if (sess.isNotEmpty()) cfg.sessionParameters = sessionParams
                runCatching { d.createCaptureSession(cfg) }.onFailure { log("createCaptureSession threw $it"); d.close(); finish() }
            }
            override fun onDisconnected(d: CameraDevice) { log("disconnected"); d.close() }
            override fun onError(d: CameraDevice, e: Int) { log("open error $e"); d.close(); finish() }
        }, handler)
    }

    /**
     * Distortion calibration: one still request into both the largest same-aspect YUV (which
     * the HAL corrects for lens distortion, like the viewfinder) and RAW_SENSOR (which it does
     * not), after a second of preview to settle AE/AF. Writes files/calib_<id>_y_<w>x<h>_rs<stride>.bin
     * (the Y plane) and files/calib_<id>_raw_<w>x<h>_rs<stride>.bin.
     */
    @SuppressLint("MissingPermission")
    private fun calibrate(id: String) {
        val m = getSystemService(CameraManager::class.java)
        val c = m.getCameraCharacteristics(id)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val raw = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxBy { it.width.toLong() * it.height }
        val aspect = raw.width.toFloat() / raw.height
        val ys = map.getOutputSizes(ImageFormat.YUV_420_888).filter { kotlin.math.abs(it.width.toFloat() / it.height - aspect) < 0.02f }
            .maxBy { it.width.toLong() * it.height }
        val rawReader = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, 2)
        val yuvReader = ImageReader.newInstance(ys.width, ys.height, ImageFormat.YUV_420_888, 3)
        var armed = false
        var pending = 2
        fun save(img: android.media.Image, kind: String) {
            val pl = img.planes[0]
            val bytes = ByteArray(pl.buffer.remaining()).also { pl.buffer.get(it) }
            val f = File(getExternalFilesDir(null), "calib_${id}_${kind}_${img.width}x${img.height}_rs${pl.rowStride}.bin")
            f.writeBytes(bytes)
            log("calib $kind ${img.width}x${img.height} rs=${pl.rowStride} -> $f")
        }
        m.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                fun done() { if (--pending == 0) { d.close(); finish() } }
                yuvReader.setOnImageAvailableListener({ r ->
                    val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                    if (armed) { save(img, "y"); img.close(); r.setOnImageAvailableListener(null, null); done() } else img.close()
                }, handler)
                rawReader.setOnImageAvailableListener({ r ->
                    val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                    save(img, "raw"); img.close(); done()
                }, handler)
                @Suppress("DEPRECATION")
                d.createCaptureSession(listOf(yuvReader.surface, rawReader.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        val pv = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(yuvReader.surface) }
                        s.setRepeatingRequest(pv.build(), null, handler)
                        handler.postDelayed({
                            s.stopRepeating()
                            handler.postDelayed({
                                armed = true
                                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                    addTarget(yuvReader.surface); addTarget(rawReader.surface)
                                }
                                s.capture(b.build(), null, handler)
                            }, 300)
                        }, 1500)
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { log("calib configure FAILED"); d.close(); finish() }
                }, handler)
            }
            override fun onDisconnected(d: CameraDevice) { d.close() }
            override fun onError(d: CameraDevice, e: Int) { log("calib open error $e"); d.close(); finish() }
        }, handler)
    }

    /** A vendor key the camera does not advertise, made by name (its constructor is hidden). */
    private fun newKey(name: String, type: Class<*>): CaptureRequest.Key<*> {
        val prim = mapOf(java.lang.Integer::class.java to Int::class.javaPrimitiveType, java.lang.Byte::class.java to Byte::class.javaPrimitiveType,
            java.lang.Long::class.java to Long::class.javaPrimitiveType, java.lang.Float::class.java to Float::class.javaPrimitiveType)[type] ?: type
        return CaptureRequest.Key::class.java.getDeclaredConstructor(String::class.java, Class::class.java)
            .apply { isAccessible = true }.newInstance(name, prim)
    }

    /** "b:1" Byte, "l:" Long, "f:" Float, "ia:" IntArray, "ba:" ByteArray, else Int. */
    private fun castLike(v: String): Any {
        val (t, n) = if (':' in v) v.split(':', limit = 2).let { it[0] to it[1] } else "i" to v
        return when (t) {
            "b" -> n.toInt().toByte(); "l" -> n.toLong(); "f" -> n.toFloat()
            "ia" -> intArrayOf(n.toInt()); "ba" -> byteArrayOf(n.toInt().toByte()); else -> n.toInt()
        }
    }
}
