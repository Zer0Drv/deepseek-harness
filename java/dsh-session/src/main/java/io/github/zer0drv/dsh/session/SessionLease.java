package io.github.zer0drv.dsh.session;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Nonblocking turn ownership shared by Java processes using the same local session store. */
public final class SessionLease implements AutoCloseable {
    // Prevent opening a second descriptor in this JVM. On POSIX, closing that descriptor
    // could release the first process-scoped lock even though the original channel remains open.
    private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();
    private final Path path;
    private final FileChannel channel;
    private boolean closed;

    static SessionLease acquire(Path home, String id) throws IOException {
        Path directory = Files.createDirectories(home.resolve("session-locks")).toRealPath();
        Path path = directory.resolve(UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)) + ".lock");
        if (!HELD.add(path)) throw busy();
        try {
            var channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS);
            try {
                if (channel.tryLock() == null) throw busy();
                return new SessionLease(path, channel);
            } catch (IOException | RuntimeException ex) {
                channel.close();
                throw ex;
            }
        } catch (IOException | RuntimeException ex) {
            HELD.remove(path);
            throw ex;
        }
    }

    private static IOException busy() {
        return new IOException("A turn or archive operation is already in progress for this session");
    }

    private SessionLease(Path path, FileChannel channel) {
        this.path = path;
        this.channel = channel;
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        // Leave the file in place. Deleting a locked path lets another process create a new inode.
        try {
            channel.close();
        } finally {
            HELD.remove(path);
        }
    }
}
