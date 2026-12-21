package io.shadereply

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Method
import java.util.UUID

/** File-backed previews are shared with SystemUI through each host's own FileProvider. */
internal object MediaPreview {
    const val MAX_INPUT = 8 * 1024 * 1024
    private val animatedFormats = setOf("image/gif", "image/webp")

    @Synchronized
    fun store(context: Context, provider: Method, mime: String, bytes: ByteArray): Uri {
        val folder = File(context.cacheDir, "shadereply-previews").apply { mkdirs() }
        val extension = if (mime == "image/jpeg") "jpg" else mime.substringAfter('/')
        val now = System.currentTimeMillis()
        folder.listFiles().orEmpty().sortedByDescending(File::lastModified).forEachIndexed { index, file ->
            if (index >= 127 || now - file.lastModified() > 86_400_000L) file.delete()
        }
        val file = File(folder, "${UUID.randomUUID()}.$extension")
        try {
            file.writeBytes(bytes)
            val authority = "${context.packageName}.external.fileprovider"
            return provider.invoke(null, context, authority, file) as Uri
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    fun encode(bytes: ByteArray, keepAnimation: Boolean): Pair<String, ByteArray>? {
        if (bytes.size > MAX_INPUT) return null
        val limit = WeChatPreviewProvider.MAX_BYTES
        val type = mime(bytes) ?: return null
        // GIF and WebP can carry animation. Keep the encoded frames in the file-backed preview.
        if (keepAnimation && type in animatedFormats) return type to bytes
        if (bytes.size <= limit) return type to bytes
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 720) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        try {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 72, out)) return null
            return out.toByteArray().takeIf { it.size <= limit }?.let { "image/webp" to it }
        } finally {
            bitmap.recycle()
        }
    }

    fun mime(b: ByteArray): String? = when {
        b.size < 12 -> null
        b[0] == 0xff.toByte() && b[1] == 0xd8.toByte() -> "image/jpeg"
        b[0] == 0x89.toByte() && b.copyOfRange(1, 4).decodeToString() == "PNG" -> "image/png"
        b.copyOfRange(0, 3).decodeToString() == "GIF" -> "image/gif"
        b.copyOfRange(0, 4).decodeToString() == "RIFF" &&
            b.copyOfRange(8, 12).decodeToString() == "WEBP" -> "image/webp"
        else -> null
    }
}
