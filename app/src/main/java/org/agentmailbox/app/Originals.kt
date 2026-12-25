package org.agentmailbox.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64

internal object Originals {
    val types = arrayOf("image/png", "image/jpeg", "image/webp")
    const val LIMIT = 8 * 1024 * 1024
    fun read(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            require(n > 0 && n <= LIMIT - out.size())
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    fun size(w: Int, h: Int) {
        require(w in 1..8192 && h in 1..8192 && w.toLong() * h <= 16_000_000)
    }

    // Check the container before BitmapFactory (which can silently return animation frame 0).
    fun staticContainer(data: ByteArray, mime: String) {
        val b = ByteBuffer.wrap(data)
        when (mime) {
            "image/jpeg" -> {
                require(data.size >= 4 && b.short.toInt() == -40 && b.getShort(data.size - 2).toInt() == -39)
            }
            "image/png" -> {
                require(b.long == -8552249625308161526L) // 89 50 4e 47 0d 0a 1a 0a
                require(b.getInt(8) == 13 && b.getInt(12) == 0x49484452)
                size(b.getInt(16), b.getInt(20))
                while (b.remaining() >= 12) {
                    val n = b.int
                    val tag = b.int
                    require(n in 0..(b.remaining() - 4))
                    require(tag != 0x6163544c && tag != 0x6663544c && tag != 0x66644154)
                    b.position(b.position() + n + 4)
                    if (tag == 0x49454e44) {
                        require(n == 0 && !b.hasRemaining())
                        return
                    }
                }
                error("missing IEND")
            }
            "image/webp" -> {
                require(b.int == 0x52494646 && b.getInt(8) == 0x57454250)
                b.order(ByteOrder.LITTLE_ENDIAN)
                require(b.int == data.size - 8)
                b.position(12)
                var frames = 0
                while (b.hasRemaining()) {
                    val tag = Integer.reverseBytes(b.int)
                    val n = b.int
                    require(n in 0..b.remaining())
                    when (tag) {
                        0x414e494d, 0x414e4d46 -> error("animated")
                        0x56503858 -> require(n == 10 && b.get(b.position()).toInt() and 2 == 0)
                        0x56503820, 0x5650384c -> frames++
                    }
                    b.position(b.position() + n + n % 2)
                }
                require(frames == 1)
            }
            else -> error("format")
        }
    }

    // Originals are immutable and shared by repeated selections. No filename from the provider.
    @Synchronized fun put(dir: File, data: ByteArray): String {
        require(data.size in 1..LIMIT)
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        val id = "img_" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        check(dir.isDirectory || dir.mkdirs())
        val target = File(dir, id)
        if (target.isFile) {
            check(target.readBytes().contentEquals(data))
            return id
        }
        val all = checkNotNull(dir.listFiles())
        all.filter { it.name.endsWith(".part") }.forEach { it.delete() }
        val files = all.filter { it.name.startsWith("img_") }
        check(files.size < 128 && files.sumOf { it.length() } + data.size <= 256L * 1024 * 1024)
        val tmp = File.createTempFile("new", ".part", dir)
        try {
            tmp.outputStream().use { it.write(data); it.fd.sync() }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
        return id
    }
}
