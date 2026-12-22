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
 * Jsoup-based HTML content cleaner and metadata extractor.
 * Strips script, style, navigation, footer, hidden/microdata, and CMS boilerplate
 * elements, then applies {@link TextNoiseFilter} to produce clean searchable text.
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
     * Structural and semantic tags that do not contain meaningful searchable content.
     */
    private static final String UNWANTED_TAGS_SELECTOR =
            "script, style, noscript, iframe, svg, header, footer, nav, aside, form, " +
            "button, input, select, textarea, audio, video, canvas, dialog, template, " +
            "object, embed, map, area, " +
            "[role=navigation], [role=banner], [role=contentinfo], [role=dialog], " +
            "[role=alertdialog], [role=search], [role=menu], [role=menubar], " +
            "[aria-hidden=true], [hidden]";

    /**
     * Common CMS boilerplate, modal, share, comment, breadcrumb, and pagination selectors.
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
     * Clean raw HTML and extract title, description, and clean content.
     *
     * @param rawHtml the raw HTML markup
     * @param baseUri base URI for resolving relative links if needed
     * @return cleaned document data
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
            log.warn("Failed to parse HTML, fallback to text strip: {}", e.getMessage());
            String fallbackText = TextNoiseFilter.stripNoise(Jsoup.clean(rawHtml, org.jsoup.safety.Safelist.none()));
            return CleanedDocumentData.builder()
                    .title("")
                    .description(TextNoiseFilter.truncateAtWordBoundary(fallbackText, MAX_PREVIEW_DESC_LENGTH))
                    .cleanContent(fallbackText)
                    .build();
        }

        // 1. Extract title before removing tags
        String title = extractTitle(doc);

        // 2. Extract and filter description from meta tags before stripping
        String rawDescription = extractDescription(doc);
        String description = TextNoiseFilter.cleanDescription(rawDescription, title);

        // 3. Remove structural noise, CMS widgets, and hidden/microdata elements
        removeNoiseElements(doc);

        // 4. Extract clean text from body and run text-level noise filtering
        Element body = doc.body() != null ? doc.body() : doc;
        String cleanContent = TextNoiseFilter.stripNoise(body.text());

        // If description is empty or was rejected as boilerplate, fallback to the beginning of cleanContent
        if (description.isBlank() && !cleanContent.isBlank()) {
            description = TextNoiseFilter.truncateAtWordBoundary(cleanContent, MAX_PREVIEW_DESC_LENGTH);
        }

        return CleanedDocumentData.builder()
                .title(TextNoiseFilter.truncateAtWordBoundary(title, MAX_TITLE_LENGTH))
                .description(TextNoiseFilter.truncateAtWordBoundary(description, MAX_DESCRIPTION_LENGTH))
                .cleanContent(cleanContent)
                .build();
    }

    private void removeNoiseElements(Document doc) {
        doc.select(UNWANTED_TAGS_SELECTOR).remove();
        Element body = doc.body();
        if (body == null) {
            return;
        }
        // Strip non-content metadata tags inside body (e.g. inline microdata meta/link)
        body.select("meta, link").remove();

        // Strip common CMS noise containers while protecting root structural tags
        for (Element el : body.select(NOISE_CONTAINER_SELECTOR)) {
            if (!isProtectedTag(el)) {
                el.remove();
            }
        }

        // Strip elements explicitly hidden via inline CSS (display:none / visibility:hidden)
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
        // Priority 1: <title> tag
        String title = TextNoiseFilter.cleanTitle(doc.title());
        if (!title.isBlank()) {
            return title;
        }

        // Priority 2: OpenGraph or Twitter title
        Element ogTitle = doc.selectFirst("meta[property=og:title], meta[name=twitter:title]");
        if (ogTitle != null && ogTitle.hasAttr("content")) {
            String ogText = TextNoiseFilter.cleanTitle(ogTitle.attr("content"));
            if (!ogText.isBlank()) {
                return ogText;
            }
        }

        // Priority 3: <h1> heading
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
        // Priority 1: meta description
        Element metaDesc = doc.selectFirst("meta[name=description], meta[name=Description]");
        if (metaDesc != null && metaDesc.hasAttr("content") && !metaDesc.attr("content").isBlank()) {
            return metaDesc.attr("content");
        }

        // Priority 2: OpenGraph description
        Element ogDesc = doc.selectFirst("meta[property=og:description], meta[name=twitter:description]");
        if (ogDesc != null && ogDesc.hasAttr("content") && !ogDesc.attr("content").isBlank()) {
            return ogDesc.attr("content");
        }

        return "";
    }
}
