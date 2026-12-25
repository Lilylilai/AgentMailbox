package org.agentmailbox.app

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.view.ViewGroup.LayoutParams
import android.widget.*
import org.agentmailbox.app.core.Raster

/** Display only. Never convert a display bitmap back to print data. */
internal class PrintProof(r: Raster) {
    private val width=r.width()
    private val rows=r.rows()
    private val known=r.profile().revision()!="c2_v1"
    private val scale=DevicePlate.scale(width,r.dpi())
    private val margin=(width-DevicePlate.EDITOR*scale)/2
    private val length=rows*25.4/r.dpi()
    private val strips=mutableListOf<Bitmap>()

    // Decode in the serial worker. Limit bitmap height for long strips on older GPUs.
    init {
        val packed=r.packed()
        val line=IntArray(width)
        for(top in 0 until rows step 1024) {
            val h=minOf(1024,rows-top)
            val bitmap=Bitmap.createBitmap(width,h,Bitmap.Config.RGB_565)
            for(y in 0 until h) {
                val start=(top+y)*(width/8)
                for(x in line.indices) line[x]=if(packed[start+x/8].toInt() and (128 shr (x%8))==0) -1 else 0xff000000.toInt()
                bitmap.setPixels(line,0,width,0,y,width,1)
            }
            strips.add(bitmap)
        }
    }
    fun dialog(activity:Activity,message:String):AlertDialog.Builder {
        val content=LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL
            val pad=(16*resources.displayMetrics.density).toInt()
            setPadding(pad,pad,pad,pad)
            val summary=if(known) "逻辑稿 384 × ${rows/scale} · ${scale}× · 左右各 ${margin} 点\n点阵长度约 %.1f mm".format(length)
                else "尚未探测设备，连接后请重新确认发送点阵。"
            addView(TextView(context).apply {
                text=listOf(summary,message).filter { it.isNotEmpty() }.joinToString("\n\n")
                setPadding(0,0,0,pad)
            })
            for(strip in strips) addView(ImageView(context).apply {
                adjustViewBounds=true
                setImageDrawable(BitmapDrawable(resources,strip).apply {
                    // Filtering is display-only. Nearest downsampling can hide whole stems.
                    isFilterBitmap=true
                    setAntiAlias(false)
                })
            },LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT)
        }
        val title=if(known) "发送点阵" else "逻辑校样"
        return AlertDialog.Builder(activity).setTitle("$title · $width × $rows")
            .setView(ScrollView(activity).apply { addView(content) })
    }
}
