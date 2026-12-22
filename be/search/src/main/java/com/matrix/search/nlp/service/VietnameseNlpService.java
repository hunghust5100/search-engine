package com.matrix.search.nlp.service;

import java.util.List;

/**
 * Contract for Vietnamese text normalization, word segmentation, and accent removal.
 */
public interface VietnameseNlpService {

    /**
     * Normalize Vietnamese text (Unicode NFC, invisible/control chars, dashes, tone placement).
     */
    String normalize(String text);

    /**
     * Segment Vietnamese words using underscore joining (e.g. "Đại_học Bách_khoa").
     */
    String segment(String text);

    /**
     * Segment text, lowercase, normalize dots/hyphens/tone placement, and remove punctuation.
     * Stopwords are intentionally preserved.
     */
    List<String> tokenize(String text);

    /**
     * Remove Vietnamese diacritics/accents (including converting 'đ'/'Đ' to 'd'/'D').
     */
    String removeAccents(String text);
}
