package org.agentmailbox.app.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.Adler32;
import java.util.zip.CRC32;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** PNG grayscale, bit depth 1, filter 0. No platform image or font APIs. */
public final class PreviewPng {
    static final int MAX_BYTES = Raster.MAX_BYTES + Raster.MAX_ROWS + 2048;

    public static byte[] encode(Mailbox.Preview preview) throws IOException {
        return encodeRaster(preview.snapshot(),preview.key());
    }
    static byte[] thumbnail(Raster r) throws IOException { return encodeRaster(r,null); }
    private static byte[] encodeRaster(Raster r,Mailbox.Key key) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(result);
        out.writeLong(0x89504e470d0a1a0aL);
        chunk(out, "IHDR", ByteBuffer.allocate(13).putInt(r.width()).putInt(r.rows())
                .put((byte) 1).array());
        int ppm = (r.dpi() * 10000 + 127) / 254;
        chunk(out, "pHYs", ByteBuffer.allocate(9).putInt(ppm).putInt(ppm).put((byte) 1).array());
        if(key!=null) {
            text(out, "job_id", key.id());
            text(out, "content_hash", key.hash());
        }
        text(out, "snapshot_hash", r.snapshotHash());
        text(out, "dpi", Integer.toString(r.dpi()));
        text(out, "profile_revision", r.profile().revision());

        int stride = r.width() / 8;
        byte[] pixels = r.packed();
        byte[] filtered = new byte[pixels.length + r.rows()];
        for (int y = 0; y < r.rows(); y++) {
            for (int i = 0; i < stride; i++) {
                // Device 1 = black. PNG grayscale 0 = black. Bit order is identical.
                filtered[y * (stride + 1) + 1 + i] = (byte) ~pixels[y * stride + i];
            }
        }
        chunk(out, "IDAT", storedZlib(filtered));
        chunk(out, "IEND", new byte[0]);
        if (result.size() > MAX_BYTES) throw new IllegalStateException("RESPONSE_LIMIT");
        return result.toByteArray();
    }

    private static void text(DataOutputStream out, String key, String value) throws IOException {
        chunk(out, "tEXt", (key + "\0" + value).getBytes(US_ASCII));
    }

    private static void chunk(DataOutputStream out, String name, byte[] data) throws IOException {
        CRC32 crc = new CRC32();
        byte[] type = name.getBytes(US_ASCII);
        crc.update(type);
        crc.update(data);
        out.writeInt(data.length);
        out.write(type);
        out.write(data);
        out.writeInt((int) crc.getValue());
    }

    // Explicit stored DEFLATE blocks make output independent of platform compressor versions.
    private static byte[] storedZlib(byte[] raw) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(buffer);
        out.writeShort(0x7801);
        for (int pos = 0; pos < raw.length;) {
            int n = Math.min(65535, raw.length - pos);
            out.writeByte(pos + n == raw.length ? 1 : 0);
            out.writeByte(n);
            out.writeByte(n >>> 8);
            out.writeByte(~n);
            out.writeByte(~n >>> 8);
            out.write(raw, pos, n);
            pos += n;
        }
        Adler32 sum = new Adler32();
        sum.update(raw);
        out.writeInt((int) sum.getValue());
        return buffer.toByteArray();
    }

    private PreviewPng() {}
}
