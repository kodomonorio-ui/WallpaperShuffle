package jp.shuffle.wall

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.min
import kotlin.math.roundToInt

class InvalidPicture : IOException()
data class Encoded(val hash: String, val image: ByteArray, val thumb: ByteArray)
data class Crop(val zoom: Float = 1f, val x: Float = .5f, val y: Float = .5f) {
    fun frame(width: Int, height: Int, ratio: Float): Rect {
        val w = (min(width.toFloat(), height * ratio) / zoom).roundToInt().coerceIn(1, width)
        val h = (min(height.toFloat(), width / ratio) / zoom).roundToInt().coerceIn(1, height)
        val left = ((width - w) * x).roundToInt().coerceIn(0, width - w)
        val top = ((height - h) * y).roundToInt().coerceIn(0, height - h)
        return Rect(left, top, left + w, top + h)
    }
}

class Images(private val context: Context) {
    private val folder = File(context.filesDir, "photos").apply { mkdirs() }
    private val small = File(context.filesDir, "thumbs").apply { mkdirs() }
    fun full(hash: String) = File(folder, "$hash.jpg")
    fun thumb(hash: String) = File(small, "$hash.jpg")
    fun display(hash: String) = full(hash).takeIf { it.isFile } ?: thumb(hash)
    fun read(hash: String): Bitmap? = BitmapFactory.decodeFile(full(hash).path)

    private fun decode(source: ImageDecoder.Source): Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val w = info.size.width
        val h = info.size.height
        if (info.isAnimated || w < 2 || h < 2 || w.toLong() * h > 120_000_000) throw InvalidPicture()
        val scale = min(1f, 3200f / maxOf(w, h))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetSize((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
    }

    fun local(uri: Uri) = decode(ImageDecoder.createSource(context.contentResolver, uri))

    fun cropped(bitmap: Bitmap, crop: Crop, ratio: Float): Encoded {
        val rect = crop.frame(bitmap.width, bitmap.height, ratio)
        val result = Bitmap.createBitmap(bitmap, rect.left, rect.top, rect.width(), rect.height())
        return try { encode(result) } finally { if (result !== bitmap) result.recycle() }
    }

    fun download(url: String): Encoded {
        val file = File.createTempFile("download", ".tmp", context.cacheDir)
        try {
            imageClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (response.code in listOf(403, 404, 410)) throw InvalidPicture()
                if (!response.isSuccessful) throw IOException()
                val body = response.body ?: throw InvalidPicture()
                if (body.contentLength() > MAX_DOWNLOAD) throw InvalidPicture()
                body.byteStream().use { input ->
                    file.outputStream().use { out ->
                        val buffer = ByteArray(32 * 1024)
                        var total = 0
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > MAX_DOWNLOAD) throw InvalidPicture()
                            out.write(buffer, 0, n)
                        }
                    }
                }
            }
            val image = try { decode(ImageDecoder.createSource(file)) } catch (_: IOException) { throw InvalidPicture() }
            try {
                return encode(image)
            } finally {
                image.recycle()
            }
        } finally {
            file.delete()
        }
    }

    // Hash the same normalized, EXIF-oriented JPEG representation for both source types.
    fun encode(bitmap: Bitmap): Encoded {
        if (bitmap.height <= bitmap.width) throw InvalidPicture()
        val jpeg = bitmap.jpeg(92)
        val scaled = Bitmap.createScaledBitmap(bitmap,
            (bitmap.width * 320f / bitmap.height).roundToInt().coerceAtLeast(1), 320, true)
        val thumb = scaled.jpeg(78)
        if (scaled !== bitmap) scaled.recycle()
        return Encoded(jpeg.digest(), jpeg, thumb)
    }

    fun write(data: Encoded) {
        fun atomic(dest: File, bytes: ByteArray) {
            if (dest.length() == bytes.size.toLong()) return
            val tmp = File(dest.parentFile, dest.name + ".tmp")
            try {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(dest)) throw IOException()
            } finally {
                tmp.delete()
            }
        }
        atomic(thumb(data.hash), data.thumb)
        atomic(full(data.hash), data.image)
    }

    private fun Bitmap.jpeg(quality: Int) = ByteArrayOutputStream().use {
        check(compress(Bitmap.CompressFormat.JPEG, quality, it))
        it.toByteArray()
    }

    private companion object { const val MAX_DOWNLOAD = 35 * 1024 * 1024 }
}
