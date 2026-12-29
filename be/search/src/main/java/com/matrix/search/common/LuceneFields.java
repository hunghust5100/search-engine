package com.matrix.search.common;

/**
 * Shared Apache Lucene document field names used by both indexer and search modules.
 */
public final class LuceneFields {

    public static final String ID = "id";
    public static final String URL = "url";
    public static final String SUBDOMAIN = "subdomain";
    public static final String TITLE = "title";
    public static final String DESCRIPTION = "description";
    public static final String CONTENT = "content";
    public static final String CONTENT_LEAD = "content_lead";
    public static final int CONTENT_LEAD_LENGTH = 512;
    public static final String TITLE_FOLDED = "title_folded";
    public static final String DESCRIPTION_FOLDED = "description_folded";
    public static final String CONTENT_FOLDED = "content_folded";
    public static final String CRAWLED_AT = "crawledAt";

    private LuceneFields() {
    }

    public static String contentLead(String content) {
        if (content == null || content.length() <= CONTENT_LEAD_LENGTH) {
            return content;
        }
        int end = content.lastIndexOf(' ', CONTENT_LEAD_LENGTH);
        if (end <= 0) {
            end = CONTENT_LEAD_LENGTH;
            if (Character.isHighSurrogate(content.charAt(end - 1)) && Character.isLowSurrogate(content.charAt(end))) {
                end--;
            }
        }
        return content.substring(0, end);
    }

    /**
     * Return {@code true} if the given field stores unaccented, syllable-split tokens.
     */
    public static boolean isFoldedField(String fieldName) {
        return TITLE_FOLDED.equals(fieldName)
                || DESCRIPTION_FOLDED.equals(fieldName)
                || CONTENT_FOLDED.equals(fieldName);
    }
}
