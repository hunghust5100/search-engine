package com.matrix.search.ranking;

import com.matrix.search.common.LuceneFields;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.Term;
import org.apache.lucene.queryparser.classic.MultiFieldQueryParser;
import org.apache.lucene.queryparser.classic.ParseException;
import org.apache.lucene.queryparser.classic.QueryParserBase;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.search.similarities.PerFieldSimilarityWrapper;
import org.apache.lucene.search.similarities.Similarity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;

/** Shared by the live search endpoint and the offline relevance evaluation. */
public final class SearchRanking {
    private static final Logger log = LoggerFactory.getLogger(SearchRanking.class);
    private static final int RERANK_DEPTH = 100;
    private static final Similarity ENHANCED = new PerFieldSimilarityWrapper() {
        private final Similarity title = new BM25Similarity(0.9f, 0.8f);
        private final Similarity description = new BM25Similarity(1.2f, 0.5f);
        private final Similarity content = new BM25Similarity(1.5f, 0.75f);

        @Override
        public Similarity get(String field) {
            return switch (field) {
                case LuceneFields.TITLE, LuceneFields.TITLE_FOLDED -> title;
                case LuceneFields.DESCRIPTION, LuceneFields.DESCRIPTION_FOLDED -> description;
                default -> content;
            };
        }
    };

    private static final String[] SEARCH_FIELDS = {
            LuceneFields.TITLE,
            LuceneFields.DESCRIPTION,
            LuceneFields.CONTENT,
            LuceneFields.TITLE_FOLDED,
            LuceneFields.DESCRIPTION_FOLDED,
            LuceneFields.CONTENT_FOLDED
    };

    private static final Map<String, Float> FIELD_BOOSTS = Map.of(
            LuceneFields.TITLE, 3.0f,
            LuceneFields.DESCRIPTION, 1.5f,
            LuceneFields.CONTENT, 1.0f,
            LuceneFields.TITLE_FOLDED, 1.5f,
            LuceneFields.DESCRIPTION_FOLDED, 0.75f,
            LuceneFields.CONTENT_FOLDED, 0.5f
    );

    private final Analyzer vietnameseAnalyzer;
    private final boolean enhanced;

    public SearchRanking(Analyzer analyzer, boolean enhanced) {
        this.vietnameseAnalyzer = analyzer;
        this.enhanced = enhanced;
    }

    public TopDocs rank(DirectoryReader reader, Query textQuery, String subdomain, int limit,
                        Map<String, Double> ranks) throws IOException {
        IndexSearcher searcher = new IndexSearcher(reader);
        searcher.setSimilarity(enhanced ? ENHANCED : new BM25Similarity(1.2f, 0.75f));
        Query filtered = applySubdomainFilter(textQuery, subdomain);
        if (!enhanced || ranks.isEmpty()) return searcher.search(filtered, limit);

        // Always rerank the same prefix before pagination, even for a one-hit page.
        TopDocs results = searcher.search(filtered, Math.max(limit, RERANK_DEPTH));
        int count = Math.min(RERANK_DEPTH, results.scoreDocs.length);
        var stored = reader.storedFields();
        var fields = Set.of(LuceneFields.URL);
        for (int i = 0; i < count; i++) {
            ScoreDoc hit = results.scoreDocs[i];
            String url = stored.document(hit.doc, fields).get(LuceneFields.URL);
            double relative = ranks.getOrDefault(url, 0.0) * ranks.size();
            hit.score *= (float) (1 + 0.15 * relative / (1 + relative));
        }
        Arrays.sort(results.scoreDocs, 0, count, Comparator.comparingDouble((ScoreDoc h) -> h.score).reversed());
        return results;
    }

    public Query buildTextQuery(String rawQuery) throws IOException {
        if (enhanced) {
            Query adaptive = AdaptiveQuery.build(rawQuery, vietnameseAnalyzer);
            if (adaptive != null) return adaptive;
        }
        MultiFieldQueryParser parser = new MultiFieldQueryParser(
                SEARCH_FIELDS,
                vietnameseAnalyzer,
                FIELD_BOOSTS);
        try {
            return parser.parse(rawQuery);
        } catch (ParseException e) {
            String escaped = QueryParserBase.escape(rawQuery);
            if (escaped.isBlank()) {
                return null;
            }
            try {
                return parser.parse(escaped);
            } catch (ParseException ex) {
                log.debug("Query could not be parsed even after escaping: '{}'", rawQuery, ex);
                return null;
            }
        }
    }

    private Query applySubdomainFilter(Query textQuery, String subdomain) {
        if (subdomain == null) {
            return textQuery;
        }
        return new BooleanQuery.Builder()
                .add(textQuery, BooleanClause.Occur.MUST)
                .add(new TermQuery(new Term(LuceneFields.SUBDOMAIN, subdomain)), BooleanClause.Occur.FILTER)
                .build();
    }

}
