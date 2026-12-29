package com.matrix.search.ranking;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MetricsTest {
    @Test
    void gradedGainAndFixedPrecisionDenominator() {
        var grades = Map.of("a", 2, "b", 1, "c", 0);
        var scores = Metrics.evaluate(List.of("c", "b", "a"), grades);
        double discount = Math.log(2) / Math.log(3);
        assertEquals((discount + 1.5) / (3 + discount), scores.ndcg10(), 1e-10);
        assertEquals(0.5, scores.reciprocalRank());
        assertEquals(0.2, scores.precision10());
        assertEquals(new Metrics(0, 0, 0), Metrics.evaluate(List.of(), grades));
    }

    @Test
    void reciprocalRankIsNotCutAtTen() {
        var docs = new java.util.ArrayList<>(Collections.nCopies(10, "unjudged"));
        docs.add("hit");
        assertEquals(new Metrics(0, 1.0 / 11, 0), Metrics.evaluate(docs, Map.of("hit", 1)));
    }
}
