package com.matrix.search.document.cleaner;

import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Bộ làm sạch HTML và trích xuất metadata dựa trên Jsoup.
 * Loại bỏ các thẻ script, style, điều hướng, chân trang, phần tử ẩn/microdata
 * và nhiễu từ CMS, sau đó dùng {@link TextNoiseFilter} để tạo văn bản sạch phục vụ tìm kiếm.
 */
@Component
@Slf4j
public class HtmlCleaner {

    private static final int MAX_TITLE_LENGTH = 512;
    private static final int MAX_DESCRIPTION_LENGTH = 1024;
    private static final int MAX_PREVIEW_DESC_LENGTH = 250;

    private static final Pattern INLINE_HIDDEN_STYLE = Pattern.compile(
            "(?:^|;)\\s*(?:display\\s*:\\s*none|visibility\\s*:\\s*hidden)(?:\\s*;|$)",
            Pattern.CASE_INSENSITIVE);

    /**
     * Các thẻ cấu trúc và ngữ nghĩa không chứa nội dung tìm kiếm có giá trị.
     */
    private static final String UNWANTED_TAGS_SELECTOR =
            "script, style, noscript, iframe, svg, header, footer, nav, aside, form, " +
            "button, input, select, textarea, audio, video, canvas, dialog, template, " +
            "object, embed, map, area, " +
            "[role=navigation], [role=banner], [role=contentinfo], [role=dialog], " +
            "[role=alertdialog], [role=search], [role=menu], [role=menubar], " +
            "[aria-hidden=true], [hidden]";

    /**
     * Các selector phổ biến của CMS: boilerplate, modal, nút chia sẻ, bình luận,
     * breadcrumb và phân trang.
     */
    private static final String NOISE_CONTAINER_SELECTOR =
            "#timeoutsess, .timeoutsess, .nv-microdata, " +
            ".skip-link, .screen-reader-text, .sr-only, .visually-hidden, " +
            ".breadcrumb, .breadcrumbs, .pagination, .pager, " +
            ".cookie-banner, .cookie-consent, .cookie-notice, .cookie-policy, " +
            ".social-share, .share-buttons, .share-links, .addthis_toolbox, " +
            ".fb-share-button, .fb-like, .fb-comments, .zalo-share-button, .twitter-share-button, " +
            "#comments, .comments-area, .related-posts, .related-news, .other-news, " +
            ".back-to-top, .scroll-top, .no-print, .noprint, " +
            ".mobile-menu, .menu-mobile, .off-canvas, .offcanvas, " +
            ".language-switcher, .lang-switcher, .hit-counter, .view-counter, " +
            ".newsletter-form, .d-none";

    private static final Set<String> PROTECTED_TAGS = Set.of("html", "body", "main", "article");

    /**
     * Làm sạch HTML thô và trích xuất tiêu đề, mô tả cùng nội dung sạch.
     *
     * @param rawHtml mã HTML thô
     * @param baseUri URI gốc để hỗ trợ chuẩn hóa link tương đối nếu cần
     * @return dữ liệu tài liệu đã được làm sạch
     */
    public CleanedDocumentData clean(String rawHtml, String baseUri) {
        if (rawHtml == null || rawHtml.isBlank()) {
            return CleanedDocumentData.builder()
                    .title("")
                    .description("")
                    .cleanContent("")
                    .build();
        }

        Document doc;
        try {
            doc = (baseUri != null && !baseUri.isBlank())
                    ? Jsoup.parse(rawHtml, baseUri)
                    : Jsoup.parse(rawHtml);
        } catch (Exception e) {
            /*
            Nếu quá trình parse gặp lỗi, ta thử
            1. Jsoup.clean(..., Safelist.none()): loại bỏ HTML markup, chỉ giữ nội dung văn bản.
            2. stripNoise(): tiếp tục lọc các đoạn văn bản nhiễu.
            */
            log.warn("Failed to parse HTML, fallback to text strip: {}", e.getMessage());
            String fallbackText = TextNoiseFilter.stripNoise(Jsoup.clean(rawHtml, org.jsoup.safety.Safelist.none()));
            return CleanedDocumentData.builder()
                    .title("")
                    .description(TextNoiseFilter.truncateAtWordBoundary(fallbackText, MAX_PREVIEW_DESC_LENGTH))
                    .cleanContent(fallbackText)
                    .build();
        }

        // 1. Lấy tiêu đề trước khi xóa các thẻ
        String title = extractTitle(doc);

        // 2. Lấy và lọc mô tả từ thẻ meta trong thẻ head trước khi dọn dẹp DOM
        String rawDescription = extractDescription(doc);
        String description = TextNoiseFilter.cleanDescription(rawDescription, title);

        // 3. Xóa các thành phần nhiễu cấu trúc, widget CMS và phần tử ẩn/microdata
        removeNoiseElements(doc);

        // 4. Trích xuất text sạch từ body rồi chạy lọc nhiễu ở tầng văn bản
        Element body = doc.body() != null ? doc.body() : doc;
        String cleanContent = TextNoiseFilter.stripNoise(body.text());

        // Nếu thiếu mô tả hoặc bị loại vì không hợp lệ thì lấy phần đầu nội dung sạch làm mô tả dự phòng
        if (description.isBlank() && !cleanContent.isBlank()) {
            description = TextNoiseFilter.truncateAtWordBoundary(cleanContent, MAX_PREVIEW_DESC_LENGTH);
        }

        return CleanedDocumentData.builder()
                .title(TextNoiseFilter.truncateAtWordBoundary(title, MAX_TITLE_LENGTH))
                .description(TextNoiseFilter.truncateAtWordBoundary(description, MAX_DESCRIPTION_LENGTH))
                .cleanContent(cleanContent)
                .build();
    }

    //xóa nhiễu html dom
    private void removeNoiseElements(Document doc) {
        doc.select(UNWANTED_TAGS_SELECTOR).remove();
        Element body = doc.body();
        if (body == null) {
            return;
        }
        // CSS selector xóa các thẻ meta, link không phải nội dung nằm trong body
        body.select("meta, link").remove();

        // Xóa các khối nhiễu phổ biến của CMS trong NOISE_CONTAINER_SELECTOR nhưng vẫn giữ các thẻ khung gốc
        for (Element el : body.select(NOISE_CONTAINER_SELECTOR)) {
            if (!isProtectedTag(el)) {
                el.remove();
            }
        }

        // Xóa các phần tử bị ẩn tường minh bằng inline CSS (display:none / visibility:hidden)
        for (Element el : body.select("[style]")) {
            if (!isProtectedTag(el) && el.hasParent()
                    && INLINE_HIDDEN_STYLE.matcher(el.attr("style")).find()) {
                el.remove();
            }
        }
    }

    private boolean isProtectedTag(Element element) {
        return PROTECTED_TAGS.contains(element.tagName().toLowerCase(Locale.ROOT));
    }

    private String extractTitle(Document doc) {
        // Ưu tiên 1: thẻ <title>
        String title = TextNoiseFilter.cleanTitle(doc.title());
        if (!title.isBlank()) {
            return title;
        }

        // Ưu tiên 2: OpenGraph (OG) hoặc Twitter title nếu ko tìm được <title>
        Element ogTitle = doc.selectFirst("meta[property=og:title], meta[name=twitter:title]");
        if (ogTitle != null && ogTitle.hasAttr("content")) {
            String ogText = TextNoiseFilter.cleanTitle(ogTitle.attr("content"));
            if (!ogText.isBlank()) {
                return ogText;
            }
        }

        // Ưu tiên 3: thẻ tiêu đề <h1>
        Element h1 = doc.selectFirst("h1");
        if (h1 != null) {
            String h1Text = TextNoiseFilter.cleanTitle(h1.text());
            if (!h1Text.isBlank()) {
                return h1Text;
            }
        }

        return "";
    }

    private String extractDescription(Document doc) {
        // Ưu tiên 1: meta description
        Element metaDesc = doc.selectFirst("meta[name=description], meta[name=Description]");
        if (metaDesc != null && metaDesc.hasAttr("content") && !metaDesc.attr("content").isBlank()) {
            return metaDesc.attr("content");
        }

        // Ưu tiên 2: OpenGraph description
        Element ogDesc = doc.selectFirst("meta[property=og:description], meta[name=twitter:description]");
        if (ogDesc != null && ogDesc.hasAttr("content") && !ogDesc.attr("content").isBlank()) {
            return ogDesc.attr("content");
        }

        return "";
    }
}
