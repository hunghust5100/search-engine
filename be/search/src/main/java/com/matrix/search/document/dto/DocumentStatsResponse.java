package com.matrix.search.document.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DocumentStatsResponse {

    private long totalDocuments;
    private long indexedDocuments;
    private long unindexedDocuments;
    private long contentBytes;
    private List<DomainStats> domains;

    public record DomainStats(String subdomain, long documents, long contentBytes) {}
}
