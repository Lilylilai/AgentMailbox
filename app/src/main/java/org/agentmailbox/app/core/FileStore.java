package org.agentmailbox.app.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;

import static java.nio.file.StandardOpenOption.*;
import static java.nio.file.StandardCopyOption.*;

/** Dedicated app-private directory on a filesystem supporting atomic rename and directory sync. */
public final class FileStore implements Store {
    private final Path dir;
    private final FileChannel lock;

    public FileStore(Path dir) throws IOException {
        this.dir = Files.createDirectories(dir);
        lock = FileChannel.open(dir.resolve(".owner"), CREATE, WRITE);
        try {
            if (lock.tryLock() == null) throw new IOException("STORE_BUSY");
            syncDirectory();
        } catch (IOException | RuntimeException e) {
            lock.close();
            throw e;
        }
    }

    private void syncDirectory() throws IOException {
        try (FileChannel channel = FileChannel.open(dir, READ)) { channel.force(true); }
    }

    private Path file(String id, String suffix) throws IOException {
        if (!lock.isOpen()) throw new IOException("STORE_CLOSED");
        if (!id.matches(Envelope.ID)) throw new IllegalArgumentException("INVALID_ID");
        return dir.resolve(id + suffix);
    }

    private Set<String> scan(String suffix) throws IOException {
        Set<String> result = new TreeSet<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir, "*" + suffix)) {
            for (Path p : entries) {
                String name = p.getFileName().toString();
                String id = name.substring(0, name.length() - suffix.length());
                if (id.matches(Envelope.ID)) result.add(id);
            }
        }
        return result;
    }

    public Set<String> ids() throws IOException { return scan(".job"); }
    public Set<String> quarantined() throws IOException { return scan(".bad"); }

    public byte[] read(String id) throws IOException {
        Path path = file(id, ".job");
        if (Files.size(path) > Job.MAX_RECORD_BYTES) throw new IllegalArgumentException("BAD_RECORD");
        return Files.readAllBytes(path);
    }

    public void replace(String id, byte[] bytes) throws IOException {
        Path target = file(id, ".job");
        if (Files.exists(file(id, ".bad"))) throw new IOException("ID_QUARANTINED");
        atomic(target, bytes);
    }

    private Path directoryFile() throws IOException {
        if (!lock.isOpen()) throw new IOException("STORE_CLOSED");
        return dir.resolve("accounts.json");
    }

    public Optional<byte[]> accounts() throws IOException {
        try (FileChannel in = FileChannel.open(directoryFile(), READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = in.size();
            if (size < 1 || size > CredentialDirectory.MAX_BYTES) throw new IOException("ACCOUNT_FORMAT");
            ByteBuffer data = ByteBuffer.allocate((int) size);
            while (data.hasRemaining())
                if (in.read(data) < 0) throw new IOException("ACCOUNT_FORMAT");
            if (size != in.size()) throw new IOException("ACCOUNT_FORMAT");
            return Optional.of(data.array());
        } catch (NoSuchFileException absent) {
            return Optional.empty();
        }
    }

    public void replaceAccounts(byte[] data) throws IOException {
        if (data.length > CredentialDirectory.MAX_BYTES) throw new IOException("ACCOUNT_LIMIT");
        atomic(directoryFile(), data);
    }

    void freeze(String id,byte[] data) throws IOException {
        if(data.length==0 || data.length>3200000) throw new IOException("PLATE_LIMIT");
        atomic(file(id,".incoming"),data);
    }
    void discardFrozen(String id) throws IOException { Files.deleteIfExists(file(id,".incoming")); }
    public byte[] frozen(Job j) throws IOException {
        for(Job.Change event:j.history()) if(event.action().startsWith("PIN_")) {
            byte[] data=Files.readAllBytes(file(j.id(),".incoming"));
            if(!event.action().equals("PIN_"+Album.sha(data))) throw new IOException("PREVIEW_STALE");
            return data;
        }
        return null; // Legacy jobs were rendered during review.
    }
    Path albumDirectory() { return dir; }
    void removeSnapshot(Raster.Ref ref) throws IOException { Files.deleteIfExists(snapshotPath(ref)); syncDirectory(); }

    private Path snapshotPath(Raster.Ref ref) throws IOException {
        if (!lock.isOpen()) throw new IOException("STORE_CLOSED");
        return dir.resolve(ref.snapshotHash() + ".raster");
    }

    public void putSnapshot(Raster raster) throws IOException {
        if (!snapshot(raster.ref()).isPresent()) atomic(snapshotPath(raster.ref()), raster.packed());
    }

    public Optional<Raster> snapshot(Raster.Ref ref) throws IOException {
        try (FileChannel in = FileChannel.open(snapshotPath(ref), READ, LinkOption.NOFOLLOW_LINKS)) {
            int length = ref.length();
            if (in.size() != length) return Optional.empty();
            ByteBuffer bytes = ByteBuffer.allocate(length);
            while (bytes.hasRemaining()) if (in.read(bytes) < 0) return Optional.empty();
            if (in.size() != length) return Optional.empty();
            return Optional.of(Raster.verify(ref, bytes.array()));
        } catch (NoSuchFileException | IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    void atomic(Path target, byte[] bytes) throws IOException {
        Path temp = Files.createTempFile(dir, target.getFileName().toString(), ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, WRITE)) {
                ByteBuffer data = ByteBuffer.wrap(bytes);
                while (data.hasRemaining()) channel.write(data);
                channel.force(true);
            }
            Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING);
            syncDirectory();
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public void quarantine(String id) throws IOException {
        Files.move(file(id, ".job"), file(id, ".bad"), ATOMIC_MOVE);
        syncDirectory();
    }

    public void close() throws IOException { lock.close(); }
}
