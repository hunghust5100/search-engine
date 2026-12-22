package com.matrix.search.storage;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/** Publishes the document CSV from the same SQLite snapshot that users can restore. */
@Component
@Slf4j
public class CrawlSnapshotExporter {
    private final Path database;
    private final Path directory;

    public CrawlSnapshotExporter(@Value("${spring.datasource.url}") String url,
                                 @Value("${app.search.crawler.snapshot-dir:../data/snapshots}") String directory)
            throws IOException {
        this.database = SqliteOwnerLock.databasePath(url);
        // Resolve against the working directory without Spring's servlet resource lookup.
        this.directory = Path.of(directory).toAbsolutePath().normalize();
    }

    public void export() throws IOException, SQLException {
        if (database == null) {
            return; // In-memory databases have no file to snapshot.
        }
        Files.createDirectories(directory);
        Path sqlite = directory.resolve("hust_search.sqlite");
        Path csv = directory.resolve("documents.csv");
        for (Path target : new Path[]{sqlite, csv}) {
            if (Files.exists(target) && (!Files.isRegularFile(target) || Files.isSameFile(database, target))) {
                throw new IOException("Invalid snapshot destination: " + target);
            }
        }

        Path staging = Files.createTempDirectory(directory, ".crawl-export-");
        Path newDb = staging.resolve(sqlite.getFileName());
        Path newCsv = staging.resolve(csv.getFileName());
        Path previousCsv = staging.resolve("previous.csv");
        boolean keepPreviousCsv = false;
        try {
            DatabaseTool.backup(database, newDb);
            DatabaseTool.exportDocuments(newDb, newCsv);
            // Prepare both files before replacing either. Restore the CSV if the DB is locked.
            if (Files.exists(csv)) {
                Files.copy(csv, previousCsv);
            }
            Files.move(newCsv, csv, ATOMIC_MOVE, REPLACE_EXISTING);
            try {
                Files.move(newDb, sqlite, ATOMIC_MOVE, REPLACE_EXISTING);
            } catch (IOException failure) {
                if (Files.exists(previousCsv)) {
                    // Leave a recoverable copy if another process locks the CSV during rollback.
                    keepPreviousCsv = true;
                    Files.move(previousCsv, csv, ATOMIC_MOVE, REPLACE_EXISTING);
                    keepPreviousCsv = false;
                } else {
                    Files.deleteIfExists(csv);
                }
                throw failure;
            }
            log.info("Saved crawl snapshots to {} and {}", sqlite, csv);
        } finally {
            Files.deleteIfExists(newDb);
            Files.deleteIfExists(newCsv);
            if (keepPreviousCsv) {
                log.error("Restore the previous CSV from {}", previousCsv);
            } else {
                Files.deleteIfExists(previousCsv);
                Files.deleteIfExists(staging);
            }
        }
    }
}
