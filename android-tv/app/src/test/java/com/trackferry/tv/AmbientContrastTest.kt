package com.trackferry.tv

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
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
    @Test fun dayThemeRemembersEachModeAndKeepsFocusLegible() {
        val host = StageHost(scale = 0f)
        val app = host.activity
        lateinit var view: View
        try {
            CarMode.choose(app, false)
            val dark = StageVoid
            ScreenSettings.chooseLight(app, true)
            CarMode.choose(app, true)
            assertEquals(dark, StageVoid)
            CarMode.choose(app, false)
            assertTrue(ScreenSettings.day)
            val cover = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLACK) }
            host.show {
                view = LocalView.current
                AmbientStage(cover, Color.Black, false, settings = true)
            }
            host.advance()
            val shot = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(shot))
            val colors = listOf(Ink, Muted, Accent, FocusRing, CurrentTrackInk, Teal)
            for (x in 0 until view.width step 50) for (y in 0 until view.height step 50) {
                val base = Color(shot.getPixel(x, y))
                for (ink in colors) assertTrue("$base $ink", (base.luminance() + .05f) / (ink.luminance() + .05f) >= 4.5f)
            }
            assertTrue(frost(Color.Black).luminance() > .65f)
            val night = frosted(cover, day = false)
            val light = frosted(cover, day = true)
            assertTrue(Color(night.getPixel(0, 0)).luminance() < .10f)
            assertTrue(Color(light.getPixel(0, 0)).luminance() > .65f)
        } finally { ScreenSettings.chooseLight(app, false); host.close() }
    }

    @Test fun settingsOn32BitBox() = checkSettings(is64Bit = false)
    @Test fun settingsOnLowRamTvEvenWithFullMotion() = checkSettings(lowRam = true)
    @Test fun settingsWithSimpleMotion() = checkSettings(simple = true)
    @Test @Config(sdk = [30]) fun settingsOnAndroid11() = checkSettings()
    @Test fun settingsOnModernTv() = checkSettings()

    @Test fun smallWhiteLogoDoesNotDimDarkCover() {
        // 居中的白块分别占约 5% 和 10%，按实际背景先模糊再计算暗幕。
        for (side in listOf(14, 20)) {
            val cover = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            cover.eraseColor(Color(0xFF174072).toArgb())
            val start = (64 - side) / 2
            cover.setPixels(IntArray(side * side) { Color.White.toArgb() }, 0, side, start, start, side, side)
            assertEquals("白块 ${side}×$side", 0f, settingsShade(softened(cover).asImageBitmap()), .02f)
        }
    }

    private fun checkSettings(is64Bit: Boolean = true, lowRam: Boolean = false, simple: Boolean = false) {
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
            var drawnCover: Int? = null
            val canvas = object : Canvas(image) {
                override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
                    drawnCover = bitmap.getPixel(0, 0)
                    super.drawBitmap(bitmap, src, dst, paint)
                }
            }
            fun draw() {
                drawnCover = null
                image.eraseColor(Color.White.toArgb())
                view.draw(canvas)
            }
            fun at(x: Float, y: Float) = Color(image.getPixel((x * image.width).toInt(), (y * image.height).toInt()))
            fun contrast(ink: Color, base: Color) = (ink.compositeOver(base).luminance() + .05f) / (base.luminance() + .05f)
            var main = 99f
            var note = 99f
            val dark = Color(0xFF174072)
            for (raw in listOf(null, Color.White, Color.Yellow, Color.Cyan, Color.Green, Color(0xFF808000), Color(0xFF00BA00), dark)) {
                cover.value = raw?.let { Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(it.toArgb()) } }
                // 模糊在后台完成，先等这张纯色封面画出来，再推进淡入动画。
                for (i in 1..50) {
                    host.advance(4)
                    draw()
                    if (drawnCover == raw?.toArgb()) break
                }
                assertEquals(raw?.toArgb(), drawnCover)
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
                assertTrue("封面 $raw 应保留双色光晕", at(.1f, .9f) != at(.84f, .05f))
                assertTrue("封面 $raw 正文 $main，次要文字 $note", main >= 4.5f && note >= 3f)
            }
            // 深色封面与曲库逐像素相同，降频或停掉动效也不应丢失光晕。
            val full = image.copy(Bitmap.Config.ARGB_8888, false)
            settings.value = false
            host.advance()
            draw()
            assertTrue(full.sameAs(image))
            if (!simple && !lowRam) {
                settings.value = true
                repeat(400) { host.motion.frame(40_000_000L) }
                host.advance()
                assertEquals(MotionTier.Reduced, host.motion.tier)
                draw()
                assertTrue(full.sameAs(image))
                ScreenSettings.choose(host.activity, MotionMode.Simple)
                host.advance()
                draw()
                assertTrue(full.sameAs(image))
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
