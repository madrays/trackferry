package com.trackferry.nativeapp.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import android.util.Base64
import androidx.core.util.writeBytes
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

internal data class LocalAvatar(val preset: String? = null, val picture: Bitmap? = null)

/** 只保存本机选款或裁下的小图，不保存相册地址。设备离线退出时也能清掉上次确认的头像。 */
internal class LocalAvatars(context: Context) {
    private val dir = File(context.noBackupFilesDir, "avatars")
    private val binding = context.getSharedPreferences("avatar_owner", Context.MODE_PRIVATE)
    val revision = MutableStateFlow(0)

    private fun file(owner: String) = AtomicFile(File(dir, Base64.encodeToString(owner.toByteArray(),
        Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)))

    @Synchronized fun bind(owner: String) {
        binding.edit().putString("active", owner).apply()
    }

    @Synchronized fun forget() {
        binding.getString("active", null)?.let { file(it).delete() }
        binding.edit().remove("active").apply()
        revision.value++
    }

    @Synchronized fun read(owner: String): LocalAvatar? {
        val bytes = try { file(owner).readFully() } catch (_: IOException) { return null }
        return if (bytes.firstOrNull() == '#'.code.toByte()) LocalAvatar(preset = bytes.decodeToString().drop(1))
        else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { LocalAvatar(picture = it) }
    }

    fun save(owner: String, next: LocalAvatar?, valid: () -> Boolean) {
        val bytes = when {
            next?.preset != null -> "#${next.preset}".toByteArray()
            next?.picture != null -> ByteArrayOutputStream().use { out ->
                check(next.picture.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
            else -> null
        }
        synchronized(this) {
            check(binding.getString("active", null) == owner && valid()) { "账号已切换" }
            if (bytes == null) file(owner).delete() else file(owner).writeBytes(bytes)
            revision.value++
        }
    }
}
