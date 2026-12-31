package com.gluform.app.assistant

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.PixelCopy
import android.view.SurfaceView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

internal object Attachments {
    private const val SIDE = 1280
    private const val SOURCE_LIMIT = 16 * 1024 * 1024

    private fun jpeg(bitmap: Bitmap): String {
        val scale = (SIDE.toDouble() / maxOf(bitmap.width, bitmap.height)).coerceAtMost(1.0)
        val small = if (scale == 1.0) bitmap else Bitmap.createScaledBitmap(bitmap,
            (bitmap.width * scale).roundToInt().coerceAtLeast(1),
            (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
        return try {
            val bytes = ByteArrayOutputStream()
            check(small.compress(Bitmap.CompressFormat.JPEG, 85, bytes))
            require(bytes.size() <= 2 * 1024 * 1024)
            Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (small !== bitmap) small.recycle()
        }
    }

    // App-selected reference picture only. Decode then re-encode without EXIF or filenames.
    fun reference(resolver: ContentResolver, uri: Uri): String {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val bytes = checkNotNull(resolver.openInputStream(uri)).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(count > 0 && out.size() + count <= SOURCE_LIMIT)
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        require(opts.outWidth in 1..32768 && opts.outHeight in 1..32768)
        require(opts.outMimeType in setOf("image/png", "image/jpeg", "image/webp"))
        opts.inJustDecodeBounds = false
        opts.inSampleSize = 1
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > SIDE * 2) opts.inSampleSize *= 2
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts))
        return try { jpeg(bitmap) } finally { bitmap.recycle() }
    }

    // Capture only the 3D surface. Never read the activity window or the rest of the screen.
    suspend fun view(surface: SurfaceView): String {
        check(surface.holder.surface.isValid && surface.width > 0 && surface.height > 0)
        val factor = (SIDE.toDouble() / maxOf(surface.width, surface.height)).coerceAtMost(1.0)
        val image = suspendCancellableCoroutine<Bitmap> { wait ->
            val dst = Bitmap.createBitmap((surface.width * factor).roundToInt().coerceAtLeast(1),
                (surface.height * factor).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            PixelCopy.request(surface, dst, { result ->
                when {
                    !wait.isActive -> dst.recycle()
                    result == PixelCopy.SUCCESS -> wait.resume(dst)
                    else -> { dst.recycle(); wait.resumeWithException(IllegalStateException("Capture failed")) }
                }
            }, Handler(Looper.getMainLooper()))
        }
        return try { withContext(Dispatchers.Default) { jpeg(image) } } finally { image.recycle() }
    }
}
