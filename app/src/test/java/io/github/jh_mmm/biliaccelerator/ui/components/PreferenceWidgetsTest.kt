package io.github.jh_mmm.biliaccelerator.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class PreferenceWidgetsTest {
    @Test
    fun preciseProgressSkipsTouchMagnets() {
        val range = 0f..100f

        assertEquals(52f, resolveSliderValue(0.52f, range, steps = 0), 0.001f)
        assertEquals(50f, resolveSliderValue(0.52f, range, steps = 0, touchKeyPoints = listOf(50f)), 0.001f)
    }

    @Test
    fun discreteProgressKeepsConfiguredSteps() {
        val range = 2f..16f

        assertEquals(3f, resolveSliderValue(0.07f, range, steps = 13), 0.001f)
        assertEquals(2f, resolveSliderValue(-0.5f, range, steps = 13), 0.001f)
        assertEquals(16f, resolveSliderValue(1.5f, range, steps = 13), 0.001f)
    }
}
