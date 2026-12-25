package org.agentmailbox.app.core;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;

import org.agentmailbox.app.core.Budget.Profile;

/** Top to bottom, MSB first, one means black. No padding, mutable views or renderer callbacks. */
public final class Raster {
    public static final int MAX_WIDTH = 4096, MAX_ROWS = 16384, MAX_DPI = 1200;
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final byte[] MAGIC = "MBXR1".getBytes(StandardCharsets.US_ASCII);

    /** The small journal representation. Legacy references may lack backing bytes. */
    public record Ref(Profile profile, int rows, String snapshotHash) {
        public Ref {
            Objects.requireNonNull(profile);
            if (rows < 1 || !snapshotHash.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("INVALID_REFERENCE");
        }
        int length() { return size(profile, rows); }
    }

    private final Ref ref;
    private final byte[] data;

    private static int size(Profile p, int rows) {
        int width = p.widthDots();
        if (width > MAX_WIDTH || width % 8 != 0 || rows < 1 || rows > MAX_ROWS
                || p.dpi() > MAX_DPI || (long) (width / 8) * rows > MAX_BYTES)
            throw new IllegalArgumentException("INVALID_GEOMETRY");
        return width / 8 * rows;
    }

    public Raster(Profile profile, int rows, byte[] packed) {
        if (packed == null || size(profile, rows) != packed.length)
            throw new IllegalArgumentException("INVALID_RASTER");
        data = packed.clone();
        ref = new Ref(profile, rows, hash(profile, rows, data));
    }

    public static Raster verify(Ref expected, byte[] packed) {
        Raster raster = new Raster(expected.profile(), expected.rows(), packed);
        if (!raster.ref.equals(expected)) throw new IllegalArgumentException("SNAPSHOT_MISMATCH");
        return raster;
    }

    private static String hash(Profile p, int rows, byte[] bytes) {
        byte[] revision = p.revision().getBytes(StandardCharsets.US_ASCII);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(MAGIC);
            digest.update(ByteBuffer.allocate(16).putInt(p.widthDots()).putInt(rows)
                    .putInt(p.dpi()).putInt(revision.length).array());
            digest.update(revision);
            StringBuilder result = new StringBuilder(64);
            for (byte b : digest.digest(bytes)) result.append(Integer.toHexString(256 + (b & 255)).substring(1));
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public Ref ref() { return ref; }
    public Profile profile() { return ref.profile(); }
    public int width() { return profile().widthDots(); }
    public int rows() { return ref.rows(); }
    public int dpi() { return profile().dpi(); }
    public String snapshotHash() { return ref.snapshotHash(); }
    public byte[] packed() { return data.clone(); }

    @Override public boolean equals(Object other) {
        return other instanceof Raster r && ref.equals(r.ref) && Arrays.equals(data, r.data);
    }
    @Override public int hashCode() { return ref.hashCode(); }
}
