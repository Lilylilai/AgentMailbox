package org.agentmailbox.app.c2

import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeoutException

data class C2PrinterInfo(
    val firmware: String,
    val dpi: Int,
    val paperWidthMm: Int,
    val printWidthDots: Int,
    val offsetStart: Int,
    val maxPacketLength: Int,
)

class C2Printer(private val transport: C2ByteTransport) : AutoCloseable {
    private val decoder = C2FrameDecoder()
    private val responses = mutableListOf<C2Frame>()

    fun probeAndReadInfo(): C2PrinterInfo {
        val firmware = request(C2Protocol.queryProtocolVersion(), 0x01, 0x15)
            .value.toString(Charsets.US_ASCII)
        val dpi = request(C2Protocol.queryDpi(), 0x05, 0x04).value.toUnsignedLeInt()
        val maxPacket = request(C2Protocol.queryMaxPacketLength(), 0x01, 0x14)
            .value.toUnsignedLeInt()
        val thermal = JSONObject(
            request(C2Protocol.queryThermalInfo(), 0x05, 0x01).value.toString(Charsets.UTF_8),
        )
        val paperWidth = thermal.getJSONObject("TPInfo").getInt("TPCurrentSize")
        val sizeDetails = JSONObject(
            request(C2Protocol.querySizeDetails(), 0x05, 0x28).value.toString(Charsets.UTF_8),
        ).getJSONArray("TPSizeInfo")
        var printWidth = 0
        var offsetStart = 0
        for (index in 0 until sizeDetails.length()) {
            val entry = sizeDetails.getJSONObject(index)
            if (entry.getInt("PaperWidth") == paperWidth) {
                printWidth = entry.getInt("HotSpot")
                offsetStart = entry.getInt("OffsetStart")
                break
            }
        }
        check(dpi > 0 && maxPacket > 0 && printWidth > 0) {
            "C2 returned incomplete geometry: dpi=$dpi maxPacket=$maxPacket width=$printWidth"
        }
        return C2PrinterInfo(firmware, dpi, paperWidth, printWidth, offsetStart, maxPacket)
    }

    internal var ticks:()->Long={System.nanoTime()/1_000_000}
    internal var wall:()->Long={System.currentTimeMillis()}
    internal var pause:(Long)->Unit={Thread.sleep(it)}
    @Volatile internal var aclLost=false

    internal fun printRaster(raster:ByteArray,heightRows:Int,info:C2PrinterInfo,trace:SendTrace) {
        val frames=C2Protocol.buildPrintJob(raster,heightRows,info.printWidthDots,info.offsetStart,info.maxPacketLength)
        val dataCount=frames.count { it.commandKey()==(0x05 to 0x1b) }
        val bytes=frames.sumOf { it.size }
        val window=SendWindow.forJob(heightRows,info.dpi,bytes,frames.size)
        val start=ticks()
        var flushed:Long?=null
        val log=trace.fields
        log.putAll(mapOf("physical_rows" to heightRows,"dpi" to info.dpi,"length_mm" to window.mm,
            "raster_bytes" to raster.size,"wire_bytes" to bytes,"frames" to frames.size,"frames_0x1b" to dataCount,
            "start_ms" to wall(),"ack_budget_ms" to window.ackMs,"minimum_dwell_ms" to window.dwellMs))
        fun checkLink() {
            if(aclLost) throw IOException("ACL")
        }
        fun drainPrint() {
            checkLink()
            drain()
            for(reply in responses) {
                if(reply.group!=5 || reply.command !in trace.acks) continue
                if(!reply.crcOk || reply.status==null) {
                    log["invalid_replies"]=(log["invalid_replies"] as? Int ?: 0)+1
                    continue // Corruption is not an explicit device rejection.
                }
                if(reply.status!=1) {
                    log["reject_command"]=reply.command
                    log["reject_status"]=reply.status
                    throw IllegalStateException("DEVICE_REJECTED")
                }
                trace.ack(reply.command,wall())
            }
            responses.clear()
        }
        try {
            // The physical C2 lost frames with per-frame waits. Keep one continuous burst.
            responses.clear()
            // A stalled RFCOMM write cannot check a loop deadline by itself.
            // Only cancellation may close the socket. No second writer or state owner.
            val timer=(transport as? BluetoothSocketTransport)?.guardWrites()
            try {
                for(frame in frames) {
                    checkLink()
                    if(ticks()-start>=120000) throw TimeoutException()
                    transport.write(frame)
                    trace.written++
                    log["last_write_ms"]=wall()
                    log["last_success"]="frame_written"
                }
            } finally {
                if(timer?.finish()==false) throw TimeoutException()
            }
            val done=ticks()
            flushed=done
            log["last_success"]="burst_complete"
            trace.stage="ack"
            val deadline=done+window.ackMs
            while(true) {
                if(ticks()>deadline) throw TimeoutException()
                drainPrint()
                val missing=trace.acks.filter { (cmd,n) -> n < if(cmd==0x1b) dataCount else 1 }
                if(missing.isEmpty() && ticks()<=deadline) break
                if(ticks()>=deadline) throw TimeoutException()
                trace.stage="ack_"+missing.keys.joinToString("_") { it.toString(16) }
                pause((deadline-ticks()).coerceIn(1L,20L))
            }
            log["last_success"]="all_acks"
            trace.stage="dwell"
            // Retain the original post-ACK mechanical guard even for late replies.
            val guard=ticks()+window.dwellMs
            while(ticks()<guard) {
                drainPrint()
                pause((guard-ticks()).coerceIn(1L,50L))
            }
            drainPrint()
            log["last_success"]="dwell_complete"
        } catch(e:Exception) {
            log["failure_stage"]=trace.stage
            log["error_ms"]=wall()
            log["exception"]=e.javaClass.simpleName
            if(e is TimeoutException) log["timeout_ms"]=log.getValue("error_ms")
            if(aclLost) log["disconnect"]="ACL_DISCONNECTED"
            else if(e is IOException) log["disconnect"]="SOCKET_IO"
            throw e
        } finally {
            val end=ticks()
            trace.finish(end-start,flushed?.let {end-it} ?: 0L)
        }
    }

    private fun request(frame: ByteArray, group: Int, command: Int, timeoutMs: Long = 3_000): C2Frame {
        transport.write(frame)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            drain()
            val response = take(group, command)
            if (response != null) {
                check(response.crcOk) { "bad CRC in reply to ${group.hex()}/${command.hex()}" }
                check(response.status == 1) {
                    "C2 rejected ${group.hex()}/${command.hex()} with status ${response.status}"
                }
                return response
            }
            Thread.sleep(20)
        }
        error("no reply to ${group.hex()}/${command.hex()} within ${timeoutMs} ms")
    }

    private fun drain() {
        val bytes = transport.readAvailable()
        if (bytes.isNotEmpty()) {
            responses += decoder.append(bytes).filter { it.direction == 0x02 }
        }
    }

    private fun take(group: Int, command: Int): C2Frame? {
        val index = responses.indexOfFirst { it.group == group && it.command == command }
        return if (index < 0) null else responses.removeAt(index)
    }

    override fun close() = transport.close()

    private fun ByteArray.toUnsignedLeInt(): Int {
        require(isNotEmpty() && size <= 4)
        var result = 0
        for (index in indices) result = result or ((this[index].toInt() and 0xFF) shl (index * 8))
        return result
    }

    private fun ByteArray.commandKey(): Pair<Int, Int> =
        if (size >= 6) (this[4].toInt() and 0xFF) to (this[5].toInt() and 0xFF) else -1 to -1

    private fun Int.hex() = toString(16).padStart(2, '0')
}
