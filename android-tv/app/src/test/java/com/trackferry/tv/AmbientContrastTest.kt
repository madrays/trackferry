package com.trackferry.tv

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowVMRuntime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AmbientContrastTest {
    @Test fun settingsOn32BitBox() = checkSettings(is64Bit = false)
    @Test fun settingsOnLowRamTvEvenWithFullMotion() = checkSettings(lowRam = true)
    @Test fun settingsWithSimpleMotion() = checkSettings(simple = true)
    @Test @Config(sdk = [30]) fun settingsOnAndroid11() = checkSettings()
    @Test fun settingsOnModernTv() = checkSettings(plain = false)

    private fun checkSettings(is64Bit: Boolean = true, lowRam: Boolean = false, simple: Boolean = false, plain: Boolean = true) {
        ShadowVMRuntime.setIs64Bit(is64Bit)
        val host = StageHost()
        val memory = shadowOf(host.activity.getSystemService(ActivityManager::class.java))
        memory.setIsLowRamDevice(lowRam)
        ScreenSettings.choose(host.activity, when {
            simple -> MotionMode.Simple
            lowRam -> MotionMode.Full
            else -> MotionMode.Auto
        })
        val cover = mutableStateOf<Bitmap?>(null)
        val settings = mutableStateOf(true)
        lateinit var view: View
        host.show {
            view = LocalView.current
            val tone = cover.value?.let { coverTone(it, "test") } ?: Color(0xFF477D7B)
            AmbientStage(cover.value, tone, false, focus = Offset(.24f, .42f), settings = settings.value)
        }
        try {
            host.advance()
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            fun draw() {
                image.eraseColor(Color.White.toArgb())
                view.draw(Canvas(image))
            }
            fun at(x: Float, y: Float) = Color(image.getPixel((x * image.width).toInt(), (y * image.height).toInt()))
            fun contrast(ink: Color, base: Color) = (ink.compositeOver(base).luminance() + .05f) / (base.luminance() + .05f)
            var main = 99f
            var note = 99f
            val dark = Color(0xFF174072)
            for (raw in listOf(null, Color.White, Color.Yellow, Color.Cyan, Color.Green, Color(0xFF808000), Color(0xFF00BA00), dark)) {
                cover.value = raw?.let { Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(it.toArgb()) } }
                host.advance(32)
                draw()
                // 左栏右侧的值、右栏的标签、未聚焦按钮和版本号。
                for (i in 1..12) {
                    val y = i / 16f
                    note = minOf(note, contrast(Muted.copy(alpha = .82f), at(.32f, y)),
                        contrast(Muted.copy(alpha = .86f), at(.44f, y)))
                    main = minOf(main, contrast(Ink.copy(alpha = ButtonLook.Plain.rest), at(.46f, y)))
                    for (x in 10..18) main = minOf(main, contrast(Ink, at(x / 20f, y)))
                }
                if (plain) assertEquals(at(.1f, .9f), at(.84f, .05f))
                assertTrue("封面 $raw 正文 $main，次要文字 $note", main >= 4.5f && note >= 3f)
            }
            println("设置页最小对比度：正文 $main，次要文字 $note")
            if (!plain) {
                // 深色封面在完整和降频时与曲库逐像素相同。简化再恢复也不能沿用实心底。
                val full = image.copy(Bitmap.Config.ARGB_8888, false)
                assertTrue(at(.1f, .9f) != at(.84f, .05f))
                settings.value = false
                host.advance()
                draw()
                assertTrue(full.sameAs(image))
                settings.value = true
                repeat(400) { host.motion.frame(40_000_000L) }
                host.advance()
                assertEquals(MotionTier.Reduced, host.motion.tier)
                draw()
                assertTrue(full.sameAs(image))
                ScreenSettings.choose(host.activity, MotionMode.Simple)
                host.advance()
                draw()
                assertEquals(at(.1f, .9f), at(.84f, .05f))
                ScreenSettings.choose(host.activity, MotionMode.Full)
                host.advance(32)
                draw()
                assertTrue(full.sameAs(image))
            }
        } finally {
            memory.setIsLowRamDevice(false)
            ScreenSettings.choose(host.activity, MotionMode.Auto)
            host.close()
        }
    }
}
