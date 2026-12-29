package com.matrix.search.ranking;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

import java.util.*;

/** The crawler replaces one adjacency list in its existing document transaction.
 * Searches read an immutable snapshot without hitting SQLite. */
@Service
@RequiredArgsConstructor
@Slf4j
public class PageRankService {
    private static final double DAMPING = 0.85;
    private final JdbcTemplate jdbc;
    private volatile Map<String, Double> ranks = Map.of();

    public Map<String, Double> snapshot() {
        return ranks;
    }

    public void replaceLinks(String source, Set<String> targets) {
        jdbc.update("DELETE FROM document_links WHERE source_url = ?", source);
        if (!targets.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO document_links(source_url, target_url) VALUES (?, ?)",
                    targets, 500, (statement, target) -> {
                        statement.setString(1, source);
                        statement.setString(2, target);
                    });
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void refresh() {
        try {
            List<String> urls = jdbc.queryForList("SELECT url FROM web_documents ORDER BY id", String.class);
            Map<String, Integer> ids = new HashMap<>();
            List<List<Integer>> edges = new ArrayList<>();
            for (String url : urls) {
                ids.put(url, ids.size());
                edges.add(new ArrayList<>());
            }
            jdbc.query("SELECT source_url, target_url FROM document_links", (RowCallbackHandler) row -> {
                Integer from = ids.get(row.getString(1));
                Integer to = ids.get(row.getString(2));
                if (from != null && to != null && !from.equals(to)) edges.get(from).add(to);
            });
            ranks = compute(urls, edges);
            log.info("PageRank snapshot covers {} pages", ranks.size());
        } catch (RuntimeException ex) {
            log.warn("Keeping previous PageRank snapshot after refresh failure", ex);
        }
    }

    static Map<String, Double> compute(List<String> urls, List<List<Integer>> edges) {
        int n = urls.size();
        if (edges.stream().allMatch(List::isEmpty)) return Map.of();
        double[] rank = new double[n];
        Arrays.fill(rank, 1.0 / n);
        for (int iteration = 0; iteration < 100; iteration++) {
            double[] next = new double[n];
            double dangling = 0;
            for (int i = 0; i < n; i++) {
                List<Integer> targets = edges.get(i);
                if (targets.isEmpty()) {
                    dangling += rank[i];
                } else {
                    double share = DAMPING * rank[i] / targets.size();
                    for (int target : targets) next[target] += share;
                }
            }
            double base = (1 - DAMPING + DAMPING * dangling) / n;
            double delta = 0;
            for (int i = 0; i < n; i++) {
                next[i] += base;
                delta += Math.abs(next[i] - rank[i]);
            }
            rank = next;
            if (delta < 1e-9) break;
        }
        Map<String, Double> result = new HashMap<>();
        for (int i = 0; i < n; i++) result.put(urls.get(i), rank[i]);
        return Map.copyOf(result);
    }
}
