package org.agentmailbox.app.c2

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.Closeable
import java.util.UUID

interface C2ByteTransport : Closeable {
    fun write(bytes: ByteArray)
    fun readAvailable(): ByteArray
}

class BluetoothSocketTransport private constructor(
    private val socket: BluetoothSocket,
) : C2ByteTransport {
    private val input = socket.inputStream
    private val output = socket.outputStream

    internal fun guardWrites()=WriteGuard(socket)
    internal class WriteGuard(private val socket:BluetoothSocket) {
        private val active=java.util.concurrent.atomic.AtomicBoolean(true)
        private val timer=java.util.Timer("C2 write timeout",true)
        init {
            timer.schedule(object:java.util.TimerTask() {
                override fun run() {
                    if(active.compareAndSet(true,false)) runCatching { socket.close() }
                }
            },120000L)
        }
        fun finish():Boolean {
            val ok=active.getAndSet(false)
            timer.cancel()
            return ok
        }
    }
    override fun write(bytes: ByteArray) {
        if (!socket.isConnected) throw java.io.EOFException()
        output.write(bytes)
        output.flush()
    }

    override fun readAvailable(): ByteArray {
        if (!socket.isConnected) throw java.io.EOFException()
        val count = input.available()
        if (count <= 0) return byteArrayOf()
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(out, offset, count - offset)
            if (read <= 0) throw java.io.EOFException()
            offset += read
        }
        return if (offset == out.size) out else out.copyOf(offset)
    }

    override fun close() {
        socket.close()
    }

    companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        @SuppressLint("MissingPermission")
        fun connect(device: BluetoothDevice): BluetoothSocketTransport {
            val socket = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            try {
                socket.connect()
                return BluetoothSocketTransport(socket)
            } catch (error: Throwable) {
                runCatching { socket.close() }
                throw error
            }
        }
    }
}
