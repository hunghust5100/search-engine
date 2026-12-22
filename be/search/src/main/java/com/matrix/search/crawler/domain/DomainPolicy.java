package com.matrix.search.crawler.domain;

import com.matrix.search.config.CrawlerConfig;
import com.matrix.search.crawler.dto.CrawlStartRequest;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** The immutable host and content rules for one crawl, including a resumed crawl. */
public record DomainPolicy(Set<String> allowedHosts, Set<String> blockedHosts,
                           int minimumQualitySamples, double minimumUsefulRatio) {

    private static final String LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";
    private static final Pattern HOST = Pattern.compile(LABEL + "(?:\\." + LABEL + ")*");

    public DomainPolicy {
        allowedHosts = Set.copyOf(allowedHosts);
        blockedHosts = Set.copyOf(blockedHosts);
        if (minimumQualitySamples < 2) {
            throw new IllegalArgumentException("minimumQualitySamples must be at least 2.");
        }
        if (!Double.isFinite(minimumUsefulRatio) || minimumUsefulRatio < 0 || minimumUsefulRatio > 1) {
            throw new IllegalArgumentException("minimumUsefulRatio must be between 0 and 1.");
        }
    }

    public static DomainPolicy resolve(CrawlerConfig config, CrawlStartRequest request) {
        String suffix = config.getAllowedDomainSuffix().toLowerCase(Locale.ROOT);
        List<String> allowed = request.getAllowedHosts() == null ? config.getAllowedHosts() : request.getAllowedHosts();
        List<String> blocked = request.getBlockedHosts() == null ? config.getBlockedHosts() : request.getBlockedHosts();
        return new DomainPolicy(normalize(allowed, suffix, "allowedHosts"), normalize(blocked, suffix, "blockedHosts"),
                config.getMinimumQualitySamples(), config.getMinimumUsefulRatio());
    }

    /** Applies the exact host lists after the URL has passed the domain suffix check. */
    public boolean allows(String host) {
        if (host == null) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        return !blockedHosts.contains(normalized) && (allowedHosts.isEmpty() || allowedHosts.contains(normalized));
    }

    private static Set<String> normalize(List<String> hosts, String suffix, String field) {
        Set<String> normalized = new HashSet<>();
        for (String value : hosts) {
            String host = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
            if (host.length() > 253 || !HOST.matcher(host).matches()
                    || !(host.equals(suffix) || host.endsWith("." + suffix))) {
                throw new IllegalArgumentException(field + " entries must be exact host names within " + suffix + ".");
            }
            normalized.add(host);
        }
        return normalized;
    }
}
