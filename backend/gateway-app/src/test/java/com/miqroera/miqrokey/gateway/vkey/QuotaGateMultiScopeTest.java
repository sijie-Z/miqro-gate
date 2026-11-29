package com.miqroera.miqrokey.gateway.vkey;

import com.miqroera.miqrokey.domain.route.RouteSnapshot;
import com.miqroera.miqrokey.testing.GatewayTestKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Multi-scope quota gate (ADR-0029 D2/D8): when user, project and key are all
 * blocked, the 429 reports the scope that lifts <b>last</b> and its
 * {@link QuotaGate#retryAfterSeconds(Instant)} value; the 90-second floor still
 * applies.
 */
@DisplayName("QuotaGate multi-scope verdicts")
class QuotaGateMultiScopeTest {

    private static final GatewayTestKeys.KeyFixture KEY = GatewayTestKeys.DEFAULT_KEY;

    @Test
    @DisplayName("three layers blocked: the latest window end and its scope name win")
    void threeLayersReportTheLatestScope() {
        Instant now = Instant.now();
        RouteSnapshot snapshot = snapshot(Map.of(KEY.userId(), now.plusSeconds(100)),
                Map.of(KEY.projectId(), now.plusSeconds(200)), Map.of(KEY.keyId(), now.plusSeconds(300)));

        AuthFailureException failure = catchThrowableOfType(() -> QuotaGate.requireNotExceeded(context(snapshot)),
                AuthFailureException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.status()).isEqualTo(429);
        assertThat(failure.code()).isEqualTo("quota_exceeded");
        assertThat(failure.getMessage()).as("错误信息必须指名最后解除的作用域").contains("key");
        assertThat(failure.retryAfterSeconds()).isBetween(290L, 300L);
    }

    @Test
    @DisplayName("single user-scope hit behaves as before: user name and the real remaining time")
    void singleLayerKeepsThePreviousBehaviour() {
        Instant now = Instant.now();
        RouteSnapshot snapshot = snapshot(Map.of(KEY.userId(), now.plusSeconds(3_600)), Map.of(), Map.of());

        AuthFailureException failure = catchThrowableOfType(() -> QuotaGate.requireNotExceeded(context(snapshot)),
                AuthFailureException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.getMessage()).contains("user");
        assertThat(failure.retryAfterSeconds()).isBetween(3_590L, 3_600L);
    }

    @Test
    @DisplayName("a window ending inside 90 seconds still advertises the floor")
    void imminentWindowIsRaisedToTheFloor() {
        Instant now = Instant.now();
        RouteSnapshot snapshot = snapshot(Map.of(), Map.of(), Map.of(KEY.keyId(), now.plusSeconds(40)));

        AuthFailureException failure = catchThrowableOfType(() -> QuotaGate.requireNotExceeded(context(snapshot)),
                AuthFailureException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.getMessage()).contains("key");
        assertThat(failure.retryAfterSeconds()).isEqualTo(QuotaGate.MIN_RETRY_AFTER_SECONDS);
    }

    @Test
    @DisplayName("no blocked scope passes the gate")
    void unblockedRequestPasses() {
        AuthContext ctx = context(snapshot(Map.of(), Map.of(), Map.of()));

        assertThat(catchThrowableOfType(() -> QuotaGate.requireNotExceeded(ctx), AuthFailureException.class)).isNull();
    }

    private static RouteSnapshot snapshot(Map<java.util.UUID, Instant> users, Map<java.util.UUID, Instant> projects,
            Map<java.util.UUID, Instant> keys) {
        return GatewayTestKeys.snapshotWithQuotaBlocks("http://localhost:9", users, projects, keys, KEY);
    }

    private static AuthContext context(RouteSnapshot snapshot) {
        return new AuthContext(KEY.keyRecord(GatewayTestKeys.TENANT_ID), KEY.bindingRecord(), Set.of(), snapshot);
    }
}
