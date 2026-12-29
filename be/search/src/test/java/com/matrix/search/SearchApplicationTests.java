package com.matrix.search;

import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.repository.WebDocumentRepository;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.support.MongoIntegrationTest;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class SearchApplicationTests extends MongoIntegrationTest {

	@Autowired
	private WebDocumentRepository documents;

	@Autowired
	private DocumentService documentService;

	@Autowired
	private MongoTemplate mongo;

	@Test
	void doesNotMarkANewerRevisionAsIndexed() {
		String url = "https://hust.edu.vn/revision";
		WebDocument old = documentService.saveOrUpdateFromCrawl(page(url, "Nội dung tài liệu từ lần thu thập cũ", null));
		assertNotNull(old);
		// Give the stored revision a timestamp ahead of this writer's clock.
		old.setUpdatedAt(Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.MILLIS));
		documents.save(old);

		WebDocument changed = documentService.saveOrUpdateFromCrawl(page(url, "Nội dung đã được cập nhật", null));
		assertNotNull(changed);
		assertEquals(old.getId(), changed.getId());
		assertEquals(old.getUpdatedAt().plusMillis(1), changed.getUpdatedAt());
		documentService.markIndexed(List.of(old));
		assertFalse(documents.findById(old.getId()).orElseThrow().isIndexed());
		documentService.markIndexed(List.of(changed));
		WebDocument unchanged = documentService.saveOrUpdateFromCrawl(page(url, "Nội dung đã được cập nhật", null));
		assertNotNull(unchanged);
		assertTrue(unchanged.isIndexed());
	}

	@Test
	void persistsLongTextAndStoresBsonDatesWithMillisecondPrecision() {
		Instant crawledAt = Instant.parse("2026-11-20T12:00:00.123456789Z");
		String content = ("Đại học Bách khoa Hà Nội ").repeat(4096).trim();
		WebDocument saved = documentService.saveOrUpdateFromCrawl(page("https://hust.edu.vn/mongo-test", content, crawledAt));
		assertNotNull(saved);
		assertNotNull(saved.getId());

		documentService.markIndexed(List.of(saved));
		WebDocument reloaded = documents.findById(saved.getId()).orElseThrow();
		assertEquals(content, reloaded.getCleanContent());
		assertEquals(crawledAt.truncatedTo(ChronoUnit.MILLIS), reloaded.getCrawledAt());
		assertTrue(reloaded.isIndexed());

		Document raw = mongo.getCollection(WebDocument.COLLECTION).find(new Document("_id", saved.getId())).first();
		assertNotNull(raw);
		assertEquals(saved.getId(), raw.getLong("_id"));
		assertEquals("hust.edu.vn", raw.getString("subdomain"));
		assertEquals(Date.from(crawledAt), raw.getDate("crawledAt"));
		assertEquals(Boolean.TRUE, raw.getBoolean("indexed"));
	}

	@Test
	void keepsOneLongIdForConcurrentWritesToTheSameUrl() throws Exception {
		String url = "https://hust.edu.vn/concurrent-revision";
		RawCrawledPage page = page(url, "Thông báo tuyển sinh của Đại học Bách khoa Hà Nội", null);
		CountDownLatch start = new CountDownLatch(1);
		try (var executor = Executors.newFixedThreadPool(8)) {
			List<Future<WebDocument>> writes = new ArrayList<>();
			for (int i = 0; i < 8; i++) {
				writes.add(executor.submit(() -> {
					start.await();
					return documentService.saveOrUpdateFromCrawl(page);
				}));
			}
			start.countDown();
			Long id = writes.getFirst().get(10, TimeUnit.SECONDS).getId();
			for (Future<WebDocument> write : writes) {
				assertEquals(id, write.get(10, TimeUnit.SECONDS).getId());
			}
		}
		assertEquals(1L, mongo.getCollection(WebDocument.COLLECTION).countDocuments(new Document("url", url)));
		assertThrows(DuplicateKeyException.class, () -> documents.insert(WebDocument.builder()
				.id(Long.MAX_VALUE).url(url).subdomain("hust.edu.vn").build()));
	}

	private RawCrawledPage page(String url, String content, Instant crawledAt) {
		return RawCrawledPage.builder()
				.url(url)
				.rawHtml("<html><body><article>" + content + "</article></body></html>")
				.crawledAt(crawledAt)
				.build();
	}

}
