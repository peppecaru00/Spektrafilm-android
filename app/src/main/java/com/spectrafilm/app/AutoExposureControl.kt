/*
 * Spektrafilm for Android — auto-exposure control. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * The auto-exposure switch with its metering methods inline as chips (no popup).
 */
package com.spectrafilm.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** "center_weighted" -> "Center Weighted". */
private fun meteringMethodLabel(id: String): String =
    id.split('_').joinToString(" ") { word -> word.replaceFirstChar { it.uppercaseChar() } }

/**
 * Auto-exposure on/off, and while on, the metering methods as one scrollable row of chips.
 * State is owned by the caller (ParamsState fields).
 */
@Composable
fun AutoExposureControl(
    autoExposure: Boolean,
    autoExposureMethod: String,
    methods: List<String>,
    onAutoExposureChange: (Boolean) -> Unit,
    onMethodChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        SwitchRow(
            stringResource(R.string.widget_ae_description),
            autoExposure,
            onAutoExposureChange,
        )
        if (autoExposure) {
            ChipSelector(autoExposureMethod, methods, ::meteringMethodLabel, onMethodChange)
        }
    }
}
