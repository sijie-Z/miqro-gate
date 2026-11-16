package com.miqroera.miqrokey.persistence;

import com.miqroera.miqrokey.domain.model.*;
import com.miqroera.miqrokey.domain.repository.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #1152 residue: the whole-entity {@code update()} paths must not roll back a
 * column another writer owns. The failure mode is the same one the issue names
 * — the method binds every value, returns the entity it was handed, and the
 * caller reads "saved" while a column moved under it.
 *
 * <p>
 * These tests read the physical columns back through raw SQL on purpose: every
 * repository {@code update()} returns the entity it was given, so asserting on
 * that return value would pass even for a column the SQL never wrote (or wrote
 * wrongly).
 * </p>
 */
@DisplayName("#1152 whole-entity update must not lose columns it does not own")
class UpdateSemanticsRegressionTest extends AbstractPostgresTest {

    @Autowired
    private VirtualKeyRepository vkRepo;
    @Autowired
    private UserRepository userRepo;
    @Autowired
    private ProjectRepository projectRepo;
    @Autowired
    private ProviderRepository providerRepo;
    @Autowired
    private ProviderProductRepository productRepo;
    @Autowired
    private UpstreamSubscriptionRepository subRepo;
    @Autowired
    private UpstreamCredentialRepository credRepo;
    @Autowired
    private ProjectProviderGrantRepository grantRepo;
    @Autowired
    private NamedParameterJdbcTemplate jdbc;

    private static final UUID TENANT_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final Instant NOW = Instant.now();

    private String suffix;
    private User user;
    private Project project;
    private Provider provider;
    private ProviderProduct product;
    private UpstreamSubscription subscription;
    private UpstreamCredential credential;
    private ProjectProviderGrant grant;

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().substring(0, 8);

        user = new User(UUID.randomUUID(), TENANT_ID, "sem-user-" + suffix, "Semantics User", new byte[]{1, 2, 3},
                UserRole.USER, UserStatus.ACTIVE, false, 0, null, null, 0, NOW, NOW);
        userRepo.insert(user);

        project = new Project(UUID.randomUUID(), TENANT_ID, "sem-proj-" + suffix, "Semantics Project", null, null,
                ProjectStatus.ACTIVE, null, 0, NOW, NOW);
        projectRepo.insert(project);

        provider = new Provider(UUID.randomUUID(), "sem-provider-" + suffix, "Semantics Provider", null, null, null,
                ProviderStatus.ACTIVE, 0, NOW, NOW);
        providerRepo.insert(provider);

        product = new ProviderProduct(UUID.randomUUID(), provider.id(), "sem-product-" + suffix, "Semantics Product",
                BillingMode.PAYG, PlanScope.NONE, CredentialTopology.SINGLE_SHARED, null, "[]", "[]", "{}", null, null,
                null, ImplementationStatus.DRAFT, null, 0, NOW, NOW);
        productRepo.insert(product);

        subscription = new UpstreamSubscription(UUID.randomUUID(), TENANT_ID, product.id(), "Semantics Subscription",
                null, BillingMode.PAYG, PlanScope.NONE, null, null, null, null, null, null, null,
                SubscriptionStatus.ACTIVE, null, null, 0, NOW, NOW);
        subRepo.insert(subscription);

        credential = new UpstreamCredential(UUID.randomUUID(), TENANT_ID, subscription.id(), null,
                "Semantics Credential", new byte[]{10, 20, 30}, CredentialStatus.ACTIVE, null, null, null, 0, NOW, NOW);
        credRepo.insert(credential);

        grant = new ProjectProviderGrant(UUID.randomUUID(), TENANT_ID, project.id(), product.id(), credential.id(),
                GrantStatus.ACTIVE, user.id(), 0, NOW, NOW);
        grantRepo.insert(grant);
    }

    private VirtualKey insertKey(String name) {
        var key = new VirtualKey(UUID.randomUUID(), TENANT_ID, "mqk_sem_" + UUID.randomUUID(), new byte[]{1, 2, 3, 4},
                "mqk_", "ab12", user.id(), project.id(), grant.id(), credential.id(), VirtualKeyPurpose.CLAUDE_CODE,
                name, "DISABLED", VirtualKeyStatus.ACTIVE, NOW, null, null, null, 0);
        vkRepo.insert(key);
        return key;
    }

    private Instant storedLastUsed(UUID keyId) {
        return jdbc.queryForObject("SELECT last_used_at FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", keyId), java.sql.Timestamp.class).toInstant();
    }

    /**
     * The entity carries {@code lastUsedAt}, and reads build it from
     * {@code COALESCE(virtual_keys.last_used_at, MAX(usage_event.occurred_at))} —
     * i.e. the column is a separate, writable override that the read path prefers.
     * A rename reads the key (getting some value), then writes the whole entity
     * back. If the SET list carries {@code last_used_at}, the rename silently
     * rewrites that override from a value read moments earlier: an admin override
     * (the column exists for exactly that) is reverted by an unrelated rename.
     */
    @Test
    @DisplayName("rename must not roll back the last_used_at override")
    void renameDoesNotRewriteLastUsedOverride() {
        var key = insertKey("sem-rename-" + suffix);

        // An admin override: the physical column, deliberately different from the
        // derived usage timestamp.
        Instant override = NOW.minus(90, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("UPDATE virtual_keys SET last_used_at = :ts WHERE id = :id",
                new MapSqlParameterSource("ts", java.sql.Timestamp.from(override)).addValue("id", key.id()));

        // Read (what the service does), then write the whole entity back as a rename.
        var current = vkRepo.findById(key.id()).orElseThrow();
        var renamed = new VirtualKey(current.id(), current.tenantId(), current.publicKeyId(), current.secretDigest(),
                current.displayPrefix(), current.lastFour(), current.userId(), current.projectId(), current.grantId(),
                current.upstreamCredentialId(), current.purpose(), "renamed-" + suffix, current.cachePolicy(),
                current.status(), current.createdAt(), current.lastUsedAt(), current.revokedAt(),
                current.replacedByKeyId(), current.version() + 1);
        vkRepo.updateLifecycle(renamed);

        assertThat(storedLastUsed(key.id())).as("the override is not rewritten by a rename").isEqualTo(override);
    }

    /**
     * Second half of the same story, and the one the issue's failure mode names
     * directly: the read returns the <em>derived</em> value (the usage-event
     * maximum) when the column is NULL, so a read-modify-write hands that derived
     * value back as if it were the column's own. Writing it into the column turns a
     * moving derived fact into a frozen one — after the next usage event the API
     * keeps reporting the moment of the rename.
     */
    @Test
    @DisplayName("rename must not freeze the derived last-used value into the column")
    void renameDoesNotFreezeDerivedLastUsed() {
        var key = insertKey("sem-freeze-" + suffix);

        // One usage event, recent: the read path derives last-used from here while
        // the column stays NULL.
        Instant usedAt = NOW.minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        jdbc.update("""
                INSERT INTO usage_event (id, tenant_id, provider_request_id, virtual_key_id, project_id,
                    provider_product_id, credential_id, model_id, cache_level, input_tokens, output_tokens,
                    total_tokens, latency_ms, upstream_status_code, is_complete, usage_missing,
                    gateway_request_id, occurred_at)
                VALUES (:id, :tenantId, 'sem-req', :keyId, :projectId, :productId, :credentialId, 'claude-3-7-sonnet',
                        'UPSTREAM', 1, 1, 2, 10, 200, TRUE, FALSE, 'sem-greq', :occurredAt)
                """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("tenantId", TENANT_ID)
                .addValue("keyId", key.id()).addValue("projectId", project.id()).addValue("productId", product.id())
                .addValue("credentialId", credential.id()).addValue("occurredAt", java.sql.Timestamp.from(usedAt)));

        var current = vkRepo.findById(key.id()).orElseThrow();
        assertThat(current.lastUsedAt()).as("the read derives last-used from usage_event").isEqualTo(usedAt);

        var renamed = new VirtualKey(current.id(), current.tenantId(), current.publicKeyId(), current.secretDigest(),
                current.displayPrefix(), current.lastFour(), current.userId(), current.projectId(), current.grantId(),
                current.upstreamCredentialId(), current.purpose(), "renamed-" + suffix, current.cachePolicy(),
                current.status(), current.createdAt(), current.lastUsedAt(), current.revokedAt(),
                current.replacedByKeyId(), current.version() + 1);
        vkRepo.updateLifecycle(renamed);

        // A later usage event must still show through: the column has to stay NULL
        // so the COALESCE keeps deriving.
        Object stored = jdbc.queryForObject("SELECT last_used_at FROM virtual_keys WHERE id = :id",
                new MapSqlParameterSource("id", key.id()), java.sql.Timestamp.class);
        assertThat(stored).as("the derived value is not frozen into the column").isNull();

        Instant later = usedAt.plus(30, ChronoUnit.MINUTES);
        jdbc.update("UPDATE usage_event SET occurred_at = :ts WHERE virtual_key_id = :id",
                new MapSqlParameterSource("ts", java.sql.Timestamp.from(later)).addValue("id", key.id()));
        assertThat(vkRepo.findById(key.id()).orElseThrow().lastUsedAt())
                .as("a later usage event still moves the reported last-used").isEqualTo(later);
    }
}
