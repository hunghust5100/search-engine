package com.matrix.search.crawler.robots;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Immutable robots.txt rule set for a single origin, already scoped to one user-agent group.
 *
 * <p>Rule matching follows the "longest match wins" principle used by major crawlers:
 * the rule whose path prefix is the longest match decides the outcome, and an Allow rule
 * wins over a Disallow rule of equal length. When no rule matches, crawling is allowed.</p>
 */
public final class RobotsRules {

    /** A single Allow/Disallow rule, optionally containing wildcards and an end anchor. */
    record Rule(String path, boolean allowed) {
        Rule {
            path = normalizeOctets(path, true);
        }

        boolean matches(String target) {
            boolean endAnchored = path.endsWith("$");
            int end = path.length() - (endAnchored ? 1 : 0);
            if (path.indexOf('*') < 0) {
                return endAnchored ? target.equals(path.substring(0, end)) : target.startsWith(path);
            }
            int ruleIndex = 0;
            int targetIndex = 0;
            int wildcard = -1;
            int wildcardEnd = 0;
            while (true) {
                if (ruleIndex == end && (!endAnchored || targetIndex == target.length())) {
                    return true;
                }
                if (ruleIndex < end && path.charAt(ruleIndex) == '*') {
                    wildcard = ruleIndex++;
                    wildcardEnd = targetIndex;
                } else if (ruleIndex < end && targetIndex < target.length()
                        && path.charAt(ruleIndex) == target.charAt(targetIndex)) {
                    ruleIndex++;
                    targetIndex++;
                } else if (wildcard >= 0 && wildcardEnd < target.length()) {
                    ruleIndex = wildcard + 1;
                    targetIndex = ++wildcardEnd;
                } else {
                    return false;
                }
            }
        }
    }

    /** Ruleset used when robots.txt is absent. */
    public static final RobotsRules ALLOW_ALL = new RobotsRules(List.of(), 0L);
    private static final RobotsRules DISALLOW_ALL = new RobotsRules(List.of(new Rule("/", false)), 0L);
    private static final String HEX_DIGITS = "0123456789ABCDEF";

    private final List<Rule> rules;
    private final long crawlDelayMs;

    public RobotsRules(List<Rule> rules, long crawlDelayMs) {
        this.rules = List.copyOf(rules);
        this.crawlDelayMs = crawlDelayMs;
    }

    /**
     * Returns a ruleset that disallows every path.
     */
    public static RobotsRules disallowAll() {
        return DISALLOW_ALL;
    }

    /**
     * Checks whether the given path (including its query string) may be fetched.
     */
    public boolean isAllowed(String path) {
        String target = normalizeOctets(path, false);
        Rule best = null;
        for (Rule rule : rules) {
            if (!rule.matches(target)) {
                continue;
            }
            if (best == null
                    || rule.path().length() > best.path().length()
                    || (rule.path().length() == best.path().length() && rule.allowed() && !best.allowed())) {
                best = rule;
            }
        }
        return best == null || best.allowed();
    }

    private static String normalizeOctets(String value, boolean pattern) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder normalized = new StringBuilder(bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            int octet = Byte.toUnsignedInt(bytes[i]);
            if (octet == '%' && i + 2 < bytes.length) {
                int high = Character.digit((char) bytes[i + 1], 16);
                int low = Character.digit((char) bytes[i + 2], 16);
                if (high >= 0 && low >= 0) {
                    int decoded = high * 16 + low;
                    if (isUnreserved(decoded)) {
                        normalized.append((char) decoded);
                    } else {
                        appendEscape(normalized, decoded);
                    }
                    i += 2;
                    continue;
                }
            }
            boolean literalWildcard = octet == '*' && !pattern;
            boolean literalAnchor = octet == '$' && (!pattern || i != bytes.length - 1);
            if (octet > 127 || literalWildcard || literalAnchor) {
                appendEscape(normalized, octet);
            } else {
                normalized.append((char) octet);
            }
        }
        return normalized.toString();
    }

    private static boolean isUnreserved(int octet) {
        return (octet >= 'a' && octet <= 'z') || (octet >= 'A' && octet <= 'Z')
                || (octet >= '0' && octet <= '9') || "-._~".indexOf(octet) >= 0;
    }

    private static void appendEscape(StringBuilder value, int octet) {
        value.append('%').append(HEX_DIGITS.charAt(octet >>> 4)).append(HEX_DIGITS.charAt(octet & 15));
    }

    /**
     * Crawl delay requested by robots.txt in milliseconds (0 when not specified).
     */
    public long crawlDelayMs() {
        return crawlDelayMs;
    }
}
