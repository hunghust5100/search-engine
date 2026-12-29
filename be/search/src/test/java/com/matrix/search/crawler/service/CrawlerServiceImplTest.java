package com.matrix.search.crawler.service;

import com.matrix.search.crawler.service.HostFrontier.Task;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

class CrawlerServiceImplTest {

    private static final String BASE = "https://hust.edu.vn/page";
    private static final Function<String, Optional<String>> NORMALIZE =
            url -> url == null || url.isBlank() ? Optional.empty() : Optional.of(url);
    private static final Predicate<String> ALLOW_ALL = host -> true;

    @Test
    void normalPageKeepsLinksAndIsNotLimited() {
        Document doc = Jsoup.parse("""
                <html><body>
                <article>
                  <a href="/a">a</a>
                  <a href="https://news.hust.edu.vn/b">b</a>
                  <a href="/a">duplicate</a>
                </article>
                </body></html>
                """, BASE);

        CrawlerServiceImpl.ExtractedLinks links =
                CrawlerServiceImpl.collectLinks(doc, 0, NORMALIZE, ALLOW_ALL);

        assertThat(links.queued()).extracting(Task::url)
                .containsExactly("https://hust.edu.vn/a", "https://news.hust.edu.vn/b");
        assertThat(links.hosts()).containsExactly("hust.edu.vn", "news.hust.edu.vn");
        assertThat(links.outgoing()).hasSize(2);
        assertThat(links.discoveryLimited()).isFalse();
        assertThat(links.rankingLimited()).isFalse();
    }

    @Test
    void countCapStopsAtMaxChildUrlsAndMarksDiscoveryLimited() {
        int total = CrawlerServiceImpl.MAX_CHILD_URLS + 50;
        StringBuilder html = new StringBuilder("<html><body><article>");
        for (int i = 0; i < total; i++) {
            html.append("<a href=\"/c/").append(i).append("\">link</a>");
        }
        html.append("</article></body></html>");
        Document doc = Jsoup.parse(html.toString(), BASE);

        CrawlerServiceImpl.ExtractedLinks links =
                CrawlerServiceImpl.collectLinks(doc, 0, NORMALIZE, ALLOW_ALL);

        assertThat(links.queued()).hasSize(CrawlerServiceImpl.MAX_CHILD_URLS);
        assertThat(links.queued()).extracting(Task::url).doesNotHaveDuplicates();
        assertThat(links.discoveryLimited()).isTrue();
    }

    @Test
    void byteCapStopsAtLinkBudgetAndMarksDiscoveryLimited() {
        int total = 3_000;
        StringBuilder html = new StringBuilder("<html><body><article>");
        for (int i = 0; i < total; i++) {
            html.append("<a href=\"/long/").append(i).append("\">link</a>");
        }
        html.append("</article></body></html>");
        Document doc = Jsoup.parse(html.toString(), BASE);
        Function<String, Optional<String>> normalize = url -> {
            int index = Integer.parseInt(url.substring(url.lastIndexOf('/') + 1));
            return Optional.of("https://hust.edu.vn/" + "x".repeat(1_024) + index);
        };

        CrawlerServiceImpl.ExtractedLinks links =
                CrawlerServiceImpl.collectLinks(doc, 0, normalize, ALLOW_ALL);

        long queuedBytes = links.queued().stream()
                .mapToLong(task -> task.url().length() + task.host().length() + 128)
                .sum();
        assertThat(links.queued()).isNotEmpty();
        assertThat(links.queued().size()).isLessThan(total);
        assertThat(links.queued().size()).isLessThan(CrawlerServiceImpl.MAX_CHILD_URLS);
        assertThat(queuedBytes).isLessThanOrEqualTo(CrawlerServiceImpl.MAX_LINK_BYTES);
        assertThat(links.discoveryLimited()).isTrue();
    }
}
