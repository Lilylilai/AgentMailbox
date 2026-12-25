package org.agentmailbox.app.c2

import kotlin.math.ceil

/** One monotonic ACK budget after the continuous burst. No ACK restarts the clock. */
internal data class SendWindow(val mm:Double,val dwellMs:Long,val ackMs:Long) {
    companion object {
        fun forJob(rows:Int,dpi:Int,bytes:Int,frames:Int):SendWindow {
            val mm=rows*25.4/dpi
            val dwell=ceil(1500+mm*1000/8).toLong().coerceAtMost(120000)
            val ack=dwell+12000+ceil(bytes*1000.0/32768).toLong()+12L*frames
            return SendWindow(mm,dwell,ack.coerceAtMost(120000))
        }
    }
}

/** Allow-list only. No frame payload, exception messages, device identifiers or credentials. */
internal class SendTrace(val shortId:String,val revision:String,val logicalRows:Int) {
    val fields=linkedMapOf<String,Any>("job" to shortId,"revision" to revision,"logical_rows" to logicalRows,
        "paper" to "unknown","disconnect" to "none","last_success" to "prepared")
    val acks=linkedMapOf(0x19 to 0,0x1b to 0,0x1a to 0,0x16 to 0)
    var written=0
    var stage="write"
    fun ack(command:Int,at:Long) {
        acks[command]=acks.getValue(command)+1
        fields["last_ack_ms"]=at
    }
    fun finish(elapsed:Long,waited:Long) {
        fields["written"]=written
        fields["elapsed_ms"]=elapsed
        fields["waited_ms"]=waited
        acks.forEach { (k,v)-> fields["ack_0x"+k.toString(16)]=v }
    }
}
