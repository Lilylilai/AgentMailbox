package org.agentmailbox.app.core;

import java.io.IOException;
import java.util.*;

/** Exclusive ownership by one Mailbox instance. A failed replace must never return success. */
public interface Store extends AutoCloseable {
    Set<String> ids() throws IOException;
    Set<String> quarantined() throws IOException;
    byte[] read(String id) throws IOException;
    void replace(String id, byte[] bytes) throws IOException;
    Optional<byte[]> accounts() throws IOException;
    void replaceAccounts(byte[] data) throws IOException;
    void putSnapshot(Raster snapshot) throws IOException;
    /** Empty if missing or corrupt. Other I/O errors must propagate. */
    Optional<Raster> snapshot(Raster.Ref ref) throws IOException;
    void quarantine(String id) throws IOException;
    @Override default void close() throws IOException {}

    final class Memory implements Store {
        private final Map<String, byte[]> files = new HashMap<>(), bad = new HashMap<>();
        private byte[] directory;
        public Optional<byte[]> accounts() {
            return directory == null ? Optional.empty() : Optional.of(directory.clone());
        }
        public void replaceAccounts(byte[] data) { directory = data.clone(); }
        private final Map<String, Raster> snapshots = new HashMap<>();
        public void putSnapshot(Raster snapshot) { snapshots.put(snapshot.snapshotHash(), snapshot); }
        public Optional<Raster> snapshot(Raster.Ref ref) {
            return Optional.ofNullable(snapshots.get(ref.snapshotHash())).filter(r -> r.ref().equals(ref));
        }
        public Set<String> ids() { return new HashSet<>(files.keySet()); }
        public Set<String> quarantined() { return new HashSet<>(bad.keySet()); }
        public byte[] read(String id) { return files.get(id).clone(); }
        public void replace(String id, byte[] bytes) { files.put(id, bytes.clone()); }
        public void quarantine(String id) { bad.put(id, files.remove(id)); }
    }
}
