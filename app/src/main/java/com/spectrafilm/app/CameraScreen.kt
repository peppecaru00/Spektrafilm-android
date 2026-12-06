/*
 * Spektrafilm for Android — RAW camera screen. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Viewfinder (optionally through a film look), lens switcher, histogram, full manual
 * exposure and focus, and a shutter that saves an unprocessed DNG to DCIM/Spektrafilm.
 * The camera stays open after a shot; the thumbnail opens the last one in the editor.
 */
package com.spectrafilm.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Build
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as GSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.spectrafilm.engine.AppRenderOutcome
import com.spectrafilm.engine.SpektraEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private enum class CamControl { ISO, SHUTTER, FOCUS, EV }

/** "1/250", "1/2", "2s". */
internal fun formatShutter(ns: Long): String {
    if (ns <= 0) return "—"
    val s = ns / 1e9
    return if (s >= 0.5) "%.1fs".format(Locale.US, s).replace(".0s", "s") else "1/${(1.0 / s).roundToInt()}"
}

@Composable
fun CameraScreen(onBack: () -> Unit, onOpenShot: (android.net.Uri) -> Unit) {
    val ctx = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (granted) {
            CameraContent(onBack, onOpenShot)
        } else {
            Column(
                Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(stringResource(R.string.camera_permission_needed), color = Color.White)
                FilledTonalButton(onClick = { ask.launch(Manifest.permission.CAMERA) }) {
                    Text(stringResource(R.string.camera_permission_grant))
                }
            }
            BackButton(onBack, Modifier.statusBarsPadding().padding(8.dp))
        }
    }
}

@Composable
private fun BackButton(onBack: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(onClick = onBack, modifier = modifier) {
        Icon(MaterialSymbols.ArrowBack, contentDescription = stringResource(R.string.camera_close), tint = Color.White)
    }
}

@Composable
private fun CameraContent(onBack: () -> Unit, onOpenShot: (android.net.Uri) -> Unit) {
    val ctx = LocalContext.current
    val controller = remember { CameraRawController(ctx.applicationContext) }
    val lenses = remember { controller.rawLenses() }
    var lensId by rememberSaveable { mutableStateOf(lenses.firstOrNull { it.zoomLabel == "1x" }?.id ?: lenses.firstOrNull()?.id) }
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    val ranges by controller.ranges.collectAsState()
    val live by controller.live.collectAsState()
    val histogram by controller.histogram.collectAsState()
    val busy by controller.busy.collectAsState()
    val error by controller.error.collectAsState()
    val lastShot by controller.lastShot.collectAsState()
    var settings by remember { mutableStateOf(ManualSettings()) }
    var control by rememberSaveable { mutableStateOf(CamControl.SHUTTER) }

    // Open (or switch) the camera once the GL surface has handed over its texture.
    LaunchedEffect(lensId, texture) {
        val t = texture ?: return@LaunchedEffect
        lensId?.let { controller.open(it, t) }
    }
    LaunchedEffect(settings) { controller.update(settings) }
    // Close the camera when the app leaves the screen, reopen on return.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_PAUSE -> controller.close()
                Lifecycle.Event.ON_RESUME -> { val t = texture; val id = lensId; if (t != null && id != null) controller.open(id, t) }
                else -> Unit
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs); controller.release() }
    }
    // Portrait-locked like a camera app, so the preview never turns under the hand; the DNG
    // still gets the way the phone is held from the orientation sensor below.
    DisposableEffect(Unit) {
        val activity = ctx.findActivity()
        val before = activity?.requestedOrientation
        activity?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose { if (before != null) activity.requestedOrientation = before }
    }
    // Device orientation, for the DNG's orientation tag.
    DisposableEffect(Unit) {
        val listener = object : OrientationEventListener(ctx) {
            override fun onOrientationChanged(o: Int) {
                if (o != ORIENTATION_UNKNOWN) controller.deviceRotation = ((o + 45) / 90 * 90) % 360
            }
        }
        listener.enable()
        onDispose { listener.disable() }
    }

    // Look: bake the picked built-in look into a 3D LUT for the viewfinder.
    val presets = remember { runCatching { BuiltInPresets.load(ctx) }.getOrDefault(emptyList()) }
    var lookId by rememberSaveable { mutableStateOf<String?>(null) }
    var lut by remember { mutableStateOf<CubeLut?>(null) }
    // How the editor will expose this look's RAW: re-metered to mid-grey, or the RAW EV.
    var lookExposure by remember { mutableStateOf<Pair<Boolean, Float>>(false to 0f) }
    LaunchedEffect(lookId) {
        controller.lookId = lookId
        val preset = presets.firstOrNull { it.id == lookId }
        lut = if (preset == null) null else withContext(Dispatchers.Default) {
            runCatching {
                val state = ParamsState()
                BuiltInPresets.apply(preset, state)
                lookExposure = state.autoExposure to state.rawExposureEv
                val bake = ctx.appContainer.engine().bakeCubeLut(state.toParams(), 33, SpektraEngine.SHAPER_SRGB)
                bake.reportOutcome(AppRenderOutcome.CONSUMED)
                CubeLut.parse(bake.text)
            }.getOrNull()
        }
    }

    val displayDeg = when (LocalView.current.display?.rotation) {
        Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0
    }
    val rotation = (ranges.sensorOrientation - displayDeg + 360) % 360

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(1f)) {
            CameraViewfinder(
                lut = lut,
                gain = run {
                    val meter by controller.meter.collectAsState()
                    val (auto, ev) = lookExposure
                    // shortcut: every metering method previews as centre-weighted.
                    if (auto) (0.184f / meter).coerceIn(0.0625f, 16f) else Math.pow(2.0, ev.toDouble()).toFloat()
                },
                rotation = rotation,
                bufferSize = ranges.previewSize,
                onTexture = { texture = it },
                modifier = Modifier.fillMaxSize(),
            )
            FocusOverlay(
                rotation = rotation,
                bufferSize = ranges.previewSize,
                faces = controller.faces.collectAsState().value,
                target = controller.target.collectAsState().value,
                tracking = controller.tracking.collectAsState().value,
                onTap = { x, y -> controller.focusAt(x, y) },
                modifier = Modifier.fillMaxSize(),
            )
            Row(
                Modifier.fillMaxWidth().statusBarsPadding().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack)
                Spacer(Modifier.weight(1f))
                Histogram(histogram, Modifier.size(width = 120.dp, height = 48.dp))
            }
            if (error != null) {
                Text(
                    stringResource(R.string.camera_error, error ?: ""),
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center).background(Color(0x99000000)).padding(12.dp),
                )
            }
            if (lenses.size > 1) {
                Row(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                        .background(Color(0x66000000), CircleShape).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    lenses.forEach { l ->
                        val on = l.id == lensId
                        Box(
                            Modifier.size(44.dp).clip(CircleShape)
                                .background(if (on) Color.White.copy(alpha = 0.9f) else Color.Transparent)
                                .clickable { lensId = l.id },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(l.zoomLabel, color = if (on) Color.Black else Color.White, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }

        // A Surface, not a background, so text in the panel gets the onSurface content colour.
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) { Column(
            Modifier.fillMaxWidth().navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Look for the viewfinder.
            ChipSelector(
                selected = lookId,
                options = listOf<String?>(null) + presets.map { it.id },
                display = { id -> presets.firstOrNull { it.id == id }?.name ?: ctx.getString(R.string.camera_look_none) },
                onSelect = { lookId = it },
            )
            // Which setting the slider drives, each showing its live value (A = auto).
            val labels = mapOf(
                CamControl.ISO to "ISO",
                CamControl.SHUTTER to formatShutter(settings.exposureNs ?: live.exposureNs),
                CamControl.FOCUS to stringResource(R.string.camera_focus),
                CamControl.EV to "EV %+.1f".format(Locale.US, settings.evSteps * ranges.evStep),
            )
            ConnectedChoiceRow(
                options = CamControl.entries.filter { it != CamControl.FOCUS || ranges.minFocusDiopters > 0f }
                    .map { it to labels.getValue(it) },
                selected = control,
                onSelect = { control = it },
            )
            ControlSlider(control, settings, live, ranges) { settings = it }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LastShotThumb(lastShot, onOpenShot, Modifier.size(56.dp))
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.size(76.dp).border(4.dp, MaterialTheme.colorScheme.onSurface, CircleShape).padding(8.dp)
                        .clip(CircleShape)
                        .background(if (busy) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface)
                        .clickable(enabled = !busy) { controller.capture() },
                )
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.size(56.dp))
            }
        } }
    }
}

/** The slider for [control], plus an Auto chip. Exposure and ISO move on a log scale. */
@Composable
private fun ControlSlider(
    control: CamControl,
    s: ManualSettings,
    live: LiveExposure,
    r: CameraRanges,
    onChange: (ManualSettings) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val isAuto = when (control) {
            CamControl.ISO -> s.iso == null
            CamControl.SHUTTER -> s.exposureNs == null
            CamControl.FOCUS -> s.focusDiopters == null
            CamControl.EV -> s.evSteps == 0
        }
        FilterChip(
            selected = isAuto,
            onClick = {
                onChange(when (control) {
                    CamControl.ISO -> s.copy(iso = null)
                    CamControl.SHUTTER -> s.copy(exposureNs = null)
                    CamControl.FOCUS -> s.copy(focusDiopters = null)
                    CamControl.EV -> s.copy(evSteps = 0)
                })
            },
            label = { Text(stringResource(R.string.camera_auto)) },
        )
        Box(Modifier.weight(1f)) {
            when (control) {
                CamControl.ISO -> {
                    val lo = ln(r.iso.first.toFloat()); val hi = ln(r.iso.last.toFloat())
                    val cur = (s.iso ?: live.iso.coerceIn(r.iso.first, r.iso.last)).toFloat()
                    EnhancedSlider("ISO", ((ln(cur) - lo) / (hi - lo)).coerceIn(0f, 1f), 0f..1f,
                        { onChange(s.copy(iso = exp(lo + it * (hi - lo)).roundToInt())) }, decimals = 2,
                        format = { exp(lo + it * (hi - lo)).roundToInt().toString() })
                }
                CamControl.SHUTTER -> {
                    val lo = ln(r.exposureNs.first.toDouble()); val hi = ln(r.exposureNs.last.toDouble())
                    val cur = (s.exposureNs ?: live.exposureNs.coerceIn(r.exposureNs.first, r.exposureNs.last)).toDouble()
                    EnhancedSlider(stringResource(R.string.camera_shutter), ((ln(cur) - lo) / (hi - lo)).toFloat().coerceIn(0f, 1f), 0f..1f,
                        { onChange(s.copy(exposureNs = exp(lo + it * (hi - lo)).roundToLong())) }, decimals = 2,
                        format = { formatShutter(exp(lo + it * (hi - lo)).roundToLong()) })
                }
                CamControl.FOCUS -> EnhancedSlider(
                    stringResource(R.string.camera_focus_distance),
                    s.focusDiopters ?: live.focusDiopters.coerceIn(0f, r.minFocusDiopters), 0f..r.minFocusDiopters,
                    { onChange(s.copy(focusDiopters = it)) }, decimals = 1,
                )
                CamControl.EV -> EnhancedSlider(
                    stringResource(R.string.camera_ev), s.evSteps.toFloat(),
                    r.evSteps.first.toFloat()..r.evSteps.last.coerceAtLeast(r.evSteps.first + 1).toFloat(),
                    { onChange(s.copy(evSteps = it.roundToInt())) }, step = 1f, decimals = 0, default = 0f,
                    format = { "%+.1f".format(Locale.US, it * r.evStep) },
                )
            }
        }
    }
}

@Composable
private fun Histogram(bins: FloatArray, modifier: Modifier = Modifier) {
    Canvas(modifier.clip(RoundedCornerShape(6.dp)).background(Color(0x66000000))) {
        val w = size.width / bins.size
        bins.forEachIndexed { i, v ->
            val h = v * size.height
            drawRect(Color.White.copy(alpha = 0.8f), Offset(i * w, size.height - h), GSize(w, h))
        }
    }
}

@Composable
private fun LastShotThumb(uri: android.net.Uri?, onOpen: (android.net.Uri) -> Unit, modifier: Modifier) {
    val ctx = LocalContext.current
    var thumb by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(uri) {
        thumb = if (uri == null || Build.VERSION.SDK_INT < 29) null else withContext(Dispatchers.IO) {
            runCatching { ctx.contentResolver.loadThumbnail(uri, android.util.Size(160, 160), null).asImageBitmap() }.getOrNull()
        }
    }
    Box(
        modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(enabled = uri != null) { uri?.let(onOpen) },
        contentAlignment = Alignment.Center,
    ) {
        thumb?.let {
            Image(it, contentDescription = stringResource(R.string.camera_last_shot), contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

/**
 * Taps on the viewfinder (focus and follow there; tap the box again to let go), and the boxes
 * over it: faces thin and white, the tapped subject yellow while followed, white once lost.
 * The frame is fitted inside the view exactly as [CameraViewfinder] draws it.
 */
@Composable
private fun FocusOverlay(
    rotation: Int,
    bufferSize: Size,
    faces: List<NRect>,
    target: NRect?,
    tracking: Boolean,
    onTap: (Float, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tap = androidx.compose.runtime.rememberUpdatedState(onTap)
    fun frameRect(w: Float, h: Float): androidx.compose.ui.geometry.Rect {
        val turned = rotation % 180 == 90
        val aspect = if (turned) bufferSize.height.toFloat() / bufferSize.width else bufferSize.width.toFloat() / bufferSize.height
        val fw = if (aspect > w / h) w else h * aspect
        val fh = if (aspect > w / h) w / aspect else h
        return androidx.compose.ui.geometry.Rect(Offset((w - fw) / 2, (h - fh) / 2), GSize(fw, fh))
    }
    Canvas(
        modifier.pointerInput(rotation, bufferSize) {
            detectTapGestures { o ->
                val f = frameRect(size.width.toFloat(), size.height.toFloat())
                if (!f.contains(o)) return@detectTapGestures
                val (bx, by) = uprightToBuffer((o.x - f.left) / f.width, (o.y - f.top) / f.height, rotation)
                tap.value(bx, by)
            }
        },
    ) {
        val f = frameRect(size.width, size.height)
        fun box(r: NRect, color: Color, stroke: Float) {
            val u = r.upright(rotation)
            drawRoundRect(
                color,
                topLeft = Offset(f.left + u.l * f.width, f.top + u.t * f.height),
                size = GSize(u.w * f.width, u.h * f.height),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(8.dp.toPx()),
                style = androidx.compose.ui.graphics.drawscope.Stroke(stroke),
            )
        }
        if (target == null) faces.forEach { box(it, Color.White.copy(alpha = 0.85f), 1.5.dp.toPx()) }
        target?.let { box(it, if (tracking) Color(0xFFFFD54F) else Color.White, 2.dp.toPx()) }
    }
}
