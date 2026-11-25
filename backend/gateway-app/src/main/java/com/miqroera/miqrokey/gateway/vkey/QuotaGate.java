package com.miqroera.miqrokey.gateway.vkey;

import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.Instant;

/**
 * Quota soft-landing gate (#684, ADR-0020): when an exceeded REJECT quota rule
 * covers the request's user or project, the gateway answers {@code 429
 * quota_exceeded} until the window rolls over or the admin raises the limit.
 * The verdict comes from the route snapshot (control-plane evaluated) — the hot
 * path only reads an in-memory set, never a database.
 */
public final class QuotaGate {

    /**
     * Floor for {@code Retry-After}: the enforcement evaluator cycle plus the
     * snapshot refresh that publishes a cleared verdict. A smaller value would tell
     * a well-behaved client to retry while the block is still in the snapshot.
     */
    static final long MIN_RETRY_AFTER_SECONDS = 90;

    private QuotaGate() {
    }

    public static void requireNotExceeded(AuthContext ctx) {
        Instant userUntil = ctx.snapshot().quotaBlockedUserUntil(ctx.key().userId());
        if (userUntil != null) {
            throw blocked("user", userUntil);
        }
        Instant projectUntil = ctx.snapshot().quotaBlockedProjectUntil(ctx.binding().projectId());
        if (projectUntil != null) {
            throw blocked("project", projectUntil);
        }
    }

    private static AuthFailureException blocked(String scope, Instant until) {
        return new AuthFailureException(HttpStatus.TOO_MANY_REQUESTS, "quota_exceeded",
                "The usage quota for this " + scope + " has been exceeded; requests are rejected until the quota"
                        + " resets or the limit is raised",
                retryAfterSeconds(until));
    }

    /**
     * Seconds until the window rolls over.
     *
     * <p>
     * A blocked key is released by the enforcement evaluator on its next cycle plus
     * the snapshot refresh that publishes the cleared verdict — up to about 90
     * seconds with the shipped defaults. When the window end is already in the past
     * (the block outlived its window while the snapshot still carries it),
     * {@code Math.max(1, ...)} used to advertise {@code Retry-After: 1}: a client
     * honouring the header would retry within a second and be refused again,
     * repeatedly, for the whole release lag. Reporting the real worst case makes
     * the header something a compliant client can actually act on.
     * </p>
     */
    static long retryAfterSeconds(Instant until) {
        long computed = Duration.between(Instant.now(), until).getSeconds();
        return Math.max(MIN_RETRY_AFTER_SECONDS, computed);
    }
}
