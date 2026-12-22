package com.matrix.search.crawler.domain;

import com.matrix.search.config.CrawlerConfig;
import com.matrix.search.crawler.dto.CrawlStartRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class DomainPolicyTest {

    @Test
    void treatsRootAndSubdomainsAsExactHostsAndLetsTheBlocklistTakePrecedence() {
        CrawlerConfig config = new CrawlerConfig();
        config.setAllowedHosts(List.of(" HUST.EDU.VN ", "school.hust.edu.vn", "other.hust.edu.vn"));
        config.setBlockedHosts(List.of("school.hust.edu.vn"));

        DomainPolicy policy = DomainPolicy.resolve(config, CrawlStartRequest.builder().build());

        assertThat(policy.allows("hust.edu.vn")).isTrue();
        assertThat(policy.allows("OTHER.HUST.EDU.VN")).isTrue();
        assertThat(policy.allows("school.hust.edu.vn")).isFalse();
        assertThat(policy.allows("sub.other.hust.edu.vn")).isFalse();
    }

    @Test
    void replacesEachListIndependentlyAndAcceptsAnExplicitEmptyList() {
        CrawlerConfig config = new CrawlerConfig();
        config.setAllowedHosts(List.of("hust.edu.vn"));
        config.setBlockedHosts(List.of("school.hust.edu.vn"));

        DomainPolicy policy = DomainPolicy.resolve(config,
                CrawlStartRequest.builder().allowedHosts(List.of()).build());

        assertThat(policy.allows("other.hust.edu.vn")).isTrue();
        assertThat(policy.allows("school.hust.edu.vn")).isFalse();

        DomainPolicy rootBlocked = DomainPolicy.resolve(config, CrawlStartRequest.builder()
                .allowedHosts(List.of())
                .blockedHosts(List.of("hust.edu.vn"))
                .build());
        assertThat(rootBlocked.allows("hust.edu.vn")).isFalse();
        assertThat(rootBlocked.allows("school.hust.edu.vn")).isTrue();
    }

    @Test
    void rejectsUrlsWildcardsAndOffDomainLookalikes() {
        for (String host : List.of("https://hust.edu.vn", "*.hust.edu.vn", "homehust.edu.vn", "hust.edu.vn.example")) {
            CrawlStartRequest request = CrawlStartRequest.builder().allowedHosts(List.of(host)).build();

            assertThatIllegalArgumentException().isThrownBy(() -> DomainPolicy.resolve(new CrawlerConfig(), request))
                    .withMessageContaining("allowedHosts");
        }
    }
}
