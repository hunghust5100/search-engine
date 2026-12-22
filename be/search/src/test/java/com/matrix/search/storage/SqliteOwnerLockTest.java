package com.matrix.search.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqliteOwnerLockTest {

    @TempDir
    Path directory;

    @Test
    void rejectsAnotherBackendRegardlessOfUrlFormUntilTheOwnerCloses() throws IOException {
        Path database = directory.resolve("search docs.sqlite");
        String ordinary = "jdbc:sqlite:" + directory.resolve("legacy/../search docs.sqlite");
        String uri = "jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=rwc";
        Path lockFile = directory.resolve("search docs.sqlite.crawler.lock");

        try (SqliteOwnerLock owner = new SqliteOwnerLock(ordinary)) {
            assertThatThrownBy(() -> new SqliteOwnerLock(uri)).isInstanceOf(IOException.class)
                    .hasMessageContaining("Another search backend owns");
        }
        try (SqliteOwnerLock nextOwner = new SqliteOwnerLock(uri)) {
            assertThat(lockFile).exists();
        }
        assertThat(lockFile).exists();
    }

    @Test
    void allowsSeparatePersistentDatabasesAndMemoryConnections() throws IOException {
        try (SqliteOwnerLock first = new SqliteOwnerLock("jdbc:sqlite:" + directory.resolve("one.db"));
             SqliteOwnerLock second = new SqliteOwnerLock("jdbc:sqlite:" + directory.resolve("two.db"));
             SqliteOwnerLock memory = new SqliteOwnerLock("jdbc:sqlite::memory:");
             SqliteOwnerLock shared = new SqliteOwnerLock("jdbc:sqlite:file::memory:?cache=shared");
             SqliteOwnerLock named = new SqliteOwnerLock("jdbc:sqlite:file:" + directory.resolve("named")
                     + "?cache=shared&mode=memory")) {
            assertThat(directory.resolve("one.db.crawler.lock")).exists();
            assertThat(directory.resolve("two.db.crawler.lock")).exists();
            assertThat(directory.resolve("named.crawler.lock")).doesNotExist();
        }
    }
}
