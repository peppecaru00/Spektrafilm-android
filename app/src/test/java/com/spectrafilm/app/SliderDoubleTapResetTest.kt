package com.spectrafilm.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A double tap anywhere on a slider (here its label) puts it back to its default. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class SliderDoubleTapResetTest {
    @get:Rule(order = 0) val hostActivity = ComposeHostActivityRule()

    @get:Rule(order = 1) val compose = createComposeRule()

    @Test
    fun doubleTapOnTheLabelResets() {
        var seen = 0f
        compose.setContent {
            MaterialTheme {
                var v by remember { mutableFloatStateOf(0.6f) }
                seen = v
                EnhancedSlider("Grain amount", v, 0f..1f, { v = it }, step = 0.01f, default = 0.2f)
            }
        }
        compose.onNodeWithText("Grain amount").performTouchInput { doubleClick() }
        compose.waitForIdle()
        assertEquals(0.2f, seen, 1e-6f)
    }
}
