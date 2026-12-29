package com.matrix.search.search;

import com.matrix.search.config.VnNlpConfig;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.indexer.service.IndexerService;
import com.matrix.search.indexer.service.IndexerServiceImpl;
import com.matrix.search.nlp.analyzer.VietnameseAnalyzer;
import com.matrix.search.nlp.service.VietnameseNlpServiceImpl;
import com.matrix.search.ranking.PageRankService;
import com.matrix.search.search.controller.SearchController;
import com.matrix.search.search.dto.SearchHitDto;
import com.matrix.search.search.dto.SearchRequest;
import com.matrix.search.search.dto.SearchResponse;
import com.matrix.search.search.service.SearchService;
import com.matrix.search.search.service.SearchServiceImpl;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringJUnitConfig({VnNlpConfig.class, VietnameseNlpServiceImpl.class, VietnameseAnalyzer.class})
class SearchServiceAndControllerTest {

    private static final Instant CRAWLED_AT = Instant.parse("2026-11-20T12:00:00Z");

    @TempDir
    Path tempIndexDir;

    @Autowired
    private VietnameseAnalyzer vietnameseAnalyzer;

    private Directory directory;
    private IndexerService indexerService;
    private SearchService searchService;
    private SearchController searchController;

    @BeforeEach
    void setUp() throws IOException {
        directory = FSDirectory.open(tempIndexDir);
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        indexerService = new IndexerServiceImpl(
                directory,
                vietnameseAnalyzer,
                beanFactory.getBeanProvider(DocumentService.class));
        searchService = new SearchServiceImpl(directory, vietnameseAnalyzer);
        searchController = new SearchController(searchService);
    }

    @AfterEach
    void tearDown() throws IOException {
        directory.close();
    }

    @Test
    void returnsEmptyResponseWhenIndexDoesNotExistOrQueryIsBlank() {
        SearchResponse uninitialized = searchService.search(new SearchRequest("Bách khoa", null, 0, 10));
        assertEquals(0L, uninitialized.getTotalHits());
        assertTrue(uninitialized.getHits().isEmpty());

        indexSampleDocuments();

        SearchResponse blankQuery = searchService.search(new SearchRequest("   ", null, 0, 10));
        assertEquals(0L, blankQuery.getTotalHits());
        assertTrue(blankQuery.getHits().isEmpty());
    }

    @Test
    void ranksTitleBoostedDocumentHigherWithBM25AndHighlightsSnippet() {
        WebDocument contentOnlyMatch = createDoc(
                1L,
                "https://hust.edu.vn/tin-tuc/1",
                "hust.edu.vn",
                "Thông báo lịch học kỳ mới",
                "Kế hoạch giảng dạy chung",
                "Sinh viên trường Đại học Bách khoa Hà Nội xem thông tin tuyển sinh đại học chính quy năm 2026.");

        WebDocument titleMatch = createDoc(
                2L,
                "https://ts.hust.edu.vn/tuyen-sinh-2026",
                "ts.hust.edu.vn",
                "Tuyển sinh đại học chính quy năm 2026",
                "Đề án tuyển sinh Đại học Bách khoa Hà Nội",
                "Chi tiết chỉ tiêu và phương thức xét tuyển tài năng, điểm thi đánh giá tư duy.");

        indexerService.indexBatch(List.of(contentOnlyMatch, titleMatch));

        SearchResponse response = searchService.search(new SearchRequest("tuyển sinh đại học", null, 0, 10));

        assertEquals(2L, response.getTotalHits());
        assertEquals(2, response.getHits().size());

        SearchHitDto topHit = response.getHits().get(0);
        SearchHitDto secondHit = response.getHits().get(1);
        assertEquals("https://ts.hust.edu.vn/tuyen-sinh-2026", topHit.getUrl());
        assertTrue(topHit.getScore() > secondHit.getScore(),
                "Title-matched document should have a higher BM25 score than content-only match");
        assertNotNull(secondHit.getSnippet());
        assertTrue(secondHit.getSnippet().contains("<mark>"),
                "Expected highlighted <mark> tag in snippet: " + secondHit.getSnippet());
    }

    @Test
    void supportsUnaccentedVietnameseQueriesAndSubdomainFiltering() {
        indexSampleDocuments();

        SearchResponse unaccented = searchService.search(new SearchRequest("tri tue nhan tao", null, 0, 10));
        assertEquals(1L, unaccented.getTotalHits());
        assertEquals("https://soict.hust.edu.vn/ai-research", unaccented.getHits().get(0).getUrl());

        SearchResponse filteredHit = searchService.search(
                new SearchRequest("Bách khoa Hà Nội", "SOICT.HUST.EDU.VN", 0, 10));
        assertEquals(1L, filteredHit.getTotalHits());
        assertEquals("soict.hust.edu.vn", filteredHit.getHits().get(0).getSubdomain());

        SearchResponse filteredMiss = searchService.search(
                new SearchRequest("trí tuệ nhân tạo", "ts.hust.edu.vn", 0, 10));
        assertEquals(0L, filteredMiss.getTotalHits());
        assertTrue(filteredMiss.getHits().isEmpty());
    }

    @Test
    void paginatesResultsAndHandlesSpecialQueryCharactersGracefully() {
        indexSampleDocuments();

        SearchResponse page0 = searchService.search(new SearchRequest("Bách khoa", null, 0, 1));
        SearchResponse page1 = searchService.search(new SearchRequest("Bách khoa", null, 1, 1));

        assertEquals(2L, page0.getTotalHits());
        assertEquals(1, page0.getHits().size());
        assertEquals(1, page1.getHits().size());
        assertTrue(!page0.getHits().get(0).getUrl().equals(page1.getHits().get(0).getUrl()));

        SearchResponse escapedQuery = searchService.search(
                new SearchRequest("Bách khoa: [2026] (Hà Nội) + * ?", null, 0, 10));
        assertTrue(escapedQuery.getTotalHits() >= 1L);
    }

    @Test
    void validatesPaginationAndExposesRestEndpoints() {
        indexSampleDocuments();

        assertThrows(IllegalArgumentException.class, () ->
                searchService.search(new SearchRequest("Bách khoa", null, -1, 10)));
        assertThrows(IllegalArgumentException.class, () ->
                searchService.search(new SearchRequest("Bách khoa", null, 0, 0)));

        ResponseEntity<?> okResponse = searchController.search("tuyen sinh", null, 0, 10);
        assertEquals(HttpStatus.OK, okResponse.getStatusCode());
        SearchResponse body = (SearchResponse) okResponse.getBody();
        assertNotNull(body);
        assertEquals(1L, body.getTotalHits());

        ResponseEntity<?> badResponse = searchController.search("tuyen sinh", null, -1, 10);
        assertEquals(HttpStatus.BAD_REQUEST, badResponse.getStatusCode());
    }

    @Test
    void supportsExactPhraseQueriesAndRanksAccentedMatchHigherThanUnaccented() {
        WebDocument accentedDoc = createDoc(
                100L,
                "https://soict.hust.edu.vn/ai-accented",
                "soict.hust.edu.vn",
                "Nghiên cứu trí tuệ nhân tạo",
                "Phòng thí nghiệm trí tuệ nhân tạo",
                "Các đề tài trí tuệ nhân tạo tại trường.");

        WebDocument unaccentedDoc = createDoc(
                101L,
                "https://soict.hust.edu.vn/ai-unaccented",
                "soict.hust.edu.vn",
                "Nghien cuu tri tue nhan tao",
                "Phong thi nghiem tri tue nhan tao",
                "Cac de tai tri tue nhan tao tai truong.");

        indexerService.indexBatch(List.of(accentedDoc, unaccentedDoc));

        SearchResponse phraseAccented = searchService.search(new SearchRequest("\"trí tuệ nhân tạo\"", null, 0, 10));
        assertTrue(phraseAccented.getTotalHits() >= 1L);
        assertEquals("https://soict.hust.edu.vn/ai-accented", phraseAccented.getHits().getFirst().getUrl());

        SearchResponse phraseUnaccented = searchService.search(new SearchRequest("\"tri tue nhan tao\"", null, 0, 10));
        assertEquals(2L, phraseUnaccented.getTotalHits());

        SearchResponse rankingCheck = searchService.search(new SearchRequest("trí tuệ nhân tạo", null, 0, 10));
        assertEquals(2L, rankingCheck.getTotalHits());
        assertEquals("https://soict.hust.edu.vn/ai-accented", rankingCheck.getHits().get(0).getUrl());
        assertTrue(rankingCheck.getHits().get(0).getScore() > rankingCheck.getHits().get(1).getScore(),
                "Accented match must outrank unaccented-only match");
    }

    @Test
    void acceptsQueryOnlyJsonAndSerializesNullWhenNoSuggestionIsNeeded() {
        indexSampleDocuments();
        JsonMapper mapper = new JsonMapper();
        SearchRequest request = mapper.readValue("""
                {"q":"sihn"}
                """, SearchRequest.class);
        SearchResponse response = searchService.search(request);
        assertEquals(0, response.getPage());
        assertEquals(10, response.getSize());
        assertEquals("sinh", mapper.valueToTree(response).get("suggestedQuery").asString());
        request.setQ("sinh");
        assertTrue(mapper.valueToTree(searchService.search(request)).get("suggestedQuery").isNull());
    }

    @Test
    void suggestsSpellingWithoutChangingTheSearchOrItsFilters() {
        indexSampleDocuments();
        indexerService.indexDocument(createDoc(30L, "https://hust.edu.vn/hb", "hust.edu.vn",
                "Học bổng sinh viên", "Thông tin học phí", "Sinh viên đăng ký học bổng."));
        assertSuggestion("tuyển sihn đại học", "tuyển sinh đại học");
        assertSuggestion("học bổng sinh viêen", "học bổng sinh viên");
        assertSuggestion("đại học bách khoaa", "đại học bách khoa");
        assertSuggestion("tuyen sinhh dai hoc", "tuyen sinh dai hoc");
        assertSuggestion("học phí", null);
        assertSuggestion("hoc phi", null);
        assertSuggestion("sihn  viêen", "sinh  viên");
        assertSuggestion("sihn  HUST IT3011 2026", "sinh  HUST IT3011 2026");

        SearchResponse response = (SearchResponse) searchController.search("sihn", "ts.hust.edu.vn", 0, 5).getBody();
        assertNotNull(response);
        assertEquals("sinh", response.getSuggestedQuery());
        assertEquals("sihn", response.getQuery());
        assertEquals(0, response.getTotalHits());
        assertEquals("ts.hust.edu.vn", response.getSubdomain());
        assertTrue(searchService.search(new SearchRequest("sinh", "ts.hust.edu.vn", 0, 5)).getTotalHits() > 0);
    }

    @Test
    void leavesProperNamesSyntaxAndUnknownDistantWordsAlone() {
        indexSampleDocuments();
        for (String query : List.of("SOICT", "HUST", "IT3011", "SIHN", "Sihn", "Sihn123", "2026",
                "https://sihn.vn", "sihn.vn", "title:sihn", "\"sihn\"", "sihn AND hoc",
                "sihn*", "sihn~1", "zzzzz", "sihn OR hoc", "+sihn", "a".repeat(257))) {
            assertSuggestion(query, null);
        }
    }

    @Test
    void refreshesBothDictionariesOnCommitAndKeepsKnownWordsWithWeakContext() {
        assertSuggestion("sihn", null);
        indexSampleDocuments();
        assertSuggestion("sihn", "sinh");
        indexerService.indexDocument(createDoc(40L, "https://hust.edu.vn/a", "hust.edu.vn",
                "sihn", "", ""));
        assertSuggestion("sihn", null);
        assertSuggestion("sihn đại học", null);
        indexerService.indexDocument(createDoc(40L, "https://hust.edu.vn/a", "hust.edu.vn",
                "sinh", "", ""));
        assertSuggestion("sihn", "sinh");
        assertSuggestion("sihn đại học", "sinh đại học");
    }

    @Test
    void contextualSpellingUsesNeighboringWordsAndPreservesOriginalQuery() {
        indexerService.indexBatch(List.of(
                rankedDoc(1, "Thông tin tuyển sinh"),
                rankedDoc(2, "Tuyển sinh năm nay"),
                rankedDoc(3, "Tuyển sinh đại học"),
                rankedDoc(4, "Xinh đẹp"),
                rankedDoc(5, "Học phí"),
                rankedDoc(6, "Xem phim phim phim phim phim")));
        assertSuggestion("tuyển xinh", "tuyển sinh");
        assertSuggestion("tuyển  xinh đại học", "tuyển  sinh đại học");
        assertSuggestion("xinh đẹp", null);
        assertSuggestion("xinh", null);
        assertSuggestion("Tuyển Xinh", null);
        assertSuggestion("IT1 học phii 2026", "IT1 học phí 2026");
        assertSuggestion("hoc phii", "hoc phi");
        assertSuggestion("học phí", null);
        assertSuggestion("tuyển sihn", "tuyển sinh");
        assertSuggestion("\"tuyển xinh\"", null);
    }

    @Test
    void trigramBreaksTiedPairsAndContextRefreshesAfterDocumentUpdates() {
        indexerService.indexBatch(List.of(
                rankedDoc(1, "alpha matrix omega"),
                rankedDoc(2, "alpha matric beta"),
                rankedDoc(3, "beta matric omega")));
        assertSuggestion("alpha matriz", null);
        assertSuggestion("alpha matriz omega", "alpha matrix omega");
        indexerService.indexDocument(rankedDoc(1, "alpha matric omega"));
        assertSuggestion("alpha matriz omega", "alpha matric omega");
    }

    @Test
    void usesFrequencyToBreakTiesButRejectsAmbiguousOrDistantMatches() {
        indexerService.indexDocument(createDoc(1L, "https://hust.edu.vn/a", "hust.edu.vn",
                "matrix", "matric", "alphabet"));
        assertSuggestion("matriz", null);
        assertSuggestion("alphabxx", "alphabet");
        assertSuggestion("alphaxxx", null);
        indexerService.indexDocument(createDoc(2L, "https://hust.edu.vn/b", "hust.edu.vn",
                "matrix", "matrix", "matrix matrix matrix"));
        assertSuggestion("matriz", "matrix");
    }

    @Test
    void foldedCoverageAndPhraseBoostRespectExplicitSyntaxAndYear() {
        indexerService.indexBatch(List.of(
                rankedDoc(1, "Học ngành vật lý"),
                rankedDoc(2, "Phí đăng ký học"),
                rankedDoc(3, "Học phí năm 2026")));
        var response = searchService.search(new SearchRequest("hoc phi", null, 0, 10));
        assertEquals(2, response.getTotalHits());
        assertEquals("Học phí năm 2026", response.getHits().getFirst().getTitle());
        assertEquals(3, searchService.search(new SearchRequest("hoc OR phi", null, 0, 10)).getTotalHits());
        assertEquals(0, searchService.search(new SearchRequest("hoc phi 2025", null, 0, 10)).getTotalHits());
    }

    @Test
    void expansionCountsAsOneAlternativeAndPreservesQuotedIntent() {
        indexerService.indexBatch(List.of(rankedDoc(1, "Ký túc xá"), rankedDoc(2, "Trí tuệ nhân tạo")));
        assertEquals(1, searchService.search(new SearchRequest("KTX", null, 0, 10)).getTotalHits());
        assertEquals(0, searchService.search(new SearchRequest("\"KTX\"", null, 0, 10)).getTotalHits());
        assertEquals(1, searchService.search(new SearchRequest("AI", null, 0, 10)).getTotalHits());
        assertEquals(0, searchService.search(new SearchRequest("ai", null, 0, 10)).getTotalHits());
    }

    @Test
    void pageRankBreaksTextTiesBeforePaginationAndCanBeDisabled() {
        indexerService.indexBatch(List.of(rankedDoc(1, "robotics"), rankedDoc(2, "robotics")));
        var ranks = org.mockito.Mockito.mock(PageRankService.class);
        String a = "https://hust.edu.vn/1";
        String b = "https://hust.edu.vn/2";
        org.mockito.Mockito.when(ranks.snapshot()).thenReturn(java.util.Map.of(a, 0.1, b, 0.9));
        var enhanced = new SearchServiceImpl(directory, vietnameseAnalyzer, ranks, true);
        var baseline = new SearchServiceImpl(directory, vietnameseAnalyzer, ranks, false);
        var first = new SearchRequest("robotics", null, 0, 1);
        assertEquals(a, baseline.search(first).getHits().getFirst().getUrl());
        assertEquals(b, enhanced.search(first).getHits().getFirst().getUrl());
        assertEquals(a, enhanced.search(new SearchRequest("robotics", null, 1, 1)).getHits().getFirst().getUrl());
    }

    private WebDocument rankedDoc(long id, String title) {
        return createDoc(id, "https://hust.edu.vn/" + id, "hust.edu.vn", title, "", "");
    }

    private void assertSuggestion(String query, String expected) {
        SearchResponse result = (SearchResponse) searchController
                .searchPost(new SearchRequest(query, null, 0, 10)).getBody();
        assertNotNull(result);
        assertEquals(query, result.getQuery());
        assertEquals(expected, result.getSuggestedQuery(), query);
    }

    private void indexSampleDocuments() {
        WebDocument doc1 = createDoc(
                10L,
                "https://ts.hust.edu.vn/tuyen-sinh",
                "ts.hust.edu.vn",
                "Thông tin tuyển sinh Đại học Bách khoa Hà Nội",
                "Cổng thông tin tuyển sinh đại học chính quy",
                "Đại học Bách khoa Hà Nội công bố phương thức tuyển sinh đại học năm 2026.");

        WebDocument doc2 = createDoc(
                20L,
                "https://soict.hust.edu.vn/ai-research",
                "soict.hust.edu.vn",
                "Nghiên cứu Trí tuệ nhân tạo tại Trường CNTT&TT",
                "Trường Công nghệ Thông tin và Truyền thông - Đại học Bách khoa Hà Nội",
                "Các nhóm nghiên cứu về trí tuệ nhân tạo, học máy và khoa học dữ liệu tại Bách khoa Hà Nội.");

        indexerService.indexBatch(List.of(doc1, doc2));
    }

    private static WebDocument createDoc(
            Long id,
            String url,
            String subdomain,
            String title,
            String description,
            String cleanContent) {
        WebDocument doc = new WebDocument();
        doc.setId(id);
        doc.setUrl(url);
        doc.setSubdomain(subdomain);
        doc.setTitle(title);
        doc.setDescription(description);
        doc.setCleanContent(cleanContent);
        doc.setCrawledAt(CRAWLED_AT);
        doc.setUpdatedAt(CRAWLED_AT);
        return doc;
    }
}
