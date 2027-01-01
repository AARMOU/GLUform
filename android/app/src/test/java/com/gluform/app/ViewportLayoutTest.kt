package com.gluform.app

import com.gluform.app.ui.ViewportLayout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewportLayoutTest {
    @Test fun rotatingFoldDoesNotDockBothPanelsAndCrushViewport() {
        for (width in listOf(360f, 600f, 720f, 800f, 1000f, 1109f)) {
            assertTrue("Expected overlay panels at ${width}dp", ViewportLayout.useCompactLayout(width))
        }
    }

    @Test fun openingTheKeyboardNeverMovesTheAssistant() {
        // Galaxy Z Fold 6 at 420 dpi: unfolded 707 x 823 dp, rotated 823 x 707, cover 350 x 823.
        // The old rule used the height left above the keyboard, about 498 dp.
        assertFalse(ViewportLayout.assistantBeside(707f,823f))
        assertFalse(ViewportLayout.assistantBeside(823f,707f))
        assertFalse(ViewportLayout.assistantBeside(350f,823f))
        assertTrue("The height with the keyboard open must not be used here",ViewportLayout.assistantBeside(707f,498f))
        assertTrue(ViewportLayout.assistantBeside(823f,350f))
    }

    @Test fun wideScreensKeepAtLeastMinimumCanvasWidth() {
        val threshold = ViewportLayout.MIN_DOCKED_LAYOUT_WIDTH_DP.toFloat()
        assertFalse(ViewportLayout.useCompactLayout(threshold))
        assertFalse(ViewportLayout.useCompactLayout(1280f))
        assertTrue(
            threshold - ViewportLayout.LEFT_PANEL_WIDTH_DP - ViewportLayout.RIGHT_PANEL_WIDTH_DP >=
                ViewportLayout.MIN_VIEWPORT_WIDTH_DP
        )
    }
}
