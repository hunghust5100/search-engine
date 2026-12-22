package com.matrix.search.nlp.normalizer;

import org.junit.jupiter.api.Test;

import java.text.Normalizer;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VietnameseTextNormalizerTest {

    @Test
    void normalizesNfdToNfcAndStripsInvisibleAndControlChars() {
        String nfd = Normalizer.normalize("Trường Đại học", Normalizer.Form.NFD);
        String noisy = "\uFEFF" + nfd + "\u200B\u00AD\u0007Bách\u0000khoa";

        String normalized = VietnameseTextNormalizer.normalizeForSegmentation(noisy);
        assertEquals("Trường Đại học Bách khoa", normalized);
        assertEquals(Normalizer.normalize(normalized, Normalizer.Form.NFC), normalized);
    }

    @Test
    void normalizesUnicodeDashesAndSplitsCompoundPlaceHyphens() {
        String text = "Hà Nội–Huế—TP. Hồ Chí Minh; Mát-xcơ-va; ô-tô; ET−E4; 2025–2026";
        String normalized = VietnameseTextNormalizer.normalizeForSegmentation(text);

        assertEquals("Hà Nội - Huế - TP. Hồ Chí Minh; Mát-xcơ-va; ô-tô; ET-E4; 2025-2026", normalized);
    }

    @Test
    void unifiesTonePlacementToNewStyleAndPreservesCaseAndClosedSyllables() {
        assertEquals("hoà", VietnameseTextNormalizer.normalizeTonePlacement("hòa"));
        assertEquals("hoá", VietnameseTextNormalizer.normalizeTonePlacement("hóa"));
        assertEquals("hoả", VietnameseTextNormalizer.normalizeTonePlacement("hỏa"));
        assertEquals("hoã", VietnameseTextNormalizer.normalizeTonePlacement("hõa"));
        assertEquals("hoạ", VietnameseTextNormalizer.normalizeTonePlacement("họa"));
        assertEquals("khoẻ", VietnameseTextNormalizer.normalizeTonePlacement("khỏe"));
        assertEquals("thuỷ", VietnameseTextNormalizer.normalizeTonePlacement("thủy"));
        assertEquals("tuý", VietnameseTextNormalizer.normalizeTonePlacement("túy"));
        assertEquals("quý", VietnameseTextNormalizer.normalizeTonePlacement("qúy"));

        assertEquals("HOÀ", VietnameseTextNormalizer.normalizeTonePlacement("HÒA"));
        assertEquals("Thuỷ_lợi", VietnameseTextNormalizer.normalizeTonePlacement("Thủy_lợi"));
        assertEquals("Hoà_bình", VietnameseTextNormalizer.normalizeTonePlacement("Hòa_bình"));

        // Closed syllables must remain untouched
        assertEquals("toán hoàn hoạt thuận quyền",
                VietnameseTextNormalizer.normalizeTonePlacement("toán hoàn hoạt thuận quyền"));
    }

    @Test
    void handlesDotsInAbbreviationsDomainsAndNumbers() {
        assertEquals(List.of("tp"), VietnameseTextNormalizer.normalizeToken("tp."));
        assertEquals(List.of("usa"), VietnameseTextNormalizer.normalizeToken("u.s.a."));
        assertEquals(List.of("pgs", "ts"), VietnameseTextNormalizer.normalizeToken("pgs.ts."));
        assertEquals(List.of("gs", "ts"), VietnameseTextNormalizer.normalizeToken("gs.ts"));
        assertEquals(List.of("hust.edu.vn"), VietnameseTextNormalizer.normalizeToken("hust.edu.vn"));
        assertEquals(List.of("8.5"), VietnameseTextNormalizer.normalizeToken("8.5"));
        assertEquals(List.of("1.2.3"), VietnameseTextNormalizer.normalizeToken("1.2.3"));
        assertTrue(VietnameseTextNormalizer.normalizeToken("...").isEmpty());
    }

    @Test
    void handlesHyphensInWordsRangesCodesAndCompoundPlaces() {
        assertEquals(List.of("mátxcơva"), VietnameseTextNormalizer.normalizeToken("mát-xcơ-va"));
        assertEquals(List.of("ôtô"), VietnameseTextNormalizer.normalizeToken("ô-tô"));
        assertEquals(List.of("ete4"), VietnameseTextNormalizer.normalizeToken("et-e4"));
        assertEquals(List.of("2025", "2026"), VietnameseTextNormalizer.normalizeToken("2025-2026"));
        assertEquals(List.of("hà_nội", "huế"), VietnameseTextNormalizer.normalizeToken("hà_nội-huế"));
        assertTrue(VietnameseTextNormalizer.normalizeToken("---").isEmpty());
    }

    @Test
    void removeAccentsStripsDiacriticsAndConvertsD() {
        assertEquals("Truong Dai hoc Bach khoa Ha Noi - DHBKHN",
                VietnameseTextNormalizer.removeAccents("Trường Đại học Bách khoa Hà Nội - ĐHBKHN"));
        assertEquals("", VietnameseTextNormalizer.removeAccents(null));
        assertEquals("", VietnameseTextNormalizer.removeAccents(""));
    }
}
