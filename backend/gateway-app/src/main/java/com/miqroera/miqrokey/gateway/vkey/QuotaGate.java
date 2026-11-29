package com.miqroera.miqrokey.gateway.vkey;

import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.Instant;

/**
 * Quota soft-landing gate (#684, ADR-0020): when an exceeded REJECT quota rule
 * covers the request's user, project or Virtual Key, the gateway answers {@code
 * 429 quota_exceeded} until the latest blocking window rolls over or the admin
 * raises the limit. The verdict comes from the route snapshot (control-plane
 * evaluated) — the hot path only reads an in-memory set, never a database.
 *
 * <p>
 * All three scopes are checked and the <b>latest</b> window end wins (ADR-0029
 * D2/D8): the earliest one lifting does not release the request, because the
 * other layers still block it. The scope named in the error is the one that
 * lifts last. With a single scope hit the behaviour is unchanged from the
 * two-scope implementation.
 * </p>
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
        Instant latest = null;
        String scope = null;
        Instant userUntil = ctx.snapshot().quotaBlockedUserUntil(ctx.key().userId());
        if (userUntil != null) {
            latest = userUntil;
            scope = "user";
        }
        Instant projectUntil = ctx.snapshot().quotaBlockedProjectUntil(ctx.binding().projectId());
        if (projectUntil != null && (latest == null || projectUntil.isAfter(latest))) {
            latest = projectUntil;
            scope = "project";
        }
        Instant keyUntil = ctx.snapshot().quotaBlockedKeyUntil(ctx.key().keyId());
        if (keyUntil != null && (latest == null || keyUntil.isAfter(latest))) {
            latest = keyUntil;
            scope = "key";
        }
        if (latest != null) {
            throw blocked(scope, latest);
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
