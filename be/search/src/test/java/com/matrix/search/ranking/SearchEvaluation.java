package com.matrix.search.ranking;

import com.matrix.search.common.LuceneFields;
import com.matrix.search.config.VnNlpConfig;
import com.matrix.search.nlp.analyzer.VietnameseAnalyzer;
import com.matrix.search.nlp.service.VietnameseNlpServiceImpl;
import com.mongodb.ConnectionString;
import com.mongodb.client.MongoClients;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Opt in with mvn -Dtest=SearchEvaluation test. Never starts Spring or writes the corpus. */
class SearchEvaluation {
    @Test
    void compare() throws IOException {
        var judgments = load(Path.of(System.getProperty("qrels", "evaluation/qrels.tsv")));
        Path index = Path.of(System.getProperty("indexDir", "../data/lucene-index-mongo"));
        if (!Files.isDirectory(index)) throw new IllegalStateException("Missing Lucene index " + index);
        try (var dir = FSDirectory.open(index);
             var reader = DirectoryReader.open(dir);
             var analyzer = new VietnameseAnalyzer(new VietnameseNlpServiceImpl(new VnNlpConfig().vnCoreNLP()))) {
            var ranks = readRanks();
            System.out.printf("Documents=%d PageRank URLs=%d Queries=%d%n", reader.numDocs(), ranks.size(), judgments.size());
            var report = new ArrayList<String>();
            report.add("model\tquery\tNDCG@10\tRR\tPrecision@10\tunjudged@10");
            evaluate("baseline", new SearchRanking(analyzer, false), reader, judgments, Map.of(), report);
            var enhanced = new SearchRanking(analyzer, true);
            evaluate("enhanced", enhanced, reader, judgments, Map.of(), report);
            if (!ranks.isEmpty()) evaluate("enhanced+pagerank", enhanced, reader, judgments, ranks, report);
            Files.write(Path.of("target/evaluation.tsv"), report);
        }
    }

    private static Map<String, Double> readRanks() {
        String uri = System.getProperty("mongoUri", System.getenv("EVALUATION_MONGODB_URI"));
        if (uri == null || uri.isBlank()) {
            return Map.of();
        }
        ConnectionString connection = new ConnectionString(uri);
        String database = connection.getDatabase();
        if (database == null || database.isBlank()) {
            throw new IllegalArgumentException("The evaluation MongoDB URI must include a database name");
        }
        try (var client = MongoClients.create(connection)) {
            return PageRankService.readRanks(new MongoTemplate(client, database));
        }
    }

    private static Map<String, Map<String, Integer>> load(Path path) throws IOException {
        Map<String, Map<String, Integer>> byQuery = new LinkedHashMap<>();
        for (String line : Files.readAllLines(path)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] parts = line.split("\\t");
            if (parts.length != 3 || parts[0].isBlank() || !parts[1].matches("[012]") || parts[2].isBlank()
                    || byQuery.computeIfAbsent(parts[0], q -> new HashMap<>())
                    .putIfAbsent(parts[2], Integer.parseInt(parts[1])) != null) {
                throw new IllegalArgumentException("Invalid or duplicate judgment: " + line);
            }
        }
        if (byQuery.isEmpty()) throw new IllegalArgumentException("No judgments");
        return byQuery;
    }

    private static void evaluate(String model, SearchRanking ranking, DirectoryReader reader,
                                 Map<String, Map<String, Integer>> judgments, Map<String, Double> ranks,
                                 List<String> report) throws IOException {
        var metrics = new ArrayList<Metrics>();
        var stored = reader.storedFields();
        var fields = Set.of(LuceneFields.URL);
        int unknown = 0;
        for (var entry : judgments.entrySet()) {
            String query = entry.getKey();
            var hits = ranking.rank(reader, ranking.buildTextQuery(query), null, reader.numDocs(), ranks);
            List<String> urls = new ArrayList<>();
            int missing = 0;
            // RR needs the first judged relevant URL even if it occurs beyond rank ten.
            boolean found = false;
            for (ScoreDoc hit : hits.scoreDocs) {
                String url = stored.document(hit.doc, fields).get(LuceneFields.URL);
                Integer grade = entry.getValue().get(url);
                if (urls.size() < 10 && grade == null) missing++;
                urls.add(url);
                found |= grade != null && grade > 0;
                if (found && urls.size() >= 10) break;
            }
            Metrics result = Metrics.evaluate(urls, entry.getValue());
            metrics.add(result);
            unknown += missing;
            report.add(row(model, query, result, missing));
        }
        String summary = row(model, "MEAN", Metrics.mean(metrics), unknown);
        report.add(summary);
        System.out.println(summary);
    }

    private static String row(String model, String query, Metrics m, int missing) {
        return String.format(Locale.ROOT, "%s\t%s\t%.4f\t%.4f\t%.4f\t%d", model, query,
                m.ndcg10(), m.reciprocalRank(), m.precision10(), missing);
    }
}
