/*
 * Spektrafilm for Android — camera viewfinder with a live look. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * A GLES 3 surface fed by the camera's preview stream (an external OES texture). With a
 * look picked, every frame goes through that look's baked 3D LUT, the same table the
 * editor's GPU preview uses: the frame is decoded from sRGB to linear, moved to linear
 * ProPhoto (the engine's input space), and looked up through the sRGB shaper. It is the
 * look's pointwise colour and tone only (no grain or halation), and it runs on the
 * camera's processed preview, not on the RAW: a framing guide, not the final render.
 */
package com.spectrafilm.app

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.util.Size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * [onTexture] gets the SurfaceTexture to open the camera into (on the main thread, each
 * time the GL surface is (re)created). [rotation] is how far the sensor-oriented buffer turns
 * to stand upright, used only for the frame's proportions: the SurfaceTexture transform
 * already turns the image itself upright (the camera screen is locked to portrait); [bufferSize] is the preview stream's size.
 */
@Composable
fun CameraViewfinder(
    lut: CubeLut?,
    /** Linear gain before the look, matching the editor's exposure for the RAW. */
    gain: Float,
    rotation: Int,
    bufferSize: Size,
    onTexture: (SurfaceTexture) -> Unit,
    modifier: Modifier = Modifier,
    /** Each change asks for the next drawn frame, as seen (look included), in [onSnapshot]. */
    snapshotTick: Int = 0,
    onSnapshot: (Bitmap) -> Unit = {},
) {
    val cb = rememberUpdatedState(onTexture)
    val snap = rememberUpdatedState(onSnapshot)
    val renderer = remember { ViewfinderRenderer { st -> cb.value(st) } }
    LaunchedEffect(snapshotTick) {
        if (snapshotTick != 0) { renderer.onSnapshot = { snap.value(it) }; renderer.requestRender() }
    }
    renderer.rotation = rotation
    renderer.bufferSize = bufferSize
    renderer.setLut(lut)
    renderer.gain = gain
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            GLSurfaceView(ctx).apply {
                setEGLContextClientVersion(3)
                setRenderer(renderer)
                renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                renderer.requestRender = { requestRender() }
            }
        },
    )
}

private class ViewfinderRenderer(private val onTexture: (SurfaceTexture) -> Unit) : GLSurfaceView.Renderer {
    @Volatile var rotation = 90
    @Volatile var gain = 1f
    @Volatile var bufferSize = Size(1440, 1080)
    @Volatile var requestRender: () -> Unit = {}
    /** Set to read back the next frame; called on the main thread. */
    @Volatile var onSnapshot: ((Bitmap) -> Unit)? = null
    @Volatile private var pendingLut: CubeLut? = null
    @Volatile private var lutChanged = false
    private var lutOn = false

    private var program = 0
    private var oesTex = 0
    private var lutTex = 0
    private var texture: SurfaceTexture? = null
    private var viewW = 1
    private var viewH = 1
    private val stMatrix = FloatArray(16)
    private val main = Handler(Looper.getMainLooper())

    fun setLut(lut: CubeLut?) {
        if (lut !== pendingLut) { pendingLut = lut; lutChanged = true; requestRender() }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val t = IntArray(2)
        GLES30.glGenTextures(2, t, 0)
        oesTex = t[0]; lutTex = t[1]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        program = buildProgram()
        lutChanged = true
        val st = SurfaceTexture(oesTex)
        st.setOnFrameAvailableListener { requestRender() }
        texture?.release()
        texture = st
        main.post { onTexture(st) }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width; viewH = height
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = texture ?: return
        runCatching { st.updateTexImage() }
        st.getTransformMatrix(stMatrix)
        if (lutChanged) {
            lutChanged = false
            val lut = pendingLut
            lutOn = lut != null
            if (lut != null) uploadLut(lut)
        }
        GLES30.glViewport(0, 0, viewW, viewH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (program == 0) return
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCam"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uLut"), 1)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uUseLut"), if (lutOn) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uGain"), gain)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uSt"), 1, false, stMatrix, 0)
        // Fit the upright frame inside the view.
        val quarter = (rotation / 90) and 3
        val bw = if (quarter % 2 == 1) bufferSize.height else bufferSize.width
        val bh = if (quarter % 2 == 1) bufferSize.width else bufferSize.height
        val frameAspect = bw.toFloat() / bh
        val viewAspect = viewW.toFloat() / viewH
        val sx = if (frameAspect > viewAspect) 1f else frameAspect / viewAspect
        val sy = if (frameAspect > viewAspect) viewAspect / frameAspect else 1f
        GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uScale"), sx, sy)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        onSnapshot?.let { cb ->
            onSnapshot = null
            val fw = (sx * viewW).toInt().coerceAtLeast(1)
            val fh = (sy * viewH).toInt().coerceAtLeast(1)
            val buf = ByteBuffer.allocateDirect(fw * fh * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels((viewW - fw) / 2, (viewH - fh) / 2, fw, fh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            val raw = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(buf) }
            // GL rows run bottom-up.
            val upright = Bitmap.createBitmap(raw, 0, 0, fw, fh, Matrix().apply { preScale(1f, -1f) }, false)
            raw.recycle()
            main.post { cb(upright) }
        }
    }

    private fun uploadLut(lut: CubeLut) {
        // Same layout as LutGpuPreview: blue-fastest -> (width=B, height=G, depth=R).
        val n = lut.size
        val fb = ByteBuffer.allocateDirect(lut.rgb.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(lut.rgb); fb.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F, n, n, n, 0, GLES30.GL_RGB, GLES30.GL_FLOAT, fb)
    }

    private fun buildProgram(): Int {
        fun compile(type: Int, src: String) = GLES30.glCreateShader(type).also {
            GLES30.glShaderSource(it, src); GLES30.glCompileShader(it)
        }
        val vs = compile(GLES30.GL_VERTEX_SHADER, VERT)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, FRAG)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs); GLES30.glAttachShader(p, fs)
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        GLES30.glDeleteShader(vs); GLES30.glDeleteShader(fs)
        if (ok[0] == 0) { GLES30.glDeleteProgram(p); return 0 }
        return p
    }

    companion object {
        // Quad from gl_VertexID, mapped through the SurfaceTexture's own transform (which
        // already includes the sensor orientation).
        private const val VERT = """#version 300 es
            uniform vec2 uScale;
            uniform mat4 uSt;
            out vec2 vUv;
            void main() {
                float x = float(gl_VertexID & 1);
                float y = float((gl_VertexID >> 1) & 1);
                vec2 uv = vec2(x, y);
                vUv = (uSt * vec4(uv, 0.0, 1.0)).xy;
                gl_Position = vec4((vec2(x, y) * 2.0 - 1.0) * uScale, 0.0, 1.0);
            }
        """
        private const val FRAG = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            precision highp sampler3D;
            in vec2 vUv;
            uniform samplerExternalOES uCam;
            uniform sampler3D uLut;
            uniform int uUseLut;
            uniform float uGain;
            out vec4 fragColor;
            vec3 srgbDecode(vec3 c) {
                return mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), c));
            }
            vec3 shaperEncode(vec3 c) {
                return mix(c * 12.92, 1.055 * pow(max(c, 0.0), vec3(1.0 / 2.4)) - 0.055,
                           step(vec3(0.0031308), c));
            }
            // Linear sRGB (D65) -> linear ProPhoto (D50, Bradford), column-major.
            const mat3 SRGB_TO_PROPHOTO = mat3(
                0.5293459, 0.0983620, 0.0168799,
                0.3300437, 0.8734707, 0.1176744,
                0.1406104, 0.0281673, 0.8654457);
            void main() {
                vec3 c = texture(uCam, vUv).rgb;
                if (uUseLut == 1) {
                    vec3 lin = SRGB_TO_PROPHOTO * srgbDecode(c) * uGain;
                    vec3 e = shaperEncode(clamp(lin, 0.0, 1.0));
                    c = texture(uLut, vec3(e.b, e.g, e.r)).rgb;
                }
                fragColor = vec4(c, 1.0);
            }
        """
    }
}
