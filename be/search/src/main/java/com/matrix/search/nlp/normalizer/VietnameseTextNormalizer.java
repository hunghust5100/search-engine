package com.matrix.search.nlp.normalizer;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure utility for Vietnamese text normalization before segmentation and token indexing.
 *
 * <p>Handles Unicode NFC normalization, invisible/control character cleanup, Unicode dash
 * unification, Vietnamese tone placement unification (old to new style for open {@code oa},
 * {@code oe}, {@code uy} syllables), and dot ({@code .}) / hyphen ({@code -}) rules.</p>
 */
public final class VietnameseTextNormalizer {

    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern INVISIBLE_CHARS = Pattern.compile("[\\u200B-\\u200D\\uFEFF\\u00AD]");
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cntrl}&&[^\\r\\n\\t]]");
    private static final Pattern UNICODE_DASHES = Pattern.compile("[\\u2010-\\u2015\\u2212]");
    private static final Pattern COMPOUND_PLACE_HYPHEN = Pattern.compile("(?<=\\p{Ll})-(?=\\p{Lu})");

    // Open syllables oa, oe, uy (not followed by another letter, so closed syllables like toán/hoàn/thuận are untouched)
    private static final Pattern OLD_TONE_SYLLABLE = Pattern.compile(
            "([òóỏõọÒÓỎÕỌ])([aAeE])(?!\\p{L})|([ùúủũụÙÚỦŨỤ])([yY])(?!\\p{L})");

    private static final Pattern DECIMAL_OR_VERSION = Pattern.compile("^\\d+(?:\\.\\d+)+$");
    private static final Pattern SINGLE_LETTER_ACRONYM = Pattern.compile("^\\p{L}(?:\\.\\p{L})+$");
    private static final Pattern DOMAIN_NAME = Pattern.compile(
            "^[a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.(?:vn|com|edu|org|net|gov|io|info|ac)$");
    private static final Pattern LETTER_DOT_ABBR = Pattern.compile("^\\p{L}+(?:\\.\\p{L}+)+$");
    private static final Pattern NUMERIC_RANGE = Pattern.compile("^\\d+-\\d+$");

    private VietnameseTextNormalizer() {
    }

    /**
     * Normalize raw Vietnamese text before passing it to VnCoreNLP word segmentation.
     */
    public static String normalizeForSegmentation(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFC);
        normalized = INVISIBLE_CHARS.matcher(normalized).replaceAll("");
        normalized = CONTROL_CHARS.matcher(normalized).replaceAll(" ");
        normalized = UNICODE_DASHES.matcher(normalized).replaceAll("-");
        normalized = normalizeTonePlacement(normalized);
        normalized = COMPOUND_PLACE_HYPHEN.matcher(normalized).replaceAll(" - ");
        return normalized;
    }

    /**
     * Normalize a segmented (typically lowercased) token, handling tone placement,
     * dots ({@code .}), and hyphens ({@code -}).
     *
     * @return zero, one, or multiple normalized meaningful tokens
     */
    public static List<String> normalizeToken(String rawLowerToken) {
        if (rawLowerToken == null) {
            return List.of();
        }
        String token = trimDotsAndHyphens(rawLowerToken.trim());
        if (token.isEmpty() || !isMeaningfulToken(token)) {
            return List.of();
        }

        if (token.indexOf('_') >= 0 && token.indexOf('-') >= 0) {
            String[] parts = token.split("-");
            List<String> result = new ArrayList<>(parts.length);
            for (String part : parts) {
                result.addAll(normalizeToken(part));
            }
            return result;
        }

        token = normalizeTonePlacement(token);

        if (token.indexOf('.') >= 0) {
            if (DECIMAL_OR_VERSION.matcher(token).matches()) {
                return List.of(token);
            }
            if (SINGLE_LETTER_ACRONYM.matcher(token).matches()) {
                String collapsed = token.replace(".", "");
                return isMeaningfulToken(collapsed) ? List.of(collapsed) : List.of();
            }
            String lowerForDomain = token.toLowerCase(Locale.ROOT);
            if (DOMAIN_NAME.matcher(lowerForDomain).matches()) {
                return List.of(token);
            }
            if (LETTER_DOT_ABBR.matcher(token).matches()) {
                String[] parts = token.split("\\.");
                List<String> result = new ArrayList<>(parts.length);
                for (String part : parts) {
                    if (isMeaningfulToken(part)) {
                        result.add(part);
                    }
                }
                return result;
            }
            token = token.replace(".", "");
        }

        if (token.indexOf('-') >= 0) {
            if (NUMERIC_RANGE.matcher(token).matches()) {
                String[] parts = token.split("-");
                List<String> result = new ArrayList<>(parts.length);
                for (String part : parts) {
                    if (isMeaningfulToken(part)) {
                        result.add(part);
                    }
                }
                return result;
            }
            token = token.replace("-", "");
        }

        token = trimDotsAndHyphens(token);
        return isMeaningfulToken(token) ? List.of(token) : List.of();
    }

    /**
     * Unify Vietnamese tone mark placement from old style to new style for open
     * {@code oa}, {@code oe}, and {@code uy} syllables while preserving letter case.
     */
    public static String normalizeTonePlacement(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        Matcher matcher = OLD_TONE_SYLLABLE.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text.length());
        do {
            char first;
            char second;
            if (matcher.group(1) != null) {
                first = matcher.group(1).charAt(0);
                second = matcher.group(2).charAt(0);
            } else {
                first = matcher.group(3).charAt(0);
                second = matcher.group(4).charAt(0);
            }
            String replacement = shiftToneToSecondVowel(first, second);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        } while (matcher.find());
        matcher.appendTail(sb);
        return sb.toString();
    }

    /**
     * Remove Vietnamese diacritics/accents and convert {@code đ}/{@code Đ} to {@code d}/{@code D}.
     */
    public static String removeAccents(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String decomposed = Normalizer.normalize(text, Normalizer.Form.NFD);
        String withoutMarks = COMBINING_MARKS.matcher(decomposed).replaceAll("");
        return withoutMarks.replace('đ', 'd').replace('Đ', 'D');
    }

    /**
     * Check whether a token contains at least one letter or digit.
     */
    public static boolean isMeaningfulToken(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            if (Character.isLetterOrDigit(token.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static String shiftToneToSecondVowel(char first, char second) {
        char baseFirst = switch (first) {
            case 'ò', 'ó', 'ỏ', 'õ', 'ọ' -> 'o';
            case 'Ò', 'Ó', 'Ỏ', 'Õ', 'Ọ' -> 'O';
            case 'ù', 'ú', 'ủ', 'ũ', 'ụ' -> 'u';
            case 'Ù', 'Ú', 'Ủ', 'Ũ', 'Ụ' -> 'U';
            default -> first;
        };
        int toneIndex = switch (first) {
            case 'ò', 'Ò', 'ù', 'Ù' -> 0; // huyền
            case 'ó', 'Ó', 'ú', 'Ú' -> 1; // sắc
            case 'ỏ', 'Ỏ', 'ủ', 'Ủ' -> 2; // hỏi
            case 'õ', 'Õ', 'ũ', 'Ũ' -> 3; // ngã
            case 'ọ', 'Ọ', 'ụ', 'Ụ' -> 4; // nặng
            default -> -1;
        };
        char tonedSecond = switch (second) {
            case 'a' -> "àáảãạ".charAt(toneIndex);
            case 'A' -> "ÀÁẢÃẠ".charAt(toneIndex);
            case 'e' -> "èéẻẽẹ".charAt(toneIndex);
            case 'E' -> "ÈÉẺẼẸ".charAt(toneIndex);
            case 'y' -> "ỳýỷỹỵ".charAt(toneIndex);
            case 'Y' -> "ỲÝỶỸỴ".charAt(toneIndex);
            default -> second;
        };
        return new String(new char[]{baseFirst, tonedSecond});
    }

    private static String trimDotsAndHyphens(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isTrimChar(s.charAt(start))) {
            start++;
        }
        while (end > start && isTrimChar(s.charAt(end - 1))) {
            end--;
        }
        return (start == 0 && end == s.length()) ? s : s.substring(start, end);
    }

    private static boolean isTrimChar(char c) {
        return c == '.' || c == '-' || Character.isWhitespace(c);
    }
}
