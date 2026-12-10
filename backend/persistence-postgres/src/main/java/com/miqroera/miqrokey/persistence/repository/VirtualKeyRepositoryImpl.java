package com.miqroera.miqrokey.persistence.repository;

import com.miqroera.miqrokey.domain.model.VirtualKey;
import com.miqroera.miqrokey.domain.model.VirtualKeyPurpose;
import com.miqroera.miqrokey.domain.model.VirtualKeyStatus;
import com.miqroera.miqrokey.domain.repository.VirtualKeyRepository;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
@Transactional(readOnly = true)
public class VirtualKeyRepositoryImpl implements VirtualKeyRepository {

    /**
     * Read queries join the latest usage timestamp from {@code usage_event} (single
     * source of truth for "last used"); the physical
     * {@code virtual_keys.last_used_at} column is kept for future admin overrides
     * and is only a fallback (never written by the gateway).
     */
    private static final String LAST_USED_JOIN = """
            LEFT JOIN (SELECT virtual_key_id, MAX(occurred_at) AS last_used
                       FROM usage_event GROUP BY virtual_key_id) lu
              ON lu.virtual_key_id = vk.id""";

    private static final String SELECT_WITH_LAST_USED = """
            SELECT vk.*, COALESCE(vk.last_used_at, lu.last_used) AS effective_last_used
            FROM virtual_keys vk
            """ + LAST_USED_JOIN;

    private static final RowMapper<VirtualKey> ROW_MAPPER = (rs, rowNum) -> new VirtualKey((UUID) rs.getObject("id"),
            (UUID) rs.getObject("tenant_id"), rs.getString("public_key_id"), rs.getBytes("secret_digest"),
            rs.getString("display_prefix"), rs.getString("last_four"), (UUID) rs.getObject("user_id"),
            (UUID) rs.getObject("project_id"), (UUID) rs.getObject("grant_id"),
            (UUID) rs.getObject("upstream_credential_id"), VirtualKeyPurpose.valueOf(rs.getString("purpose")),
            rs.getString("name"), rs.getString("cache_policy"), VirtualKeyStatus.valueOf(rs.getString("status")),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("effective_last_used") != null ? rs.getTimestamp("effective_last_used").toInstant() : null,
            rs.getTimestamp("revoked_at") != null ? rs.getTimestamp("revoked_at").toInstant() : null,
            (UUID) rs.getObject("replaced_by_key_id"), rs.getLong("version"),
            rs.getTimestamp("expires_at") != null ? rs.getTimestamp("expires_at").toInstant() : null,
            rs.getString("cache_injection_policy"));

    private final NamedParameterJdbcTemplate jdbc;

    public VirtualKeyRepositoryImpl(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<VirtualKey> findById(UUID id) {
        try {
            return Optional.ofNullable(jdbc.queryForObject(SELECT_WITH_LAST_USED + " WHERE vk.id = :id",
                    new MapSqlParameterSource("id", id), ROW_MAPPER));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    public List<VirtualKey> findAllByIds(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.query(SELECT_WITH_LAST_USED + " WHERE vk.id IN (:ids)", new MapSqlParameterSource("ids", ids),
                ROW_MAPPER);
    }

    @Override
    public Optional<VirtualKey> findByPublicKeyId(String publicKeyId) {
        try {
            return Optional
                    .ofNullable(jdbc.queryForObject(SELECT_WITH_LAST_USED + " WHERE vk.public_key_id = :publicKeyId",
                            new MapSqlParameterSource("publicKeyId", publicKeyId), ROW_MAPPER));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Override
    public List<VirtualKey> findAllByUserId(UUID userId) {
        return jdbc.query(SELECT_WITH_LAST_USED + " WHERE vk.user_id = :userId ORDER BY vk.created_at DESC",
                new MapSqlParameterSource("userId", userId), ROW_MAPPER);
    }

    @Override
    public List<VirtualKey> findAllByTenantIdAndUserId(UUID tenantId, UUID userId) {
        return jdbc.query(
                SELECT_WITH_LAST_USED
                        + " WHERE vk.tenant_id = :tenantId AND vk.user_id = :userId ORDER BY vk.created_at DESC",
                new MapSqlParameterSource("tenantId", tenantId).addValue("userId", userId), ROW_MAPPER);
    }

    @Override
    public List<VirtualKey> findAllByProjectId(UUID projectId) {
        return jdbc.query(SELECT_WITH_LAST_USED + " WHERE vk.project_id = :projectId ORDER BY vk.created_at DESC",
                new MapSqlParameterSource("projectId", projectId), ROW_MAPPER);
    }

    @Override
    public List<VirtualKey> findAllByGrantId(UUID grantId) {
        return jdbc.query(SELECT_WITH_LAST_USED + " WHERE vk.grant_id = :grantId ORDER BY vk.created_at DESC",
                new MapSqlParameterSource("grantId", grantId), ROW_MAPPER);
    }

    @Override
    public List<VirtualKey> findAllByTenantId(UUID tenantId) {
        return jdbc.query(SELECT_WITH_LAST_USED + " WHERE vk.tenant_id = :tenantId ORDER BY vk.created_at DESC",
                new MapSqlParameterSource("tenantId", tenantId), ROW_MAPPER);
    }

    @Override
    @Transactional
    public VirtualKey insert(VirtualKey key) {
        jdbc.update("""
                INSERT INTO virtual_keys (id, tenant_id, public_key_id, secret_digest, display_prefix,
                    last_four, user_id, project_id, grant_id, upstream_credential_id,
                    purpose, name, cache_policy, status, created_at, last_used_at, revoked_at,
                    replaced_by_key_id, version, expires_at, cache_injection_policy)
                VALUES (:id, :tenantId, :publicKeyId, :secretDigest, :displayPrefix,
                    :lastFour, :userId, :projectId, :grantId, :upstreamCredentialId,
                    :purpose, :name, :cachePolicy, :status, :createdAt, :lastUsedAt, :revokedAt,
                    :replacedByKeyId, :version, :expiresAt, :cacheInjectionPolicy)
                """, toParams(key));
        return key;
    }

    /**
     * Narrow update of the lifecycle / metadata columns the admin and user flows
     * actually change: name, status, revocation, the rotation pointer and the
     * request-side cache-injection policy (ADR-0023).
     *
     * <p>
     * {@code last_used_at} is deliberately <em>not</em> written here (#1152). Reads
     * expose that field as {@code COALESCE(virtual_keys.last_used_at,
     * MAX(usage_event.occurred_at))}, i.e. the column is an override on top of a
     * derived value. A whole-entity write would take whatever the read returned —
     * the derived maximum when the column is NULL — and freeze it into the column,
     * so the API would report the moment of the unrelated rename instead of the
     * next request's usage; it would also revert a real override from a value read
     * moments earlier. The field has no writer today (nothing sets the override),
     * so like the other immutable columns it stays out of this statement rather
     * than being replayed from a stale snapshot.
     * </p>
     */
    @Override
    @Transactional
    public VirtualKey updateLifecycle(VirtualKey key) {
        long expectedVersion = key.version() - 1;
        var params = toParams(key).addValue("expectedVersion", expectedVersion);
        int rows = jdbc.update("""
                UPDATE virtual_keys SET name = :name, status = :status,
                    revoked_at = :revokedAt, replaced_by_key_id = :replacedByKeyId,
                    cache_injection_policy = :cacheInjectionPolicy,
                    version = version + 1
                WHERE id = :id AND tenant_id = :tenantId AND version = :expectedVersion
                """, params);
        if (rows != 1)
            throw new OptimisticLockingFailureException("Optimistic lock failure: virtual key " + key.id());
        return key;
    }

    @Override
    public boolean existsByPublicKeyId(String publicKeyId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM virtual_keys WHERE public_key_id = :publicKeyId",
                new MapSqlParameterSource("publicKeyId", publicKeyId), Integer.class);
        return count != null && count > 0;
    }

    @Override
    @Transactional
    public void replaceKeyModels(UUID tenantId, UUID virtualKeyId, Collection<String> modelIds) {
        jdbc.update("DELETE FROM virtual_key_models WHERE tenant_id = :tenantId AND virtual_key_id = :virtualKeyId",
                new MapSqlParameterSource().addValue("tenantId", tenantId).addValue("virtualKeyId", virtualKeyId));
        for (String modelId : modelIds) {
            jdbc.update("""
                    INSERT INTO virtual_key_models (tenant_id, virtual_key_id, model_id)
                    VALUES (:tenantId, :virtualKeyId, :modelId)
                    """, new MapSqlParameterSource().addValue("tenantId", tenantId)
                    .addValue("virtualKeyId", virtualKeyId).addValue("modelId", modelId));
        }
    }

    @Override
    public Set<String> findModelIds(UUID virtualKeyId) {
        List<String> models = jdbc.queryForList(
                "SELECT model_id FROM virtual_key_models WHERE virtual_key_id = :virtualKeyId ORDER BY model_id",
                new MapSqlParameterSource("virtualKeyId", virtualKeyId), String.class);
        return Set.copyOf(models);
    }

    private MapSqlParameterSource toParams(VirtualKey k) {
        return new MapSqlParameterSource().addValue("id", k.id()).addValue("tenantId", k.tenantId())
                .addValue("publicKeyId", k.publicKeyId()).addValue("secretDigest", k.secretDigest())
                .addValue("displayPrefix", k.displayPrefix()).addValue("lastFour", k.lastFour())
                .addValue("userId", k.userId()).addValue("projectId", k.projectId()).addValue("grantId", k.grantId())
                .addValue("upstreamCredentialId", k.upstreamCredentialId()).addValue("purpose", k.purpose().name())
                .addValue("name", k.name()).addValue("cachePolicy", k.cachePolicy())
                .addValue("status", k.status().name()).addValue("createdAt", Timestamp.from(k.createdAt()))
                .addValue("lastUsedAt", k.lastUsedAt() != null ? Timestamp.from(k.lastUsedAt()) : null)
                .addValue("revokedAt", k.revokedAt() != null ? Timestamp.from(k.revokedAt()) : null)
                .addValue("replacedByKeyId", k.replacedByKeyId()).addValue("version", k.version())
                .addValue("expiresAt", k.expiresAt() != null ? Timestamp.from(k.expiresAt()) : null)
                .addValue("cacheInjectionPolicy", k.cacheInjectionPolicy());
    }
}
