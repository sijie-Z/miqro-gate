package com.miqroera.miqrokey.controlplane.service;

import com.miqroera.miqrokey.domain.usage.CacheBustFingerprints;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Zero-content prompt-cache bust root-cause analyzer (ADR-0031 D3).
 *
 * <p>
 * Compares consecutive turns of a session using only the four 8-byte
 * irreversible structural hashes ({@code tools_hash}, {@code system_hash},
 * {@code prefix_hash}, {@code params_hash}), {@code credential_id}, and turn
 * spacing — zero prompt, code, tool payload, or response text is ever read or
 * returned.
 * </p>
 */
@Service
public class CacheBustDiagnosisService {

    /** Upstream prompt-cache idle TTL heuristic (5 minutes, Anthropic default). */
    public static final long DEFAULT_TTL_SECONDS = 300L;

    private static final int MAX_TURNS = 200;

    private final NamedParameterJdbcTemplate jdbc;

    public CacheBustDiagnosisService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public enum BustReason {
        FIRST_TURN, CACHE_HIT, TOOLS_MUTATED, SYSTEM_PROMPT_DYNAMIC, PARAMS_CHANGED, CREDENTIAL_SWITCHED, HISTORY_REWRITTEN, TTL_EXPIRED, UNKNOWN_MISS
    }

    public record TurnDiagnosis(UUID usageEventId, Instant occurredAt, String modelId, UUID credentialId,
            Long inputTokens, Long cacheReadTokens, Long cacheCreationTokens, Long deltaSeconds, BustReason reason,
            String toolsHash, String systemHash, String prefixHash, String paramsHash) {
    }

    public record SessionCacheBustReport(String sessionId, int totalTurns, int cacheHitTurns, int bustTurns,
            List<TurnDiagnosis> turns) {
    }

    public record ProfiledSessionSummary(String sessionId, long turns, long cacheHitTurns, Instant lastOccurredAt) {
    }

    public List<ProfiledSessionSummary> listProfiledSessions(UUID tenantId, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 100));
        return jdbc.query("""
                SELECT session_id,
                       count(*) AS turns,
                       count(*) FILTER (WHERE COALESCE(cache_read_input_tokens, 0) > 0) AS hit_turns,
                       max(occurred_at) AS last_occurred_at
                FROM usage_event
                WHERE tenant_id = :tenantId
                  AND session_id IS NOT NULL
                  AND params_hash IS NOT NULL
                GROUP BY session_id
                ORDER BY max(occurred_at) DESC
                LIMIT :limit
                """, new MapSqlParameterSource("tenantId", tenantId).addValue("limit", boundedLimit),
                (rs, i) -> new ProfiledSessionSummary(rs.getString("session_id"), rs.getLong("turns"),
                        rs.getLong("hit_turns"), rs.getTimestamp("last_occurred_at").toInstant()));
    }

    public SessionCacheBustReport diagnoseSession(UUID tenantId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SESSION_ID_REQUIRED", "sessionId must not be blank");
        }
        String normalizedSession = sessionId.trim();
        List<RawTurn> rows = jdbc.query("""
                SELECT id, occurred_at, model_id, credential_id,
                       input_tokens, cache_read_input_tokens, cache_creation_input_tokens,
                       tools_hash, system_hash, prefix_hash, params_hash
                FROM usage_event
                WHERE tenant_id = :tenantId
                  AND session_id = :sessionId
                  AND params_hash IS NOT NULL
                ORDER BY occurred_at ASC, id ASC
                LIMIT :limit
                """,
                new MapSqlParameterSource("tenantId", tenantId).addValue("sessionId", normalizedSession)
                        .addValue("limit", MAX_TURNS),
                (rs, i) -> new RawTurn((UUID) rs.getObject("id"), rs.getTimestamp("occurred_at").toInstant(),
                        rs.getString("model_id"), (UUID) rs.getObject("credential_id"),
                        rs.getObject("input_tokens", Long.class), rs.getObject("cache_read_input_tokens", Long.class),
                        rs.getObject("cache_creation_input_tokens", Long.class), rs.getBytes("tools_hash"),
                        rs.getBytes("system_hash"), rs.getBytes("prefix_hash"), rs.getBytes("params_hash")));

        List<TurnDiagnosis> diagnosed = new ArrayList<>(rows.size());
        RawTurn prev = null;
        int hitTurns = 0;
        int bustTurns = 0;
        for (RawTurn cur : rows) {
            Long deltaSeconds = prev == null
                    ? null
                    : Duration.between(prev.occurredAt(), cur.occurredAt()).getSeconds();
            BustReason reason = classify(prev, cur, deltaSeconds);
            if (reason == BustReason.CACHE_HIT) {
                hitTurns++;
            } else if (reason != BustReason.FIRST_TURN) {
                bustTurns++;
            }
            diagnosed.add(new TurnDiagnosis(cur.id(), cur.occurredAt(), cur.modelId(), cur.credentialId(),
                    cur.inputTokens(), cur.cacheReadTokens(), cur.cacheCreationTokens(), deltaSeconds, reason,
                    CacheBustFingerprints.toHex(cur.toolsHash()), CacheBustFingerprints.toHex(cur.systemHash()),
                    CacheBustFingerprints.toHex(cur.prefixHash()), CacheBustFingerprints.toHex(cur.paramsHash())));
            prev = cur;
        }
        return new SessionCacheBustReport(normalizedSession, diagnosed.size(), hitTurns, bustTurns, diagnosed);
    }

    static BustReason classify(RawTurn prev, RawTurn cur, Long deltaSeconds) {
        if (prev == null) {
            return BustReason.FIRST_TURN;
        }
        if (cur.cacheReadTokens() != null && cur.cacheReadTokens() > 0) {
            return BustReason.CACHE_HIT;
        }
        if (!Arrays.equals(prev.toolsHash(), cur.toolsHash())) {
            return BustReason.TOOLS_MUTATED;
        }
        if (!Arrays.equals(prev.systemHash(), cur.systemHash())) {
            return BustReason.SYSTEM_PROMPT_DYNAMIC;
        }
        if (!Arrays.equals(prev.paramsHash(), cur.paramsHash())) {
            return BustReason.PARAMS_CHANGED;
        }
        if (prev.credentialId() != null && !prev.credentialId().equals(cur.credentialId())) {
            return BustReason.CREDENTIAL_SWITCHED;
        }
        if (deltaSeconds != null && deltaSeconds > DEFAULT_TTL_SECONDS) {
            return BustReason.TTL_EXPIRED;
        }
        if (!Arrays.equals(prev.prefixHash(), cur.prefixHash())) {
            return BustReason.HISTORY_REWRITTEN;
        }
        return BustReason.UNKNOWN_MISS;
    }

    record RawTurn(UUID id, Instant occurredAt, String modelId, UUID credentialId, Long inputTokens,
            Long cacheReadTokens, Long cacheCreationTokens, byte[] toolsHash, byte[] systemHash, byte[] prefixHash,
            byte[] paramsHash) {
    }
}
