package com.miqroera.miqrokey.gateway.vkey;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code Retry-After} must name a delay a compliant client can actually act on.
 *
 * <p>
 * A quota block is released by the enforcement evaluator on its next cycle plus
 * the snapshot refresh that publishes the cleared verdict — about 90 seconds
 * with the shipped defaults. When the window end is already in the past (the
 * block outlived its window but the snapshot still carries it), the old
 * {@code Math.max(1, ...)} advertised one second, so a retrying client was
 * refused again immediately, over and over, for the whole release lag.
 * </p>
 */
@DisplayName("QuotaGate Retry-After")
class QuotaGateRetryAfterTest {

    @Test
    @DisplayName("a window that already ended still advertises the release lag, not one second")
    void pastWindowAdvertisesTheReleaseLag() {
        long seconds = QuotaGate.retryAfterSeconds(Instant.now().minus(Duration.ofMinutes(5)));

        assertThat(seconds).describedAs("a client retrying after this many seconds must find the block gone")
                .isEqualTo(QuotaGate.MIN_RETRY_AFTER_SECONDS);
        assertThat(seconds).isGreaterThan(1);
    }

    @Test
    @DisplayName("a window still in the future reports the real remaining time")
    void futureWindowReportsRemaining() {
        long seconds = QuotaGate.retryAfterSeconds(Instant.now().plus(Duration.ofMinutes(30)));

        // ~1800s, allowing for the seconds that elapse between the two Instant.now()
        // calls; the point is that the floor did not swallow the real value.
        assertThat(seconds).isBetween(1_790L, 1_801L);
        assertThat(seconds).isGreaterThan(QuotaGate.MIN_RETRY_AFTER_SECONDS);
    }

    @Test
    @DisplayName("a window ending inside the floor is raised to it")
    void imminentWindowIsRaisedToTheFloor() {
        long seconds = QuotaGate.retryAfterSeconds(Instant.now().plus(Duration.ofSeconds(5)));

        assertThat(seconds).isEqualTo(QuotaGate.MIN_RETRY_AFTER_SECONDS);
    }
}
