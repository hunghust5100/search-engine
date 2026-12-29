package com.matrix.search.crawler.service;

import java.util.concurrent.TimeUnit;

/** Changes only when a page request for the host completes. */
record HostPacing(int penaltyLevel, int successStreak) {

    static final HostPacing NORMAL = new HostPacing(0, 0);

    private static final int MAX_PENALTY_LEVEL = 6;
    private static final int SUCCESSES_PER_RECOVERY_STEP = 12;
    private static final long MIN_BACKOFF_BASE_MS = TimeUnit.SECONDS.toMillis(1);
    private static final long MAX_ADAPTIVE_DELAY_MS = TimeUnit.MINUTES.toMillis(1);

    record Checkpoint(long readyAt, HostPacing pacing) { }

    long delayMs(long minimumDelayMs) {
        if (penaltyLevel == 0) {
            return minimumDelayMs;
        }
        long base = Math.clamp(minimumDelayMs, MIN_BACKOFF_BASE_MS, MAX_ADAPTIVE_DELAY_MS);
        return Math.max(minimumDelayMs, Math.min(MAX_ADAPTIVE_DELAY_MS, base << penaltyLevel));
    }

    HostPacing afterResponse(Integer httpStatus, boolean rateLimited) {
        return afterResponse(httpStatus, rateLimited, false);
    }

    HostPacing afterResponse(Integer httpStatus, boolean rateLimited, boolean followedRedirect) {
        if (rateLimited) {
            return new HostPacing(Math.min(penaltyLevel + 1, MAX_PENALTY_LEVEL), 0);
        }
        if (penaltyLevel == 0 || followedRedirect) {
            return this;
        }
        if (httpStatus == null || httpStatus < 200 || httpStatus >= 300 || httpStatus == 206) {
            return new HostPacing(penaltyLevel, 0);
        }
        if (successStreak + 1 == SUCCESSES_PER_RECOVERY_STEP) {
            return new HostPacing(penaltyLevel - 1, 0);
        }
        return new HostPacing(penaltyLevel, successStreak + 1);
    }
}
