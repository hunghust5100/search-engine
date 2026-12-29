package com.matrix.search.ranking;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

record Metrics(double ndcg10, double reciprocalRank, double precision10) {
    static Metrics evaluate(List<String> results, Map<String, Integer> judgments) {
        double ideal = dcg(judgments.values().stream().sorted(Comparator.reverseOrder()).limit(10).toList());
        List<Integer> top = results.stream().limit(10).map(url -> judgments.getOrDefault(url, 0)).toList();
        double rr = 0;
        for (int i = 0; i < results.size(); i++) {
            if (judgments.getOrDefault(results.get(i), 0) > 0) {
                rr = 1.0 / (i + 1);
                break;
            }
        }
        return new Metrics(ideal == 0 ? 0 : dcg(top) / ideal, rr,
                top.stream().filter(grade -> grade > 0).count() / 10.0);
    }

    private static double dcg(List<Integer> grades) {
        double sum = 0;
        for (int i = 0; i < grades.size(); i++) {
            sum += (Math.pow(2, grades.get(i)) - 1) * Math.log(2) / Math.log(i + 2);
        }
        return sum;
    }

    static Metrics mean(List<Metrics> values) {
        return new Metrics(values.stream().mapToDouble(Metrics::ndcg10).average().orElseThrow(),
                values.stream().mapToDouble(Metrics::reciprocalRank).average().orElseThrow(),
                values.stream().mapToDouble(Metrics::precision10).average().orElseThrow());
    }
}
