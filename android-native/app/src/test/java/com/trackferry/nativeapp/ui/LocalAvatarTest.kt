package com.trackferry.nativeapp.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import com.trackferry.nativeapp.data.LocalAvatar
import com.trackferry.nativeapp.data.LocalAvatars
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalAvatarTest {
    @Test fun cropUsesTheSameSquareForPreviewAndFile() {
        val crop = AvatarCrop(600, 300)
        assertEquals(Rect(150, 0, 450, 300), crop.rect())
        val zoomed = crop.move(Offset(-1200f, 1200f), 200, 2f)
        assertEquals(Rect(450, 0, 600, 150), zoomed.rect())
        val photo = Bitmap.createBitmap(600, 300, Bitmap.Config.ARGB_8888)
        photo.eraseColor(android.graphics.Color.BLUE)
        val output = zoomed.render(photo)
        assertEquals(256, output.width)
        assertEquals(256, output.height)
        assertEquals(android.graphics.Color.BLUE, output.getPixel(10, 10))
    }

    @Test fun logoutOnlyForgetsTheActiveAccountAndRejectsLateSaves() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val avatars = LocalAvatars(app)
        avatars.bind("test:1")
        avatars.save("test:1", LocalAvatar("koi")) { true }
        assertNull(avatars.read("test:2"))
        assertNull(avatars.read("other:1"))
        avatars.bind("other:1")
        val image = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        avatars.save("other:1", LocalAvatar(picture = image)) { true }
        assertEquals(128, LocalAvatars(app).read("other:1")?.picture?.height)
        avatars.forget()
        assertNull(avatars.read("other:1"))
        assertTrue(runCatching { avatars.save("other:1", LocalAvatar("vinyl")) { true } }.isFailure)
        assertEquals("koi", avatars.read("test:1")?.preset)
        avatars.bind("test:1")
        avatars.save("test:1", null) { true }
        assertNull(avatars.read("test:1"))
    }
}
