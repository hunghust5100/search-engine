package com.matrix.search.storage;

import com.matrix.search.document.entity.WebDocument;
import com.mongodb.ClientSessionOptions;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.json.JsonMode;
import org.bson.json.JsonWriterSettings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

/** Publishes complete MongoDB data and its document CSV as one immutable directory. */
@Component
@Slf4j
public class CrawlSnapshotExporter {

    private static final List<String> CRAWL_COLLECTIONS = List.of(
            "crawl_runs", "crawl_urls", "crawl_host_cooldowns", "crawler_domain_run_quality");
    private static final List<String> SHARED_COLLECTIONS = List.of("document_sequences", "crawler_domains",
            "crawl_host_deadlines");
    private static final List<String> CSV_FIELDS = List.of("_id", "url", "subdomain", "title", "description",
            "cleanContent", "contentHash", "indexed", "crawledAt", "updatedAt");
    private static final String CSV_HEADER =
            "id,url,subdomain,title,description,clean_content,content_hash,indexed,crawled_at,updated_at";
    private static final JsonWriterSettings JSON = JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build();
    private static final String MANIFEST = "snapshot.json";

    private final MongoClient client;
    private final MongoTemplate mongo;
    private final Path directory;

    public CrawlSnapshotExporter(MongoClient client, MongoTemplate mongo,
                                 @Value("${app.search.crawler.snapshot-dir:../data/mongo-snapshots}") String directory) {
        this.client = client;
        this.mongo = mongo;
        this.directory = Path.of(directory).toAbsolutePath().normalize();
    }

    /** Whether the immutable snapshot directory for this run is published and matches its manifest. */
    public boolean isPublished(String runId) {
        if (runId == null) {
            return false;
        }
        try {
            if (!UUID.fromString(runId).toString().equals(runId)) {
                return false;
            }
            Path output = directory.resolve("crawl-" + runId);
            Path manifest = output.resolve(MANIFEST);
            if (!Files.isDirectory(output) || !Files.isRegularFile(manifest)) {
                return false;
            }
            return runId.equals(Document.parse(Files.readString(manifest)).getString("runId"));
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    public void export(String runId, Runnable beforePublish) throws IOException {
        if (!UUID.fromString(runId).toString().equals(runId)) {
            throw new IllegalArgumentException("Invalid crawl run ID");
        }
        Files.createDirectories(directory);
        Path output = directory.resolve("crawl-" + runId);
        if (Files.exists(output)) {
            verifyPublished(output, runId);
            return;
        }
        Path staging = Files.createTempDirectory(directory, ".crawl-export-" + runId + "-");
        try {
            writeSnapshot(staging, runId);
            Files.writeString(staging.resolve(MANIFEST), new Document("runId", runId)
                    .append("exportedAt", Instant.now().toString()).toJson());
            beforePublish.run();
            // One atomic rename publishes every file together, even if export is interrupted.
            Files.move(staging, output, ATOMIC_MOVE);
        } catch (IOException | RuntimeException failure) {
            cleanStaging(staging, failure);
            throw failure;
        }
        log.info("Saved completed crawl snapshot to {}", output);
    }

    private static void verifyPublished(Path output, String runId) throws IOException {
        Path manifest = output.resolve(MANIFEST);
        if (!Files.isRegularFile(manifest)
                || !runId.equals(Document.parse(Files.readString(manifest)).getString("runId"))
                || !Files.isRegularFile(output.resolve("documents.csv"))
                || !Files.isRegularFile(output.resolve(WebDocument.COLLECTION + ".jsonl"))) {
            throw new IOException("Incomplete or conflicting crawl snapshot at " + output);
        }
        for (String collection : CRAWL_COLLECTIONS) {
            if (!Files.isRegularFile(output.resolve(collection + ".jsonl"))) {
                throw new IOException("Missing snapshot collection " + collection + " at " + output);
            }
        }
        for (String collection : SHARED_COLLECTIONS) {
            if (!Files.isRegularFile(output.resolve(collection + ".jsonl"))) {
                throw new IOException("Missing snapshot collection " + collection + " at " + output);
            }
        }
    }

    private void writeSnapshot(Path staging, String runId) throws IOException {
        MongoDatabase database = mongo.getDb();
        // The session pins the read timestamp across every cursor without a write transaction.
        try (ClientSession session = client.startSession(ClientSessionOptions.builder().snapshot(true).build());
             Writer csv = Files.newBufferedWriter(staging.resolve("documents.csv"))) {
            csv.write('\uFEFF');
            csv.write(CSV_HEADER + "\r\n");
            writeCollection(database.getCollection(WebDocument.COLLECTION), session, staging, new Document(), csv);
            for (String collection : SHARED_COLLECTIONS) {
                writeCollection(database.getCollection(collection), session, staging, new Document(), null);
            }
            for (String collection : CRAWL_COLLECTIONS) {
                String runField = collection.equals("crawl_runs") ? "_id" : "runId";
                writeCollection(database.getCollection(collection), session, staging, new Document(runField, runId), null);
            }
        }
    }

    private static void writeCollection(MongoCollection<Document> collection, ClientSession session,
                                        Path staging, Document filter, Writer csv) throws IOException {
        String name = collection.getNamespace().getCollectionName();
        Path path = staging.resolve(name + ".jsonl");
        var query = collection.find(session, filter).batchSize(100);
        if (csv != null) {
            query.sort(new Document("_id", 1));
        }
        try (Writer json = Files.newBufferedWriter(path);
             var records = query.iterator()) {
            if (name.equals("crawl_runs") && !records.hasNext()) {
                throw new IOException("Crawl run disappeared before snapshot: " + filter.getString("_id"));
            }
            while (records.hasNext()) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("Crawl export interrupted");
                }
                Document document = records.next();
                if (name.equals("crawl_runs")) {
                    // A restored database already has the snapshot and must not export it again.
                    document.put("exportState", "COMPLETE");
                }
                json.write(document.toJson(JSON));
                json.write('\n');
                if (csv != null) {
                    writeCsvRow(csv, document);
                }
            }
        }
    }

    private static void writeCsvRow(Writer csv, Document document) throws IOException {
        boolean first = true;
        for (String field : CSV_FIELDS) {
            if (!first) {
                csv.write(',');
            }
            first = false;
            Object value = document.get(field);
            if (value == null) {
                continue;
            }
            String text = switch (value) {
                case Date date -> date.toInstant().toString();
                case Boolean flag -> flag ? "1" : "0";
                default -> value.toString();
            };
            csv.write('"');
            csv.write(spreadsheetText(text).replace("\"", "\"\""));
            csv.write('"');
        }
        csv.write("\r\n");
    }

    private static String spreadsheetText(String value) {
        String leading = value.stripLeading();
        if (value.startsWith("\t") || value.startsWith("\r") || value.startsWith("\n")
                || (!leading.isEmpty() && "=+-@".indexOf(leading.charAt(0)) >= 0)) {
            return "'" + value;
        }
        return value;
    }

    private static void cleanStaging(Path staging, Exception failure) {
        try (var files = Files.newDirectoryStream(staging)) {
            for (Path file : files) {
                Files.deleteIfExists(file);
            }
        } catch (IOException cleanup) {
            failure.addSuppressed(cleanup);
        }
        try {
            Files.deleteIfExists(staging);
        } catch (IOException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }
}
