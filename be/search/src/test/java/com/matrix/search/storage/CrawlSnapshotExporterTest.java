package com.matrix.search.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CrawlSnapshotExporterTest {
    @TempDir Path root;

    @Test
    void refreshesBothFilesFromOneDatabaseAndPreservesThemIfCsvGenerationFails() throws Exception {
        String url = "jdbc:sqlite:" + root.resolve("live.sqlite");
        Path directory = root.resolve("snapshots");
        Path backup = directory.resolve("hust_search.sqlite");
        Path csv = directory.resolve("documents.csv");
        var exporter = new CrawlSnapshotExporter(url, directory.toString());
        try (var live = DriverManager.getConnection(url); var sql = live.createStatement()) {
            try (var mode = sql.executeQuery("PRAGMA journal_mode=WAL")) {
                assertThat(mode.next()).isTrue();
                assertThat(mode.getString(1)).isEqualTo("wal");
            }
            ScriptUtils.executeSqlScript(live, new ClassPathResource("db/schema-sqlite.sql"));
            sql.executeUpdate("""
                    INSERT INTO web_documents (url, subdomain, clean_content, indexed, crawled_at, updated_at)
                    VALUES ('https://hust.edu.vn/', 'hust.edu.vn', 'First version', 1, 'now', 'now')
                    """);
            exporter.export();
            assertThat(Files.readString(csv)).contains("First version");
            sql.executeUpdate("UPDATE web_documents SET clean_content = 'Học bổng'");
            exporter.export();
            assertThat(Files.readString(csv)).contains("Học bổng").doesNotContain("First version");
            try (var copy = DriverManager.getConnection("jdbc:sqlite:" + backup);
                 var query = copy.createStatement();
                 var rows = query.executeQuery("SELECT clean_content, indexed FROM web_documents")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("Học bổng");
                assertThat(rows.getBoolean(2)).isTrue();
            }
            byte[] oldDb = Files.readAllBytes(backup);
            byte[] oldCsv = Files.readAllBytes(csv);
            sql.executeUpdate("DROP TABLE web_documents");
            assertThatThrownBy(exporter::export).isInstanceOf(SQLException.class);
            assertThat(Files.readAllBytes(backup)).isEqualTo(oldDb);
            assertThat(Files.readAllBytes(csv)).isEqualTo(oldCsv);
            try (var files = Files.list(directory)) {
                assertThat(files).containsExactlyInAnyOrder(backup, csv);
            }
        }
    }

    @Test
    void neverReplacesTheActiveDatabase() throws Exception {
        Path active = Files.createFile(root.resolve("hust_search.sqlite"));
        var exporter = new CrawlSnapshotExporter("jdbc:sqlite:" + active, root.toString());
        assertThatThrownBy(exporter::export).isInstanceOf(IOException.class)
                .hasMessageContaining("Invalid snapshot destination");
    }
}
