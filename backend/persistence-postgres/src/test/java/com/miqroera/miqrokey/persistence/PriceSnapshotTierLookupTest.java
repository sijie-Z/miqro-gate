package com.miqroera.miqrokey.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.miqroera.miqrokey.domain.repository.PriceSnapshotRepository;
import com.miqroera.miqrokey.domain.usage.PriceSnapshot;
import com.miqroera.miqrokey.domain.usage.PriceTokenType;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Tiered price lookup (#1299).
 *
 * <p>
 * {@code price_snapshot} priced every volume with one flat {@code unit_price}
 * until V79. A provider that charges per volume band (first N tokens at one
 * rate, the rest at another) therefore had no correct representation — and
 * because the lookup took "the newest row", several band rows at one
 * {@code effective_from} resolved to whichever row the database returned. That
 * is a silent wrong number, not an error.
 * </p>
 *
 * <p>
 * These tests pin the three behaviours the band logic has to keep:
 * </p>
 * <ol>
 * <li>A volume inside a band gets that band's price.</li>
 * <li>A volume no band covers, with no flat row present, resolves to
 * <em>nothing</em> — the caller records it as unpriced rather than borrowing a
 * neighbouring band's number.</li>
 * <li>Existing flat rows keep working: asking with any volume gives the flat
 * price, so no pre-V79 data or caller changes meaning.</li>
 * </ol>
 */
@DisplayName("Tiered price lookup (#1299)")
class PriceSnapshotTierLookupTest extends AbstractPostgresTest {

    private static final String MODEL = "tier-model";
    private static final Instant EFFECTIVE = Instant.parse("2026-11-01T00:00:00Z");
    private static final Instant AT = Instant.parse("2026-11-15T00:00:00Z");

    @Autowired
    PriceSnapshotRepository repository;
    @Autowired
    NamedParameterJdbcTemplate jdbc;

    /**
     * Fresh per test method (JUnit builds one instance each), so no cross-test
     * collisions.
     */
    private final UUID provider = UUID.randomUUID();
    private final UUID productId = UUID.randomUUID();

    @BeforeEach
    void seedProduct() {
        // Same shape PriceSnapshotDeterminismTest uses: only the columns the FK
        // needs, namespaced by this instance's own UUIDs so cleanup can be scoped.
        jdbc.update("""
                INSERT INTO providers (id, slug, display_name, status, version)
                VALUES (:id, :slug, 'Tier Provider', 'ACTIVE', 0)
                """, new MapSqlParameterSource("id", provider).addValue("slug", "tier-" + provider));
        jdbc.update("""
                INSERT INTO provider_products
                    (id, provider_id, product_code, display_name, billing_mode, credential_topology,
                     supported_wire_protocols, base_url_templates, auth_scheme, implementation_status, version)
                VALUES (:id, :providerId, :code, 'Tier Product', 'PAYG', 'SINGLE_SHARED',
                        '["messages"]', '[{"url":"https://api.test.example"}]', '{"type":"bearer"}', 'VERIFIED', 0)
                """, new MapSqlParameterSource("id", productId).addValue("providerId", provider).addValue("code",
                "tier-" + productId));
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM price_snapshot WHERE provider_product_id = :id",
                new MapSqlParameterSource("id", productId));
        jdbc.update("DELETE FROM provider_products WHERE id = :id", new MapSqlParameterSource("id", productId));
        jdbc.update("DELETE FROM providers WHERE id = :id", new MapSqlParameterSource("id", provider));
    }

    private PriceSnapshot band(long from, Long to, String price) {
        return new PriceSnapshot(UUID.randomUUID(), productId, MODEL, PriceTokenType.INPUT, "CNY",
                new BigDecimal(price), EFFECTIVE, "MANUAL", null, Instant.now(), from, to);
    }

    private PriceSnapshot flat(String price) {
        return new PriceSnapshot(UUID.randomUUID(), productId, MODEL, PriceTokenType.INPUT, "CNY",
                new BigDecimal(price), EFFECTIVE, "MANUAL", null, Instant.now());
    }

    private Optional<PriceSnapshot> lookup(long volume) {
        return repository.findLatestAt(productId, MODEL, PriceTokenType.INPUT, AT, volume);
    }

    @Test
    @DisplayName("a volume inside a band gets that band's price")
    void volumeInsideBandUsesThatBand() {
        repository.insert(band(0, 1_000_000L, "10.0000000000"));
        repository.insert(band(1_000_000L, null, "6.0000000000"));

        assertThat(lookup(500_000L)).get().extracting(PriceSnapshot::unitPrice)
                .isEqualTo(new BigDecimal("10.0000000000"));
        assertThat(lookup(1_000_000L)).get().as("band start is inclusive").extracting(PriceSnapshot::unitPrice)
                .isEqualTo(new BigDecimal("6.0000000000"));
        assertThat(lookup(9_999_999L)).get().extracting(PriceSnapshot::unitPrice)
                .isEqualTo(new BigDecimal("6.0000000000"));
    }

    @Test
    @DisplayName("a volume no band covers is unpriced, not borrowed from a neighbour")
    void uncoveredVolumeIsUnpriced() {
        // Bands start at 1,000,000: nothing prices the 0..999,999 range.
        repository.insert(band(1_000_000L, null, "6.0000000000"));

        assertThat(lookup(500_000L))
                .as("no band defines this volume, so there is no price for it — the caller must record it "
                        + "as unpriced rather than print a neighbouring band's number")
                .isEmpty();
    }

    @Test
    @DisplayName("existing flat rows keep their meaning for every volume")
    void flatRowServesAnyVolume() {
        repository.insert(flat("12.5000000000"));

        for (long volume : new long[]{0L, 1L, 999_999L, 1_000_000L, 50_000_000L}) {
            assertThat(lookup(volume)).as("flat price at volume %d", volume).get().extracting(PriceSnapshot::unitPrice)
                    .isEqualTo(new BigDecimal("12.5000000000"));
        }
    }

    @Test
    @DisplayName("a banded row wins over a flat row at the same effective_from")
    void bandBeatsFlatAtSameInstant() {
        repository.insert(flat("12.5000000000"));
        repository.insert(band(0, 1_000_000L, "9.0000000000"));

        assertThat(lookup(500_000L)).get().extracting(PriceSnapshot::unitPrice)
                .as("the band is more specific than the catch-all flat row").isEqualTo(new BigDecimal("9.0000000000"));
    }

    @Test
    @DisplayName("the 4-arg lookup is unchanged for pre-V79 rows")
    void fourArgLookupStillWorks() {
        repository.insert(flat("12.5000000000"));

        assertThat(repository.findLatestAt(productId, MODEL, PriceTokenType.INPUT, AT)).get()
                .extracting(PriceSnapshot::unitPrice).isEqualTo(new BigDecimal("12.5000000000"));
    }
}
