package com.matrix.search.crawler.robots;

import com.matrix.search.config.CrawlerConfig;
import com.matrix.search.crawler.domain.DomainOutcome;
import com.matrix.search.crawler.filter.UrlFilter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Fetches, parses and caches {@code robots.txt} rules per origin, scoped to the
 * configured crawler user agent.
 *
 * <p>A missing file permits crawling. Network errors, server errors and explicit access
 * denials block crawling. Groups for the configured bot are combined, with the
 * {@code *} group used when no bot group exists.</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RobotsTxtService {

    private static final int MAX_ROBOTS_BYTES = 512 * 1024;
    private static final int MAX_ROBOTS_REDIRECTS = 5;
    private static final long TEMPORARY_FAILURE_DELAY_MS = TimeUnit.MINUTES.toMillis(1);

    private final CrawlerConfig config;
    private final UrlFilter urlFilter;
    private final ConcurrentHashMap<String, Lookup> rulesByOrigin = new ConcurrentHashMap<>();

    public interface RequestGate {
        /** Returns zero when acquired, otherwise the earliest time the caller should try again. */
        long acquire(String host);

        void release(String host, long startedAt, long retryAt, long crawlDelayMs, Integer httpStatus);
    }

    private static final RequestGate NO_GATE = new RequestGate() {
        @Override
        public long acquire(String host) {
            return 0L;
        }

        @Override
        public void release(String host, long startedAt, long retryAt, long crawlDelayMs, Integer httpStatus) { }
    };

    /**
     * Checks whether the given absolute URL may be fetched under its origin's robots.txt.
     */
    public boolean isAllowed(String url) {
        return check(url, urlFilter::isAllowedHost, config.getUserAgent(),
                config.getTimeoutMs(), config.getAllowedDomainSuffix()).allowed();
    }

    public Decision check(String url, Predicate<String> hostAllowed, String userAgent, int timeoutMs,
                          String allowedDomainSuffix) {
        return check(url, hostAllowed, userAgent, timeoutMs, allowedDomainSuffix, NO_GATE);
    }

    public Decision check(String url, Predicate<String> hostAllowed, String userAgent, int timeoutMs,
                          String allowedDomainSuffix, RequestGate gate) {
        return allowedUrl(url, null, hostAllowed, allowedDomainSuffix)
                .map(uri -> rulesFor(uri, hostAllowed, userAgent, timeoutMs, allowedDomainSuffix, gate)
                        .decide(targetPath(uri)))
                .orElseGet(() -> new Decision(false, 0L, DomainOutcome.ROBOTS_DENIED, null));
    }

    /**
     * Returns the crawl delay (milliseconds) requested by the URL's robots.txt,
     * or 0 when the file is absent or specifies no delay.
     */
    public long crawlDelayMs(String url) {
        return check(url, urlFilter::isAllowedHost, config.getUserAgent(),
                config.getTimeoutMs(), config.getAllowedDomainSuffix()).crawlDelayMs();
    }

    /**
     * Clears cached robots.txt rules so they are re-fetched on the next check.
     */
    public void clearCache() {
        rulesByOrigin.clear();
    }

    private Optional<URI> allowedUrl(String url, String baseUrl, Predicate<String> hostAllowed,
                                     String allowedDomainSuffix) {
        return urlFilter.normalizeAndFilter(url, baseUrl, allowedDomainSuffix)
                .map(URI::create)
                .filter(uri -> hostAllowed.test(uri.getHost()));
    }

    private Lookup rulesFor(URI url, Predicate<String> hostAllowed, String userAgent, int timeoutMs,
                            String allowedDomainSuffix, RequestGate gate) {
        String origin = url.getScheme() + "://" + url.getRawAuthority();
        return rulesByOrigin.compute(origin, (key, previous) -> {
            if (previous != null && (previous.nextUrl() == null || previous.retryAt() > System.currentTimeMillis())) {
                return previous;
            }
            return fetchRules(origin, previous, hostAllowed, userAgent, timeoutMs, allowedDomainSuffix, gate);
        });
    }

    private Lookup fetchRules(String origin, Lookup previous, Predicate<String> hostAllowed, String userAgent,
                              int timeoutMs, String allowedDomainSuffix, RequestGate gate) {
        String robotsUrl = origin + "/robots.txt";
        String currentUrl = previous == null ? robotsUrl : previous.nextUrl();
        Integer redirectStatus = previous == null ? null : previous.redirectStatus();
        int redirects = previous == null ? 0 : previous.redirects();
        while (true) {
            URI uri = URI.create(currentUrl);
            String host = uri.getHost();
            if (!hostAllowed.test(host)) {
                return failedLookup(DomainOutcome.ROBOTS_DENIED, null, redirectStatus);
            }
            long gateDeadline = gate.acquire(host);
            if (gateDeadline > 0) {
                return deferred(null, null, gateDeadline, currentUrl, redirects, redirectStatus);
            }
            long startedAt = System.currentTimeMillis();
            long retryAt = 0L;
            long crawlDelay = 0L;
            Integer status = null;
            try {
                Connection.Response response = Jsoup.connect(currentUrl)
                        .userAgent(userAgent)
                        .timeout(timeoutMs)
                        .ignoreHttpErrors(true)
                        .ignoreContentType(true)
                        .maxBodySize(MAX_ROBOTS_BYTES)
                        .followRedirects(false)
                        .execute();
                status = response.statusCode();
                if (status >= 200 && status < 300 && status != 206) {
                    String body = response.charset("UTF-8").readBody();
                    if (response.isTruncated()) {
                        retryAt = System.currentTimeMillis() + TEMPORARY_FAILURE_DELAY_MS;
                        return deferred(DomainOutcome.ROBOTS_HTTP_ERROR, status, retryAt, currentUrl, redirects,
                                redirectStatus);
                    }
                    RobotsRules rules = parse(body, botToken(userAgent));
                    crawlDelay = rules.crawlDelayMs();
                    return new Lookup(rules, null, status, 0, null, 0, null);
                }
                String retryAfter = response.header("Retry-After");
                boolean rateLimited = status == 429 || (status == 503 && retryAfter != null);
                response.bodyStream().close();
                if (status >= 400 && status < 500 && status != 401 && status != 403 && status != 429) {
                    log.debug("robots.txt at {} returned {}; crawling permitted", robotsUrl, status);
                    return new Lookup(RobotsRules.ALLOW_ALL, null, status, 0, null, 0, null);
                }
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    if (redirectStatus == null) {
                        redirectStatus = status;
                    }
                    Optional<URI> target = allowedUrl(response.header("Location"), currentUrl,
                            hostAllowed, allowedDomainSuffix);
                    if (target.isPresent() && redirects < MAX_ROBOTS_REDIRECTS) {
                        currentUrl = target.get().toASCIIString();
                        redirects++;
                        continue;
                    }
                    return failedLookup(DomainOutcome.ROBOTS_REDIRECT_REJECTED, status, redirectStatus);
                }
                log.info("No usable robots.txt at {} (HTTP {}); crawling disallowed", robotsUrl, status);
                if (status == 401 || status == 403) {
                    return failedLookup(DomainOutcome.ROBOTS_DENIED, status, redirectStatus);
                }
                long now = System.currentTimeMillis();
                retryAt = Math.max(now + TEMPORARY_FAILURE_DELAY_MS,
                        RetryAfter.deadline(retryAfter, now, TEMPORARY_FAILURE_DELAY_MS));
                return deferred(rateLimited ? DomainOutcome.ROBOTS_RATE_LIMITED : DomainOutcome.ROBOTS_HTTP_ERROR,
                        status, retryAt, currentUrl, redirects, redirectStatus);
            } catch (IOException | IllegalArgumentException e) {
                log.info("Unable to read robots.txt at {} ({}). Crawling disallowed.", currentUrl, e.toString());
                retryAt = System.currentTimeMillis() + TEMPORARY_FAILURE_DELAY_MS;
                return deferred(DomainOutcome.ROBOTS_NETWORK_ERROR, status, retryAt, currentUrl, redirects,
                        redirectStatus);
            } finally {
                gate.release(host, startedAt, retryAt, crawlDelay, status);
            }
        }
    }

    private Lookup failedLookup(DomainOutcome outcome, Integer status, Integer redirectStatus) {
        return redirectStatus == null
                ? new Lookup(RobotsRules.disallowAll(), outcome, status, 0, null, 0, null)
                : new Lookup(RobotsRules.disallowAll(), DomainOutcome.ROBOTS_REDIRECT_REJECTED, redirectStatus,
                        0, null, 0, null);
    }

    private Lookup deferred(DomainOutcome outcome, Integer status, long retryAt, String nextUrl, int redirects,
                            Integer redirectStatus) {
        return new Lookup(null, outcome, status, retryAt, nextUrl, redirects, redirectStatus);
    }

    public record Decision(boolean allowed, long crawlDelayMs, DomainOutcome outcome, Integer httpStatus, long retryAt) {
        public Decision(boolean allowed, long crawlDelayMs, DomainOutcome outcome, Integer httpStatus) {
            this(allowed, crawlDelayMs, outcome, httpStatus, 0);
        }
    }

    private record Lookup(RobotsRules rules, DomainOutcome failure, Integer httpStatus, long retryAt, String nextUrl,
                          int redirects, Integer redirectStatus) {
        Decision decide(String path) {
            if (failure != null || retryAt > 0) {
                return new Decision(false, 0L, failure, httpStatus, retryAt);
            }
            boolean allowed = rules.isAllowed(path);
            return new Decision(allowed, rules.crawlDelayMs(), allowed ? null : DomainOutcome.ROBOTS_DENIED,
                    allowed ? null : httpStatus);
        }
    }

    /**
     * Parses a robots.txt body and selects the rule group for the given bot token,
     * falling back to the {@code *} group when no group matches.
     */
    private RobotsRules parse(String body, String botToken) {
        Map<String, Group> groups = new LinkedHashMap<>();
        List<String> currentAgents = new ArrayList<>();
        boolean afterDirective = false;

        if (body.startsWith("\uFEFF")) {
            body = body.substring(1);
        }
        for (String rawLine : body.split("\\R")) {
            String line = stripComment(rawLine).trim();
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String directive = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();

            if ("user-agent".equals(directive)) {
                if (value.isEmpty()) {
                    continue;
                }
                if (afterDirective) {
                    // A directive line ends the previous group header and starts a new group.
                    currentAgents = new ArrayList<>();
                    afterDirective = false;
                }
                currentAgents.add(value.toLowerCase(Locale.ROOT));
                continue;
            }

            switch (directive) {
                case "allow", "disallow" -> {
                    afterDirective = true;
                    for (String agent : currentAgents) {
                        Group group = groups.computeIfAbsent(agent, a -> new Group());
                        if (value.startsWith("/")) {
                            group.rules.add(new RobotsRules.Rule(value, "allow".equals(directive)));
                        }
                    }
                }
                case "crawl-delay" -> {
                    afterDirective = true;
                    long delayMs = parseDelayMs(value);
                    if (delayMs >= 0) {
                        for (String agent : currentAgents) {
                            Group group = groups.computeIfAbsent(agent, a -> new Group());
                            group.crawlDelayMs = Math.max(group.crawlDelayMs, delayMs);
                        }
                    }
                }
                default -> {
                    // Unknown directives are ignored per the robots exclusion protocol.
                }
            }
        }

        Group group = groups.get(botToken);
        if (group == null) {
            group = groups.get("*");
        }
        if (group == null) {
            return RobotsRules.ALLOW_ALL;
        }
        return new RobotsRules(group.rules, group.crawlDelayMs);
    }

    private long parseDelayMs(String value) {
        try {
            double seconds = Double.parseDouble(value);
            return Double.isFinite(seconds) && seconds >= 0
                    ? (long) Math.ceil(seconds * 1000)
                    : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private String targetPath(URI uri) {
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        String query = uri.getRawQuery();
        return query == null ? path : path + "?" + query;
    }

    private String botToken(String userAgent) {
        int slash = userAgent.indexOf('/');
        return (slash > 0 ? userAgent.substring(0, slash) : userAgent).trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Removes an unescaped trailing comment from a robots.txt line.
     */
    private String stripComment(String line) {
        int hash = line.indexOf('#');
        return hash >= 0 ? line.substring(0, hash) : line;
    }

    /** Mutable builder state for one user-agent group while parsing. */
    private static final class Group {
        private final List<RobotsRules.Rule> rules = new ArrayList<>();
        private long crawlDelayMs;
    }
}
