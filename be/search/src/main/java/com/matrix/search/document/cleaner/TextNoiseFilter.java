package com.matrix.search.document.cleaner;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bộ chuẩn hóa văn bản, xóa nhiễu/boilerplate của CMS và lọc chất lượng phục vụ tìm kiếm.
 * Được thiết kế từ các mẫu quan sát trên dữ liệu crawl của {@code *.hust.edu.vn} để cả
 * bước làm sạch HTML trực tiếp lẫn văn bản đã trích xuất đều dùng chung một bộ luật.
 */
public final class TextNoiseFilter {

    private static final int MIN_CONTENT_LENGTH = 10; //Nội dung phải có ít nhất 10 ký tự
    private static final int MIN_WORD_COUNT = 2; //Nội dung phải có ít nhất 2 token chữ/số
    private static final int SHORT_ERROR_MAX_LENGTH = 350; //Ngưỡng 350 ký tự để áp dụng một số quy tắc nhận diện trang lỗi ngắn

    private static final Set<String> LOADING_TEXT = Set.of(
            "loading", "loading...", "loading…",
            "đang tải ứng dụng", "đang tải ứng dụng...", "đang tải ứng dụng…"
    );

    // Chuẩn hóa khoảng trắng và ký tự điều khiển
    // Các mã Unicode như \u00A0 (NBSP), \u2000-\u200A, \u202F, \u3000 là khoảng trắng đặc biệt dễ làm lỗi regex \\s cũ
    private static final Pattern SPECIAL_SPACES = Pattern.compile("[\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+");
    // Ký tự ẩn / zero-width / đổi hướng chữ (BiDi) / variation selector gây nhiễu so khớp chuỗi
    private static final Pattern INVISIBLE_CHARS = Pattern.compile("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF\\u00AD\\uFE0E\\uFE0F]");
    private static final Pattern EMOJI_AND_PICTOGRAPHS = Pattern.compile(
            "[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{2300}-\\x{23FF}]+");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    // \\p{L} và \\p{N} khớp chữ cái/số mọi ngôn ngữ (bao gồm tiếng Việt có dấu)
    private static final Pattern WORD_TOKEN = Pattern.compile("[\\p{L}\\p{N}]+");

    // Nhiễu đặc thù của CMS NukeViet (hust.edu.vn, svbk, iet, act, sme, smse, scls, ...)
    private static final Pattern NUKEVIET_SESSION_TIMEOUT = Pattern.compile(
            "Bạn đã không sử dụng Site,?\\s*Bấm vào đây để duy trì trạng thái đăng nhập\\.\\s*Thời gian chờ:\\s*\\d+\\s*giây",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern NUKEVIET_SHARE_FRIEND = Pattern.compile(
            "Giới thiệu bài viết cho bạn bè\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern NUKEVIET_COMMENTS_PROMPT = Pattern.compile(
            "Ý kiến bạn đọc\\s+Bạn cần đăng nhập với tư cách là Thành viên chính thức để có thể bình luận\\.?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    // Khối microdata bị leak thành text: 2 mốc ISO timestamp + URL + (tùy chọn) ảnh + ngày đăng kiểu NukeViet
    private static final Pattern NUKEVIET_MICRODATA_BLOCK = Pattern.compile(
            "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:[+-]\\d{2}:\\d{2}|Z)"
                    + "\\s+\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:[+-]\\d{2}:\\d{2}|Z)"
                    + "\\s+https?://\\S+"
                    + "\\s+(?:https?://\\S+|/\\S+)"
                    + "(?:\\s+[^\\n]{0,120}?\\s+https?://\\S+\\.(?:png|jpg|jpeg|gif|webp|svg)(?:\\?\\S*)?)?"
                    + "(?:\\s+(?:Thứ\\s+(?:hai|ba|tư|năm|sáu|bảy)|Chủ\\s+nhật)\\s*-\\s*\\d{2}/\\d{2}/\\d{4}\\s+\\d{2}:\\d{2})?",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    // Cắt từ cụm "tin liên quan" trở tới hết chuỗi vì thường là danh sách link rác cuối bài
    private static final Pattern NUKEVIET_RELATED_TAIL = Pattern.compile(
            "\\s+(?:Những tin mới hơn|Những tin cũ hơn|Các tin khác|Tin liên quan)\\s+.*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern NUKEVIET_TWEET_TAIL = Pattern.compile(
            "\\s+Tweet(?:\\s+(?:Những tin mới hơn|Những tin cũ hơn|Các tin khác|Tin liên quan).*)?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    // Lookahead (?=...) để xóa chữ "Tweet" mà không ăn mất phần nội dung/widget đứng ngay sau
    private static final Pattern NUKEVIET_TWEET_INLINE = Pattern.compile(
            "\\s+Tweet(?=\\s+(?:Ý kiến bạn đọc|Bạn đã không sử dụng Site|Giới thiệu bài viết cho bạn bè|$))",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    // Dùng .*? (non-greedy) để dừng đúng ở "trao đổi quốc tế" ở cuối footer thống kê HUST
    private static final Pattern HUST_HIGHLIGHT_STATS_FOOTER = Pattern.compile(
            "\\s*NHỮNG CON SỐ NỔI BẬT\\s+THÀNH LẬP NĂM\\s+1956\\s+ĐÀO TẠO\\s*>?\\s*[\\d.,]+\\s+sinh viên chính quy.*?trao đổi quốc tế\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern VIEW_AND_REPLY_COUNTERS = Pattern.compile(
            "(?:Đã xem|Lượt xem|Số lượt xem|Phản hồi)\\s*:\\s*\\d+",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    // Boilerplate của Drupal trên library.hust.edu.vn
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

    // Thành phần giao diện / trợ năng / điều hướng chung của CMS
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

    // Đường dẫn file ảnh nhúng hoặc ảnh theme còn sót lại trong text
    private static final Pattern ASSET_IMAGE_URL = Pattern.compile(
            "https?://\\S+\\.(?:png|jpg|jpeg|gif|webp|svg|ico)(?:\\?\\S*)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RELATIVE_THEME_IMAGE = Pattern.compile(
            "(?:^|\\s)/themes/\\S+\\.(?:png|jpg|jpeg|gif|webp|svg|ico)(?:\\?\\S*)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NO_IMAGE_FILE = Pattern.compile(
            "\\bno_image\\.(?:gif|png|jpg|jpeg|webp)\\b",
            Pattern.CASE_INSENSITIVE);

    // Định dạng meta description sinh tự động của NukeViet kiểu "... - https://..."
    private static final Pattern NUKEVIET_SYNTHETIC_DESC = Pattern.compile(
            "^.+?\\s+-\\s+https?://\\S+$",
            Pattern.CASE_INSENSITIVE);

    // Mẫu trang lỗi, trang chờ kích hoạt hoặc placeholder (chỉ kiểm tra khi chuỗi ngắn)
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

    // Các tiêu đề mục rỗng trên research.hust.edu.vn (ví dụ trang phòng lab chưa có nội dung)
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
     * Chuẩn hóa Unicode (NFD -> NFC), xóa ký tự ẩn/zero-width và emoji,
     * sau đó gộp mọi chuỗi khoảng trắng liên tiếp thành một dấu cách ASCII.
     */
    public static String normalizeText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        // Tiếng Việt từ macOS/file hệ thống đôi khi ở dạng NFD (tách dấu); NFC đưa về dạng chuẩn để so khớp
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFC);
        normalized = SPECIAL_SPACES.matcher(normalized).replaceAll(" ");
        normalized = INVISIBLE_CHARS.matcher(normalized).replaceAll("");
        normalized = EMOJI_AND_PICTOGRAPHS.matcher(normalized).replaceAll(" ");
        return WHITESPACE.matcher(normalized).replaceAll(" ").trim();
    }

    /**
     * Chuẩn hóa và làm sạch tiêu đề tài liệu.
     */
    public static String cleanTitle(String rawTitle) {
        return normalizeText(rawTitle);
    }

    /**
     * Chuẩn hóa và lọc thẻ meta description.
     * Trả về chuỗi rỗng nếu là boilerplate của CMS để caller fallback về đầu nội dung sạch.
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
        // Tránh dùng lại meta description nếu nó chỉ lặp lại y hệt tiêu đề
        if (title != null && !title.isBlank() && desc.equalsIgnoreCase(title.trim())) {
            return "";
        }
        return desc;
    }

    /**
     * Làm sạch nội dung text đã trích xuất bằng cách chuẩn hóa Unicode/ký tự và xóa
     * boilerplate CMS, microdata rò rỉ, banner hết phiên, widget chia sẻ/bình luận,
     * danh sách tin liên quan và đường dẫn tài nguyên nhúng.
     */
    public static String stripNoise(String rawText) {
        String text = normalizeText(rawText);
        if (text.isEmpty()) {
            return "";
        }

        // 1. Microdata NukeViet và đường dẫn ảnh nhúng
        text = NUKEVIET_MICRODATA_BLOCK.matcher(text).replaceAll(" ");
        text = RELATIVE_THEME_IMAGE.matcher(text).replaceAll(" ");
        text = ASSET_IMAGE_URL.matcher(text).replaceAll(" ");
        text = NO_IMAGE_FILE.matcher(text).replaceAll(" ");

        // 2. Header lặp, skip link, badge đầu trang
        text = LEADING_SKIP_LINK.matcher(text).replaceFirst("");
        text = LIBRARY_HEADER_VI.matcher(text).replaceFirst("");
        text = LIBRARY_HEADER_EN.matcher(text).replaceFirst("");
        text = LEADING_PREVIEW_BADGE.matcher(text).replaceFirst("");

        // 3. Boilerplate cuối trang của CMS (phải chuẩn hóa khoảng trắng xen kẽ vì các pattern phụ thuộc ranh giới/$)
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

        // 4. Footer thư viện và phân trang
        text = normalizeSpaces(text);
        text = LIBRARY_FOOTER_VI.matcher(text).replaceFirst("");
        text = LIBRARY_FOOTER_EN.matcher(text).replaceFirst("");
        text = normalizeSpaces(text);
        text = LIBRARY_PAGINATION.matcher(text).replaceFirst("");

        // 5. Thành phần UI nội tuyến, bộ đếm và bản quyền cuối trang
        text = VIEW_AND_REPLY_COUNTERS.matcher(text).replaceAll(" ");
        text = REPEATED_MENU_WORDS.matcher(text).replaceAll(" ");
        text = REPEATED_PREV_NEXT.matcher(text).replaceAll(" ");
        text = normalizeSpaces(text);
        text = TRAILING_COPYRIGHT.matcher(text).replaceFirst("");

        return normalizeSpaces(text);
    }

    /**
     * Đánh giá xem tài liệu sau khi làm sạch có đủ nội dung có nghĩa để lưu và đánh chỉ mục hay không.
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
        // Loại bỏ mảnh text quá ngắn không tạo thành cụm từ có nghĩa
        if (text.length() < MIN_CONTENT_LENGTH || countWords(text) < MIN_WORD_COUNT) {
            return false;
        }
        // Loại trang mà phần thân chỉ lặp lại tiêu đề ngắn/nhãn năm mà không có nội dung bài viết
        return !(!title.isEmpty() && text.equalsIgnoreCase(title));
    }

    /**
     * Kiểm tra riêng xem văn bản có khớp trang lỗi ngắn, site chưa kích hoạt,
     * màn hình chỉ có đăng nhập hoặc placeholder "đang cập nhật" hay không.
     */
    public static boolean isPlaceholderOrError(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        String stripped = normalizeText(text);
        // Chỉ áp dụng cho chuỗi ngắn để tránh xóa nhầm bài viết dài có nhắc tới từ khóa lỗi
        if (stripped.length() > SHORT_ERROR_MAX_LENGTH) {
            return false;
        }
        return PLACEHOLDER_OR_ERROR_SHORT.matcher(stripped).find();
    }

    /**
     * Kiểm tra xem văn bản có chỉ toàn các tiêu đề mục rỗng của {@code research.hust.edu.vn} hay không.
     */
    public static boolean isResearchSkeleton(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        Matcher matcher = RESEARCH_SKELETON_HEADINGS.matcher(text);
        if (!matcher.find()) {
            return false;
        }
        // Reset matcher để quét lại toàn bộ chuỗi và kiểm tra phần chữ còn lại sau khi gỡ khung tiêu đề
        String remainder = normalizeSpaces(matcher.reset().replaceAll(" "));
        return remainder.length() < 25;
    }

    /**
     * Cắt chuỗi mà không làm đứt giữa từ nếu có thể.
     */
    public static String truncateAtWordBoundary(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text == null ? "" : text;
        }
        int lastSpace = text.lastIndexOf(' ', maxLength);
        // Chỉ cắt ở dấu cách gần nhất nếu không làm mất quá nửa độ dài mong muốn
        if (lastSpace >= maxLength / 2) {
            return text.substring(0, lastSpace).trim();
        }
        return text.substring(0, maxLength).trim();
    }

    /**
     * Đếm số token từ chữ/số trong văn bản.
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
