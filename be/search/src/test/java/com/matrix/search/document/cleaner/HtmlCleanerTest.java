package com.matrix.search.document.cleaner;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HtmlCleanerTest {

    private HtmlCleaner htmlCleaner;

    @BeforeEach
    void setUp() {
        htmlCleaner = new HtmlCleaner();
    }

    @Test
    void cleansNullOrEmptyHtmlSafely() {
        CleanedDocumentData nullResult = htmlCleaner.clean(null, null);
        assertNotNull(nullResult);
        assertEquals("", nullResult.title());
        assertEquals("", nullResult.description());
        assertEquals("", nullResult.cleanContent());

        CleanedDocumentData emptyResult = htmlCleaner.clean("   ", "");
        assertNotNull(emptyResult);
        assertEquals("", emptyResult.title());
        assertEquals("", emptyResult.description());
        assertEquals("", emptyResult.cleanContent());
    }

    @Test
    void extractsTitleFromTitleTag() {
        String html = "<html><head><title>  Đại học Bách khoa Hà Nội  </title></head><body><p>Nội dung</p></body></html>";
        CleanedDocumentData result = htmlCleaner.clean(html, "https://hust.edu.vn");
        assertEquals("Đại học Bách khoa Hà Nội", result.title());
    }

    @Test
    void extractsTitleFromOgTitleWhenTitleTagMissing() {
        String html = "<html><head><meta property=\"og:title\" content=\"Cổng thông tin tuyển sinh HUST\" /></head><body></body></html>";
        CleanedDocumentData result = htmlCleaner.clean(html, "https://ts.hust.edu.vn");
        assertEquals("Cổng thông tin tuyển sinh HUST", result.title());
    }

    @Test
    void extractsTitleFromH1WhenHeadTitlesMissing() {
        String html = "<html><body><h1>Thông báo học bổng tài năng</h1><p>Nội dung học bổng...</p></body></html>";
        CleanedDocumentData result = htmlCleaner.clean(html, "https://ctt.hust.edu.vn");
        assertEquals("Thông báo học bổng tài năng", result.title());
    }

    @Test
    void extractsDescriptionFromMetaTag() {
        String html = """
                <html>
                <head>
                    <title>Trang chủ</title>
                    <meta name="description" content="Trường Đại học Bách khoa Hà Nội đào tạo kỹ thuật công nghệ hàng đầu." />
                </head>
                <body><p>Chào mừng bạn đến với HUST.</p></body>
                </html>
                """;
        CleanedDocumentData result = htmlCleaner.clean(html, "https://hust.edu.vn");
        assertEquals("Trường Đại học Bách khoa Hà Nội đào tạo kỹ thuật công nghệ hàng đầu.", result.description());
    }

    @Test
    void extractsDescriptionFromOgDescriptionWhenMetaMissing() {
        String html = """
                <html>
                <head>
                    <meta property="og:description" content="Mô tả qua thẻ OpenGraph" />
                </head>
                <body><p>Chi tiết bài viết</p></body>
                </html>
                """;
        CleanedDocumentData result = htmlCleaner.clean(html, "https://hust.edu.vn");
        assertEquals("Mô tả qua thẻ OpenGraph", result.description());
    }

    @Test
    void fallbacksDescriptionToContentPrefixWhenMetaTagsMissing() {
        String html = "<html><body><p>Đại học Bách khoa Hà Nội được thành lập năm 1956, là trung tâm đào tạo và nghiên cứu khoa học kỹ thuật hàng đầu của cả nước.</p></body></html>";
        CleanedDocumentData result = htmlCleaner.clean(html, "https://hust.edu.vn");
        assertTrue(result.description().startsWith("Đại học Bách khoa Hà Nội được thành lập"));
    }

    @Test
    void stripsUnwantedNoiseTagsFromCleanContent() {
        String html = """
                <html>
                <head>
                    <title>Tiêu đề bài viết</title>
                    <style>body { font-size: 14px; }</style>
                    <script>console.log("tracking code");</script>
                </head>
                <body>
                    <header>Header logo and top bar</header>
                    <nav><a href="/home">Home</a> | <a href="/about">About</a></nav>
                    <aside>Sidebar advertisements</aside>
                    <main>
                        <article>
                            <h2>Thông báo xét tuyển</h2>
                            <p>Thí sinh đăng ký trực tuyến trước ngày 15/07/2026.</p>
                        </article>
                    </main>
                    <form action="/search"><input type="text" name="q"><button>Search</button></form>
                    <footer>Bản quyền thuộc về Trường ĐH Bách khoa Hà Nội &copy; 2026</footer>
                </body>
                </html>
                """;

        CleanedDocumentData result = htmlCleaner.clean(html, "https://hust.edu.vn/tuyen-sinh");
        String content = result.cleanContent();

        // Should include main article content
        assertTrue(content.contains("Thông báo xét tuyển"));
        assertTrue(content.contains("Thí sinh đăng ký trực tuyến trước ngày 15/07/2026."));

        // Should NOT include scripts, styles, header, nav, aside, form, footer
        assertFalse(content.contains("console.log"));
        assertFalse(content.contains("font-size"));
        assertFalse(content.contains("Header logo"));
        assertFalse(content.contains("Sidebar advertisements"));
        assertFalse(content.contains("Bản quyền thuộc về Trường ĐH Bách khoa"));
    }

    @Test
    void normalizesWhitespaceAndEntities() {
        String html = "<body><p>Trường&nbsp;&nbsp;&nbsp;Đại   học \n\n\t Bách&amp;Khoa &quot;Hà Nội&quot;</p></body>";
        CleanedDocumentData result = htmlCleaner.clean(html, "https://hust.edu.vn");
        assertEquals("Trường Đại học Bách&Khoa \"Hà Nội\"", result.cleanContent());
    }

    @Test
    void removesHiddenElementsMicrodataModalsAndCmsNoiseContainers() {
        String html = """
                <html>
                <head>
                    <title>Thông báo học bổng HUST</title>
                    <meta name="description" content="Thông báo học bổng - Detail - Học bổng - https://hust.edu.vn/vi/hoc-bong.html" />
                </head>
                <body>
                    <a class="skip-link" href="#main">Skip to content</a>
                    <div class="nv-microdata">2026-07-13T18:58:45+07:00 https://hust.edu.vn/logo.png</div>
                    <div style="display: none;">Hidden SEO spam text</div>
                    <div aria-hidden="true">Screen reader hidden icon label</div>
                    <nav class="breadcrumb">Trang chủ &gt; Học bổng</nav>
                    <main>
                        <article>
                            <h1>Thông báo học bổng tài năng năm 2026</h1>
                            <p>Đại học Bách khoa Hà Nội trao 150 suất học bổng cho sinh viên xuất sắc học kỳ 2026.1.</p>
                        </article>
                    </main>
                    <div class="social-share">Tweet Chia sẻ Facebook</div>
                    <div class="related-news">Những tin cũ hơn Tin cũ không liên quan</div>
                    <div id="timeoutsess">Bạn đã không sử dụng Site, Bấm vào đây để duy trì trạng thái đăng nhập. Thời gian chờ: 60 giây</div>
                </body>
                </html>
                """;

        CleanedDocumentData result = htmlCleaner.clean(html, "https://hust.edu.vn/vi/hoc-bong.html");
        String content = result.cleanContent();

        assertTrue(content.contains("Thông báo học bổng tài năng năm 2026"));
        assertTrue(content.contains("150 suất học bổng"));
        assertFalse(content.contains("Skip to content"));
        assertFalse(content.contains("Hidden SEO spam"));
        assertFalse(content.contains("Screen reader hidden"));
        assertFalse(content.contains("Trang chủ > Học bổng"));
        assertFalse(content.contains("Tweet Chia sẻ"));
        assertFalse(content.contains("Tin cũ không liên quan"));
        assertFalse(content.contains("duy trì trạng thái đăng nhập"));
        // Synthetic NukeViet meta description should be rejected and replaced by clean body prefix
        assertFalse(result.description().contains("https://"));
        assertTrue(result.description().contains("Thông báo học bổng tài năng"));
    }
}
