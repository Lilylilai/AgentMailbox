package org.agentmailbox.app

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal object FontImport {
    const val MAX=8*1024*1024
    private val ttf=setOf("font/ttf","application/x-font-ttf","application/x-font-truetype","application/font-sfnt")
    private val otf=setOf("font/otf","application/x-font-otf","application/vnd.ms-opentype","application/font-sfnt")
    val types get()=(ttf+otf).toTypedArray()
    fun read(resolver:ContentResolver, uri:Uri):ByteArray {
        val type=resolver.getType(uri)
        return checkNotNull(resolver.openInputStream(uri)).use { read(type,it) }
    }
    fun read(type:String?,input:InputStream):ByteArray {
        require(type!=null && type in types)
        val out=ByteArrayOutputStream()
        val buf=ByteArray(16384)
        while(true) {
            val count=input.read(buf)
            if(count<0) break
            require(count>0 && out.size()+count<=MAX)
            out.write(buf,0,count)
        }
        val bytes=out.toByteArray()
        require(bytes.size>=12)
        val signature=java.nio.ByteBuffer.wrap(bytes).int
        require(signature==65536 && type in ttf || signature==0x4f54544f && type in otf)
        // Chromium's FontFace parser must also accept it before any IndexedDB write.
        return bytes
    }
}
