package org.agentmailbox.app.c2

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.roundToInt

data class C2Raster(val bytes: ByteArray, val heightRows: Int)

object C2TestNoteRenderer {
    fun render(printWidthDots: Int): C2Raster {
        require(printWidthDots > 0 && printWidthDots % 8 == 0)
        val height = (printWidthDots * 0.22).roundToInt().coerceIn(150, 300)
        val bitmap = Bitmap.createBitmap(printWidthDots, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)

        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textAlign = Paint.Align.CENTER
            textSize = (printWidthDots * 0.065f).coerceIn(38f, 80f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val caption = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textAlign = Paint.Align.CENTER
            textSize = (printWidthDots * 0.025f).coerceIn(20f, 34f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }
        val centerX = printWidthDots / 2f
        canvas.drawText("这是一张测试纸条。", centerX, height * 0.54f, title)
        canvas.drawText("Agent Mailbox · C2", centerX, height * 0.79f, caption)

        val rowBytes = printWidthDots / 8
        val raster = ByteArray(rowBytes * height)
        for (y in 0 until height) {
            for (x in 0 until printWidthDots) {
                val luminance = Color.luminance(bitmap.getPixel(x, y))
                if (luminance < 0.5f) {
                    val index = y * rowBytes + x / 8
                    raster[index] = (raster[index].toInt() or (1 shl (7 - x % 8))).toByte()
                }
            }
        }
        bitmap.recycle()
        return C2Raster(raster, height)
    }
}
