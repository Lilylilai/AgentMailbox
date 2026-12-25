package org.agentmailbox.app

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.util.Base64
import kotlin.math.roundToInt

internal object ImageImport {
    fun load(resolver: ContentResolver, uri: Uri, dir: File): String {
        require(uri.scheme == "content" && !uri.authority.isNullOrEmpty())
        val type = requireNotNull(resolver.getType(uri))
        require(type in Originals.types)
        val data = requireNotNull(resolver.openInputStream(uri)).use(Originals::read)
        return decode(data, type, dir)
    }

    fun decode(data: ByteArray, type: String, dir: File): String {
        require(data.size in 1..Originals.LIMIT)
        Originals.staticContainer(data, type)
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
        require(type == opts.outMimeType)
        Originals.size(opts.outWidth, opts.outHeight)
        opts.inJustDecodeBounds = false
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > 1344) opts.inSampleSize *= 2
        val source = requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, opts))
        val preview = try {
            val orientation = if (type == "image/jpeg") ExifInterface(data.inputStream())
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) else 1
            thumbnail(source, orientation)
        } finally {
            source.recycle()
        }
        val id = Originals.put(dir,data)
        return preview.put("id",id).put("filename",id+"."+type.substringAfter('/')).toString()
    }

    private fun thumbnail(source: Bitmap, orientation: Int): JSONObject {
        val rotate = when (orientation) {
            3, 4 -> 180f
            5, 6 -> 90f
            7, 8 -> -90f
            else -> 0f
        }
        val swap = orientation in 5..8
        val scale = minOf(1f, 672f / maxOf(source.width, source.height))
        val w = maxOf(1, ((if (swap) source.height else source.width) * scale).roundToInt())
        val h = maxOf(1, ((if (swap) source.width else source.height) * scale).roundToInt())
        val transform = Matrix().apply {
            postTranslate(-source.width / 2f, -source.height / 2f)
            postRotate(rotate)
            postScale(if (orientation in listOf(2, 4, 5, 7)) -scale else scale, scale)
            postTranslate(w / 2f, h / 2f)
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(w * h)
        try {
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                drawBitmap(source, transform, Paint(Paint.FILTER_BITMAP_FLAG))
            }
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        } finally {
            bitmap.recycle()
        }
        val gray = ByteArray(pixels.size) { i ->
            val p = pixels[i]
            ((299 * Color.red(p) + 587 * Color.green(p) + 114 * Color.blue(p) + 500) / 1000).toByte()
        }
        return JSONObject().put("w", w).put("h", h).put("gray", Base64.getEncoder().encodeToString(gray))
    }
}
