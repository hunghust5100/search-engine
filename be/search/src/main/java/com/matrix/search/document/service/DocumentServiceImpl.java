package com.matrix.search.document.service;

import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.document.cleaner.CleanedDocumentData;
import com.matrix.search.document.cleaner.HtmlCleaner;
import com.matrix.search.document.cleaner.TextNoiseFilter;
import com.matrix.search.document.dto.DocumentStatsResponse;
import com.matrix.search.document.dto.DocumentStatsResponse.DomainStats;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.repository.WebDocumentRepository;
import com.matrix.search.document.util.HashUtils;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Implementation of {@link DocumentService}.
 * Cleans HTML using Jsoup, hashes clean content with SHA-256 to detect revisions,
 * and persists {@link WebDocument} entities.
 */
@Service
@RequiredArgsConstructor
public class DocumentServiceImpl implements DocumentService {

    public static final String SEQUENCE_COLLECTION = "document_sequences";

    private final WebDocumentRepository repository;
    private final HtmlCleaner htmlCleaner;
    private final MongoTemplate mongo;

    @Override
    public @Nullable WebDocument saveOrUpdateFromCrawl(RawCrawledPage rawPage) {
        return prepareFromCrawl(rawPage).get();
    }

    @Override
    public Supplier<@Nullable WebDocument> prepareFromCrawl(RawCrawledPage rawPage) {
        if (rawPage == null) {
            throw new IllegalArgumentException("RawCrawledPage must not be null");
        }
        String url = rawPage.getUrl();
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("Page URL must not be blank");
        }

        CleanedDocumentData cleaned = htmlCleaner.clean(rawPage.getRawHtml(), url);
        if (!TextNoiseFilter.isSearchable(cleaned)) {
            return () -> null;
        }

        String contentHash = HashUtils.sha256Hex(cleaned.cleanContent());
        String subdomain = resolveSubdomain(rawPage.getSubdomain(), url);
        Instant crawlTime = (rawPage.getCrawledAt() == null ? Instant.now() : rawPage.getCrawledAt())
                .truncatedTo(ChronoUnit.MILLIS);
        Set<String> outgoingLinks = rawPage.getOutgoingLinks() == null ? Set.of() : Set.copyOf(rawPage.getOutgoingLinks());
        return () -> persist(url, subdomain, cleaned, contentHash, crawlTime, outgoingLinks);
    }

    private WebDocument persist(String url, String subdomain, CleanedDocumentData cleaned, String contentHash,
                                Instant crawlTime, Set<String> outgoingLinks) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        while (true) {
            WebDocument current = repository.findByUrl(url).orElse(null);
            if (current == null) {
                WebDocument document = WebDocument.builder()
                        .id(nextId())
                        .url(url)
                        .subdomain(subdomain)
                        .title(cleaned.title())
                        .description(cleaned.description())
                        .cleanContent(cleaned.cleanContent())
                        .contentHash(contentHash)
                        .outgoingLinks(outgoingLinks)
                        .crawledAt(crawlTime)
                        .updatedAt(now)
                        .build();
                try {
                    return mongo.insert(document);
                } catch (DuplicateKeyException ex) {
                    // A transaction must retry at its boundary after a conflicting insert.
                    if (TransactionSynchronizationManager.isActualTransactionActive() || !repository.existsByUrl(url)) {
                        throw ex;
                    }
                    continue;
                }
            }

            Instant revision = current.getUpdatedAt();
            // The revision token must advance even when two writes fall in the same BSON millisecond.
            Instant nextRevision = revision == null || now.isAfter(revision) ? now : revision.plusMillis(1);
            Update update = new Update()
                    .set("subdomain", subdomain)
                    .set("crawledAt", crawlTime)
                    .set("updatedAt", nextRevision);
            if (!outgoingLinks.equals(current.getOutgoingLinks())) {
                update.set("outgoingLinks", outgoingLinks);
            }
            if (!contentHash.equalsIgnoreCase(current.getContentHash())) {
                update.set("title", cleaned.title())
                        .set("description", cleaned.description())
                        .set("cleanContent", cleaned.cleanContent())
                        .set("contentHash", contentHash)
                        .set("indexed", false);
            }
            WebDocument updated = mongo.findAndModify(
                    revisionQuery(current), update, FindAndModifyOptions.options().returnNew(true), WebDocument.class);
            if (updated != null) {
                return updated;
            }
        }
    }

    private long nextId() {
        Document counter = mongo.findAndModify(
                Query.query(Criteria.where("_id").is(WebDocument.COLLECTION)),
                new Update().inc("value", 1L), FindAndModifyOptions.options().upsert(true).returnNew(true),
                Document.class, SEQUENCE_COLLECTION);
        if (counter == null) {
            throw new IllegalStateException("MongoDB did not return the document ID");
        }
        return counter.getLong("value");
    }

    private Query revisionQuery(WebDocument document) {
        return Query.query(Criteria.where("_id").is(document.getId()).and("updatedAt").is(document.getUpdatedAt()));
    }

    @Override
    public List<WebDocument> findUnindexedDocuments(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Pageable pageable = PageRequest.of(0, limit);
        return repository.findByIndexedFalseOrderByIdAsc(pageable);
    }

    @Override
    public Stream<WebDocument> streamDocumentsForRebuild() {
        Query query = new Query().with(Sort.by(Sort.Direction.ASC, "id")).cursorBatchSize(100);
        query.fields().exclude("outgoingLinks");
        return mongo.stream(query, WebDocument.class);
    }

    @Override
    public void markIndexed(List<WebDocument> snapshots) {
        if (snapshots.isEmpty()) {
            return;
        }
        BulkOperations bulk = mongo.bulkOps(BulkOperations.BulkMode.UNORDERED, WebDocument.class);
        for (WebDocument snapshot : snapshots) {
            Query currentUnindexed = revisionQuery(snapshot).addCriteria(Criteria.where("indexed").is(false));
            bulk.updateOne(currentUnindexed, new Update().set("indexed", true));
        }
        bulk.execute();
    }

    public Optional<WebDocument> findById(Long id) {
        return repository.findById(id);
    }

    public Optional<WebDocument> findByUrl(String url) {
        return repository.findByUrl(url);
    }

    public DocumentStatsResponse getStats() {
        var rows = repository.summarizeByDomain();
        long total = 0, indexed = 0, bytes = 0;
        var domains = new ArrayList<DomainStats>(rows.size());
        for (var row : rows) {
            total += row.documents();
            indexed += row.indexedDocuments();
            bytes += row.contentBytes();
            domains.add(new DomainStats(row.subdomain(), row.documents(), row.contentBytes()));
        }
        return new DocumentStatsResponse(total, indexed, total - indexed, bytes, domains);
    }

    private String resolveSubdomain(String givenSubdomain, String url) {
        if (givenSubdomain != null && !givenSubdomain.isBlank()) {
            return givenSubdomain.trim().toLowerCase(Locale.ROOT);
        }
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            if (host != null && !host.isBlank()) {
                return host.toLowerCase(Locale.ROOT);
            }
        } catch (Exception ignored) {
        }
        return "hust.edu.vn";
    }
}
