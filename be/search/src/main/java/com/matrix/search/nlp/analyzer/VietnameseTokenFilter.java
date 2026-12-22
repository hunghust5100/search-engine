package com.matrix.search.nlp.analyzer;

import com.matrix.search.nlp.normalizer.VietnameseTextNormalizer;
import org.apache.lucene.analysis.TokenFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

/**
 * Custom Lucene {@link TokenFilter} that normalizes Vietnamese tokens (tone placement, dots,
 * hyphens) without stopword removal.
 *
 * <p>In {@link Mode#ACCENTED}, compound tokens are preserved sequentially as accented terms.
 * In {@link Mode#FOLDED}, tokens are stripped of accents and split on {@code _} into sequential
 * syllables with {@code positionIncrement = 1} so phrase queries match accurately.</p>
 */
public final class VietnameseTokenFilter extends TokenFilter {

    /**
     * Token emission strategy determined per Lucene field.
     */
    public enum Mode {
        ACCENTED,
        FOLDED
    }

    private final Mode mode;
    private final CharTermAttribute termAttr = addAttribute(CharTermAttribute.class);
    private final PositionIncrementAttribute posIncrAttr = addAttribute(PositionIncrementAttribute.class);

    private final Queue<String> pendingTokens = new ArrayDeque<>();
    private State savedState;

    /**
     * Create a filter wrapping an upstream {@link TokenStream} with the specified mode.
     */
    public VietnameseTokenFilter(TokenStream input, Mode mode) {
        super(input);
        this.mode = mode;
    }

    @Override
    public void reset() throws IOException {
        super.reset();
        pendingTokens.clear();
        savedState = null;
    }

    @Override
    public boolean incrementToken() throws IOException {
        if (!pendingTokens.isEmpty()) {
            restoreState(savedState);
            termAttr.setEmpty().append(pendingTokens.poll());
            posIncrAttr.setPositionIncrement(1);
            return true;
        }

        int skippedPositions = 0;
        while (input.incrementToken()) {
            int inputPosInc = posIncrAttr.getPositionIncrement();
            String current = termAttr.toString();
            List<String> expanded = expandToken(current);
            if (expanded.isEmpty()) {
                skippedPositions += inputPosInc;
                continue;
            }

            termAttr.setEmpty().append(expanded.getFirst());
            posIncrAttr.setPositionIncrement(inputPosInc + skippedPositions);
            if (expanded.size() > 1) {
                for (int i = 1; i < expanded.size(); i++) {
                    pendingTokens.add(expanded.get(i));
                }
                savedState = captureState();
            }
            return true;
        }
        return false;
    }

    private List<String> expandToken(String current) {
        List<String> normalized = VietnameseTextNormalizer.normalizeToken(current);
        if (normalized.isEmpty() || mode == Mode.ACCENTED) {
            return normalized;
        }

        List<String> syllables = new ArrayList<>();
        for (String token : normalized) {
            String unaccented = VietnameseTextNormalizer.removeAccents(token);
            if (unaccented.indexOf('_') >= 0) {
                for (String part : unaccented.split("_")) {
                    if (VietnameseTextNormalizer.isMeaningfulToken(part)) {
                        syllables.add(part);
                    }
                }
            } else if (VietnameseTextNormalizer.isMeaningfulToken(unaccented)) {
                syllables.add(unaccented);
            }
        }
        return syllables;
    }
}
