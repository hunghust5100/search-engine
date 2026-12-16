package com.matrix.search.crawler.robots;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RobotsRulesTest {

    @Test
    void matchesWildcardAndEndAnchorWithoutChangingPlainPrefixRules() {
        RobotsRules rules = new RobotsRules(List.of(
                new RobotsRules.Rule("/saved$", false),
                new RobotsRules.Rule("/reports/*/draft$", false),
                new RobotsRules.Rule("/restricted", false)), 0);

        assertThat(rules.isAllowed("/saved")).isFalse();
        assertThat(rules.isAllowed("/saved/")).isTrue();
        assertThat(rules.isAllowed("/reports/2026/december/draft")).isFalse();
        assertThat(rules.isAllowed("/reports/2026/december/draft?preview=no")).isTrue();
        assertThat(rules.isAllowed("/restricted/article")).isFalse();
    }

    @Test
    void matchesEncodedUnreservedAndUnicodeOctetsAndPreservesEncodedSeparators() {
        RobotsRules rules = new RobotsRules(List.of(
                new RobotsRules.Rule("/việt/%62", false),
                new RobotsRules.Rule("/việt/blog", true),
                new RobotsRules.Rule("/literal%2Fslash", false),
                new RobotsRules.Rule("/literal%2Astar", false)), 0);

        assertThat(rules.isAllowed("/vi%e1%bb%87t/book")).isFalse();
        assertThat(rules.isAllowed("/vi%E1%BB%87t/blog")).isTrue();
        assertThat(rules.isAllowed("/literal%2fslash")).isFalse();
        assertThat(rules.isAllowed("/literal/slash")).isTrue();
        assertThat(rules.isAllowed("/literal*star")).isFalse();
    }
}
