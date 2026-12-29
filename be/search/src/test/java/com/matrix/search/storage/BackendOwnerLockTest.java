package com.matrix.search.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackendOwnerLockTest {
    @TempDir private Path root;

    @Test
    void rejectsASecondBackendForTheSameDirectoryAndReleasesOnClose() throws IOException {
        Path index = root.resolve("lucene index");
        try (var owner = new BackendOwnerLock(index.toString());
             var other = new BackendOwnerLock(root.resolve("different index").toString())) {
            assertThatThrownBy(() -> new BackendOwnerLock(root.resolve("alias/../lucene index").toString()))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Another search backend owns the Lucene directory");
        }
        try (var reopened = new BackendOwnerLock(index.toString())) {
            // A previous process can leave the file behind without owning its lock.
        }
    }
}
