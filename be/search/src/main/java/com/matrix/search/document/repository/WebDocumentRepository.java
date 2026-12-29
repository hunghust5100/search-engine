package com.matrix.search.document.repository;

import com.matrix.search.document.entity.WebDocument;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.repository.Aggregation;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;

import java.util.List;
import java.util.Optional;

/**
 * MongoDB queries for normalized web documents.
 */
public interface WebDocumentRepository extends MongoRepository<WebDocument, Long> {

    String WITHOUT_OUTGOING_LINKS = "{ 'outgoingLinks': 0 }";

    /**
     * Find document by canonical URL.
     */
    Optional<WebDocument> findByUrl(String url);

    record DomainTotals(@Nullable String subdomain, long documents, long indexedDocuments, long contentBytes) {}

    @Aggregation(pipeline = {
            """
            { '$group': {
                '_id': '$subdomain',
                'documents': { '$sum': 1 },
                'indexedDocuments': { '$sum': { '$cond': [{ '$eq': ['$indexed', true] }, 1, 0] } },
                'contentBytes': { '$sum': { '$strLenBytes': { '$ifNull': ['$cleanContent', ''] } } }
            } }
            """,
            "{ '$project': { '_id': 0, 'subdomain': '$_id', 'documents': 1, 'indexedDocuments': 1, 'contentBytes': 1 } }",
            "{ '$sort': { 'documents': -1, 'subdomain': 1 } }"
    })
    List<DomainTotals> summarizeByDomain();

    @Query(value = "{}", fields = WITHOUT_OUTGOING_LINKS)
    Page<WebDocument> findPageWithoutOutgoingLinks(Pageable pageable);

    /**
     * Check if a document with the given URL already exists.
     */
    boolean existsByUrl(String url);

    /**
     * Find a document by content SHA-256 hash.
     */
    Optional<WebDocument> findFirstByContentHash(String contentHash);

    /**
     * Find unindexed documents ordered by ID ascending with limit/pageable.
     */
    @Query(value = "{ 'indexed': false }", fields = WITHOUT_OUTGOING_LINKS, sort = "{ '_id': 1 }")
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

}
