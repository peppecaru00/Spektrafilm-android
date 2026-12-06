/*
 * Spektrafilm for Android — the editor's top app bar. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Split out of EditorScreen.kt (#273).
 */
package com.spectrafilm.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun EditorTopBar(
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    /** Hold Undo: the named history list. */
    onShowHistory: () -> Unit,
    /** Hold Compare: true while the finger is down, the unedited photo shows. */
    onPeekOriginal: (Boolean) -> Unit,
    /**
     * A slider is moving: Undo, Redo and Compare fade back so the bar does not compete with
     * the photo. State, read in the draw phase, so a drag does not recompose the bar.
     */
    fading: State<Boolean>,
    onOpenSource: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenCamera: () -> Unit,
    /** Opens the Photo info sheet; null while there is no photo to describe (the demo image). */
    onPhotoInfo: (() -> Unit)?,
    /** A rendered photo is on screen: Crop and the view toggles have something to act on. */
    hasPhoto: Boolean,
    onCrop: () -> Unit,
    compare: Boolean,
    /** Compare and hold-for-original have a photo to act on (off while the Crop tab draws its own canvas). */
    compareEnabled: Boolean = hasPhoto,
    /** Histogram and clipping warnings have a preview to draw on (off while Crop or Frame draws its own canvas). */
    viewTogglesEnabled: Boolean = hasPhoto,
    histogram: Boolean,
    clipWarnings: Boolean,
    onToggleCompare: () -> Unit,
    onToggleHistogram: () -> Unit,
    onToggleClipWarnings: () -> Unit,
    onOpenLoupe: () -> Unit,
    /** The film stock in use, as the bar's title. */
    title: String,
    /** The print paper, or "scanned as positive"; null hides the line. */
    subtitle: String?,
    /**
     * Expanded window: the stage rail carries Export as its FAB, so the bar keeps Crop
     * instead. Compact and medium: Export is the bar's filled button and Crop moves into
     * More, as in the kit's photo editor.
     */
    wide: Boolean,
    exportVisible: Boolean,
    exporting: Boolean,
    onExport: () -> Unit,
    /** The last export saved and nothing changed since: the pill shows its check. */
    exportSaved: Boolean,
    onShare: () -> Unit,
) {
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), Color.Transparent),
                )
            )
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
    ) {
        // In full screen the bar moves up into the status strip; CutoutAwareBarRow keeps every
        // button clear of the front camera (Pen board, "Camera cutout" row). Plan first what
        // fits beside the camera, so the row stays IN the strip instead of dropping below it:
        // the Export pill takes only the room left over, and Compare moves into More when
        // even the icon-only pill would not fit.
        val cutoutBand = rememberCutoutBand()
        val density = LocalDensity.current
        val rtl = LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
        val showPill = !wide && exportVisible
        val barPlan = with(density) {
            val rowWidth = constraints.maxWidth - 8.dp.roundToPx()
            planEditorBar(
                rowWidth = rowWidth,
                holes = cutoutBand.holes(rowWidth, 64.dp.roundToPx(), rtl),
                button = 48.dp.roundToPx(),
                library = LIBRARY_BUTTON_SLOT.roundToPx(),
                camera = CAMERA_BUTTON_SLOT.roundToPx(),
                undoRedo = UNDO_REDO_WIDTH.roundToPx(),
                pillMin = EXPORT_PILL_ICON_WIDTH.roundToPx(),
                wide = wide,
                showPill = showPill,
            )
        }
        val compareInBar = barPlan.compareInBar
        val pillMaxWidth = barPlan.pillMaxWidth?.let { with(density) { it.toDp() } }
            // Whatever the row's fixed buttons leave: Library, Camera, the Undo/Redo pair,
            // Compare and More, plus the row's 4dp padding. The pill drops its label below that.
            ?: (maxWidth - LIBRARY_BUTTON_SLOT - CAMERA_BUTTON_SLOT - UNDO_REDO_WIDTH - 96.dp - 8.dp)
        CutoutAwareBarRow(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(horizontal = 4.dp),
            band = cutoutBand,
            navigation = {
            // The Library is the way back to the shoot: the bar's navigation slot.
            // 44dp, not 48, so Library, Camera and Undo/Redo fit before a centred cutout.
            TextTooltip(stringResource(R.string.library_title)) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                    PressIconButton(
                        onClick = onOpenLibrary,
                        modifier = Modifier.size(LIBRARY_BUTTON_SLOT).helpSpot(LocalQuickHelp.current, HelpSpot.LIBRARY),
                    ) {
                        Icon(
                            SpectraIcons.SourceImage, contentDescription = stringResource(R.string.library_title),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
            // Tonal like the Share half, 40dp so it fits beside Library on a cutout phone.
            if (barPlan.cameraInBar) TextTooltip(stringResource(R.string.camera_title)) {
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                    FilledTonalIconButton(
                        onClick = onOpenCamera,
                        modifier = Modifier.size(CAMERA_BUTTON_SLOT),
                    ) {
                        Icon(MaterialSymbols.PhotoCamera, contentDescription = stringResource(R.string.camera_title))
                    }
                }
            }
            },
            title = {
            // The kit's editor title: what this photo is being made with, the film stock,
            // with the print paper under it. Says something the photo itself cannot.
            Column(
                Modifier
                    .padding(horizontal = 4.dp)
                    .semantics(mergeDescendants = true) { heading() },
            ) {
                Text(
                    title,
                    // Emphasized title (M3 Expressive type): the one heading on the editor.
                    style = MaterialTheme.typography.titleMediumEmphasized,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            },
            actions = {
            if (wide) {
                TextTooltip(stringResource(R.string.editor_crop_transform_tooltip)) {
                    PressIconButton(onClick = onCrop, enabled = hasPhoto) {
                        Icon(
                            SpectraIcons.Crop, contentDescription = stringResource(R.string.editor_crop_transform),
                            tint = if (hasPhoto) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                        )
                    }
                }
            }
            // Undo / redo — in-session edit history. Disabled (dimmed) when the
            // respective stack is empty; one slider drag = one undo step. Holding Undo lists
            // every step by name. No tooltip on the hold buttons: a tooltip also opens on
            // long press and would land on top of what the hold does.
            val fadeAlpha by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (fading.value) BAR_FADE_ALPHA else 1f,
                animationSpec = if (fading.value) PANEL_DIM_OUT_SPEC else PANEL_DIM_IN_SPEC,
                label = "barFade",
            )
            val fade = Modifier.graphicsLayer { alpha = fadeAlpha }
            // Undo and Redo as one connected pair: one bar item, narrower than two buttons.
            Row(
                fade.heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(CONNECTED_GAP),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HoldIconButton(
                    onClick = onUndo,
                    onHoldStart = onShowHistory,
                    holdLabel = stringResource(R.string.editor_history_title),
                    enabled = canUndo || canRedo,
                    groupShape = connectedShape(0, 2),
                    groupWidth = UNDO_REDO_HALF,
                    modifier = Modifier.helpSpot(LocalQuickHelp.current, HelpSpot.UNDO),
                ) {
                    Icon(
                        SpectraIcons.Undo, contentDescription = stringResource(R.string.editor_action_undo),
                        tint = if (canUndo) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                    )
                }
                HoldIconButton(
                    onClick = onRedo,
                    onHoldStart = null,
                    enabled = canRedo,
                    groupShape = connectedShape(1, 2),
                    groupWidth = UNDO_REDO_HALF,
                ) {
                    Icon(
                        SpectraIcons.Redo, contentDescription = stringResource(R.string.editor_action_redo),
                        tint = if (canRedo) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                    )
                }
            }
            // Compare: tap for the split view, hold for the original while the finger is down.
            // Beside a camera cutout with no room, it moves into More (holding the photo
            // still shows the original).
            if (compareInBar) HoldIconButton(
                onClick = onToggleCompare,
                onHoldStart = { onPeekOriginal(true) },
                onHoldEnd = { onPeekOriginal(false) },
                enabled = compareEnabled,
                modifier = fade
                    .helpSpot(LocalQuickHelp.current, HelpSpot.COMPARE)
                    .semantics { toggleableState = ToggleableState(compare) },
            ) {
                Icon(
                    SpectraIcons.Compare, contentDescription = stringResource(R.string.editor_compare),
                    tint = when {
                        !compareEnabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                        compare -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
            }
            // Hidden, not disabled, when there is nothing to export.
            if (showPill) {
                ExportSharePill(
                    exporting = exporting,
                    saved = exportSaved,
                    onExport = onExport,
                    onShare = onShare,
                    modifier = Modifier.helpSpot(LocalQuickHelp.current, HelpSpot.EXPORT),
                    maxWidth = pillMaxWidth,
                )
            }
            // M3 app bars carry one or two essential actions: Export, then Undo and Redo.
            // Opening another photo, the view toggles, Settings and About live behind the
            // overflow menu.
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                TextTooltip(stringResource(R.string.editor_action_more)) {
                    PressIconButton(onClick = { menuOpen = true }) {
                        Icon(
                            SpectraIcons.More,
                            contentDescription = stringResource(R.string.editor_action_more),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                androidx.compose.material3.DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                ) {
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.editor_open_photo)) },
                        leadingIcon = { Icon(SpectraIcons.OpenPhoto, contentDescription = null) },
                        onClick = { menuOpen = false; onOpenSource() },
                    )
                    if (!barPlan.cameraInBar) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(R.string.camera_title)) },
                            leadingIcon = { Icon(MaterialSymbols.PhotoCamera, contentDescription = null) },
                            onClick = { menuOpen = false; onOpenCamera() },
                        )
                    }
                    if (!wide) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(R.string.editor_crop_transform)) },
                            leadingIcon = { Icon(SpectraIcons.Crop, contentDescription = null) },
                            enabled = hasPhoto,
                            onClick = { menuOpen = false; onCrop() },
                        )
                    }
                    HorizontalDivider()
                    // View toggles, moved off the photo: checkable items with a tick when on
                    // (m3-design-language, Menus: selected items get a checkmark). Each acts
                    // at once on the photo, so the menu closes after a tap. Compare has its
                    // own bar button now (tap: split view, hold: the original), except when
                    // the bar sits beside a camera cutout with no room for it.
                    if (!compareInBar) {
                        ViewToggleItem(stringResource(R.string.editor_compare), SpectraIcons.Compare, compare, compareEnabled) {
                            menuOpen = false; onToggleCompare()
                        }
                    }
                    ViewToggleItem(stringResource(R.string.editor_histogram), SpectraIcons.Histogram, histogram, viewTogglesEnabled) {
                        menuOpen = false; onToggleHistogram()
                    }
                    ViewToggleItem(stringResource(R.string.editor_menu_clipping), SpectraIcons.Clipping, clipWarnings, viewTogglesEnabled) {
                        menuOpen = false; onToggleClipWarnings()
                    }
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.editor_magnifier)) },
                        leadingIcon = { Icon(SpectraIcons.Loupe, contentDescription = null) },
                        enabled = hasPhoto,
                        onClick = { menuOpen = false; onOpenLoupe() },
                    )
                    HorizontalDivider()
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.photo_info_title)) },
                        leadingIcon = { Icon(SpectraIcons.Info, contentDescription = null) },
                        enabled = onPhotoInfo != null,
                        onClick = { menuOpen = false; onPhotoInfo?.invoke() },
                    )
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.editor_action_settings)) },
                        leadingIcon = { Icon(SpectraIcons.Settings, contentDescription = null) },
                        onClick = { menuOpen = false; onOpenSettings() },
                    )
                    val quickHelp = LocalQuickHelp.current
                    if (quickHelp != null) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(R.string.help_menu)) },
                            leadingIcon = { Icon(SpectraIcons.Help, contentDescription = null) },
                            onClick = { menuOpen = false; quickHelp.open() },
                        )
                    }
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(R.string.editor_action_about)) },
                        leadingIcon = { Icon(SpectraIcons.Info, contentDescription = null) },
                        onClick = { menuOpen = false; onOpenAbout() },
                    )
                }
            }
            },
        )
    }
}

/** A checkable More-menu item for one of the photo view toggles. */
@Composable
private fun ViewToggleItem(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    checked: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    androidx.compose.material3.DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = { Icon(icon, contentDescription = null) },
        trailingIcon = if (checked) {
            { Icon(SpectraIcons.Check, contentDescription = null) }
        } else {
            null
        },
        enabled = enabled,
        onClick = onClick,
        modifier = Modifier.semantics {
            role = Role.Checkbox
            toggleableState = ToggleableState(checked)
        },
    )
}

/** What the editor bar shows so that it fits beside the front camera ([planEditorBar]). */
internal data class EditorBarPlan(
    val compareInBar: Boolean,
    /** Camera sits beside Library; it moves into More only if even dropping Compare is not enough. */
    val cameraInBar: Boolean = true,
    /** Room for the Export pill in px; null when no cutout reaches the bar (plain sizing). */
    val pillMaxWidth: Int?,
)

/**
 * Plans the compact editor bar around camera cutout [holes] (from [CutoutBand.holes]), all in
 * px: Library and Camera at the start; then from the end More, the Export pill (when [showPill]),
 * Compare, Redo, Undo, and Crop when [wide]. Keeps Compare in the bar if everything fits
 * with the icon-only pill ([pillMin]), else moves it into More; if nothing helps, keeps it
 * (the row then drops below the cutout and has the full width). The pill gets the widest
 * room that still fits, so it shows its label whenever there is space for it.
 */
internal fun planEditorBar(
    rowWidth: Int,
    holes: List<Pair<Int, Int>>,
    button: Int,
    pillMin: Int,
    wide: Boolean,
    showPill: Boolean,
    library: Int = button,
    camera: Int = button,
    undoRedo: Int = 2 * button,
): EditorBarPlan {
    if (holes.isEmpty()) return EditorBarPlan(compareInBar = true, pillMaxWidth = null)
    fun fits(cameraInBar: Boolean, compareInBar: Boolean, pill: Int): Boolean {
        val actions = buildList {
            if (wide) add(button)
            add(undoRedo)
            if (compareInBar) add(button)
            if (showPill) add(pill)
            add(button)
        }
        val leading = if (cameraInBar) listOf(library, camera) else listOf(library)
        return placeBesideCutout(rowWidth, holes, leading, actions).fits
    }
    // Compare gives way first, then Camera; if nothing helps, keep both (the row drops below).
    val (camera, compareInBar) = listOf(true to true, true to false, false to false)
        .firstOrNull { (cam, cmp) -> fits(cam, cmp, pillMin) } ?: (true to true)
    if (!showPill || !fits(camera, compareInBar, pillMin)) {
        return EditorBarPlan(compareInBar, pillMaxWidth = null, cameraInBar = camera)
    }
    var lo = pillMin
    var hi = rowWidth
    while (lo < hi) {
        val mid = (lo + hi + 1) / 2
        if (fits(camera, compareInBar, mid)) lo = mid else hi = mid - 1
    }
    return EditorBarPlan(compareInBar, pillMaxWidth = lo, cameraInBar = camera)
}

/** The Library button. */
internal val LIBRARY_BUTTON_SLOT = 44.dp
/** The tonal Camera button. */
internal val CAMERA_BUTTON_SLOT = 40.dp
/** One half of the Undo/Redo pair. */
internal val UNDO_REDO_HALF = 34.dp
/** The Undo/Redo pair: two halves and the connected gap. */
internal val UNDO_REDO_WIDTH = UNDO_REDO_HALF * 2 + CONNECTED_GAP

/** How far Undo, Redo and Compare fade while a slider moves (interaction rules). */
internal const val BAR_FADE_ALPHA = 0.25f
