package com.matrix.search.storage;

import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.support.MongoIntegrationTest;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = "app.search.indexer.interval-ms=60000")
@DirtiesContext
class CrawlSnapshotExporterTest extends MongoIntegrationTest {
    private static final String RUN_ID = "b775440f-5514-468e-8a73-d3bf2df89920";
    private static final String OLD_RUN_ID = "0ca22cf4-1ffe-4c93-90ca-39430afcdaf4";
    @TempDir private Path root;
    @Autowired private MongoClient client;
    @Autowired private MongoTemplate mongo;

    @Test
    void exportsBsonTypesAndMatchingCsvAndKeepsPublishedFilesIfALaterExportFails() throws Exception {
        var time = Instant.parse("2026-12-15T14:00:00.128Z");
        mongo.getCollection(WebDocument.COLLECTION).insertOne(new Document("_id", 4L)
                .append("url", "https://hust.edu.vn/").append("subdomain", "hust.edu.vn")
                .append("title", "=1+1").append("cleanContent", "Học bổng, \"sinh viên\"")
                .append("indexed", false).append("crawledAt", Date.from(time)).append("updatedAt", Date.from(time)));
        mongo.getCollection("crawl_runs").insertOne(new Document("_id", RUN_ID).append("runNumber", 2L)
                .append("state", "COMPLETED").append("exportState", "PENDING").append("finishedAt", Date.from(time)));
        mongo.getCollection("crawl_runs").insertOne(new Document("_id", OLD_RUN_ID).append("runNumber", 1L)
                .append("state", "COMPLETED"));
        mongo.getCollection("crawl_urls").insertMany(java.util.List.of(
                new Document("runId", RUN_ID).append("url", "https://hust.edu.vn/current"),
                new Document("runId", OLD_RUN_ID).append("url", "https://hust.edu.vn/old")));
        mongo.getCollection("unrelated_collection").insertOne(new Document("x", true));

        var exporter = new CrawlSnapshotExporter(client, mongo, root.toString());
        exporter.export(RUN_ID, () -> {});
        Path snapshot;
        try (var entries = Files.list(root)) {
            var paths = entries.toList();
            assertThat(paths).hasSize(1);
            snapshot = paths.getFirst();
        }
        assertThat(snapshot.getFileName().toString()).isEqualTo("crawl-" + RUN_ID);
        assertThat(snapshot.resolve("unrelated_collection.jsonl")).doesNotExist();
        Path jsonPath = snapshot.resolve("web_documents.jsonl");
        Path csvPath = snapshot.resolve("documents.csv");
        String json = Files.readString(jsonPath);
        String csv = Files.readString(csvPath);
        assertThat(json).contains("$numberLong", "$date");
        var row = Document.parse(json);
        assertThat(row.getLong("_id")).isEqualTo(4L);
        assertThat(row.getDate("crawledAt")).isEqualTo(Date.from(time));
        assertThat(row.getString("cleanContent")).isEqualTo("Học bổng, \"sinh viên\"");
        assertThat(csv).startsWith("\uFEFFid,url,").contains("\"'=1+1\"", "\"Học bổng, \"\"sinh viên\"\"\"", time.toString());
        var exportedRun = Document.parse(Files.readString(snapshot.resolve("crawl_runs.jsonl")));
        assertThat(exportedRun.getString("state")).isEqualTo("COMPLETED");
        assertThat(exportedRun.getString("exportState")).isEqualTo("COMPLETE");
        assertThat(exportedRun.getString("_id")).isEqualTo(RUN_ID);
        assertThat(Files.readString(snapshot.resolve("crawl_urls.jsonl"))).contains("/current").doesNotContain("/old");

        // If publication succeeded and its database acknowledgement did not, retry sees the same files.
        exporter.export(RUN_ID, () -> { throw new AssertionError("already published"); });

        MongoTemplate failure = mock(MongoTemplate.class);
        MongoDatabase broken = mock(MongoDatabase.class);
        when(failure.getDb()).thenReturn(broken);
        when(broken.getCollection(WebDocument.COLLECTION)).thenReturn(mongo.getCollection(WebDocument.COLLECTION));
        when(broken.getCollection("document_sequences")).thenThrow(new IllegalStateException("Sequence read failed"));
        var failingExporter = new CrawlSnapshotExporter(client, failure, root.toString());

        assertThatThrownBy(() -> failingExporter.export(OLD_RUN_ID, () -> {})).hasMessage("Sequence read failed");
        assertThat(Files.readString(jsonPath)).isEqualTo(json);
        assertThat(Files.readString(csvPath)).isEqualTo(csv);
        try (var entries = Files.list(root)) {
            assertThat(entries).containsExactly(snapshot);
        }
    }
}
