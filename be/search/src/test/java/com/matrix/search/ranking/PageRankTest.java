package com.matrix.search.ranking;

import com.matrix.search.crawler.dto.RawCrawledPage;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.support.MongoIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PageRankTest {
    @Test
    void preservesMassAndRedistributesDanglingRank() {
        var scores = PageRankService.compute(List.of("a", "b", "c"),
                new int[][] { {1}, {}, {1} });
        assertEquals(1, scores.values().stream().mapToDouble(Double::doubleValue).sum(), 1e-9);
        assertEquals(scores.get("a"), scores.get("c"));
        assertEquals(2.7 / 4.7, scores.get("b"), 1e-8);
    }
}

@SpringBootTest
class MongoPageRankTest extends MongoIntegrationTest {

    @Autowired
    private DocumentService documents;

    @Autowired
    private PageRankService reader;

    @Test
    void replacesOutdatedEdgesEvenWhenPageTextDoesNotChange() {
        String a = "https://hust.edu.vn/a";
        String b = "https://hust.edu.vn/b";
        String c = "https://hust.edu.vn/c";
        save(a, Set.of(b, c));
        save(b, Set.of());
        save(c, Set.of());
        reader.refresh();
        var original = reader.snapshot();
        assertTrue(original.get(b) > original.get(a));
        assertEquals(original.get(b), original.get(c));

        save(a, Set.of(c, "https://hust.edu.vn/unknown", a));
        reader.refresh();
        var ranks = reader.snapshot();
        assertEquals(3, ranks.size());
        assertEquals(ranks.get(a), ranks.get(b));
        assertTrue(ranks.get(c) > ranks.get(b));

        save(a, Set.of());
        reader.refresh();
        assertTrue(reader.snapshot().isEmpty());
    }

    private void save(String url, Set<String> links) {
        assertNotNull(documents.saveOrUpdateFromCrawl(RawCrawledPage.builder()
                .url(url)
                .rawHtml("<html><main><p>University news and information for students.</p></main></html>")
                .outgoingLinks(links)
                .build()));
    }
}
