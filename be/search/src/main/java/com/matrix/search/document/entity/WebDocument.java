package com.matrix.search.document.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.Set;

/**
 * Normalized web document stored in MongoDB and indexed into Apache Lucene.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(WebDocument.COLLECTION)
@CompoundIndex(name = "indexed_id", def = "{'indexed': 1, '_id': 1}")
public class WebDocument {

    public static final String COLLECTION = "web_documents";

    @Id
    private Long id;

    @Indexed(unique = true)
    private String url;

    @Indexed
    private String subdomain;

    private String title;

    private String description;

    private String cleanContent;

    @Indexed
    private String contentHash;

    @Builder.Default
    @JsonIgnore
    @ToString.Exclude
    private Set<String> outgoingLinks = Set.of();

    @Builder.Default
    private boolean indexed = false;

    private Instant crawledAt;

    private Instant updatedAt;
}
