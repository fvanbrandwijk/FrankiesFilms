package com.streamvault.core.ui.design

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

class RegionFilterContrastTest {
    @Test fun regionFilterLabelsAndFocusAcrossAllThemes() {
        listOf("classic_blue", "m3_purple", "light", "forest", "sunset", "ocean", "rose", "amoled_black", "vintage").forEach { id ->
            val b = AppPalette.forTheme(id).forBrowsing()
            fun check(name: String, a: Color, c: Color, minimum: Float) {
                val ratio = (maxOf(a.luminance(), c.luminance()) + .05f) / (minOf(a.luminance(), c.luminance()) + .05f)
                println("REGION $id $name=$ratio")
                assertTrue("$id $name=$ratio", ratio >= minimum)
            }
            check("TextPrimary/ControlContainer", b.textPrimary, b.controlContainer, 4.5f)
            check("OnSelectedContainer/SelectedContainer", b.onSelectedContainer, b.selectedContainer, 4.5f)
            check("TextPrimary/SurfaceAccent", b.textPrimary, b.surfaceAccent, 4.5f)
            check("Focus/SelectedContainer", b.focus, b.selectedContainer, 3f)
            check("Focus/SurfaceAccent", b.focus, b.surfaceAccent, 3f)
        }
    }
}
