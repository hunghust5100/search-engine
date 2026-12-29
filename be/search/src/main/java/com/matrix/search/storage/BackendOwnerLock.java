package com.matrix.search.storage;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

/** Guards local backend processes that use the same Lucene directory. */
@Component("backendOwnerLock")
public final class BackendOwnerLock implements AutoCloseable {

    private final FileChannel channel;

    public BackendOwnerLock(@Value("${app.search.lucene.index-dir:../data/lucene-index-mongo}") String indexDir)
            throws IOException {
        Path lockPath = Files.createDirectories(Path.of(indexDir).toAbsolutePath().normalize())
                .resolve("backend.lock");
        channel = FileChannel.open(lockPath, CREATE, WRITE);
        try {
            if (channel.tryLock() == null) {
                throw new IOException("Another search backend owns the Lucene directory: " + lockPath.getParent());
            }
        } catch (OverlappingFileLockException e) {
            var failure = new IOException("Another search backend owns the Lucene directory: " + lockPath.getParent(), e);
            closeAfterFailure(failure);
            throw failure;
        } catch (IOException | RuntimeException e) {
            closeAfterFailure(e);
            throw e;
        }
    }

    private void closeAfterFailure(Exception failure) {
        try {
            channel.close();
        } catch (IOException e) {
            failure.addSuppressed(e);
        }
    }

    @Override
    @PreDestroy
    public void close() throws IOException {
        channel.close();
    }
}
