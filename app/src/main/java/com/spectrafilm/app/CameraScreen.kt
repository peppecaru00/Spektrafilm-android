/*
 * Spektrafilm for Android — RAW camera screen. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Viewfinder (optionally through a film look), lens switcher, histogram, full manual
 * exposure and focus, and a shutter that saves an unprocessed DNG to DCIM/Spektrafilm.
 * The camera stays open after a shot; the thumbnail opens the Spektrafilm gallery.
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
import androidx.compose.animation.Crossfade
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.spectrafilm.engine.AppRenderOutcome
import com.spectrafilm.engine.SpektraEngine
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class CamControl { ISO, SHUTTER, FOCUS, EV, WB, TINT }

/** "1/250", "1/2", "2s". */
internal fun formatShutter(ns: Long): String {
    if (ns <= 0) return "—"
    val s = ns / 1e9
    return if (s >= 0.5) "%.1fs".format(Locale.US, s).replace(".0s", "s") else "1/${(1.0 / s).roundToInt()}"
}

@Composable
fun CameraScreen(onBack: () -> Unit, onOpenShot: (android.net.Uri) -> Unit, onOpenGallery: () -> Unit) {
    val ctx = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        if (granted) {
            CameraContent(onBack, onOpenShot, onOpenGallery)
        } else {
            Column(
                Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(stringResource(R.string.camera_permission_needed), color = MaterialTheme.colorScheme.onSurface)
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
        Icon(MaterialSymbols.ArrowBack, contentDescription = stringResource(R.string.camera_close), tint = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun CameraContent(onBack: () -> Unit, onOpenShot: (android.net.Uri) -> Unit, onOpenGallery: () -> Unit) {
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
    var burst by rememberSaveable { mutableIntStateOf(CameraRawController.BURST_AUTO) }
    LaunchedEffect(burst) { controller.burstFrames = burst }
    var bracket by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(bracket) { controller.bracketed = bracket }
    val overEv by controller.overexposeEv.collectAsState()
    val merging by controller.merging.collectAsState()
    val shotFrames by controller.shotFrames.collectAsState()
    val underEv by controller.underexposeEv.collectAsState()
    var protect by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(protect) { controller.protectHighlights = protect }
    val hiResMode by controller.hiResMode.collectAsState()
    var hiRes by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(hiRes) { controller.hiRes = hiRes }
    var jpeg by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(jpeg) { controller.jpeg = jpeg }

    // Open (or switch) the camera once the GL surface has handed over its texture.
    LaunchedEffect(Unit) { controller.loadLatestShot() }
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

    // Laid out like a pro camera app: the preview at the frame's own (upright) shape from the
    // top, with back, histogram, lens and exposure rows over it; below it the open slider, the
    // shutter centred in the remaining space, and the looks underneath (where camera apps keep
    // their modes). Colours come from the app theme.
    val frameAspect = ranges.previewSize.let { s ->
        if (rotation % 180 == 90) s.height.toFloat() / s.width else s.width.toFloat() / s.height
    }
    var sliderOpen by rememberSaveable { mutableStateOf(false) }
    var showHistogram by rememberSaveable { mutableStateOf(false) }
    val developing by controller.developing.collectAsState()
    // Instant preview: the viewfinder frame grabbed at the shutter, shown until the shot that
    // replaces [previewBase] as the last shot (its DNG, or its developed JPEG) has loaded.
    var snapTick by remember { mutableIntStateOf(0) }
    var snapShot by remember { mutableIntStateOf(0) }
    var shotPreview by remember { mutableStateOf<ImageBitmap?>(null) }
    var previewBase by remember { mutableStateOf<android.net.Uri?>(null) }
    var viewing by remember { mutableStateOf(false) }
    val pending = busy || merging || developing > 0
    val colors = MaterialTheme.colorScheme
    val overlay = colors.surfaceContainer.copy(alpha = 0.6f)
    // A Surface, so text below the preview gets the theme's onSurface colour.
    Surface(color = colors.surface) { BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        val minBottom = 232.dp
        val finderHeight = minOf(maxWidth / frameAspect, maxHeight - minBottom)
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().height(finderHeight), contentAlignment = Alignment.Center) {
                Box(Modifier.height(finderHeight).aspectRatio(frameAspect)) {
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
                        snapshotTick = snapTick,
                        onSnapshot = { shotPreview = it.asImageBitmap(); controller.preview(snapShot, it) },
                    )
                    FocusOverlay(
                        rotation = rotation,
                        bufferSize = ranges.previewSize,
                        faces = controller.faces.collectAsState().value,
                        target = controller.target.collectAsState().value,
                        tracking = controller.tracking.collectAsState().value,
                        onTap = { x, y -> sliderOpen = false; controller.focusAt(x, y) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Column(
                    Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(8.dp),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BackButton(onBack, Modifier.background(overlay, CircleShape))
                    Spacer(Modifier.weight(1f))
                    // Output: the DNG as shot, or developed to a JPEG (CameraJpeg).
                    val formatLabel = stringResource(if (jpeg) R.string.camera_format_jpeg else R.string.camera_format_raw)
                    IconButton(
                        onClick = { jpeg = !jpeg },
                        modifier = Modifier.background(overlay, CircleShape).semantics { contentDescription = formatLabel },
                    ) {
                        Text(if (jpeg) "JPG" else "RAW", style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
                    }
                    // Full-resolution RAW, on lenses that have a measured mode for it.
                    hiResMode?.let { m ->
                        val hrLabel = stringResource(R.string.camera_hi_res, m.megapixels)
                        IconButton(
                            onClick = { hiRes = !hiRes },
                            modifier = Modifier.background(if (hiRes) colors.primaryContainer else overlay, CircleShape)
                                .semantics { contentDescription = hrLabel },
                        ) {
                            Text("HR", style = MaterialTheme.typography.labelLarge, color = if (hiRes) colors.onPrimaryContainer else colors.onSurface)
                        }
                    }
                    // Highlight protection for merged bursts: on = darkened for blown highlights.
                    val protectLabel = stringResource(R.string.camera_protect_highlights)
                    IconButton(
                        onClick = { protect = !protect },
                        modifier = Modifier.background(if (protect) colors.primaryContainer else overlay, CircleShape),
                    ) {
                        Icon(
                            MaterialSymbols.Exposure, contentDescription = protectLabel,
                            tint = if (protect) colors.onPrimaryContainer else colors.onSurface,
                        )
                    }
                    val histLabel = stringResource(R.string.editor_histogram)
                    IconButton(
                        onClick = { showHistogram = !showHistogram },
                        modifier = Modifier.background(if (showHistogram) colors.primaryContainer else overlay, CircleShape),
                    ) {
                        Icon(
                            MaterialSymbols.BarChart, contentDescription = histLabel,
                            tint = if (showHistogram) colors.onPrimaryContainer else colors.onSurface,
                        )
                    }
                }
                // Under the buttons, so the top row keeps its width for them.
                if (showHistogram) Histogram(histogram, Modifier.size(width = 120.dp, height = 48.dp))
                }
                if (merging) {
                    Text(
                        stringResource(R.string.camera_burst_merging, shotFrames) + when {
                            overEv > 0f && underEv >= 0.05f -> "  −%.1f / +%.1f EV".format(underEv, overEv)
                            overEv > 0f -> "  +%.1f EV".format(overEv)
                            underEv > 0f -> "  −%.1f EV".format(underEv)
                            else -> ""
                        },
                        color = colors.onSurface,
                        modifier = Modifier.background(overlay, RoundedCornerShape(8.dp)).padding(12.dp),
                    )
                }
                if (error != null) {
                    Text(
                        stringResource(R.string.camera_error, error ?: ""),
                        color = colors.onErrorContainer,
                        modifier = Modifier.background(colors.errorContainer, RoundedCornerShape(8.dp)).padding(12.dp),
                    )
                }
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // The open setting's dial takes the lens row's place, fading in and out.
                    androidx.compose.animation.AnimatedContent(
                        targetState = sliderOpen,
                        transitionSpec = { androidx.compose.animation.fadeIn() togetherWith androidx.compose.animation.fadeOut() },
                        contentAlignment = Alignment.Center,
                        label = "dial",
                    ) { open ->
                        if (open) {
                            ControlDial(control, settings, live, ranges, { settings = it }, onAuto = { settings = it; sliderOpen = false })
                        } else if (lenses.size > 1) {
                            LensRow(lenses, lensId) { lensId = it }
                        } else {
                            Spacer(Modifier.height(52.dp))
                        }
                    }
                    ExposureRow(
                        controls = CamControl.entries.filter { it != CamControl.FOCUS || ranges.minFocusDiopters > 0f },
                        settings = settings, live = live, ranges = ranges,
                        open = control.takeIf { sliderOpen },
                        onTap = { c -> sliderOpen = !(sliderOpen && control == c); control = c },
                    )
                }
            }
            Column(Modifier.fillMaxWidth().weight(1f)) {
                // The shutter in the middle of the space left, as in a camera app.
                Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 24.dp)) {
                    LastShotThumb(
                        lastShot, shotPreview, pending, developing,
                        onLoaded = { if (it != previewBase) shotPreview = null },
                        // Still developing: the instant preview; done: the gallery, as a stock camera does.
                        onOpen = { if (pending || shotPreview != null) viewing = true else onOpenGallery() },
                        modifier = Modifier.size(56.dp).align(Alignment.CenterStart),
                    )
                    Box(
                        Modifier.align(Alignment.Center).requiredSize(80.dp)
                            .border(4.dp, colors.onSurface, CircleShape).padding(7.dp)
                            .clip(CircleShape)
                            .background(if (busy) colors.outline else colors.primary)
                            .clickable(enabled = !busy) {
                                previewBase = lastShot
                                snapShot = controller.capture()
                                snapTick++
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        // Capturing (frames coming in) or merging them.
                        if (busy || merging) SpectraLoadingIndicator(Modifier.size(48.dp), color = colors.onPrimary)
                    }
                    val autoFrames = autoBurstFrames(settings.iso ?: live.iso, settings.exposureNs ?: live.exposureNs)
                    BurstButton(burst, autoFrames, { burst = it }, bracket, { bracket = it }, Modifier.size(56.dp).align(Alignment.CenterEnd))
                }
                // Look for the viewfinder.
                Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
                    ChipSelector(
                        selected = lookId,
                        options = listOf<String?>(null) + presets.map { it.id },
                        display = { id -> presets.firstOrNull { it.id == id }?.name ?: ctx.getString(R.string.camera_look_none) },
                        onSelect = { lookId = it },
                    )
                }
            }
        }
        if (viewing) ShotViewer(lastShot, shotPreview, pending, onClose = { viewing = false }, onEdit = { u -> viewing = false; onOpenShot(u) })
    } }
}

/**
 * The last shot full screen: the instant preview while it develops, then the developed file
 * fading in over it. Tap to close; Edit once it is done.
 */
@Composable
private fun ShotViewer(
    uri: android.net.Uri?,
    preview: ImageBitmap?,
    pending: Boolean,
    onClose: () -> Unit,
    onEdit: (android.net.Uri) -> Unit,
) {
    val ctx = LocalContext.current
    var full by remember { mutableStateOf<Pair<android.net.Uri, ImageBitmap>?>(null) }
    LaunchedEffect(uri) {
        if (uri == null || Build.VERSION.SDK_INT < 29) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            runCatching { ctx.contentResolver.loadThumbnail(uri, android.util.Size(2048, 2048), null).asImageBitmap() }.getOrNull()
        }?.let { full = uri to it }
    }
    // The preview while it is the newer picture; the loaded shot once it is.
    val shown = preview ?: full?.second
    androidx.activity.compose.BackHandler(onBack = onClose)
    Box(
        Modifier.fillMaxSize().background(Color.Black).clickable(onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        Crossfade(shown, label = "shot") { img ->
            img?.let { Image(it, contentDescription = stringResource(R.string.camera_last_shot), contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) }
        }
        Row(
            Modifier.align(Alignment.BottomCenter).padding(24.dp)
                .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.7f), CircleShape)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (pending) {
                SpectraLoadingIndicator(Modifier.size(32.dp))
                Text(stringResource(R.string.camera_developing), color = MaterialTheme.colorScheme.onSurface)
            } else if (uri != null) {
                FilledTonalButton(onClick = { onEdit(uri) }) { Text(stringResource(R.string.camera_edit_shot)) }
            }
        }
    }
}

/** The lens buttons, over the bottom of the preview. */
@Composable
private fun LensRow(lenses: List<RawLens>, selected: String?, onSelect: (String) -> Unit) {
    Row(
        Modifier.background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.6f), CircleShape).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        lenses.forEach { l ->
            val on = l.id == selected
            Box(
                Modifier.size(44.dp).clip(CircleShape)
                    .background(if (on) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .clickable { onSelect(l.id) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    l.zoomLabel, style = MaterialTheme.typography.labelMedium,
                    color = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

/** Exposure values over the preview (A = auto); tapping one opens its slider above. */
@Composable
private fun ExposureRow(
    controls: List<CamControl>,
    settings: ManualSettings,
    live: LiveExposure,
    ranges: CameraRanges,
    open: CamControl?,
    onTap: (CamControl) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        controls.forEach { c ->
            val auto = when (c) {
                CamControl.ISO -> settings.iso == null
                CamControl.SHUTTER -> settings.exposureNs == null
                CamControl.FOCUS -> settings.focusDiopters == null
                CamControl.EV -> false
                CamControl.WB -> settings.wbKelvin == null
                CamControl.TINT -> settings.wbTint == null
            }
            val label = when (c) {
                CamControl.ISO -> "ISO"
                CamControl.SHUTTER -> "S"
                CamControl.FOCUS -> stringResource(R.string.camera_focus)
                CamControl.EV -> "EV"
                CamControl.WB -> "WB"
                CamControl.TINT -> stringResource(R.string.camera_tint)
            }
            val value = when (c) {
                CamControl.ISO -> (settings.iso ?: live.iso).toString()
                CamControl.SHUTTER -> formatShutter(settings.exposureNs ?: live.exposureNs)
                CamControl.FOCUS -> "%.1f".format(Locale.US, settings.focusDiopters ?: live.focusDiopters)
                CamControl.EV -> "%+.1f".format(Locale.US, settings.evSteps * ranges.evStep)
                CamControl.WB -> "${((settings.wbKelvin ?: live.wbKelvin) / 50f).roundToInt() * 50}K"
                CamControl.TINT -> "%.3f".format(Locale.US, settings.wbTint ?: live.wbTint)
            }
            val accent = if (c == open) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
            Column(
                Modifier.clip(RoundedCornerShape(10.dp)).clickable { onTap(c) }.padding(horizontal = 4.dp, vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    if (auto) "A $label" else label,
                    color = accent.copy(alpha = 0.7f), style = MaterialTheme.typography.labelMedium,
                )
                Text(value, color = accent, style = MaterialTheme.typography.titleMedium, maxLines = 1)
            }
        }
    }
}

/** How many RAW frames each shot merges: tap for the menu. */
@Composable
private fun BurstButton(
    choice: Int, autoFrames: Int, onSelect: (Int) -> Unit, bracket: Boolean, onBracket: (Boolean) -> Unit, modifier: Modifier,
) {
    var open by remember { mutableStateOf(false) }
    val auto = choice == CameraRawController.BURST_AUTO
    val frames = if (auto) autoFrames else choice
    val desc = stringResource(R.string.camera_burst)
    Box(modifier) {
        Column(
            Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp))
                .background(
                    if (frames > 1) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerHighest,
                )
                .clickable(onClickLabel = desc) { open = true },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            val fg = if (frames > 1) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
            Text(if (auto) "A ${frames}×" else "${frames}×", color = fg, style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(when {
                    frames > 1 && bracket -> R.string.camera_burst_label_bracket
                    frames > 1 -> R.string.camera_burst_label_merge
                    else -> R.string.camera_burst_label_single
                }),
                color = fg, style = MaterialTheme.typography.labelSmall,
            )
        }
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(stringResource(R.string.camera_burst_auto, autoFrames)) },
                onClick = { onSelect(CameraRawController.BURST_AUTO); open = false },
                trailingIcon = if (auto) ({ Icon(MaterialSymbols.Check, contentDescription = null) }) else null,
            )
            BURST_OPTIONS.forEach { n ->
                androidx.compose.material3.DropdownMenuItem(
                    text = {
                        Text(if (n == 1) stringResource(R.string.camera_burst_single) else stringResource(R.string.camera_burst_frames, n))
                    },
                    onClick = { onSelect(n); open = false },
                    trailingIcon = if (!auto && n == frames) ({ Icon(MaterialSymbols.Check, contentDescription = null) }) else null,
                )
            }
            // Bracketing needs a short and a long group: from 3 frames up.
            androidx.compose.material3.HorizontalDivider()
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(stringResource(R.string.camera_burst_bracket)) },
                onClick = { onBracket(!bracket); open = false },
                enabled = frames >= 3,
                trailingIcon = { androidx.compose.material3.Switch(checked = bracket && frames >= 3, onCheckedChange = null) },
            )
        }
    }
}

private val BURST_OPTIONS = listOf(1, 2, 3, 4, 6, 8, 12)
private const val WB_MIN_K = 2000f
private const val WB_MAX_K = 10000f
private const val TINT_SPAN = 0.15f

/** How a setting maps to the dial: its position 0..1, the setting at a position, and its text. */
private class DialSpec(val pos: Float, val at: (Float) -> ManualSettings, val text: (Float) -> String, val steps: Int, val auto: ManualSettings, val isAuto: Boolean)

private fun dialSpec(control: CamControl, s: ManualSettings, live: LiveExposure, r: CameraRanges): DialSpec = when (control) {
    // ISO and shutter move on a log scale.
    CamControl.ISO -> {
        val lo = ln(r.iso.first.toFloat()); val hi = ln(r.iso.last.toFloat())
        val cur = (s.iso ?: live.iso.coerceIn(r.iso.first, r.iso.last)).toFloat()
        fun iso(p: Float) = exp(lo + p * (hi - lo)).roundToInt()
        DialSpec(((ln(cur) - lo) / (hi - lo)).coerceIn(0f, 1f), { s.copy(iso = iso(it)) }, { iso(it).toString() }, 0, s.copy(iso = null), s.iso == null)
    }
    CamControl.SHUTTER -> {
        val lo = ln(r.exposureNs.first.toDouble()); val hi = ln(r.exposureNs.last.toDouble())
        val cur = (s.exposureNs ?: live.exposureNs.coerceIn(r.exposureNs.first, r.exposureNs.last)).toDouble()
        fun ns(p: Float) = exp(lo + p * (hi - lo)).roundToLong()
        DialSpec(((ln(cur) - lo) / (hi - lo)).toFloat().coerceIn(0f, 1f), { s.copy(exposureNs = ns(it)) },
            { formatShutter(ns(it)) }, 0, s.copy(exposureNs = null), s.exposureNs == null)
    }
    CamControl.FOCUS -> {
        val max = r.minFocusDiopters.coerceAtLeast(0.01f)
        DialSpec(((s.focusDiopters ?: live.focusDiopters) / max).coerceIn(0f, 1f), { s.copy(focusDiopters = it * max) },
            { "%.1f".format(Locale.US, it * max) }, 0, s.copy(focusDiopters = null), s.focusDiopters == null)
    }
    // Kelvin moves evenly in mired (1e6/K), as the eye sees a colour shift.
    CamControl.WB -> {
        val lo = 1e6f / WB_MAX_K; val hi = 1e6f / WB_MIN_K
        fun k(p: Float) = (1e6f / (hi - p * (hi - lo)) / 50f).roundToInt() * 50
        val cur = (s.wbKelvin ?: live.wbKelvin).coerceIn(WB_MIN_K, WB_MAX_K)
        DialSpec(((hi - 1e6f / cur) / (hi - lo)).coerceIn(0f, 1f), { s.copy(wbKelvin = k(it).toFloat()) },
            { "${k(it)}K" }, 0, s.copy(wbKelvin = null), s.wbKelvin == null)
    }
    CamControl.TINT -> {
        // A narrow span for fine control: 0.03 is already a visible cast.
        val lo = 1f - TINT_SPAN; val hi = 1f + TINT_SPAN
        fun t(p: Float) = ((lo + p * (hi - lo)) * 200).roundToInt() / 200f
        val cur = (s.wbTint ?: live.wbTint).coerceIn(lo, hi)
        DialSpec((cur - lo) / (hi - lo), { s.copy(wbTint = t(it)) }, { "%.3f".format(Locale.US, t(it)) }, 0,
            s.copy(wbTint = null), s.wbTint == null)
    }
    CamControl.EV -> {
        val first = r.evSteps.first; val n = (r.evSteps.last - first).coerceAtLeast(1)
        fun step(p: Float) = first + (p * n).roundToInt()
        DialSpec(((s.evSteps - first).toFloat() / n).coerceIn(0f, 1f), { s.copy(evSteps = step(it)) },
            { "%+.1f".format(Locale.US, step(it) * r.evStep) }, n, s.copy(evSteps = 0), s.evSteps == 0)
    }
}

/**
 * The open setting, where the lens row was: an "A" button (back to auto, closes the dial) and a
 * tick ruler to drag sideways under a fixed centre mark, with the value above it.
 */
@Composable
private fun ControlDial(
    control: CamControl,
    s: ManualSettings,
    live: LiveExposure,
    r: CameraRanges,
    onChange: (ManualSettings) -> Unit,
    onAuto: (ManualSettings) -> Unit,
) {
    val spec = dialSpec(control, s, live, r)
    val colors = MaterialTheme.colorScheme
    val autoLabel = stringResource(R.string.camera_auto)
    Row(
        Modifier.fillMaxWidth()
            .background(colors.surfaceContainer.copy(alpha = 0.6f), RoundedCornerShape(26.dp))
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape)
                .background(if (spec.isAuto) colors.primary else colors.surfaceContainerHighest)
                .clickable(onClickLabel = autoLabel) { onAuto(spec.auto) },
            contentAlignment = Alignment.Center,
        ) {
            Text("A", style = MaterialTheme.typography.titleMedium, color = if (spec.isAuto) colors.onPrimary else colors.onSurface)
        }
        RulerDial(spec.pos, spec.steps, { onChange(spec.at(it)) }, Modifier.weight(1f).padding(horizontal = 8.dp)) {
            Text(spec.text(spec.pos), style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
        }
    }
}

/**
 * Ticks that slide under a centre mark, [label] above them; dragging anywhere on either (the
 * whole value area, not just the ticks) moves it, left raises the value. [steps] > 0 snaps.
 */
@Composable
private fun RulerDial(pos: Float, steps: Int, onPos: (Float) -> Unit, modifier: Modifier, label: @Composable () -> Unit) {
    val current = androidx.compose.runtime.rememberUpdatedState(pos)
    // The drag handler outlives recompositions (switching ISO -> S keeps it), so it must call
    // the setting shown now, not the one it was created with.
    val setPos = androidx.compose.runtime.rememberUpdatedState(onPos)
    val tick = MaterialTheme.colorScheme.onSurface
    val mark = MaterialTheme.colorScheme.primary
    // Raw finger position, so a snapping dial still follows small drags.
    var dragPos by remember { mutableStateOf(pos) }
    Column(
        modifier.pointerInput(steps) {
            val span = size.width * 1.5f  // the whole range is 1.5 dial widths
            detectHorizontalDragGestures(
                onDragStart = { dragPos = current.value },
            ) { change, dx ->
                change.consume()
                dragPos = (dragPos - dx / span).coerceIn(0f, 1f)
                setPos.value(if (steps > 0) (dragPos * steps).roundToInt().toFloat() / steps else dragPos)
            }
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        label()
        Canvas(Modifier.fillMaxWidth().height(22.dp)) {
        val span = size.width * 1.5f
        val cx = size.width / 2
        val count = if (steps > 0) steps else 40
        for (i in 0..count) {
            val x = cx + (i.toFloat() / count - pos) * span
            if (x < 0 || x > size.width) continue
            val major = steps > 0 || i % 5 == 0
            val fade = 1f - kotlin.math.abs(x - cx) / cx * 0.7f
            val h = if (major) size.height * 0.8f else size.height * 0.45f
            drawLine(tick.copy(alpha = fade), Offset(x, size.height - h), Offset(x, size.height), strokeWidth = 1.5.dp.toPx())
        }
        drawLine(mark, Offset(cx, 0f), Offset(cx, size.height), strokeWidth = 2.5.dp.toPx())
        }
    }
}

@Composable
private fun Histogram(bins: FloatArray, modifier: Modifier = Modifier) {
    val bar = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f)
    Canvas(modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.6f))) {
        val w = size.width / bins.size
        bins.forEachIndexed { i, v ->
            val h = v * size.height
            drawRect(bar, Offset(i * w, size.height - h), GSize(w, h))
        }
    }
}

@Composable
private fun LastShotThumb(
    uri: android.net.Uri?,
    /** The instant preview of a shot still on its way; shown in place of [uri]'s thumbnail. */
    preview: ImageBitmap?,
    pending: Boolean,
    /** JPEGs still developing; a badge when more than one is queued. */
    queued: Int,
    /** [uri]'s thumbnail is in (so the preview can make way without a blank frame). */
    onLoaded: (android.net.Uri) -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier,
) {
    val ctx = LocalContext.current
    var thumb by remember { mutableStateOf<ImageBitmap?>(null) }
    val loaded = rememberUpdatedState(onLoaded)
    LaunchedEffect(uri) {
        if (uri == null || Build.VERSION.SDK_INT < 29) { thumb = null; return@LaunchedEffect }
        withContext(Dispatchers.IO) {
            runCatching { ctx.contentResolver.loadThumbnail(uri, android.util.Size(160, 160), null).asImageBitmap() }.getOrNull()
        }?.let { thumb = it; loaded.value(uri) }
    }
    val shown = preview ?: thumb
    Box(
        modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable { onOpen() },
        contentAlignment = Alignment.Center,
    ) {
        Crossfade(shown, label = "thumb") { img ->
            img?.let { Image(it, contentDescription = stringResource(R.string.camera_last_shot), contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        }
        if (pending) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)))
            SpectraLoadingIndicator(Modifier.size(40.dp), color = Color.White)
            if (queued > 1) {
                Text(
                    "$queued", style = MaterialTheme.typography.labelSmall, color = Color.White,
                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                )
            }
        }
    }
}

/**
 * Taps on the viewfinder (single AF there; tap the box again to let go), and the boxes
 * over it: faces thin and white, the tapped box yellow while focusing, white once locked.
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
