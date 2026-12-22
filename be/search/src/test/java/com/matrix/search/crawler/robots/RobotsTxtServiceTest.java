package com.matrix.search.crawler.robots;

import com.matrix.search.config.CrawlerConfig;
import com.matrix.search.crawler.domain.DomainOutcome;
import com.matrix.search.crawler.filter.UrlFilter;
import com.matrix.search.crawler.robots.RobotsTxtService.Decision;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RobotsTxtServiceTest {

    private final AtomicInteger responseStatus = new AtomicInteger(200);
    private final AtomicInteger redirectedRequests = new AtomicInteger();
    private HttpServer server;
    private RobotsTxtService robots;
    private String url;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        url = origin + "/public";
        // The production filter only permits default ports. Permit the test server's bound port.
        UrlFilter filter = mock(UrlFilter.class);
        when(filter.normalizeAndFilter(url, null, "hust.edu.vn")).thenReturn(Optional.of(url));
        when(filter.normalizeAndFilter("http://localhost:" + server.getAddress().getPort() + "/other-robots",
                origin + "/robots.txt", "hust.edu.vn"))
                .thenReturn(Optional.of("http://localhost:" + server.getAddress().getPort() + "/other-robots"));
        robots = new RobotsTxtService(new CrawlerConfig(), filter);

        server.createContext("/robots.txt", exchange -> {
            try (exchange) {
                int status = responseStatus.get();
                if (status == 302) {
                    exchange.getResponseHeaders().set("Location",
                            "http://localhost:" + server.getAddress().getPort() + "/other-robots");
                }
                if (status == 200) {
                    byte[] body = "User-agent: *\nDisallow: /public\n".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    exchange.sendResponseHeaders(status, -1);
                }
            }
        });
        server.createContext("/other-robots", exchange -> {
            try (exchange) {
                redirectedRequests.incrementAndGet();
                exchange.sendResponseHeaders(404, -1);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void distinguishesAnExplicitDenialRateLimitingAndHttpFailure() {
        assertThat(check()).isEqualTo(new Decision(false, 0, DomainOutcome.ROBOTS_DENIED, 200));
        responseStatus.set(429);
        robots.clearCache();
        assertThat(check()).isEqualTo(new Decision(false, 0, DomainOutcome.ROBOTS_RATE_LIMITED, 429));
        responseStatus.set(503);
        robots.clearCache();
        assertThat(check()).isEqualTo(new Decision(false, 0, DomainOutcome.ROBOTS_HTTP_ERROR, 503));
        responseStatus.set(404);
        robots.clearCache();
        assertThat(check().allowed()).isTrue();
    }

    @Test
    void blocksOffPolicyRedirectsBeforeMakingTheNextRequest() {
        responseStatus.set(302);

        assertThat(check()).isEqualTo(new Decision(false, 0, DomainOutcome.ROBOTS_REDIRECT_REJECTED, 302));
        assertThat(redirectedRequests.get()).isZero();
    }

    @Test
    void categorizesConnectionFailureWithoutPermittingPages() {
        server.stop(0);
        server = null;

        assertThat(check()).isEqualTo(new Decision(false, 0, DomainOutcome.ROBOTS_NETWORK_ERROR, null));
    }

    private Decision check() {
        return robots.check(url, "127.0.0.1"::equals, "InventoryTest/1", 1000, "hust.edu.vn");
    }
}
