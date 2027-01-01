package com.streamvault.core.ui.components

import org.junit.Test

class DashboardSectionButtonContrastTest {
    @Test
    fun `continue watching section titles and focus rings contrast on every theme`() = checkEveryBrowsePalette { browse ->
        // secondaryButtonColors keeps the same text and fill when focused.
        expect("section title on control", browse.textPrimary, browse.controlContainer, TEXT_CONTRAST)
        expect("focus ring against control", browse.focus, browse.controlContainer, NON_TEXT_CONTRAST)
        expect("focus ring against canvas", browse.focus, browse.canvas, NON_TEXT_CONTRAST)
        expect("focus ring against surface", browse.focus, browse.surface, NON_TEXT_CONTRAST)
    }
}
