package org.agentmailbox.app

import org.agentmailbox.app.c2.*
import org.agentmailbox.app.core.*
import org.json.JSONObject

/** Geometry reported by the driver. Only the unprobed offline editor uses the legacy profile. */
internal object DevicePlate {
    const val EDITOR = 384
    fun checked(d:C2PrinterInfo): C2PrinterInfo {
        require(d.firmware.matches(Regex("[!-~]{1,64}")))
        require(d.dpi in 100..600 && d.paperWidthMm in 20..300)
        require(d.printWidthDots in EDITOR..Raster.MAX_WIDTH && d.printWidthDots%8==0)
        require(d.offsetStart in 0..65535 && d.maxPacketLength in 1..65535)
        require(d.printWidthDots*25.4 <= (d.paperWidthMm+2)*d.dpi)
        require(C2Protocol.chunkSize(d.printWidthDots,d.maxPacketLength) in 1..65500)
        return d
    }
    const val LOGICAL_DPI = 203
    fun scale(width:Int,dpi:Int) = if(width==1248 && dpi==300) 3 else 1
    fun scale(d:C2PrinterInfo) = scale(d.printWidthDots,d.dpi)
    fun margin(d:C2PrinterInfo) = (d.printWidthDots-EDITOR*scale(d))/2

    // Approval pins device geometry and mapping version, but the budget and archive
    // always see the original 384-dot editor density, even for a 300 dpi head.
    fun profile(d:C2PrinterInfo?): Budget.Profile {
        if(d==null) return Budget.Profile(EDITOR,LOGICAL_DPI,"c2_v1")
        checked(d)
        val stamp="logical2|nearest${scale(d)}|${d.printWidthDots}|${d.dpi}|${d.firmware}|${d.paperWidthMm}|${d.offsetStart}|${d.maxPacketLength}"
        return Budget.Profile(EDITOR,LOGICAL_DPI,"c2_"+Album.sha(stamp.toByteArray()).take(60))
    }
    fun logical(bytes:ByteArray,rows:Int,d:C2PrinterInfo?) = Raster(profile(d),rows,bytes)
    fun record(d:C2PrinterInfo) = JSONObject().put("firmware",d.firmware).put("dpi",d.dpi)
        .put("paperWidthMm",d.paperWidthMm).put("printWidthDots",d.printWidthDots)
        .put("offsetStart",d.offsetStart).put("maxPacketLength",d.maxPacketLength)
    fun parse(o:JSONObject)=checked(C2PrinterInfo(o.getString("firmware"),o.getInt("dpi"),
        o.getInt("paperWidthMm"),o.getInt("printWidthDots"),o.getInt("offsetStart"),o.getInt("maxPacketLength")))
    const val NATIVE = "device_native_text_3x_v1"
    const val LEGACY = "nearest_center_v2"
    // The WebView supplies already-rendered 1152-dot rows. No glyphs are sampled here.
    fun pad(content:ByteArray,rows:Int):ByteArray {
        require(rows in 1..Raster.MAX_BYTES/156 && content.size==144*rows)
        val out=ByteArray(156*rows)
        repeat(rows) { y -> content.copyInto(out,156*y+6,144*y,144*(y+1)) }
        return out
    }
    fun native(r:Raster,bytes:ByteArray):Raster {
        val rows=r.rows()*3
        require(bytes.size==156*rows)
        repeat(rows) { y -> for(i in 0..5) require(bytes[156*y+i]==0.toByte() && bytes[156*y+150+i]==0.toByte()) }
        return Raster(Budget.Profile(1248,300,r.profile().revision()),rows,bytes)
    }
    /** Pack directly in C2 order. There is no bitmap conversion, resampling filter or lossy codec. */
    fun physical(source:Raster,d:C2PrinterInfo):Raster {
        check(source.profile()==profile(d)) { "PROFILE_CHANGED" }
        val n=scale(d)
        val stride=d.printWidthDots/8
        val rows=source.rows()*n
        require(rows<=Raster.MAX_ROWS && rows*stride<=Raster.MAX_BYTES) { "OVER_BUDGET" }
        val output=Budget.Profile(d.printWidthDots,d.dpi,source.profile().revision())
        val src=source.packed()
        if(d.printWidthDots==EDITOR) return Raster(output,rows,src)
        val left=margin(d)
        val dst=ByteArray(rows*stride)
        for(y in 0 until source.rows()) {
            val row=y*n*stride
            for(x in 0 until EDITOR) {
                if(src[y*48+x/8].toInt() and (128 shr (x%8))==0) continue
                val start=left+x*n
                for(dx in 0 until n) {
                    val bit=start+dx
                    val i=row+bit/8
                    dst[i]=(dst[i].toInt() or (128 shr (bit%8))).toByte()
                }
            }
            for(dy in 1 until n) dst.copyInto(dst,row+dy*stride,row,row+stride)
        }
        return Raster(output,rows,dst)
    }
}
