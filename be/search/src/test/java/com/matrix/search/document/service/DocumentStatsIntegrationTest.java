package com.matrix.search.document.service;

import com.matrix.search.document.cleaner.HtmlCleaner;
import com.matrix.search.document.dto.DocumentStatsResponse.DomainStats;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.support.MongoIntegrationTest;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.mongodb.test.autoconfigure.DataMongoTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataMongoTest
@Import({DocumentServiceImpl.class, HtmlCleaner.class})
class DocumentStatsIntegrationTest extends MongoIntegrationTest {

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private DocumentServiceImpl documents;

    @Test
    void summarizesUtf8BytesAndIndexedCountsWithMissingFields() {
        String unicode = "Đại học 📚";
        long unicodeBytes = unicode.getBytes(StandardCharsets.UTF_8).length;
        mongo.insert(List.of(
                new Document("_id", 1L).append("url", "https://hust.edu.vn/1").append("subdomain", "hust.edu.vn")
                        .append("cleanContent", unicode).append("indexed", true),
                new Document("_id", 2L).append("url", "https://hust.edu.vn/2").append("subdomain", "hust.edu.vn")
                        .append("cleanContent", null),
                new Document("_id", 3L).append("url", "https://library.hust.edu.vn/3")
                        .append("subdomain", "library.hust.edu.vn").append("cleanContent", "ASCII")
                        .append("indexed", false),
                new Document("_id", 4L).append("url", "https://hust.edu.vn/4").append("indexed", null)
        ), WebDocument.COLLECTION);

        var stats = documents.getStats();

        assertThat(stats.getTotalDocuments()).isEqualTo(4);
        assertThat(stats.getIndexedDocuments()).isOne();
        assertThat(stats.getUnindexedDocuments()).isEqualTo(3);
        assertThat(stats.getContentBytes()).isEqualTo(unicodeBytes + 5);
        assertThat(stats.getDomains()).containsExactly(
                new DomainStats("hust.edu.vn", 2, unicodeBytes),
                new DomainStats(null, 1, 0),
                new DomainStats("library.hust.edu.vn", 1, 5));
    }
}
