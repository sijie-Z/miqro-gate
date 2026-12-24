package com.miqroera.miqrokey.gateway.config;

import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * Dedicated bounded-elastic scheduler for blocking response cache I/O (L2
 * PostgreSQL reads and async cache fills), keeping DB latency isolated from
 * {@code credential-decrypt} / SSRF DNS checks and never running blocking I/O
 * on the Reactor Netty event loop.
 *
 * <p>
 * Wrapped rather than exposed directly as a {@link Scheduler} bean so the
 * existing {@code credentialDecryptScheduler} injection points remain
 * unambiguous without requiring {@code @Qualifier} across the codebase.
 * </p>
 */
public final class CacheIoScheduler {

    private final Scheduler scheduler = Schedulers.newBoundedElastic(4, 100, "cache-io");

    public Scheduler scheduler() {
        return scheduler;
    }

    public void dispose() {
        scheduler.dispose();
    }
}
