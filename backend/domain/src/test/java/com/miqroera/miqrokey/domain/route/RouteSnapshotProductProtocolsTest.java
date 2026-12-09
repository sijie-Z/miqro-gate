package com.miqroera.miqrokey.domain.route;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The product wire-protocol declarations are part of the routing snapshot: an
 * unknown product must read as "undeclared" (empty, never null), the map is
 * copied defensively (null values and a null map included), and a
 * declaration-only difference must make snapshots unequal so the refresher
 * never keeps a stale view.
 */
@DisplayName("RouteSnapshot product wire protocols")
class RouteSnapshotProductProtocolsTest {

    private static final UUID PRODUCT = UUID.fromString("7a000000-0000-4000-8000-000000000001");
    private static final UUID OTHER_PRODUCT = UUID.fromString("7a000000-0000-4000-8000-000000000002");

    @Test
    @DisplayName("an unknown or null product id yields an empty set, never null")
    void unknownProductYieldsEmptySet() {
        RouteSnapshot snapshot = snapshot(Map.of());

        assertThat(snapshot.productProtocols(PRODUCT)).isNotNull().isEmpty();
        assertThat(snapshot.productProtocols(null)).isNotNull().isEmpty();
        assertThat(RouteSnapshot.empty(0L, Instant.EPOCH).productProtocols(PRODUCT)).isNotNull().isEmpty();
    }

    @Test
    @DisplayName("the map and its sets are copied defensively; a null value normalizes to empty")
    void defensiveCopyAndNullNormalization() {
        Set<String> declared = new HashSet<>(Set.of("OPENAI_COMPATIBLE"));
        Map<UUID, Set<String>> source = new HashMap<>();
        source.put(PRODUCT, declared);
        source.put(OTHER_PRODUCT, null);

        RouteSnapshot snapshot = snapshot(source);

        declared.add("ANTHROPIC_MESSAGES");
        source.clear();

        assertThat(snapshot.productProtocols(PRODUCT)).containsExactly("OPENAI_COMPATIBLE");
        assertThat(snapshot.productProtocols(OTHER_PRODUCT)).isEmpty();
        assertThat(snapshot(null).productProtocols(PRODUCT)).isEmpty();
    }

    @Test
    @DisplayName("a difference in product protocols makes snapshots unequal")
    void productProtocolsParticipateInEquality() {
        RouteSnapshot base = snapshot(Map.of(PRODUCT, Set.of("OPENAI_COMPATIBLE")));
        RouteSnapshot same = snapshot(Map.of(PRODUCT, Set.of("OPENAI_COMPATIBLE")));
        RouteSnapshot other = snapshot(Map.of(PRODUCT, Set.of("ANTHROPIC_MESSAGES")));

        assertThat(base).isEqualTo(same).hasSameHashCodeAs(same);
        assertThat(base).isNotEqualTo(other);
    }

    private static RouteSnapshot snapshot(Map<UUID, Set<String>> productProtocols) {
        return new RouteSnapshot(1L, Instant.EPOCH, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of(), Map.of(), productProtocols, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of());
    }
}
