package com.matrix.search.crawler.domain;

/** Result of checking or fetching a URL. Only assessed HTML contributes to content quality. */
public enum DomainOutcome {
    ROBOTS_DENIED,
    ROBOTS_NETWORK_ERROR,
    ROBOTS_RATE_LIMITED,
    ROBOTS_HTTP_ERROR,
    ROBOTS_REDIRECT_REJECTED,
    NETWORK_ERROR,
    REDIRECT,
    REDIRECT_REJECTED,
    RATE_LIMITED,
    HTTP_ERROR,
    NON_HTML,
    TRUNCATED,
    HTML_UNASSESSED,
    USEFUL_HTML,
    LOW_VALUE_HTML
}
