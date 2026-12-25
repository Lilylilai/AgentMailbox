package org.agentmailbox.app.c2

import java.io.ByteArrayOutputStream

data class C2Frame(
    val group: Int,
    val command: Int,
    val direction: Int,
    val status: Int?,
    val value: ByteArray,
    val crcOk: Boolean,
)

/** Pure Kotlin implementation of the C2 A5 wire format. */
object C2Protocol {
    private const val CRC_KEY = 0x35769521L
    private val crcTable = LongArray(256) { seed ->
        var value = seed.toLong()
        repeat(8) {
            value = if ((value and 1L) != 0L) {
                (value ushr 1) xor 0xEDB88320L
            } else {
                value ushr 1
            }
        }
        value and 0xFFFF_FFFFL
    }

    fun crc32(payload: ByteArray): Long {
        var crc = CRC_KEY xor 0xFFFF_FFFFL
        for (byte in payload) {
            val index = ((crc xor (byte.toInt() and 0xFF).toLong()) and 0xFF).toInt()
            crc = (crc ushr 8) xor crcTable[index]
        }
        return (crc xor 0xFFFF_FFFFL) and 0xFFFF_FFFFL
    }

    fun frame(payload: ByteArray): ByteArray {
        require(payload.size <= 0xFFFF) { "payload exceeds the C2 16-bit frame length" }
        return ByteArrayOutputStream(payload.size + 9).apply {
            write(0xA5)
            write(0x01)
            writeLe16(payload.size)
            write(payload)
            writeLe32(crc32(payload))
            write(0x5A)
        }.toByteArray()
    }

    fun request(group: Int, command: Int, data: ByteArray = byteArrayOf()): ByteArray {
        require(group in 0..0xFF && command in 0..0xFF)
        return frame(ByteArrayOutputStream(data.size + 5).apply {
            write(group)
            write(command)
            write(0x01)
            writeLe16(data.size)
            write(data)
        }.toByteArray())
    }

    fun queryProtocolVersion() = request(0x01, 0x15)
    fun queryMaxPacketLength() = request(0x01, 0x14)
    fun queryDpi() = request(0x05, 0x04)
    fun queryThermalInfo() = request(0x05, 0x01)
    fun querySizeDetails() = request(0x05, 0x28)
    fun printStart() = request(0x05, 0x19)
    fun printEnd() = request(0x05, 0x1A)
    fun feed(amount: Int = 0) = request(0x05, 0x16, le16(amount))

    fun chunkSize(printWidthDots: Int, maxPacketLength: Int): Int {
        require(printWidthDots > 0 && printWidthDots % 8 == 0)
        val rowBytes = printWidthDots / 8
        var size = 0
        val threshold = maxPacketLength - 2 * rowBytes
        while (size < threshold) size += rowBytes
        require(size > 0) { "max packet length is too small for one raster row" }
        return size
    }

    fun dataFrame(
        sequence: Int,
        chunk: ByteArray,
        printWidthDots: Int,
        offsetStart: Int,
    ): ByteArray {
        require(sequence in 1..0xFFFF)
        require(chunk.size <= 0xFFFF)
        val inner = ByteArrayOutputStream(chunk.size + 8).apply {
            write(0x01)
            writeLe16(printWidthDots / 8)
            writeLe16(offsetStart)
            write(0x00)
            writeLe16(chunk.size)
            write(chunk)
        }.toByteArray()
        val outer = ByteArrayOutputStream(inner.size + 4).apply {
            writeLe16(sequence)
            writeLe16(inner.size)
            write(inner)
        }.toByteArray()
        return frame(ByteArrayOutputStream(outer.size + 5).apply {
            write(0x05)
            write(0x1B)
            write(0x01)
            writeLe16(outer.size)
            write(outer)
        }.toByteArray())
    }

    fun buildPrintJob(
        raster: ByteArray,
        heightRows: Int,
        printWidthDots: Int,
        offsetStart: Int,
        maxPacketLength: Int,
    ): List<ByteArray> {
        require(heightRows > 0)
        require(printWidthDots > 0)
        val rowBytes = printWidthDots / 8
        require(printWidthDots % 8 == 0)
        require(raster.size == rowBytes * heightRows) {
            "raster byte count ${raster.size} does not match ${printWidthDots}x$heightRows"
        }
        val step = chunkSize(printWidthDots, maxPacketLength)
        return buildList {
            add(printStart())
            var sequence = 1
            var offset = 0
            while (offset < raster.size) {
                val end = minOf(offset + step, raster.size)
                add(dataFrame(sequence++, raster.copyOfRange(offset, end), printWidthDots, offsetStart))
                offset = end
            }
            add(printEnd())
            add(feed(0))
        }
    }

    fun le16(value: Int): ByteArray {
        require(value in 0..0xFFFF)
        return byteArrayOf((value and 0xFF).toByte(), ((value ushr 8) and 0xFF).toByte())
    }

    internal fun readLe16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    internal fun readLe32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)

    private fun ByteArrayOutputStream.writeLe16(value: Int) {
        write(value and 0xFF)
        write((value ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeLe32(value: Long) {
        write((value and 0xFF).toInt())
        write(((value ushr 8) and 0xFF).toInt())
        write(((value ushr 16) and 0xFF).toInt())
        write(((value ushr 24) and 0xFF).toInt())
    }
}

class C2FrameDecoder {
    private var pending = byteArrayOf()

    fun append(bytes: ByteArray): List<C2Frame> {
        if (bytes.isNotEmpty()) pending += bytes
        val frames = mutableListOf<C2Frame>()
        var cursor = 0
        while (cursor + 4 <= pending.size) {
            if ((pending[cursor].toInt() and 0xFF) != 0xA5 ||
                (pending[cursor + 1].toInt() and 0xFF) != 0x01
            ) {
                cursor++
                continue
            }
            val payloadLength = C2Protocol.readLe16(pending, cursor + 2)
            val frameEnd = cursor + 4 + payloadLength + 5
            if (frameEnd > pending.size) break
            val payloadStart = cursor + 4
            val payload = pending.copyOfRange(payloadStart, payloadStart + payloadLength)
            val crc = C2Protocol.readLe32(pending, payloadStart + payloadLength)
            val tailOk = (pending[frameEnd - 1].toInt() and 0xFF) == 0x5A
            frames += decodePayload(payload, tailOk && crc == C2Protocol.crc32(payload))
            cursor = frameEnd
        }
        pending = pending.copyOfRange(cursor, pending.size)
        return frames
    }

    private fun decodePayload(payload: ByteArray, crcOk: Boolean): C2Frame {
        if (payload.size < 5) return C2Frame(0, 0, 0, null, byteArrayOf(), false)
        val group = payload[0].toInt() and 0xFF
        val command = payload[1].toInt() and 0xFF
        val direction = payload[2].toInt() and 0xFF
        val contentLength = C2Protocol.readLe16(payload, 3)
        val available = minOf(contentLength, payload.size - 5)
        val content = payload.copyOfRange(5, 5 + available)
        if (content.size < 3) return C2Frame(group, command, direction, null, byteArrayOf(), crcOk)
        val status = content[0].toInt() and 0xFF
        val valueLength = C2Protocol.readLe16(content, 1)
        val valueEnd = minOf(3 + valueLength, content.size)
        return C2Frame(group, command, direction, status, content.copyOfRange(3, valueEnd), crcOk)
    }
}
