package com.matrix.search.indexer;

import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.repository.WebDocumentRepository;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.indexer.service.IndexingCoordinator.State;
import com.matrix.search.indexer.web.IndexController;
import com.matrix.search.search.dto.SearchRequest;
import com.matrix.search.search.service.SearchService;
import com.matrix.search.support.MongoIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.annotation.DirtiesContext;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(properties = {"app.search.indexer.interval-ms=250", "app.search.indexer.batch-size=1"})
@Import(IndexingIntegrationTest.Seed.class)
@DirtiesContext
class IndexingIntegrationTest extends MongoIntegrationTest {
    @TestConfiguration
    static class Seed {
        @Bean
        ApplicationRunner beforeStartup(WebDocumentRepository repository) {
            return args -> {
                // Simulate restoring a database without its Lucene directory.
                for (int i = 0; i < 2; i++) {
                    repository.insert(WebDocument.builder().id((long) i + 1)
                            .url("https://hust.edu.vn/page" + i).subdomain("hust.edu.vn")
                            .crawledAt(Instant.now()).updatedAt(Instant.now())
                            .indexed(i == 0).cleanContent("Học bổng sinh viên").build());
                }
            };
        }
    }

    @Autowired private IndexController controller;
    @Autowired private SearchService search;
    @Autowired private DocumentService documents;
    @Autowired private WebDocumentRepository repository;

    @Test
    void startupAndPeriodicUpdatesBecomeSearchableWithoutDuplicates() {
        waitForIndex();
        assertThat(hits("học bổng")).isEqualTo(2);
        documents.saveOrUpdateFromCrawl(RawCrawledPage.builder().url("https://hust.edu.vn/page0")
                .rawHtml("<article>Thông báo cuộc thi robotics</article>").httpStatus(200).build());
        waitForIndex();
        assertThat(hits("học bổng")).isEqualTo(1);
        assertThat(hits("robotics")).isEqualTo(1);
        assertThat(controller.rebuild().getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        waitForIndex();
        assertThat(hits("robotics")).isEqualTo(1);
    }

    private void waitForIndex() {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            var status = controller.status();
            assertThat(status.state()).isEqualTo(State.IDLE);
            assertThat(status.indexedDocuments()).isEqualTo(2);
            assertThat(status.unindexedDocuments()).isZero();
            // status() caches counts for a few seconds; read Mongo directly so the
            // wait cannot end on a stale IDLE snapshot from before the last write.
            assertThat(repository.countByIndexedFalse()).isZero();
        });
    }

    private long hits(String query) {
        return search.search(SearchRequest.builder().q(query).build()).getTotalHits();
    }
}
