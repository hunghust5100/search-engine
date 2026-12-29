package com.matrix.search.common;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LuceneFieldsTest {

    @Test
    void returnsShortAndExactLengthTextUnchanged() {
        String shortText = "Đại học Bách khoa Hà Nội";
        assertThat(LuceneFields.contentLead(shortText)).isEqualTo(shortText);
        assertThat(LuceneFields.contentLead(null)).isNull();

        String exact = "a".repeat(LuceneFields.CONTENT_LEAD_LENGTH);
        assertThat(LuceneFields.contentLead(exact)).isEqualTo(exact);
    }

    @Test
    void cutsLongTextAtTheLastSpaceWithinTheWindow() {
        String text = "Đại học Bách khoa Hà Nội ".repeat(40) + "tail";
        int lastSpace = text.lastIndexOf(' ', LuceneFields.CONTENT_LEAD_LENGTH);

        String lead = LuceneFields.contentLead(text);

        assertThat(lead).isEqualTo(text.substring(0, lastSpace));
        assertThat(lead).doesNotEndWith(" ");
        assertThat(lead.length()).isLessThanOrEqualTo(LuceneFields.CONTENT_LEAD_LENGTH);
    }

    @Test
    void hardCutsAtTheWindowWhenThereIsNoSpace() {
        String vietnamese = "ĐạihọcBáchkhoaHàNội".repeat(60);
        assertThat(vietnamese.length()).isGreaterThan(LuceneFields.CONTENT_LEAD_LENGTH);

        String lead = LuceneFields.contentLead(vietnamese);

        assertThat(lead).isEqualTo(vietnamese.substring(0, LuceneFields.CONTENT_LEAD_LENGTH));
        assertThat(lead).hasSize(LuceneFields.CONTENT_LEAD_LENGTH);
        assertThat(vietnamese).startsWith(lead);
    }

    @Test
    void keepsVietnameseCharactersIntactInASpaceDelimitedLead() {
        String text = "Học phí và tuyển sinh ".repeat(40) + "x";
        int lastSpace = text.lastIndexOf(' ', LuceneFields.CONTENT_LEAD_LENGTH);

        String lead = LuceneFields.contentLead(text);

        assertThat(lead).isEqualTo(text.substring(0, lastSpace));
        assertThat(lead).startsWith("Học phí và tuyển sinh");
        assertThat(lead.length()).isLessThanOrEqualTo(LuceneFields.CONTENT_LEAD_LENGTH);
    }
}
