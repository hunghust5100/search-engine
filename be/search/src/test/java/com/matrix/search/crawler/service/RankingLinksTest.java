package com.matrix.search.crawler.service;

import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RankingLinksTest {
    @Test
    void ignoresChromeSelfAndNofollow() {
        var links = Jsoup.parse("""
                <nav><a href="a">nav</a></nav>
                <footer><a href="b">footer</a></footer>
                <a href="c" rel="external NoFollow">skip</a>
                <a href="source">self</a>
                <article><a href="d">keep</a></article>
                """).select("a[href]");
        assertEquals(java.util.List.of("d"), links.stream()
                .filter(link -> CrawlerServiceImpl.countsForRank(link, link.attr("href"), "source"))
                .map(link -> link.attr("href")).toList());
    }
}
