package com.matrix.search.ranking;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PageRankTest {
    @Test
    void preservesMassAndRedistributesDanglingRank() {
        var scores = PageRankService.compute(List.of("a", "b", "c"),
                List.of(List.of(1), List.of(), List.of(1)));
        assertEquals(1, scores.values().stream().mapToDouble(Double::doubleValue).sum(), 1e-9);
        assertEquals(scores.get("a"), scores.get("c"));
        assertEquals(2.7 / 4.7, scores.get("b"), 1e-8);
    }

    @Test
    void persistsLinksReplacesOutdatedEdgesAndIgnoresUnknownTargets() {
        try (var db = new SingleConnectionDataSource("jdbc:sqlite::memory:", true)) {
            new ResourceDatabasePopulator(new ClassPathResource("db/schema-sqlite.sql")).execute(db);
            var jdbc = new JdbcTemplate(db);
            jdbc.execute("PRAGMA foreign_keys = ON");
            for (String url : List.of("a", "b", "c")) {
                jdbc.update("INSERT INTO web_documents(url, subdomain, indexed, crawled_at, updated_at) VALUES (?, 'x', 1, '', '')", url);
            }
            var writer = new PageRankService(jdbc);
            writer.replaceLinks("a", Set.of("b", "c"));
            writer.replaceLinks("a", Set.of("c", "unknown", "a"));
            var reader = new PageRankService(jdbc);
            reader.refresh();
            var ranks = reader.snapshot();
            assertEquals(3, ranks.size());
            assertEquals(ranks.get("a"), ranks.get("b"));
            assertTrue(ranks.get("c") > ranks.get("b"));
            writer.replaceLinks("a", Set.of());
            reader.refresh();
            assertTrue(reader.snapshot().isEmpty());
        }
    }
}
