package com.matrix.search.document.repository;

import com.matrix.search.document.entity.WebDocument;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Spring Data JPA repository for persisting and querying {@link WebDocument} entities.
 */
@Repository
public interface WebDocumentRepository extends JpaRepository<WebDocument, Long> {

    /**
     * Find document by canonical URL.
     */
    Optional<WebDocument> findByUrl(String url);

    interface DomainTotals {
        String getSubdomain();
        long getDocuments();
        long getIndexedDocuments();
        long getContentBytes();
    }

    @Query(value = """
            SELECT subdomain, COUNT(*) AS documents, SUM(indexed) AS indexedDocuments,
                   COALESCE(SUM(octet_length(clean_content)), 0) AS contentBytes
            FROM web_documents
            GROUP BY subdomain
            ORDER BY documents DESC, subdomain
            """, nativeQuery = true)
    List<DomainTotals> summarizeByDomain();

    /**
     * Check if a document with the given URL already exists.
     */
    boolean existsByUrl(String url);

    /**
     * Find document by content SHA-256 hash (used for content deduplication across URLs).
     */
    Optional<WebDocument> findFirstByContentHash(String contentHash);

    /**
     * Find unindexed documents ordered by ID ascending with limit/pageable.
     */
    List<WebDocument> findByIndexedFalseOrderByIdAsc(Pageable pageable);

    /**
     * Find all unindexed documents.
     */
    List<WebDocument> findByIndexedFalse();

    /**
     * Count unindexed documents.
     */
    long countByIndexedFalse();

    /**
     * Count indexed documents.
     */
    long countByIndexedTrue();

    /**
     * A newer crawl may have replaced this snapshot while Lucene was writing it.
     */
    @Modifying
    @Query("UPDATE WebDocument w SET w.indexed = true WHERE w.id = :id AND w.updatedAt = :version AND w.indexed = false")
    int markIndexedIfCurrent(@Param("id") Long id, @Param("version") Instant version);
}
