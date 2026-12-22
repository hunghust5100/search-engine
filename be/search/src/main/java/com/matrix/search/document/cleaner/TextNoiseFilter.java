package com.matrix.search.document.cleaner;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Text-level normalizer, CMS boilerplate/noise stripper, and searchability quality filter.
 * Designed from patterns observed across crawled {@code *.hust.edu.vn} pages so both
 * live HTML cleaning and already-extracted text benefit from the same rules.
 */
public final class TextNoiseFilter {

    private static final int MIN_CONTENT_LENGTH = 10;
    private static final int MIN_WORD_COUNT = 2;
    private static final int SHORT_ERROR_MAX_LENGTH = 350;

    private static final Set<String> LOADING_TEXT = Set.of(
            "loading", "loading...", "loading…",
            "đang tải ứng dụng", "đang tải ứng dụng...", "đang tải ứng dụng…"
    );

    // Whitespace normalization
    private static final Pattern SPECIAL_SPACES = Pattern.compile("[\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+");
    private static final Pattern INVISIBLE_CHARS = Pattern.compile("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF\\u00AD\\uFE0E\\uFE0F]");
    private static final Pattern EMOJI_AND_PICTOGRAPHS = Pattern.compile(
            "[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{2300}-\\x{23FF}]+");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern WORD_TOKEN = Pattern.compile("[\\p{L}\\p{N}]+");

    // NukeViet CMS boilerplate (hust.edu.vn, svbk, iet, act, sme, smse, scls, ...)
    private static final Pattern NUKEVIET_SESSION_TIMEOUT = Pattern.compile(
            "Bạn đã không sử dụng Site,?\\s*Bấm vào đây để duy trì trạng thái đăng nhập\\.\\s*Thời gian chờ:\\s*\\d+\\s*giây",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern NUKEVIET_SHARE_FRIEND = Pattern.compile(
            "Giới thiệu bài viết cho bạn bè\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern NUKEVIET_COMMENTS_PROMPT = Pattern.compile(
            "Ý kiến bạn đọc\\s+Bạn cần đăng nhập với tư cách là Thành viên chính thức để có thể bình luận\\.?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern NUKEVIET_MICRODATA_BLOCK = Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:[+-]\\d{2}:\\d{2}|Z)"
                    + "\\s+\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:[+-]\\d{2}:\\d{2}|Z)"
                    + "\\s+https?://\\S+"
                    + "\\s+(?:https?://\\S+|/\\S+)"
                    + "(?:\\s+[^\\n]{0,120}?\\s+https?://\\S+\\.(?:png|jpg|jpeg|gif|webp|svg)(?:\\?\\S*)?)?"
                    + "(?:\\s+(?:Thứ\\s+(?:hai|ba|tư|năm|sáu|bảy)|Chủ\\s+nhật)\\s*-\\s*\\d{2}/\\d{2}/\\d{4}\\s+\\d{2}:\\d{2})?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern NUKEVIET_RELATED_TAIL = Pattern.compile(
            "\\s+(?:Những tin mới hơn|Những tin cũ hơn|Các tin khác|Tin liên quan)\\s+.*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern NUKEVIET_TWEET_TAIL = Pattern.compile(
            "\\s+Tweet(?:\\s+(?:Những tin mới hơn|Những tin cũ hơn|Các tin khác|Tin liên quan).*)?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern NUKEVIET_TWEET_INLINE = Pattern.compile(
            "\\s+Tweet(?=\\s+(?:Ý kiến bạn đọc|Bạn đã không sử dụng Site|Giới thiệu bài viết cho bạn bè|$))",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern HUST_HIGHLIGHT_STATS_FOOTER = Pattern.compile(
            "\\s*NHỮNG CON SỐ NỔI BẬT\\s+THÀNH LẬP NĂM\\s+1956\\s+ĐÀO TẠO\\s*>?\\s*[\\d.,]+\\s+sinh viên chính quy.*?trao đổi quốc tế\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern VIEW_AND_REPLY_COUNTERS = Pattern.compile(
            "(?:Đã xem|Lượt xem|Số lượt xem|Phản hồi)\\s*:\\s*\\d+",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    // Drupal library.hust.edu.vn boilerplate
    private static final Pattern LIBRARY_HEADER_VI = Pattern.compile(
            "^Video hướng dẫn sử dụng thư viện:\\s*https?://\\S+\\s*(?:Module đếm lượt\\s+Tài nguyên số Đại học Bách [Kk]hoa Hà Nội\\s*)?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern LIBRARY_HEADER_EN = Pattern.compile(
            "^Video hướng dẫn sử dụng thư viện:\\s*https?://\\S+\\s*(?:Module Counter\\s+Digital resources Hanoi University of Science and Technology\\s*)?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern LIBRARY_FOOTER_VI = Pattern.compile(
            "(?:Ngôn ngữ\\s+Tiếng Việt\\s+)?Trung tâm Tri thức số\\s*-\\s*Đại học Bách khoa Hà Nội\\s+Số\\s+1\\s+Đại Cồ Việt.*?Sitemap\\s+Mạng xã hội\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern LIBRARY_FOOTER_EN = Pattern.compile(
            "(?:Language\\s+English\\s+)?Digital Knowledge Center\\s*-\\s*Hanoi University of Science and Technology\\s+No\\.\\s*1\\s+Dai Co Viet.*?Sitemap\\s+Social(?:\\s+Media)?\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern LIBRARY_PAGINATION = Pattern.compile(
            "\\bTrang\\s+(?:\\d+\\s+)+sau\\s*›\\s*cuối\\s*»\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    // Generic CMS / accessibility / UI chrome
    private static final Pattern LEADING_SKIP_LINK = Pattern.compile(
            "^(?:Skip to (?:main\\s+)?content|Bỏ qua tới nội dung chính)\\s+",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern LEADING_PREVIEW_BADGE = Pattern.compile(
            "^(?:Preview\\s+)+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern REPEATED_MENU_WORDS = Pattern.compile(
            "\\b(?:Menu\\s+){2,}Menu\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern REPEATED_PREV_NEXT = Pattern.compile(
            "\\b(?:Previous\\s+Next\\s*){2,}|\\bPrevious\\s+Next\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TRAILING_COPYRIGHT = Pattern.compile(
            "\\s*(?:©\\s*\\d{4}[^.]{0,100}\\.?|Bản quyền thuộc về[^.]{0,120}\\.?)\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    // Embedded asset URLs / theme image paths
    private static final Pattern ASSET_IMAGE_URL = Pattern.compile(
            "https?://\\S+\\.(?:png|jpg|jpeg|gif|webp|svg|ico)(?:\\?\\S*)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RELATIVE_THEME_IMAGE = Pattern.compile(
            "(?:^|\\s)/themes/\\S+\\.(?:png|jpg|jpeg|gif|webp|svg|ico)(?:\\?\\S*)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NO_IMAGE_FILE = Pattern.compile(
            "\\bno_image\\.(?:gif|png|jpg|jpeg|webp)\\b",
            Pattern.CASE_INSENSITIVE);

    // NukeViet meta description synthetic format: "Title - [Detail|Viewcat] - Category - https://..."
    private static final Pattern NUKEVIET_SYNTHETIC_DESC = Pattern.compile(
            "^.+?\\s+-\\s+https?://\\S+$",
            Pattern.CASE_INSENSITIVE);

    // Low-value / placeholder / error page patterns (checked when text is short)
    private static final Pattern PLACEHOLDER_OR_ERROR_SHORT = Pattern.compile(
            "(?:trang thông tin này chưa kích hoạt"
                    + "|content is being updated\\.?\\s*(?:please check back later\\.?)?"
                    + "|please check back later"
                    + "|website đang (?:được )?bảo trì"
                    + "|hệ thống đang (?:được )?bảo trì"
                    + "|under construction"
                    + "|404\\s*not\\s*found"
                    + "|page\\s*not\\s*found"
                    + "|không tìm thấy trang"
                    + "|access\\s*denied"
                    + "|403\\s*forbidden"
                    + "|500\\s*internal\\s*server\\s*error"
                    + "|thành viên đăng nhập\\s+đăng ký\\s*khôi phục mật khẩu"
                    + "|^danh sách album$"
                    + "|^đang cập nhật(?: nội dung)?(?:\\.+|…)?$"
                    + "|thông tin(?:\\s+\\S+){0,4}\\s+đang được cập nhật\\.?)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    // research.hust.edu.vn empty section headings (e.g. lab pages with no body yet)
    private static final Pattern RESEARCH_SKELETON_HEADINGS = Pattern.compile(
            "(?:TIN TỨC NỔI BẬT"
                    + "|ĐỀ TÀI/DỰ ÁN NGHIÊN CỨU"
                    + "|SỞ HỮU TRÍ TUỆ"
                    + "|SẢN PHẨM KHOA HỌC CÔNG NGHỆ"
                    + "|GIẢI THƯỞNG NỔI BẬT"
                    + "|ĐƠN VỊ ĐỒNG HÀNH VÀ LIÊN KẾT"
                    + "|CÁC PHÒNG NGHIÊN CỨU"
                    + "|Preview)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private TextNoiseFilter() {
    }

    /**
     * Normalize Unicode (NFD -> NFC), strip invisible/zero-width characters and emojis,
     * and collapse all whitespace runs into a single ASCII space.
     */
    public static String normalizeText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFC);
        normalized = SPECIAL_SPACES.matcher(normalized).replaceAll(" ");
        normalized = INVISIBLE_CHARS.matcher(normalized).replaceAll("");
        normalized = EMOJI_AND_PICTOGRAPHS.matcher(normalized).replaceAll(" ");
        return WHITESPACE.matcher(normalized).replaceAll(" ").trim();
    }

    /**
     * Normalize and clean a document title.
     */
    public static String cleanTitle(String rawTitle) {
        return normalizeText(rawTitle);
    }

    /**
     * Normalize and filter a meta description.
     * Returns an empty string if the description is CMS boilerplate so callers can
     * fall back to the beginning of the cleaned body text.
     */
    public static String cleanDescription(String rawDescription, String title) {
        String desc = normalizeText(rawDescription);
        if (desc.isEmpty()) {
            return "";
        }
        if (NUKEVIET_SYNTHETIC_DESC.matcher(desc).matches()) {
            return "";
        }
        if (NUKEVIET_SESSION_TIMEOUT.matcher(desc).find()
                || LIBRARY_HEADER_VI.matcher(desc).find()
                || LIBRARY_HEADER_EN.matcher(desc).find()) {
            return "";
        }
        if (desc.length() <= SHORT_ERROR_MAX_LENGTH && PLACEHOLDER_OR_ERROR_SHORT.matcher(desc).find()) {
            return "";
        }
        if (title != null && !title.isBlank() && desc.equalsIgnoreCase(title.trim())) {
            return "";
        }
        return desc;
    }

    /**
     * Clean extracted body text by normalizing Unicode/characters and stripping
     * recurring CMS boilerplate, microdata leaks, session banners, share/comment
     * widgets, related-news link dumps, and embedded asset paths.
     */
    public static String stripNoise(String rawText) {
        String text = normalizeText(rawText);
        if (text.isEmpty()) {
            return "";
        }

        // 1. NukeViet microdata & embedded asset paths
        text = NUKEVIET_MICRODATA_BLOCK.matcher(text).replaceAll(" ");
        text = RELATIVE_THEME_IMAGE.matcher(text).replaceAll(" ");
        text = ASSET_IMAGE_URL.matcher(text).replaceAll(" ");
        text = NO_IMAGE_FILE.matcher(text).replaceAll(" ");

        // 2. Recurring headers, skip links, badges
        text = LEADING_SKIP_LINK.matcher(text).replaceFirst("");
        text = LIBRARY_HEADER_VI.matcher(text).replaceFirst("");
        text = LIBRARY_HEADER_EN.matcher(text).replaceFirst("");
        text = LEADING_PREVIEW_BADGE.matcher(text).replaceFirst("");

        // 3. Trailing CMS boilerplate (loop once in order from outermost to innermost)
        text = normalizeSpaces(text);
        text = NUKEVIET_SHARE_FRIEND.matcher(text).replaceFirst("");
        text = normalizeSpaces(text);
        text = NUKEVIET_SESSION_TIMEOUT.matcher(text).replaceAll(" ");
        text = normalizeSpaces(text);
        text = NUKEVIET_SHARE_FRIEND.matcher(text).replaceFirst("");
        text = normalizeSpaces(text);
        text = NUKEVIET_RELATED_TAIL.matcher(text).replaceFirst("");
        text = normalizeSpaces(text);
        text = NUKEVIET_COMMENTS_PROMPT.matcher(text).replaceAll(" ");
        text = NUKEVIET_TWEET_INLINE.matcher(text).replaceAll(" ");
        text = normalizeSpaces(text);
        text = NUKEVIET_TWEET_TAIL.matcher(text).replaceFirst("");
        text = normalizeSpaces(text);
        text = HUST_HIGHLIGHT_STATS_FOOTER.matcher(text).replaceFirst("");

        // 4. Library footer & pagination
        text = normalizeSpaces(text);
        text = LIBRARY_FOOTER_VI.matcher(text).replaceFirst("");
        text = LIBRARY_FOOTER_EN.matcher(text).replaceFirst("");
        text = normalizeSpaces(text);
        text = LIBRARY_PAGINATION.matcher(text).replaceFirst("");

        // 5. Inline UI chrome & counters
        text = VIEW_AND_REPLY_COUNTERS.matcher(text).replaceAll(" ");
        text = REPEATED_MENU_WORDS.matcher(text).replaceAll(" ");
        text = REPEATED_PREV_NEXT.matcher(text).replaceAll(" ");
        text = normalizeSpaces(text);
        text = TRAILING_COPYRIGHT.matcher(text).replaceFirst("");

        return normalizeSpaces(text);
    }

    /**
     * Evaluate whether a cleaned document contains enough meaningful text to be worth storing and indexing.
     */
    public static boolean isSearchable(CleanedDocumentData cleaned) {
        if (cleaned == null) {
            return false;
        }
        String text = normalizeText(cleaned.cleanContent());
        if (text.isEmpty()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        if (LOADING_TEXT.contains(lower)) {
            return false;
        }
        String title = normalizeText(cleaned.title());
        if (title.equalsIgnoreCase("Account Suspended")
                && lower.startsWith("account suspended please contact your hosting provider")) {
            return false;
        }
        if (isPlaceholderOrError(text)) {
            return false;
        }
        if (isResearchSkeleton(text)) {
            return false;
        }
        // Tiny fragments with no meaningful phrase are dropped
        if (text.length() < MIN_CONTENT_LENGTH || countWords(text) < MIN_WORD_COUNT) {
            return false;
        }
        // Pages whose body only repeats a short title/year label without prose
        return !(!title.isEmpty() && text.equalsIgnoreCase(title));
    }

    /**
     * Check specifically whether text matches a short error, unactivated site,
     * login-only screen, or "content is being updated" placeholder.
     */
    public static boolean isPlaceholderOrError(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        String stripped = normalizeText(text);
        if (stripped.length() > SHORT_ERROR_MAX_LENGTH) {
            return false;
        }
        return PLACEHOLDER_OR_ERROR_SHORT.matcher(stripped).find();
    }

    /**
     * Check whether text consists solely of empty {@code research.hust.edu.vn} section headings.
     */
    public static boolean isResearchSkeleton(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        Matcher matcher = RESEARCH_SKELETON_HEADINGS.matcher(text);
        if (!matcher.find()) {
            return false;
        }
        String remainder = normalizeSpaces(matcher.reset().replaceAll(" "));
        return remainder.length() < 25;
    }

    /**
     * Truncate text without cutting inside a word when possible.
     */
    public static String truncateAtWordBoundary(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text == null ? "" : text;
        }
        int lastSpace = text.lastIndexOf(' ', maxLength);
        if (lastSpace >= maxLength / 2) {
            return text.substring(0, lastSpace).trim();
        }
        return text.substring(0, maxLength).trim();
    }

    /**
     * Count alphanumeric word tokens in text.
     */
    public static int countWords(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int count = 0;
        Matcher matcher = WORD_TOKEN.matcher(text);
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static String normalizeSpaces(String text) {
        return WHITESPACE.matcher(text).replaceAll(" ").trim();
    }
}
