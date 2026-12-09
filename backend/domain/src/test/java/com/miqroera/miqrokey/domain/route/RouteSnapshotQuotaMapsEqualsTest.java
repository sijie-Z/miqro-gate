package com.miqroera.miqrokey.domain.route;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RouteSnapshot} equality covers the three quota-block maps (ADR-0029 §4
 * step 3): before the change the maps were copied into the record but omitted
 * from {@code equals}/{@code hashCode}, so a snapshot whose only difference was
 * a new block compared as unchanged.
 */
@DisplayName("RouteSnapshot quota map equality")
class RouteSnapshotQuotaMapsEqualsTest {

    private static final UUID SCOPE = UUID.fromString("1e000000-0000-4000-8000-00000000f085");
    private static final Instant UNTIL = Instant.parse("2026-11-29T12:00:00Z");

    @Test
    @DisplayName("a difference in any of the three quota maps makes snapshots unequal")
    void anyQuotaMapDifferenceBreaksEquality() {
        RouteSnapshot base = snapshot(Map.of(), Map.of(), Map.of());
        RouteSnapshot user = snapshot(Map.of(SCOPE, UNTIL), Map.of(), Map.of());
        RouteSnapshot project = snapshot(Map.of(), Map.of(SCOPE, UNTIL), Map.of());
        RouteSnapshot key = snapshot(Map.of(), Map.of(), Map.of(SCOPE, UNTIL));

        assertThat(base).isEqualTo(snapshot(Map.of(), Map.of(), Map.of())).hasSameHashCodeAs(base);
        assertThat(base).isNotEqualTo(user).isNotEqualTo(project).isNotEqualTo(key);
        assertThat(user).isNotEqualTo(project).isNotEqualTo(key);
    }

    @Test
    @DisplayName("empty() carries empty maps for all three scopes")
    void emptyHasNoQuotaBlocks() {
        RouteSnapshot empty = RouteSnapshot.empty(0L, Instant.EPOCH);

        assertThat(empty.quotaBlockedUserUntil(SCOPE)).isNull();
        assertThat(empty.quotaBlockedProjectUntil(SCOPE)).isNull();
        assertThat(empty.quotaBlockedKeyUntil(SCOPE)).isNull();
        assertThat(empty.quotaBlockedUser(SCOPE)).isFalse();
        assertThat(empty.quotaBlockedProject(SCOPE)).isFalse();
        assertThat(empty.quotaBlockedKey(SCOPE)).isFalse();
    }

    private static RouteSnapshot snapshot(Map<UUID, Instant> users, Map<UUID, Instant> projects,
            Map<UUID, Instant> keys) {
        return new RouteSnapshot(1L, Instant.EPOCH, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), users, projects, keys);
    }
}
