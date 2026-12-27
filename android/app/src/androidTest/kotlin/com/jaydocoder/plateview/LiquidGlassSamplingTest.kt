package com.jaydocoder.plateview

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.jaydocoder.plateview.component.glass.GlassBackdrop
import com.jaydocoder.plateview.component.glass.GlassMaterial
import com.jaydocoder.plateview.component.glass.GlassSurface
import com.jaydocoder.plateview.component.glass.shouldUseLiquidBackdrop
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class LiquidGlassSamplingTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun 动态玻璃采样独立背景且不会回读前景() {
        assumeTrue(compose.runOnIdle {
            shouldUseLiquidBackdrop(compose.activity, compose.activity.window.decorView.isHardwareAccelerated)
        })
        val backdropColor = mutableStateOf(Color.Red)
        compose.setContent {
            PlateViewTheme(useDarkTheme = false) {
                GlassBackdrop(backgroundContent = { Box(Modifier.fillMaxSize().background(backdropColor.value)) }) {
                    GlassSurface(Modifier.size(120.dp).testTag("sampling_pane"), material = GlassMaterial.Toolbar) {}
                }
            }
        }
        fun pixel(): Color {
            val image = compose.onNodeWithTag("sampling_pane").captureToImage().toPixelMap()
            return image[image.width / 2, image.height / 2]
        }
        val red = pixel()
        compose.runOnIdle { backdropColor.value = Color.Blue }
        val blue = pixel()
        assertTrue("改变独立背景后，玻璃中心应随之改变：$red / $blue", red.red - blue.red > .08f && blue.blue - red.blue > .08f)
    }
}
