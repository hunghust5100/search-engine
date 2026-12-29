package com.matrix.search.crawler.robots;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.concurrent.TimeUnit;

/** Converts Retry-After to an absolute deadline without shortening server requests. */
public final class RetryAfter {
    private RetryAfter() { }

    public static long deadline(String value, long now, long fallbackMs) {
        if (value != null && !value.isBlank()) {
            value = value.trim();
            if (value.chars().allMatch(c -> c >= '0' && c <= '9')) {
                try {
                    return after(now, TimeUnit.SECONDS.toMillis(Long.parseLong(value)));
                } catch (NumberFormatException tooLarge) {
                    return Long.MAX_VALUE;
                }
            }
            try {
                Instant requested = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                return Math.max(now, requested.toEpochMilli());
            } catch (DateTimeParseException ignored) {
                // Fall back for invalid values.
            }
        }
        return after(now, fallbackMs);
    }

    private static long after(long now, long delay) {
        return now + Math.min(delay, Long.MAX_VALUE - now);
    }
}
