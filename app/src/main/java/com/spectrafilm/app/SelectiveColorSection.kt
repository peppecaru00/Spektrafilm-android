/*
 * Spektrafilm for Android — selective color panel. GPLv3.
 */
package com.spectrafilm.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Swatch colour (an sRGB hue, not a theme colour: it names the band) and name of each band. */
private val BAND_SWATCHES = listOf(
    Color.hsv(0f, 0.7f, 0.9f) to R.string.editor_selective_red,
    Color.hsv(30f, 0.7f, 0.9f) to R.string.editor_selective_orange,
    Color.hsv(55f, 0.7f, 0.9f) to R.string.editor_selective_yellow,
    Color.hsv(120f, 0.7f, 0.9f) to R.string.editor_selective_green,
    Color.hsv(180f, 0.7f, 0.9f) to R.string.editor_selective_aqua,
    Color.hsv(220f, 0.7f, 0.9f) to R.string.editor_selective_blue,
    Color.hsv(270f, 0.7f, 0.9f) to R.string.editor_selective_purple,
    Color.hsv(310f, 0.7f, 0.9f) to R.string.editor_selective_magenta,
)

@Composable
internal fun SelectiveColorSection(s: ParamsState) {
    var band by rememberSaveable { mutableIntStateOf(0) }
    val sc = s.selectiveColor
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp).selectableGroup(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            BAND_SWATCHES.forEachIndexed { i, (color, nameRes) ->
                val name = stringResource(nameRes)
                val edited = sc.hue[i] != 0f || sc.saturation[i] != 0f || sc.luminance[i] != 0f
                Row(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .border(
                            if (i == band) 3.dp else if (edited) 1.dp else 0.dp,
                            MaterialTheme.colorScheme.onSurface,
                            CircleShape,
                        )
                        .padding(4.dp)
                        .clip(CircleShape)
                        .background(color)
                        .selectable(selected = i == band, role = Role.Tab) { band = i }
                        .semantics { contentDescription = name },
                ) {}
            }
        }
        EnhancedSlider(
            stringResource(R.string.editor_selective_hue), sc.hue[band], -100f..100f,
            { s.selectiveColor = s.selectiveColor.withBand(band, h = it) },
            step = 1f, decimals = 0, default = 0f,
            tooltip = stringResource(R.string.editor_selective_hue_tooltip),
        )
        EnhancedSlider(
            stringResource(R.string.editor_selective_saturation), sc.saturation[band], -100f..100f,
            { s.selectiveColor = s.selectiveColor.withBand(band, s = it) },
            step = 1f, decimals = 0, default = 0f,
        )
        EnhancedSlider(
            stringResource(R.string.editor_selective_luminance), sc.luminance[band], -100f..100f,
            { s.selectiveColor = s.selectiveColor.withBand(band, l = it) },
            step = 1f, decimals = 0, default = 0f,
        )
    }
}

/**
 * The tool-rail card: all eight bands at a glance, one row each for hue, saturation and
 * luminance, a bar up or down from the centre line per band. Tap opens the full panel.
 */
@Composable
internal fun SelectiveColorOverview(s: ParamsState, onOpen: () -> Unit) {
    val sc = s.selectiveColor
    val rows = listOf(
        stringResource(R.string.editor_selective_hue) to sc.hue,
        stringResource(R.string.editor_selective_saturation) to sc.saturation,
        stringResource(R.string.editor_selective_luminance) to sc.luminance,
    )
    val line = MaterialTheme.colorScheme.outlineVariant
    val desc = stringResource(R.string.editor_category_selective_color)
    Column(
        Modifier
            .width(208.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onOpen)
            .semantics { contentDescription = desc }
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        rows.forEach { (label, values) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    label.take(1), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(14.dp),
                )
                Canvas(Modifier.weight(1f).height(26.dp)) {
                    val cell = size.width / BAND_SWATCHES.size
                    val mid = size.height / 2f
                    drawLine(line, Offset(0f, mid), Offset(size.width, mid), strokeWidth = 1f)
                    BAND_SWATCHES.forEachIndexed { i, (color, _) ->
                        val cx = cell * (i + 0.5f)
                        val v = (values[i] / 100f).coerceIn(-1f, 1f)
                        if (v != 0f) {
                            val top = if (v > 0f) mid - v * mid else mid
                            drawRect(color, Offset(cx - cell * 0.3f, top), Size(cell * 0.6f, kotlin.math.abs(v) * mid))
                        }
                        drawCircle(color, radius = 2.5.dp.toPx(), center = Offset(cx, mid))
                    }
                }
            }
        }
    }
}
