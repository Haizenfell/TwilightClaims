package com.twilight.claims.network;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import static java.nio.file.StandardOpenOption.*;

final class DatasetLock implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;
    final UUID dataset;

    DatasetLock(Path directory, String server) throws IOException {
        Files.createDirectories(directory);
        channel = FileChannel.open(directory.resolve("network.lock"), CREATE, WRITE);
        try {
            lock = channel.tryLock();
            if (lock == null) throw new IOException("Another process owns this dataset");
            Path identity = directory.resolve("network-identity");
            if (!Files.exists(identity)) {
                Path temp = Files.createTempFile(directory, "identity-", ".tmp");
                try {
                    Files.writeString(temp, server + "\n" + UUID.randomUUID() + "\n");
                    try (FileChannel file = FileChannel.open(temp, WRITE)) { file.force(true); }
                    Files.move(temp, identity, StandardCopyOption.ATOMIC_MOVE);
                    try (FileChannel dir = FileChannel.open(directory, READ)) { dir.force(true); }
                } finally { Files.deleteIfExists(temp); }
            }
            var fields = Files.readAllLines(identity);
            if (fields.size() != 2 || !server.equals(fields.get(0))) throw new IOException("Configured server ID differs from persistent identity");
            dataset = UUID.fromString(fields.get(1));
        } catch (RuntimeException | IOException e) {
            channel.close();
            throw e;
        }
    }
    public void close() throws IOException {
        try { lock.release(); } finally { channel.close(); }
    }
}
