package com.matrix.search.spellcheck;

import com.matrix.search.common.LuceneFields;
import com.matrix.search.nlp.normalizer.VietnameseTextNormalizer;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.LeafReader;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.index.memory.MemoryIndex;
import org.apache.lucene.util.Bits;
import org.apache.lucene.util.BytesRef;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Snapshot independent of the search reader, which closes after each search. */
record SpellingDictionary(long version, MemoryIndex index, Map<String, Long> accented, Map<String, Long> folded,
                          Map<String, List<String>> variants, ContextModel context) {
    static final String ACCENTED = "accented";
    static final String FOLDED = "folded";
    private static final Pattern WORD = Pattern.compile("[\\p{IsLatin}]{1,32}");

    static SpellingDictionary build(DirectoryReader reader) throws IOException {
        Map<String, Long> accented = new HashMap<>();
        Map<String, Long> folded = new HashMap<>();
        for (var leaf : reader.leaves()) {
            for (String field : new String[]{LuceneFields.TITLE, LuceneFields.DESCRIPTION, LuceneFields.CONTENT}) {
                collect(leaf.reader(), field, accented);
            }
        }
        Map<String, List<String>> variants = new HashMap<>();
        accented.forEach((word, count) -> {
            String plain = VietnameseTextNormalizer.removeAccents(word);
            folded.merge(plain, count, Long::sum);
            variants.computeIfAbsent(plain, ignored -> new ArrayList<>()).add(word);
        });

        // Store each distinct spelling once. Real occurrence counts live in the maps above.
        MemoryIndex index = new MemoryIndex();
        index.addField(ACCENTED, index.keywordTokenStream(accented.keySet()));
        index.addField(FOLDED, index.keywordTokenStream(folded.keySet()));
        index.freeze();
        return new SpellingDictionary(reader.getVersion(), index, accented, folded, variants, ContextModel.build(reader));
    }

    private static void collect(LeafReader reader, String field, Map<String, Long> counts) throws IOException {
        var terms = reader.terms(field);
        if (terms == null) return;
        TermsEnum iterator = terms.iterator();
        Bits live = reader.getLiveDocs();
        PostingsEnum postings = null;
        for (BytesRef term = iterator.next(); term != null; term = iterator.next()) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("Spelling term scan interrupted");
            }
            long frequency = iterator.totalTermFreq();
            if (live != null) {
                // Updated documents can leave deleted postings behind until the next merge.
                frequency = 0;
                postings = iterator.postings(postings, PostingsEnum.FREQS);
                for (int id = postings.nextDoc(); id != PostingsEnum.NO_MORE_DOCS; id = postings.nextDoc()) {
                    if (live.get(id)) frequency += postings.freq();
                }
            }
            if (frequency == 0) continue;
            for (String part : term.utf8ToString().split("_")) {
                if (WORD.matcher(part).matches()) {
                    counts.merge(VietnameseTextNormalizer.normalizeTonePlacement(part), frequency, Long::sum);
                }
            }
        }
    }
}
