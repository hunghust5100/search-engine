package com.matrix.search.storage;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/** Holds a process lock while a backend owns a persistent SQLite crawl database. */
@Component("sqliteOwnerLock")
public final class SqliteOwnerLock implements AutoCloseable {

    private static final String SQLITE = "jdbc:sqlite:";
    private final FileLock lock;

    public SqliteOwnerLock(@Value("${spring.datasource.url}") String url) throws IOException {
        Path database = databasePath(url);
        if (database == null) {
            lock = null;
            return;
        }
        Path lockPath = database.resolveSibling(database.getFileName() + ".crawler.lock");
        lock = acquire(lockPath);
    }

    private static Path databasePath(String url) throws IOException {
        if (!url.startsWith(SQLITE)) {
            return null;
        }
        String filename = url.substring(SQLITE.length());
        int queryAt = filename.indexOf('?');
        if (queryAt >= 0) {
            String parameters = filename.substring(queryAt + 1);
            if (filename.startsWith("file:")
                    && Arrays.asList(parameters.split("&")).contains("mode=memory")) {
                return null;
            }
            filename = filename.substring(0, queryAt);
        }
        if (filename.isEmpty() || filename.equals(":memory:") || filename.equals("file::memory:")) {
            return null;
        }
        Path path;
        if (filename.startsWith("file:")) {
            URI uri = URI.create(filename);
            path = uri.isOpaque() ? Path.of(uri.getSchemeSpecificPart()) : Path.of(uri);
        } else {
            path = Path.of(filename);
        }
        path = path.toAbsolutePath().normalize();
        if (Files.exists(path)) {
            return path.toRealPath();
        }
        return Files.createDirectories(path.getParent()).toRealPath().resolve(path.getFileName());
    }

    private static FileLock acquire(Path lockPath) throws IOException {
        FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock acquired = channel.tryLock();
            if (acquired != null) {
                return acquired;
            }
            throw alreadyOpen(lockPath, null);
        } catch (OverlappingFileLockException e) {
            channel.close();
            throw alreadyOpen(lockPath, e);
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    private static IOException alreadyOpen(Path lockPath, Throwable cause) {
        return new IOException("Another search backend owns this SQLite database (lock " + lockPath + ").", cause);
    }

    @Override
    @PreDestroy
    public void close() throws IOException {
        if (lock != null) {
            lock.acquiredBy().close();
        }
    }
}
