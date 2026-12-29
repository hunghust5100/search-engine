package com.matrix.search.document.service;

import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.document.cleaner.CleanedDocumentData;
import com.matrix.search.document.cleaner.HtmlCleaner;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.repository.WebDocumentRepository;
import com.matrix.search.document.util.HashUtils;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DocumentServiceImplTest {

    private WebDocumentRepository repository;
    private HtmlCleaner htmlCleaner;
    private MongoTemplate mongo;
    private DocumentServiceImpl documentService;

    @BeforeEach
    void setUp() {
        repository = mock(WebDocumentRepository.class);
        htmlCleaner = mock(HtmlCleaner.class);
        mongo = mock(MongoTemplate.class);
        documentService = new DocumentServiceImpl(repository, htmlCleaner, mongo);
    }

    @Test
    void saveOrUpdateRejectsInvalidInputs() {
        assertThrows(IllegalArgumentException.class, () -> documentService.saveOrUpdateFromCrawl(null));

        RawCrawledPage emptyUrl = RawCrawledPage.builder().url("  ").rawHtml("<html></html>").build();
        assertThrows(IllegalArgumentException.class, () -> documentService.saveOrUpdateFromCrawl(emptyUrl));
    }

    @Test
    void skipsUnsearchablePagesBeforeWritingToTheDatabase() {
        String url = "https://hust.edu.vn/portal";
        String html = "<html></html>";
        RawCrawledPage rawPage = RawCrawledPage.builder().url(url).rawHtml(html).build();
        when(htmlCleaner.clean(html, url)).thenReturn(
                new CleanedDocumentData("Portal", "", ""),
                new CleanedDocumentData("Portal", "", "Loading..."),
                new CleanedDocumentData("BKOffice", "", "Đang tải ứng dụng..."),
                new CleanedDocumentData("Account Suspended", "",
                        "Account Suspended Please contact your hosting provider."));

        assertNull(documentService.saveOrUpdateFromCrawl(rawPage));
        assertNull(documentService.saveOrUpdateFromCrawl(rawPage));
        assertNull(documentService.saveOrUpdateFromCrawl(rawPage));
        assertNull(documentService.saveOrUpdateFromCrawl(rawPage));
        verifyNoInteractions(repository, mongo);
    }

    @Test
    void saveOrUpdateCreatesNewDocumentWithIndexedFalse() {
        String url = "https://hust.edu.vn/tin-tuc";
        String html = "<html><head><title>Tin tức</title></head><body>Nội dung tin tức mới</body></html>";
        Instant crawlTime = Instant.parse("2026-11-20T10:00:00Z");

        RawCrawledPage rawPage = RawCrawledPage.builder()
                .url(url)
                .subdomain("hust.edu.vn")
                .rawHtml(html)
                .outgoingLinks(Set.of("https://hust.edu.vn/old-link"))
                .httpStatus(200)
                .crawledAt(crawlTime)
                .build();

        CleanedDocumentData cleaned = CleanedDocumentData.builder()
                .title("Tin tức HUST")
                .description("Mô tả tin tức")
                .cleanContent("Nội dung tin tức mới")
                .build();

        when(htmlCleaner.clean(html, url)).thenReturn(cleaned);
        when(repository.findByUrl(url)).thenReturn(Optional.empty());
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(Document.class), eq(DocumentServiceImpl.SEQUENCE_COLLECTION)))
                .thenReturn(new Document("value", 100L));
        when(mongo.insert(any(WebDocument.class))).thenAnswer(invocation -> invocation.getArgument(0));

        var prepared = documentService.prepareFromCrawl(rawPage);
        verifyNoInteractions(repository, mongo);
        WebDocument saved = prepared.get();

        assertNotNull(saved);
        assertEquals(100L, saved.getId());
        assertEquals(url, saved.getUrl());
        assertEquals("hust.edu.vn", saved.getSubdomain());
        assertEquals("Tin tức HUST", saved.getTitle());
        assertEquals("Mô tả tin tức", saved.getDescription());
        assertEquals("Nội dung tin tức mới", saved.getCleanContent());
        assertEquals(HashUtils.sha256Hex("Nội dung tin tức mới"), saved.getContentHash());
        assertEquals(Set.of("https://hust.edu.vn/old-link"), saved.getOutgoingLinks());
        assertFalse(saved.isIndexed());
        assertEquals(crawlTime, saved.getCrawledAt());

        verify(mongo).insert(saved);
    }

    @Test
    void saveOrUpdateDetectsContentChangeAndResetsIndexedFalse() {
        String url = "https://hust.edu.vn/tuyen-sinh";
        String oldContent = "Nội dung cũ";
        String oldHash = HashUtils.sha256Hex(oldContent);

        WebDocument existing = WebDocument.builder()
                .id(50L)
                .url(url)
                .subdomain("hust.edu.vn")
                .title("Tuyển sinh cũ")
                .description("Mô tả cũ")
                .cleanContent(oldContent)
                .contentHash(oldHash)
                .indexed(true) // Was already indexed
                .crawledAt(Instant.parse("2026-11-15T00:00:00Z"))
                .updatedAt(Instant.parse("2026-11-15T00:00:00Z"))
                .build();

        String newHtml = "<html><body>Nội dung cập nhật mới hoàn toàn</body></html>";
        String newCleanText = "Nội dung cập nhật mới hoàn toàn";
        CleanedDocumentData cleaned = CleanedDocumentData.builder()
                .title("Tuyển sinh mới")
                .description("Mô tả mới")
                .cleanContent(newCleanText)
                .build();

        RawCrawledPage rawPage = RawCrawledPage.builder()
                .url(url)
                .rawHtml(newHtml)
                .httpStatus(200)
                .crawledAt(Instant.now())
                .build();

        when(htmlCleaner.clean(newHtml, url)).thenReturn(cleaned);
        when(repository.findByUrl(url)).thenReturn(Optional.of(existing));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(WebDocument.class))).thenReturn(existing);

        documentService.saveOrUpdateFromCrawl(rawPage);

        ArgumentCaptor<Update> updates = ArgumentCaptor.forClass(Update.class);
        verify(mongo).findAndModify(any(Query.class), updates.capture(), any(FindAndModifyOptions.class),
                eq(WebDocument.class));
        Document fields = updates.getValue().getUpdateObject().get("$set", Document.class);
        assertEquals("Tuyển sinh mới", fields.getString("title"));
        assertEquals(newCleanText, fields.getString("cleanContent"));
        assertEquals(HashUtils.sha256Hex(newCleanText), fields.getString("contentHash"));
        assertFalse(fields.getBoolean("indexed"));
    }

    @Test
    void saveOrUpdateRetainsIndexedStatusWhenContentHashIsUnchanged() {
        String url = "https://hust.edu.vn/lien-he";
        String content = "Số 1 Đại Cồ Việt, Hai Bà Trưng, Hà Nội";
        String hash = HashUtils.sha256Hex(content);

        WebDocument existing = WebDocument.builder()
                .id(60L)
                .url(url)
                .subdomain("hust.edu.vn")
                .title("Liên hệ")
                .description("Thông tin liên hệ")
                .cleanContent(content)
                .contentHash(hash)
                .outgoingLinks(Set.of("https://hust.edu.vn/old-link"))
                .indexed(true) // Was already indexed
                .crawledAt(Instant.parse("2026-11-10T00:00:00Z"))
                .updatedAt(Instant.parse("2026-11-10T00:00:00Z"))
                .build();

        String rawHtml = "<html><body>Số 1 Đại Cồ Việt, Hai Bà Trưng, Hà Nội</body></html>";
        CleanedDocumentData cleaned = CleanedDocumentData.builder()
                .title("Liên hệ")
                .description("Thông tin liên hệ")
                .cleanContent(content)
                .build();

        RawCrawledPage rawPage = RawCrawledPage.builder()
                .url(url)
                .rawHtml(rawHtml)
                .outgoingLinks(Set.of("https://hust.edu.vn/new-link"))
                .httpStatus(200)
                .crawledAt(Instant.now())
                .build();

        when(htmlCleaner.clean(rawHtml, url)).thenReturn(cleaned);
        when(repository.findByUrl(url)).thenReturn(Optional.of(existing));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class),
                eq(WebDocument.class))).thenReturn(existing);

        WebDocument saved = documentService.saveOrUpdateFromCrawl(rawPage);

        assertTrue(saved.isIndexed());
        assertEquals(hash, saved.getContentHash());

        ArgumentCaptor<Update> updates = ArgumentCaptor.forClass(Update.class);
        verify(mongo).findAndModify(any(Query.class), updates.capture(), any(FindAndModifyOptions.class),
                eq(WebDocument.class));
        Document fields = updates.getValue().getUpdateObject().get("$set", Document.class);
        assertFalse(fields.containsKey("indexed"));
        assertFalse(fields.containsKey("contentHash"));
        assertEquals(Set.of("https://hust.edu.vn/new-link"), fields.get("outgoingLinks"));
    }

    @Test
    void findUnindexedDocumentsCallsRepositoryWithPagination() {
        WebDocument doc1 = WebDocument.builder().id(1L).indexed(false).build();
        WebDocument doc2 = WebDocument.builder().id(2L).indexed(false).build();

        when(repository.findByIndexedFalseOrderByIdAsc(any(Pageable.class))).thenReturn(List.of(doc1, doc2));

        List<WebDocument> results = documentService.findUnindexedDocuments(10);
        assertEquals(2, results.size());

        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findByIndexedFalseOrderByIdAsc(captor.capture());
        assertEquals(10, captor.getValue().getPageSize());

        // limit <= 0 returns empty list immediately
        assertTrue(documentService.findUnindexedDocuments(0).isEmpty());
    }

    @Test
    void markIndexedUpdatesOnlyUnindexedDocumentsOfTheSameRevision() {
        Instant version = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        WebDocument snapshot = WebDocument.builder().id(1L).updatedAt(version).build();
        BulkOperations bulk = mock(BulkOperations.class);
        when(mongo.bulkOps(BulkOperations.BulkMode.UNORDERED, WebDocument.class)).thenReturn(bulk);

        documentService.markIndexed(List.of(snapshot));
        documentService.markIndexed(List.of());

        ArgumentCaptor<Query> queries = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> updates = ArgumentCaptor.forClass(Update.class);
        verify(bulk).updateOne(queries.capture(), updates.capture());
        assertEquals(new Document("_id", 1L).append("updatedAt", version).append("indexed", false),
                queries.getValue().getQueryObject());
        assertEquals(new Document("$set", new Document("indexed", true)), updates.getValue().getUpdateObject());
        verify(bulk).execute();
    }
}
