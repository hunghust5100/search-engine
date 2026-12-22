package com.matrix.search.nlp.service;

import com.matrix.search.nlp.normalizer.VietnameseTextNormalizer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import vn.pipeline.Annotation;
import vn.pipeline.VnCoreNLP;
import vn.pipeline.Word;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * VnCoreNLP-backed implementation of {@link VietnameseNlpService}.
 */
@Service
@RequiredArgsConstructor
public class VietnameseNlpServiceImpl implements VietnameseNlpService {

    private static final Pattern LINE_PATTERN = Pattern.compile("[^\\r\\n]+");

    private final VnCoreNLP vnCoreNLP;

    @Override
    public String normalize(String text) {
        return VietnameseTextNormalizer.normalizeForSegmentation(text);
    }

    @Override
    public String segment(String text) {
        List<SegmentedToken> tokens = segmentWithOffsets(text);
        if (tokens.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tokens.size(); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(tokens.get(i).term());
        }
        return sb.toString();
    }

    @Override
    public List<String> tokenize(String text) {
        List<SegmentedToken> segmented = segmentWithOffsets(text);
        if (segmented.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(segmented.size());
        for (SegmentedToken token : segmented) {
            String lower = token.term().toLowerCase(Locale.ROOT);
            result.addAll(VietnameseTextNormalizer.normalizeToken(lower));
        }
        return result;
    }

    @Override
    public String removeAccents(String text) {
        return VietnameseTextNormalizer.removeAccents(text);
    }

    /**
     * Segment text line-by-line with VnCoreNLP and compute character offsets relative to {@code rawText}.
     */
    public List<SegmentedToken> segmentWithOffsets(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return List.of();
        }

        List<SegmentedToken> tokens = new ArrayList<>();
        Matcher lineMatcher = LINE_PATTERN.matcher(rawText);

        while (lineMatcher.find()) {
            int lineStart = lineMatcher.start();
            String rawLine = lineMatcher.group();
            String cleanedLine = cleanForNlp(rawLine);
            if (cleanedLine.isBlank()) {
                continue;
            }

            List<Word> words = runVnCoreNlp(cleanedLine);
            int localCursor = 0;
            int lineLen = rawLine.length();

            for (Word word : words) {
                String form = word.getForm();
                if (form == null || form.isBlank() || !VietnameseTextNormalizer.isMeaningfulToken(form)) {
                    continue;
                }
                OffsetRange localRange = locateTokenOffsets(rawLine, form, localCursor, lineLen);
                localCursor = localRange.end();
                tokens.add(new SegmentedToken(
                        form,
                        lineStart + localRange.start(),
                        lineStart + localRange.end()));
            }
        }
        return tokens;
    }

    private List<Word> runVnCoreNlp(String text) {
        try {
            Annotation annotation = new Annotation(text);
            synchronized (vnCoreNLP) {
                vnCoreNLP.annotate(annotation);
            }
            return annotation.getWords() != null ? annotation.getWords() : List.of();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to annotate Vietnamese text with VnCoreNLP", e);
        }
    }

    private String cleanForNlp(String rawText) {
        return VietnameseTextNormalizer.normalizeForSegmentation(rawText);
    }

    private OffsetRange locateTokenOffsets(String rawText, String form, int cursor, int maxLen) {
        String[] parts = form.split("_");
        int start = -1;
        int end = cursor;
        int searchFrom = Math.min(cursor, maxLen);

        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            int found = findPartMatch(rawText, part, searchFrom);
            if (found >= 0) {
                if (start < 0) {
                    start = found;
                }
                end = found + part.length();
                searchFrom = end;
            }
        }

        if (start < 0 || end <= start || end > maxLen) {
            while (cursor < maxLen && Character.isWhitespace(rawText.charAt(cursor))) {
                cursor++;
            }
            int fallbackStart = Math.min(cursor, maxLen);
            int fallbackEnd = Math.min(fallbackStart + form.length(), maxLen);
            return new OffsetRange(fallbackStart, fallbackEnd);
        }
        return new OffsetRange(start, end);
    }

    private int findPartMatch(String haystack, String needle, int fromIndex) {
        int exact = indexOfIgnoreCase(haystack, needle, fromIndex);
        if (exact >= 0) {
            return exact;
        }
        // Fallback when VnCoreNLP changes tone placement (e.g. Thủy -> Thuỷ, Hòa -> Hoà)
        String unaccentedNeedle = removeAccents(needle).toLowerCase(Locale.ROOT);
        int needleLen = needle.length();
        int limit = haystack.length() - needleLen;
        for (int i = Math.max(0, fromIndex); i <= limit; i++) {
            String candidate = haystack.substring(i, i + needleLen);
            if (removeAccents(candidate).toLowerCase(Locale.ROOT).equals(unaccentedNeedle)) {
                return i;
            }
        }
        return -1;
    }

    private int indexOfIgnoreCase(String haystack, String needle, int fromIndex) {
        int needleLen = needle.length();
        int limit = haystack.length() - needleLen;
        for (int i = Math.max(0, fromIndex); i <= limit; i++) {
            if (haystack.regionMatches(true, i, needle, 0, needleLen)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Segmented token paired with its character offsets in the source text.
     */
    public record SegmentedToken(String term, int startOffset, int endOffset) {
    }

    private record OffsetRange(int start, int end) {
    }
}
