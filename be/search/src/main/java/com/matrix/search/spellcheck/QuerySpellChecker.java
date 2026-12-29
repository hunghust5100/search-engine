package com.matrix.search.spellcheck;

import com.matrix.search.nlp.normalizer.VietnameseTextNormalizer;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.spell.DirectSpellChecker;
import org.apache.lucene.search.spell.SuggestMode;
import org.apache.lucene.search.spell.SuggestWord;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/** Stateless word corrections over a cached dictionary for one search directory. */
public final class QuerySpellChecker {
    private static final int MAX_CANDIDATES = 5;
    private static final int CONTEXT_CANDIDATES = 64;
    private static final double MIN_CONTEXT_SCORE = 0.95;
    private static final double CONTEXT_MARGIN = 0.05;
    private static final double MIN_SCORE = 0.70;
    private static final double MIN_MARGIN = 0.02;
    private static final Pattern SYNTAX = Pattern.compile("[+\\-!(){}\\[\\]^\"~*?:\\\\/|&]|\\b(?:AND|OR|NOT)\\b");
    private static final Pattern TOKEN = Pattern.compile("\\S+");
    private static final Pattern LOWERCASE = Pattern.compile("[\\p{IsLatin}&&\\p{Ll}]{3,32}");

    private final DirectSpellChecker checker = new DirectSpellChecker();
    private SpellingDictionary cached;

    public QuerySpellChecker() {
        checker.setMinQueryLength(3);
        checker.setMinPrefix(0);
        checker.setMaxEdits(2);
        checker.setAccuracy(0.3f);
        // Every dictionary term occurs in the single MemoryIndex document.
        checker.setMaxQueryFrequency(1f);
    }

    public String suggest(String query, DirectoryReader source) throws IOException {
        if (query.length() > 256 || SYNTAX.matcher(query).find() || source.numDocs() == 0) return null;
        return suggest(query, () -> dictionary(source));
    }

    String suggest(String query, SpellingDictionary dictionary) throws IOException {
        if (dictionary == null || query.length() > 256 || SYNTAX.matcher(query).find()) return null;
        return suggest(query, () -> dictionary);
    }

    @FunctionalInterface
    private interface DictionarySource {
        SpellingDictionary get() throws IOException;
    }

    private String suggest(String query, DictionarySource source) throws IOException {
        List<MatchResult> tokens = TOKEN.matcher(query).results().toList();
        List<String> words = tokens.stream()
                .map(t -> VietnameseTextNormalizer.normalizeForSegmentation(t.group())).toList();
        if (words.stream().noneMatch(word -> LOWERCASE.matcher(word).matches())) return null;
        boolean folded = VietnameseTextNormalizer.removeAccents(query).equals(query);
        SpellingDictionary dictionary = source.get();
        Map<String, Long> counts = folded ? dictionary.folded() : dictionary.accented();
        String field = folded ? SpellingDictionary.FOLDED : SpellingDictionary.ACCENTED;
        List<String> context = words.stream().map(w -> w.toLowerCase(Locale.ROOT)).toList();
        StringBuilder result = new StringBuilder();
        int cursor = 0;
        try (IndexReader reader = dictionary.index().createSearcher().getIndexReader()) {
            for (int i = 0; i < words.size(); i++) {
                String word = words.get(i);
                if (!LOWERCASE.matcher(word).matches()) continue;
                boolean known = counts.containsKey(word);
                Term term = new Term(field, word);
                if (known && words.size() == 1) continue;
                String correction = words.size() == 1 ? bestMatch(term, reader, counts)
                        : contextualMatch(term, reader, dictionary, context, i, folded, known);
                if (correction != null) {
                    result.append(query, cursor, tokens.get(i).start()).append(correction);
                    cursor = tokens.get(i).end();
                }
            }
        }
        return result.isEmpty() ? null : result.append(query, cursor, query.length()).toString();
    }

    private String contextualMatch(Term term, IndexReader reader, SpellingDictionary dictionary,
                                   List<String> words, int position, boolean folded, boolean known) throws IOException {
        var counts = folded ? dictionary.folded() : dictionary.accented();
        var original = dictionary.context().evidence(words, position, term.text(), folded);
        if (known && (original.pairs() >= 3 || original.triples() > 0)) return null;

        String best = null;
        double first = 0, second = 0;
        for (var entry : candidates(term, reader, dictionary, folded).entrySet()) {
            String candidate = entry.getKey();
            int distance = entry.getValue();
            if (known && distance > 1) continue;
            var evidence = dictionary.context().evidence(words, position, candidate, folded);
            if (evidence.pairs() == 0) continue;
            // Known spellings require strong evidence, not just a popular alternative.
            if (known && evidence.pairs() < 8 * (1 + original.pairs())) continue;
            double similarity = 1.0 - (double) distance / Math.max(term.text().length(), candidate.length());
            double score = 1.2 * similarity + 0.015 * Math.log1p(counts.get(candidate))
                    + 0.10 * evidence.score();
            if (score > first) {
                second = first;
                first = score;
                best = candidate;
            } else {
                second = Math.max(second, score);
            }
        }
        // Ambiguous contextual matches must not be broken by a context-free frequency tie-break.
        if (best == null && !known) return bestMatch(term, reader, counts);
        return first >= MIN_CONTEXT_SCORE && first - second >= CONTEXT_MARGIN ? best : null;
    }

    private Map<String, Integer> candidates(Term term, IndexReader reader, SpellingDictionary dictionary,
                                            boolean folded) throws IOException {
        // In a mixed query, "học phii" should put phí in the candidate pool via phi.
        boolean mixed = !folded && VietnameseTextNormalizer.removeAccents(term.text()).equals(term.text());
        Term lookup = mixed ? new Term(SpellingDictionary.FOLDED, term.text()) : term;
        Map<String, Integer> distances = new HashMap<>();
        if (mixed) {
            for (String variant : dictionary.variants().getOrDefault(term.text(), List.of())) {
                if (!variant.equals(term.text())) distances.put(variant, 0);
            }
        }
        for (SuggestWord candidate : checker.suggestSimilar(lookup, CONTEXT_CANDIDATES, reader,
                SuggestMode.SUGGEST_ALWAYS)) {
            int distance = edits(term.text(), candidate);
            if (mixed) {
                for (String variant : dictionary.variants().get(candidate.string)) distances.put(variant, distance);
            } else {
                distances.put(candidate.string, distance);
            }
        }
        return distances;
    }

    private static int edits(String word, SuggestWord candidate) {
        // Lucene normalizes restricted Damerau-Levenshtein distance by the shorter length.
        return Math.round((1 - candidate.score) * Math.min(word.length(), candidate.string.length()));
    }

    private synchronized SpellingDictionary dictionary(DirectoryReader reader) throws IOException {
        if (cached != null && cached.version() == reader.getVersion()) return cached;
        SpellingDictionary next = SpellingDictionary.build(reader);
        // An older search may finish after a newer commit has already been cached.
        if (cached == null || next.version() > cached.version()) cached = next;
        return next;
    }

    private String bestMatch(Term term, IndexReader reader, Map<String, Long> counts) throws IOException {
        SuggestWord[] candidates = checker.suggestSimilar(term, MAX_CANDIDATES, reader);
        if (candidates.length == 0) return null;
        long maxFrequency = 0;
        for (SuggestWord candidate : candidates) {
            maxFrequency = Math.max(maxFrequency, counts.get(candidate.string));
        }
        String best = null;
        double first = 0, second = 0;
        for (SuggestWord candidate : candidates) {
            double similarity = 1.0 - (double) edits(term.text(), candidate)
                    / Math.max(term.text().length(), candidate.string.length());
            double frequency = Math.log1p(counts.get(candidate.string)) / Math.log1p(maxFrequency);
            double score = 0.8 * similarity + 0.2 * frequency;
            if (score > first) {
                second = first;
                first = score;
                best = candidate.string;
            } else {
                second = Math.max(second, score);
            }
        }
        return first >= MIN_SCORE && first - second >= MIN_MARGIN ? best : null;
    }
}
