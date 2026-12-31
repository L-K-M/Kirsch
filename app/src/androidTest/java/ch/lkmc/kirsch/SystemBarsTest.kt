package ch.lkmc.kirsch

import android.graphics.Insets
import android.test.InstrumentationTestCase
import android.view.View
import android.view.WindowInsets

@Suppress("DEPRECATION")
class SystemBarsTest : InstrumentationTestCase() {
    fun testInsetsKeepOriginalPaddingAcrossRotationAndKeyboardChanges() {
        instrumentation.runOnMainSync {
            val content = View(instrumentation.targetContext)
            content.setPadding(1, 2, 3, 4)
            SystemBars.pad(content, left = true, top = true, right = true, bottom = true, includeIme = true)

            val portrait = WindowInsets.Builder()
                .setInsets(WindowInsets.Type.systemBars(), Insets.of(0, 20, 0, 30))
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 200))
                .build()
            val landscape = WindowInsets.Builder()
                .setInsets(WindowInsets.Type.systemBars(), Insets.of(0, 12, 30, 0))
                .setInsets(WindowInsets.Type.displayCutout(), Insets.of(40, 0, 0, 0))
                .build()

            fun padding() = listOf(content.paddingLeft, content.paddingTop, content.paddingRight, content.paddingBottom)
            repeat(2) {
                assertSame(portrait, content.dispatchApplyWindowInsets(portrait))
                assertEquals(listOf(1, 22, 3, 204), padding())
            }
            content.dispatchApplyWindowInsets(landscape)
            assertEquals(listOf(41, 14, 33, 4), padding())
            content.dispatchApplyWindowInsets(WindowInsets.Builder().build())
            assertEquals(listOf(1, 2, 3, 4), padding())
        }
    }
}
