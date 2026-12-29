package com.matrix.search.document.service;

import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.document.entity.WebDocument;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Contract for normalizing, persisting, and querying crawled web documents.
 */
public interface DocumentService {

    /**
     * Extract clean text from a crawled page and save or update the stored document.
     *
     * @return the stored document, or {@code null} if the page has no searchable content
     */
    @Nullable WebDocument saveOrUpdateFromCrawl(RawCrawledPage rawPage);

    /**
     * Prepare a page for persistence. Invoke the returned operation inside the crawler checkpoint.
     */
    default Supplier<@Nullable WebDocument> prepareFromCrawl(RawCrawledPage rawPage) {
        return () -> saveOrUpdateFromCrawl(rawPage);
    }

    /**
     * Fetch documents that have not yet been indexed into Lucene.
     */
    List<WebDocument> findUnindexedDocuments(int limit);

    /** Stream the search fields in ID order. The consumer closes the cursor. */
    Stream<WebDocument> streamDocumentsForRebuild();

    /**
     * Mark documents as indexed after Lucene commit succeeds.
     */
    void markIndexed(List<WebDocument> snapshots);
}
