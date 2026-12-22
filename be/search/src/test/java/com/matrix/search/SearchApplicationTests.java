package com.matrix.search;

import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.repository.WebDocumentRepository;
import com.matrix.search.document.service.DocumentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Use real Tomcat so the default ../data/snapshots path is tested in a servlet context.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class SearchApplicationTests {

	@Autowired
	private WebDocumentRepository documents;

	@Autowired
	private DocumentService documentService;

	@Test
	void doesNotMarkANewerRevisionAsIndexed() {
		WebDocument old = documents.saveAndFlush(WebDocument.builder()
				.url("https://hust.edu.vn/revision")
				.subdomain("hust.edu.vn").cleanContent("Original").build());
		try {
			WebDocument changed = documents.findById(old.getId()).orElseThrow();
			changed.setCleanContent("New version");
			documents.saveAndFlush(changed);
			documentService.markIndexed(List.of(old));
			assertFalse(documents.findById(old.getId()).orElseThrow().isIndexed());
		} finally {
			documents.deleteById(old.getId());
		}
	}

	@Test
	void persistsLongTextAndPreservesNanosecondTimestamps() {
		Instant crawledAt = Instant.parse("2026-11-20T12:00:00.123456789Z");
		String content = "Đại học Bách khoa Hà Nội\n".repeat(4096);
		WebDocument saved = documents.saveAndFlush(WebDocument.builder()
				.url("https://hust.edu.vn/sqlite-test")
				.subdomain("hust.edu.vn")
				.cleanContent(content)
				.crawledAt(crawledAt)
				.build());
		assertNotNull(saved.getId());

		try {
			documentService.markIndexed(List.of(saved));
			WebDocument reloaded = documents.findById(saved.getId()).orElseThrow();
			assertEquals(content, reloaded.getCleanContent());
			assertEquals(crawledAt, reloaded.getCrawledAt());
			assertTrue(reloaded.isIndexed());
		} finally {
			documents.deleteById(saved.getId());
		}
	}

}
