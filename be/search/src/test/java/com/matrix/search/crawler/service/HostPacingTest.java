package com.matrix.search.crawler.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HostPacingTest {

    @Test
    void backsOffExponentiallyAndKeepsExternalDelayFloors() {
        HostPacing pacing = HostPacing.NORMAL;
        assertThat(pacing.delayMs(300)).isEqualTo(300);

        pacing = pacing.afterResponse(429, true);
        assertThat(pacing.delayMs(300)).isEqualTo(2_000);
        assertThat(pacing.delayMs(1_500)).isEqualTo(3_000);
        pacing = pacing.afterResponse(503, true);
        assertThat(pacing.delayMs(300)).isEqualTo(4_000);

        for (int i = 0; i < 12; i++) {
            pacing = pacing.afterResponse(429, true);
        }
        assertThat(pacing.delayMs(300)).isEqualTo(60_000);
        assertThat(pacing.delayMs(120_000)).isEqualTo(120_000);
    }

    @Test
    void requiresSustainedSuccessForEachRecoveryStep() {
        HostPacing backedOff = HostPacing.NORMAL.afterResponse(429, true).afterResponse(429, true);
        HostPacing pacing = afterSuccesses(backedOff, 11);
        assertThat(pacing.penaltyLevel()).isEqualTo(2);
        assertThat(pacing.successStreak()).isEqualTo(11);

        assertThat(pacing.afterResponse(null, false)).isEqualTo(backedOff);
        assertThat(pacing.afterResponse(302, false)).isEqualTo(backedOff);
        assertThat(pacing.afterResponse(206, false)).isEqualTo(backedOff);
        assertThat(pacing.afterResponse(429, true)).isEqualTo(new HostPacing(3, 0));

        HostPacing recoveredOnce = pacing.afterResponse(200, false);
        assertThat(recoveredOnce).isEqualTo(new HostPacing(1, 0));
        assertThat(afterSuccesses(recoveredOnce, 12)).isEqualTo(HostPacing.NORMAL);
    }

    private static HostPacing afterSuccesses(HostPacing start, int successes) {
        HostPacing next = start;
        for (int i = 0; i < successes; i++) {
            next = next.afterResponse(200, false);
        }
        return next;
    }

    @Test
    void followedRedirectsPreserveRecoveryButDoNotCountAsSuccessfulPages() {
        HostPacing penalized = HostPacing.NORMAL.afterResponse(429, true);
        HostPacing recovering = afterSuccesses(penalized, 11);
        assertThat(recovering.afterResponse(302, false, true)).isEqualTo(recovering);
        assertThat(recovering.afterResponse(302, false, true).afterResponse(200, false)).isEqualTo(HostPacing.NORMAL);
        assertThat(recovering.afterResponse(302, false)).isEqualTo(penalized);
    }
}
