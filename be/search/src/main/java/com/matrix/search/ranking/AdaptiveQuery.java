package com.matrix.search.ranking;

import com.matrix.search.common.LuceneFields;
import com.matrix.search.nlp.normalizer.VietnameseTextNormalizer;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.*;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/** Plain text only. The classic parser still owns explicit Lucene expressions. */
final class AdaptiveQuery {
    private static final Pattern PLAIN = Pattern.compile("[\\p{L}\\p{M}\\p{N}\\s.]+");
    private static final Pattern OPERATOR = Pattern.compile("\\b(?:AND|OR|NOT)\\b");
    private static final Map<String, List<String>> EXPANSIONS = Map.of(
            "cntt", List.of("cong nghe thong tin"),
            "ktx", List.of("ky tuc xa"),
            "dhbk", List.of("dai hoc bach khoa"),
            "hust", List.of("dai hoc bach khoa ha noi"),
            "it1", List.of("khoa hoc may tinh"),
            "it2", List.of("ky thuat may tinh"),
            "ai", List.of("tri tue nhan tao", "artificial intelligence"),
            "scholarship", List.of("hoc bong"));
    private static final Pattern UPPER_AI = Pattern.compile("\\bAI\\b");
    private static final List<String> FOLDED = List.of(
            LuceneFields.TITLE_FOLDED, LuceneFields.DESCRIPTION_FOLDED, LuceneFields.CONTENT_FOLDED);
    private static final List<String> ORIGINAL = List.of(
            LuceneFields.TITLE, LuceneFields.DESCRIPTION, LuceneFields.CONTENT);
    private static final float[] WEIGHTS = {3f, 1.5f, 1f};

    private AdaptiveQuery() {}

    static Query build(String raw, Analyzer analyzer) throws IOException {
        if (!PLAIN.matcher(raw).matches() || OPERATOR.matcher(raw).find()) return null;
        List<String> terms = analyze(analyzer, LuceneFields.CONTENT_FOLDED, raw);
        if (terms.isEmpty() || terms.size() > 32) return null;

        // One vote per distinct syllable, irrespective of how many fields match.
        Set<String> units = new LinkedHashSet<>(terms);
        BooleanQuery.Builder coverage = new BooleanQuery.Builder();
        for (String unit : units) {
            List<Query> alternatives = new ArrayList<>();
            alternatives.add(acrossFields(FOLDED, List.of(unit)));
            if (!unit.equals("ai") || UPPER_AI.matcher(raw).find()) {
                for (String phrase : EXPANSIONS.getOrDefault(unit, List.of())) {
                    List<String> words = List.of(phrase.split(" "));
                    // A multi-word expansion should not dominate a literal acronym by length.
                    alternatives.add(new BoostQuery(acrossFields(FOLDED, words), 0.65f / words.size()));
                }
            }
            coverage.add(new DisjunctionMaxQuery(alternatives, 0f), BooleanClause.Occur.SHOULD);
        }
        int min = units.size() == 3 ? 2 : (int) Math.ceil(0.75 * units.size());
        coverage.setMinimumNumberShouldMatch(min);
        BooleanQuery.Builder query = new BooleanQuery.Builder()
                .add(coverage.build(), BooleanClause.Occur.MUST);
        if (terms.size() > 1) {
            query.add(new BoostQuery(acrossFields(FOLDED, terms), 1.4f), BooleanClause.Occur.SHOULD);
        }
        // A year often follows a topic with intervening words ("năm", "chính quy").
        if (terms.size() >= 3 && terms.getLast().matches("(19|20)[0-9]{2}")) {
            query.add(acrossFields(FOLDED, terms.subList(0, terms.size() - 1)), BooleanClause.Occur.SHOULD);
            query.add(new BoostQuery(acrossFields(FOLDED, List.of(terms.getLast())), 2f), BooleanClause.Occur.MUST);
        }
        if (!VietnameseTextNormalizer.removeAccents(raw).equals(raw)) {
            List<String> accented = analyze(analyzer, LuceneFields.CONTENT, raw);
            for (String term : new LinkedHashSet<>(accented)) {
                if (!VietnameseTextNormalizer.removeAccents(term).equals(term)) {
                    query.add(acrossFields(ORIGINAL, List.of(term)), BooleanClause.Occur.SHOULD);
                }
            }
        }
        return query.build();
    }

    private static Query acrossFields(List<String> fields, List<String> words) {
        List<Query> clauses = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            String field = fields.get(i);
            Query match = words.size() == 1 ? new TermQuery(new Term(field, words.getFirst()))
                    : new PhraseQuery(field, words.toArray(String[]::new));
            clauses.add(new BoostQuery(match, WEIGHTS[i]));
        }
        return new DisjunctionMaxQuery(clauses, 0.1f);
    }

    private static List<String> analyze(Analyzer analyzer, String field, String text) throws IOException {
        List<String> terms = new ArrayList<>();
        try (var stream = analyzer.tokenStream(field, text)) {
            var token = stream.addAttribute(CharTermAttribute.class);
            stream.reset();
            while (stream.incrementToken()) terms.add(token.toString());
            stream.end();
        }
        return terms;
    }
}
