package com.matrix.search.nlp;

import com.matrix.search.common.LuceneFields;
import com.matrix.search.config.VnNlpConfig;
import com.matrix.search.nlp.analyzer.VietnameseAnalyzer;
import com.matrix.search.nlp.service.VietnameseNlpService;
import com.matrix.search.nlp.service.VietnameseNlpServiceImpl;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.queryparser.classic.MultiFieldQueryParser;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.highlight.Highlighter;
import org.apache.lucene.search.highlight.QueryScorer;
import org.apache.lucene.search.highlight.SimpleHTMLFormatter;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringJUnitConfig({VnNlpConfig.class, VietnameseNlpServiceImpl.class, VietnameseAnalyzer.class})
class VietnameseNlpAndAnalyzerTest {

    @Autowired
    private VietnameseNlpService nlpService;

    @Autowired
    private VietnameseAnalyzer vietnameseAnalyzer;

    @Test
    void segmentShouldJoinVietnameseCompoundWords() {
        String input = "Trường Đại học Bách khoa Hà Nội tuyển sinh công nghệ thông tin năm 2026.";
        String segmented = nlpService.segment(input);

        assertTrue(segmented.contains("Đại_học"), "Expected 'Đại_học' in: " + segmented);
        assertTrue(segmented.contains("Bách_khoa"), "Expected 'Bách_khoa' in: " + segmented);
        assertTrue(segmented.contains("Hà_Nội"), "Expected 'Hà_Nội' in: " + segmented);
        assertTrue(segmented.contains("tuyển_sinh"), "Expected 'tuyển_sinh' in: " + segmented);
    }

    @Test
    void removeAccentsShouldStripDiacriticsAndConvertD() {
        String input = "Trường Đại học Bách khoa Hà Nội - ĐHBKHN";
        String unaccented = nlpService.removeAccents(input);

        assertEquals("Truong Dai hoc Bach khoa Ha Noi - DHBKHN", unaccented);
    }

    @Test
    void tokenizeShouldPreserveStopwordsAndStripPunctuation() {
        String input = "Bộ Giáo dục và Đào tạo! Từ Hà Nội đến Huế.";
        List<String> tokens = nlpService.tokenize(input);

        assertTrue(tokens.contains("bộ"), "Expected stopword 'bộ' preserved in: " + tokens);
        assertTrue(tokens.contains("và"), "Expected stopword 'và' preserved in: " + tokens);
        assertTrue(tokens.contains("từ"), "Expected stopword 'từ' preserved in: " + tokens);
        assertTrue(tokens.contains("đến"), "Expected stopword 'đến' preserved in: " + tokens);
        assertFalse(tokens.contains("!"));
        assertFalse(tokens.contains("."));
    }

    @Test
    void analyzerShouldKeepAccentedAndFoldedFieldsSeparateWithSequentialPositions() throws IOException {
        String text = "Đại học Bách khoa Hà Nội";

        List<String> accentedTerms = analyzeTerms(LuceneFields.CONTENT, text);
        assertTrue(accentedTerms.contains("đại_học"), "Expected 'đại_học' in: " + accentedTerms);
        assertTrue(accentedTerms.contains("bách_khoa"), "Expected 'bách_khoa' in: " + accentedTerms);
        assertFalse(accentedTerms.contains("dai_hoc"), "Accented field must not contain unaccented tokens: " + accentedTerms);
        assertFalse(accentedTerms.contains("đại"), "Accented field must not duplicate syllables at posInc=0: " + accentedTerms);

        List<String> foldedTerms = new ArrayList<>();
        try (TokenStream ts = vietnameseAnalyzer.tokenStream(LuceneFields.CONTENT_FOLDED, text)) {
            CharTermAttribute termAttr = ts.addAttribute(CharTermAttribute.class);
            OffsetAttribute offsetAttr = ts.addAttribute(OffsetAttribute.class);
            PositionIncrementAttribute posIncrAttr = ts.addAttribute(PositionIncrementAttribute.class);
            ts.reset();
            while (ts.incrementToken()) {
                foldedTerms.add(termAttr.toString());
                assertEquals(1, posIncrAttr.getPositionIncrement(),
                        "Folded syllables must have sequential posInc=1 for phrase queries");
                assertTrue(offsetAttr.startOffset() >= 0);
                assertTrue(offsetAttr.endOffset() >= offsetAttr.startOffset());
                assertTrue(offsetAttr.endOffset() <= text.length());
            }
            ts.end();
        }

        assertEquals(List.of("dai", "hoc", "bach", "khoa", "ha", "noi"), foldedTerms);
    }

    @Test
    void analyzerShouldNormalizeDotsHyphensAndToneVariants() throws IOException {
        String text = "TP. Hà Nội, U.S.A., Mát-xcơ-va, Hà Nội-Huế-TP. Hồ Chí Minh, hust.edu.vn";
        List<String> tokens = analyzeTerms(LuceneFields.CONTENT, text);

        assertTrue(tokens.contains("tp"), "Expected 'tp' in: " + tokens);
        assertTrue(tokens.contains("usa"), "Expected 'usa' in: " + tokens);
        assertTrue(tokens.contains("mátxcơva"), "Expected 'mátxcơva' in: " + tokens);
        assertTrue(tokens.contains("hà_nội"), "Expected 'hà_nội' in: " + tokens);
        assertTrue(tokens.contains("huế"), "Expected 'huế' in: " + tokens);
        assertTrue(tokens.contains("hust.edu.vn"), "Expected 'hust.edu.vn' in: " + tokens);

        List<String> oldTone = analyzeTerms(LuceneFields.CONTENT, "Đại học Thủy lợi");
        List<String> newTone = analyzeTerms(LuceneFields.CONTENT, "Đại học Thuỷ lợi");
        assertEquals(newTone, oldTone);
    }

    @Test
    void analyzerShouldBeReusableAcrossMultipleInputs() throws IOException {
        List<String> first = analyzeTerms(LuceneFields.CONTENT, "Tuyển sinh đại học");
        List<String> second = analyzeTerms(LuceneFields.CONTENT, "Học bổng sinh viên");

        assertTrue(first.contains("tuyển_sinh"));
        assertFalse(first.contains("học_bổng"));
        assertTrue(second.contains("học_bổng"));
        assertTrue(second.contains("sinh_viên"));
        assertFalse(second.contains("tuyển_sinh"));
    }

    @Test
    void luceneIndexAndSearchShouldSupportAccentedUnaccentedAndPhraseQueries() throws Exception {
        String content = "Thông báo tuyển sinh Đại học Bách khoa Hà Nội ngành Khoa học máy tính năm 2026.";

        try (Directory directory = new ByteBuffersDirectory()) {
            IndexWriterConfig config = new IndexWriterConfig(vietnameseAnalyzer);
            try (IndexWriter writer = new IndexWriter(directory, config)) {
                Document doc = new Document();
                doc.add(new TextField(LuceneFields.CONTENT, content, Field.Store.YES));
                doc.add(new TextField(LuceneFields.CONTENT_FOLDED, content, Field.Store.NO));
                writer.addDocument(doc);
                writer.commit();
            }

            try (DirectoryReader reader = DirectoryReader.open(directory)) {
                IndexSearcher searcher = new IndexSearcher(reader);
                MultiFieldQueryParser parser = new MultiFieldQueryParser(
                        new String[]{LuceneFields.CONTENT, LuceneFields.CONTENT_FOLDED},
                        vietnameseAnalyzer,
                        Map.of(LuceneFields.CONTENT, 1.0f, LuceneFields.CONTENT_FOLDED, 0.5f));

                // 1. Accented query + Highlighter check
                Query accentedQuery = parser.parse("tuyển sinh Đại học Bách khoa");
                TopDocs accentedHits = searcher.search(accentedQuery, 10);
                assertEquals(1, accentedHits.totalHits.value());

                Highlighter highlighter = new Highlighter(
                        new SimpleHTMLFormatter("<mark>", "</mark>"),
                        new QueryScorer(accentedQuery));
                String snippet = highlighter.getBestFragment(vietnameseAnalyzer, LuceneFields.CONTENT, content);
                assertNotNull(snippet);
                assertTrue(snippet.contains("<mark>"), "Expected highlight markup in snippet: " + snippet);

                // 2. Unaccented query
                Query unaccentedQuery = parser.parse("tuyen sinh dai hoc bach khoa");
                TopDocs unaccentedHits = searcher.search(unaccentedQuery, 10);
                assertEquals(1, unaccentedHits.totalHits.value());

                // 3. Exact phrase queries (accented & unaccented)
                QueryParser accentedParser = new QueryParser(LuceneFields.CONTENT, vietnameseAnalyzer);
                QueryParser foldedParser = new QueryParser(LuceneFields.CONTENT_FOLDED, vietnameseAnalyzer);
                assertEquals(1, searcher.search(accentedParser.parse("\"Đại học Bách khoa\""), 10).totalHits.value());
                assertEquals(1, searcher.search(foldedParser.parse("\"dai hoc bach khoa\""), 10).totalHits.value());
                assertEquals(0, searcher.search(foldedParser.parse("\"bach hoc dai\""), 10).totalHits.value());
            }
        }
    }

    @Test
    void segmentShouldNotMergeAcrossNewlinesAndShouldHandleToneVariants() throws IOException {
        String multiline = "Thông báo tuyển sinh\nĐại học Thủy lợi và Đại học Bách khoa";
        String segmented = nlpService.segment(multiline);

        assertFalse(segmented.contains("tuyển_sinh_Đại_học"));
        assertTrue(segmented.contains("Đại_học"));
        assertTrue(segmented.contains("Bách_khoa"));

        List<String> terms = analyzeTerms(LuceneFields.CONTENT_FOLDED, multiline);
        assertTrue(terms.contains("thuy"));
        assertTrue(terms.contains("loi"));
    }

    private List<String> analyzeTerms(String field, String text) throws IOException {
        List<String> terms = new ArrayList<>();
        try (TokenStream ts = vietnameseAnalyzer.tokenStream(field, text)) {
            CharTermAttribute termAttr = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) {
                terms.add(termAttr.toString());
            }
            ts.end();
        }
        return terms;
    }
}
