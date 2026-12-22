package com.matrix.search.spellcheck;

import com.matrix.search.nlp.normalizer.VietnameseTextNormalizer;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.spell.DirectSpellChecker;
import org.apache.lucene.search.spell.SuggestWord;

import java.io.IOException;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Stateless word corrections over a cached dictionary for one search directory. */
public final class QuerySpellChecker {
    private static final int MAX_CANDIDATES = 5;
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
    }

    public String suggest(String query, DirectoryReader source) throws IOException {
        if (query.length() > 256 || SYNTAX.matcher(query).find() || source.numDocs() == 0) return null;
        boolean folded = VietnameseTextNormalizer.removeAccents(query).equals(query);
        SpellingDictionary dictionary = dictionary(source);
        Map<String, Long> counts = folded ? dictionary.folded() : dictionary.accented();
        String field = folded ? SpellingDictionary.FOLDED : SpellingDictionary.ACCENTED;
        Matcher tokens = TOKEN.matcher(query);
        StringBuilder result = new StringBuilder();
        try (IndexReader reader = dictionary.index().createSearcher().getIndexReader()) {
            while (tokens.find()) {
                String word = VietnameseTextNormalizer.normalizeForSegmentation(tokens.group());
                // Preserve capitalization (names and acronyms), IDs, numbers and punctuation.
                if (!LOWERCASE.matcher(word).matches() || counts.containsKey(word)) continue;
                String correction = bestMatch(new Term(field, word), reader, counts);
                if (correction != null) tokens.appendReplacement(result, Matcher.quoteReplacement(correction));
            }
        }
        return result.isEmpty() ? null : tokens.appendTail(result).toString();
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
            // Lucene's default distance is restricted Damerau-Levenshtein (adjacent
            // transpositions cost one). Rescale from shorter to longer word length.
            int a = term.text().length(), b = candidate.string.length();
            int edits = Math.round((1 - candidate.score) * Math.min(a, b));
            double similarity = 1.0 - (double) edits / Math.max(a, b);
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
