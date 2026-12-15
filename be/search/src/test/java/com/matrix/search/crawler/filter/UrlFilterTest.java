package com.matrix.search.crawler.filter;

import com.matrix.search.config.CrawlerConfig;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UrlFilterTest {

    private final UrlFilter filter = new UrlFilter(new CrawlerConfig());

    @Test
    void preservesEscapesAndDirectoryPaths() {
        assertThat(filter.normalizeAndFilter(
                "HTTPS://LIBRARY.HUST.EDU.VN:443/vi%E1%BB%87t%20nam/a%2Fb/?q=a%26b&utm_source=test#top",
                null))
                .contains("https://library.hust.edu.vn/vi%E1%BB%87t%20nam/a%2Fb/?q=a%26b");
    }

    @Test
    void resolvesQueryOnlyLinksAgainstTheSamePage() {
        assertThat(filter.normalizeAndFilter("?page=2", "https://hust.edu.vn/news/articles.html?page=1"))
                .contains("https://hust.edu.vn/news/articles.html?page=2");
    }

    @Test
    void rejectsNondefaultPortsCredentialsAndEncodedAssetExtensions() {
        assertThat(filter.normalizeAndFilter("http://hust.edu.vn:443/", null)).isEmpty();
        assertThat(filter.normalizeAndFilter("https://hust.edu.vn:80/", null)).isEmpty();
        assertThat(filter.normalizeAndFilter("https://user@hust.edu.vn/", null)).isEmpty();
        assertThat(filter.normalizeAndFilter("https://hust.edu.vn/files/report%2Epdf", null)).isEmpty();
    }
}
