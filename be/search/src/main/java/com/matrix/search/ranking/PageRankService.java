package com.matrix.search.ranking;

import com.matrix.search.document.entity.WebDocument;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.springframework.data.mongodb.core.query.Criteria.where;
import static org.springframework.data.mongodb.core.query.Query.query;

/** Computes an immutable ranking snapshot so searches need no MongoDB queries for link scores. */
@Service
@RequiredArgsConstructor
@Slf4j
public class PageRankService {
    private static final double DAMPING = 0.85;

    private final MongoTemplate mongo;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("page-rank").factory());
    private volatile Map<String, Double> ranks = Map.of();
    private boolean refreshing;
    private boolean refreshRequested;

    public Map<String, Double> snapshot() {
        return ranks;
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void requestRefresh() {
        if (worker.isShutdown()) {
            return;
        }
        refreshRequested = true;
        if (!refreshing) {
            refreshing = true;
            worker.execute(this::refreshLoop);
        }
    }

    private void refreshLoop() {
        try {
            while (takeRefreshRequest()) {
                refresh();
            }
        } finally {
            synchronized (this) {
                refreshing = false;
                if (refreshRequested) {
                    requestRefresh();
                }
            }
        }
    }

    private synchronized boolean takeRefreshRequest() {
        boolean requested = refreshRequested && !worker.isShutdown();
        refreshRequested = false;
        return requested;
    }

    void refresh() {
        try {
            ranks = readRanks(mongo);
            log.info("PageRank snapshot covers {} pages", ranks.size());
        } catch (CancellationException ex) {
            log.debug("PageRank refresh interrupted");
        } catch (RuntimeException ex) {
            log.warn("Keeping previous PageRank snapshot after refresh failure", ex);
        }
    }

    @PreDestroy
    synchronized void close() {
        worker.shutdownNow();
    }

    static Map<String, Double> readRanks(MongoTemplate mongo) {
        Map<String, Integer> ids = new HashMap<>();
        List<String> urls = new ArrayList<>();
        Query vertices = new Query().with(Sort.by("url"));
        vertices.fields().include("url").exclude("_id");
        try (var documents = mongo.stream(vertices, Document.class, WebDocument.COLLECTION)) {
            documents.forEach(document -> {
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException("Interrupted PageRank scan");
                }
                String url = document.getString("url");
                if (url != null && ids.putIfAbsent(url, urls.size()) == null) {
                    urls.add(url);
                }
            });
        }

        int[][] edges = new int[urls.size()][];
        Query adjacency = query(where("outgoingLinks.0").exists(true)).cursorBatchSize(32);
        adjacency.fields().include("url").include("outgoingLinks").exclude("_id");
        try (var documents = mongo.stream(adjacency, Document.class, WebDocument.COLLECTION)) {
            for (var rows = documents.iterator(); rows.hasNext();) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException("Interrupted PageRank scan");
                }
                Document document = rows.next();
                Integer from = ids.get(document.getString("url"));
                if (from == null) {
                    continue;
                }
                List<String> links = document.getList("outgoingLinks", String.class);
                int[] targets = new int[links.size()];
                int count = 0;
                for (String target : links) {
                    Integer to = ids.get(target);
                    if (to != null && !from.equals(to)) {
                        targets[count++] = to;
                    }
                }
                if (count > 0) {
                    edges[from] = count == targets.length ? targets : Arrays.copyOf(targets, count);
                }
            }
        }

        return compute(urls, edges);
    }

    static Map<String, Double> compute(List<String> urls, int[][] edges) {
        int n = urls.size();
        if (Arrays.stream(edges).allMatch(targets -> targets == null || targets.length == 0)) {
            return Map.of();
        }
        double[] rank = new double[n];
        Arrays.fill(rank, 1.0 / n);
        for (int iteration = 0; iteration < 100; iteration++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new CancellationException("Interrupted PageRank calculation");
            }
            double[] next = new double[n];
            double dangling = 0;
            for (int i = 0; i < n; i++) {
                int[] targets = edges[i];
                if (targets == null || targets.length == 0) {
                    dangling += rank[i];
                } else {
                    double share = DAMPING * rank[i] / targets.length;
                    for (int target : targets) {
                        next[target] += share;
                    }
                }
            }
            double base = (1 - DAMPING + DAMPING * dangling) / n;
            double delta = 0;
            for (int i = 0; i < n; i++) {
                next[i] += base;
                delta += Math.abs(next[i] - rank[i]);
            }
            rank = next;
            if (delta < 1e-9) {
                break;
            }
        }
        Map<String, Double> result = new HashMap<>();
        for (int i = 0; i < n; i++) {
            result.put(urls.get(i), rank[i]);
        }
        return Map.copyOf(result);
    }
}
