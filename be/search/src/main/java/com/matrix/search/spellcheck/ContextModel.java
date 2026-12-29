package com.matrix.search.spellcheck;

import com.matrix.search.common.LuceneFields;
import com.matrix.search.nlp.normalizer.VietnameseTextNormalizer;
import org.apache.lucene.index.DirectoryReader;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Counts contiguous syllables within individual fields. Published with the spelling snapshot. */
final class ContextModel {
    private static final Set<String> FIELDS = Set.of(
            LuceneFields.TITLE, LuceneFields.DESCRIPTION, LuceneFields.CONTENT_LEAD);
    private static final Set<String> LEGACY_CONTENT = Set.of(LuceneFields.CONTENT);
    private static final Pattern TOKEN = Pattern.compile("[\\p{IsLatin}]+|[^\\s\\p{IsLatin}]");
    private record Word(String text, String plain) {
        Word(String text) {
            this(text, VietnameseTextNormalizer.removeAccents(text));
        }
    }
    private record Gram(String first, String second, String third) {}

    private final Map<Gram, Integer> accented = new HashMap<>();
    private final Map<Gram, Integer> folded = new HashMap<>();

    static ContextModel build(DirectoryReader reader) throws IOException {
        ContextModel model = new ContextModel();
        Map<String, Word> spellings = new HashMap<>();
        for (var leaf : reader.leaves()) {
            var live = leaf.reader().getLiveDocs();
            var fields = leaf.reader().storedFields();
            for (int id = 0; id < leaf.reader().maxDoc(); id++) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("Spelling context scan interrupted");
                }
                if (live != null && !live.get(id)) continue;
                var doc = fields.document(id, FIELDS);
                model.collect(doc.get(LuceneFields.TITLE), 3, spellings);
                model.collect(doc.get(LuceneFields.DESCRIPTION), 1, spellings);
                String lead = doc.get(LuceneFields.CONTENT_LEAD);
                if (lead == null) {
                    // Commits made before the lead was stored remain readable.
                    lead = LuceneFields.contentLead(fields.document(id, LEGACY_CONTENT).get(LuceneFields.CONTENT));
                }
                model.collect(lead, 1, spellings);
            }
        }
        return model;
    }

    private void collect(String text, int weight, Map<String, Word> spellings) {
        if (text == null || text.isBlank()) return;
        String normalized = VietnameseTextNormalizer.normalizeForSegmentation(text.toLowerCase(Locale.ROOT));
        var tokens = TOKEN.matcher(normalized);
        Word before = null, previous = null;
        while (tokens.find()) {
            String word = tokens.group();
            if (Character.UnicodeScript.of(word.codePointAt(0)) != Character.UnicodeScript.LATIN || word.length() > 32) {
                before = previous = null;
                continue;
            }
            Word current = spellings.computeIfAbsent(word, Word::new);
            if (previous != null) {
                accented.merge(new Gram(previous.text, current.text, null), weight, Integer::sum);
                folded.merge(new Gram(previous.plain, current.plain, null), weight, Integer::sum);
                if (before != null) {
                    accented.merge(new Gram(before.text, previous.text, current.text), weight, Integer::sum);
                    folded.merge(new Gram(before.plain, previous.plain, current.plain), weight, Integer::sum);
                }
            }
            before = previous;
            previous = current;
        }
    }

    record Evidence(int pairs, int triples) {
        double score() {
            return Math.log1p(pairs) + 2 * Math.log1p(triples);
        }
    }

    Evidence evidence(List<String> words, int i, String candidate, boolean plain) {
        Map<Gram, Integer> counts = plain ? folded : accented;
        String left = i > 0 ? words.get(i - 1) : null;
        String right = i + 1 < words.size() ? words.get(i + 1) : null;
        int pairs = counts.getOrDefault(new Gram(left, candidate, null), 0)
                + counts.getOrDefault(new Gram(candidate, right, null), 0);
        int triples = 0;
        if (i >= 2) triples += counts.getOrDefault(new Gram(words.get(i - 2), left, candidate), 0);
        if (left != null && right != null) triples += counts.getOrDefault(new Gram(left, candidate, right), 0);
        if (i + 2 < words.size()) triples += counts.getOrDefault(new Gram(candidate, right, words.get(i + 2)), 0);
        return new Evidence(pairs, triples);
    }
}
