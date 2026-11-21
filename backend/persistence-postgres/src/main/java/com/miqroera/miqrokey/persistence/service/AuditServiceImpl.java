package com.miqroera.miqrokey.persistence.service;

import com.miqroera.miqrokey.domain.model.AdminAuditEvent;
import com.miqroera.miqrokey.domain.repository.AdminAuditEventRepository;
import com.miqroera.miqrokey.domain.service.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;

/**
 * Default {@link AuditService} implementation.
 *
 * <p>
 * Each event is tamper-evident: its {@code currentEventHash} is computed as
 * {@code SHA-256(previousHash || canonicalEncoding(allImmutableFields))}.
 * Changing any event field (tenantId, actorId, action, targetType, targetId,
 * changeSummary, adminRequestId, id, createdAt) will break the hash chain,
 * which can be verified by recomputing every link from the genesis hash.
 * </p>
 *
 * <p>
 * Concurrency is serialised at the PostgreSQL level via
 * {@code pg_advisory_xact_lock} — a transaction-scoped advisory lock that works
 * correctly even when the audit table is empty (unlike
 * {@code SELECT ... FOR UPDATE}, which cannot lock a non-existent row). This is
 * restart-safe and correct across multiple JVM instances.
 * </p>
 *
 * <p>
 * <b>Head selection:</b> {@code findMostRecent()} orders by
 * {@code chain_position DESC} — a database-monotonic identity/sequence assigned
 * at INSERT time. JVM clock ({@code Instant.now()}) and random UUID are
 * deliberately NOT used for head ordering because they can be causally out of
 * order under concurrent advisory-lock writers. The advisory lock serialises
 * the read→insert critical section, but pre-lock timestamps can disagree with
 * commit order; {@code chain_position} reflects the true causal commit order.
 * </p>
 *
 * <p>
 * A fixed global chain lock key is acceptable because the current audit chain
 * is global (not per-tenant). The advisory lock is released automatically when
 * the transaction commits or rolls back.
 * </p>
 *
 * <p>
 * <b>Transaction propagation:</b> uses default {@code REQUIRED} propagation.
 * Audit events join the caller's transaction so that the audit insert and the
 * caller's other writes are atomic (e.g. bootstrap user insert + BOOTSTRAP
 * audit event in one transaction avoids FK-lock self-deadlock). The advisory
 * lock, predecessor read, and event insert all execute in the same transaction.
 * When called without an outer transaction the method still starts its own
 * transaction via Spring's default proxy behaviour.
 * </p>
 */
@Service
public class AuditServiceImpl implements AuditService {

    private static final Logger LOG = LoggerFactory.getLogger(AuditServiceImpl.class);
    private static final byte[] GENESIS_HASH = new byte[32]; // all-zero genesis

    /**
     * Width of {@code admin_audit_events.admin_request_id}
     * ({@code V1__core_tables.sql:476}). PostgreSQL counts characters — code points
     * — so the bound below is applied in code points, not UTF-16 units.
     */
    static final int REQUEST_ID_MAX_CODE_POINTS = 64;

    private final AdminAuditEventRepository repository;
    private final Clock clock;

    /** Constructor selection is explicit: the clock seam is for tests only. */
    @org.springframework.beans.factory.annotation.Autowired
    public AuditServiceImpl(AdminAuditEventRepository repository) {
        this(repository, Clock.systemUTC());
    }

    /** Test seam: a pinned clock drives {@code created_at} + hash determinism. */
    public AuditServiceImpl(AdminAuditEventRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Override
    public void acquireChainLock() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("acquireChainLock() must run inside a transaction: outside one the "
                    + "advisory lock is released as soon as the call returns, which would silently drop the "
                    + "serialisation this call exists to establish");
        }
        repository.acquireChainLock();
    }

    @Override
    @Transactional
    public void record(UUID tenantId, UUID actorId, String action, String targetType, UUID targetId,
            String changeSummary, String requestId) {
        record(tenantId, actorId, action, targetType, targetId, changeSummary, requestId,
                AdminAuditEvent.RESULT_SUCCESS);
    }

    @Override
    @Transactional
    public void record(UUID tenantId, UUID actorId, String action, String targetType, UUID targetId,
            String changeSummary, String requestId, String result) {

        // #362: fixed to microseconds BEFORE hashing and persisting. Windows-class
        // clocks expose 100 ns ticks, and pgjdbc rounds sub-microsecond digits
        // into PG's microsecond timestamptz (round-half-up) — a pre-lock value
        // like <sec>.9999996 s was stored as the NEXT millisecond while the hash
        // covered the original one, so ~1 event in 2000 failed the hash
        // recomputation under load. Microsecond-aligned instants are stored
        // exactly, making the persisted timestamp bit-for-bit reproducible.
        Instant now = Instant.now(clock).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        UUID id = UUID.randomUUID();

        // Normalise changeSummary to the exact jsonb text form PostgreSQL will
        // persist (jsonb reorders object keys and strips insignificant
        // whitespace). Hashing the caller's raw string would make the stored
        // hash irreproducible from the persisted row, breaking tamper-evidence
        // verification for non-scalar summaries.
        String normalizedSummary = repository.normalizeChangeSummary(changeSummary);

        // #1328: bound the caller-supplied correlation id to the column width
        // BEFORE hashing — see boundRequestId.
        String boundedRequestId = boundRequestId(requestId);

        // Acquire PostgreSQL transaction-scoped advisory lock to serialise chain-link
        // construction across concurrent writers and JVM instances. The lock is
        // released when the current transaction commits.
        repository.acquireChainLock();

        // Read predecessor under the advisory lock — no FOR UPDATE needed.
        // Head selection uses chain_position DESC (database-monotonic), not
        // created_at/id, so pre-lock Instant/UUID skew cannot fork the chain.
        AdminAuditEvent predecessor = repository.findMostRecent();
        byte[] previousHash = predecessor != null ? predecessor.currentEventHash() : GENESIS_HASH.clone(); // defensive
                                                                                                           // copy —
                                                                                                           // never
                                                                                                           // mutate the
                                                                                                           // static
                                                                                                           // genesis

        // Compute hash over all security-relevant immutable event fields
        byte[] currentHash = computeEventHash(id, tenantId, actorId, action, targetType, targetId, normalizedSummary,
                boundedRequestId, now, previousHash);

        // The outcome is carried on the row but NOT into the hash: the chain proves
        // who did what and when, and folding the result in would invalidate every
        // row written before this column existed. See AdminAuditEvent's javadoc.
        AdminAuditEvent event = new AdminAuditEvent(id, tenantId, actorId, action, targetType, targetId,
                normalizedSummary, null, boundedRequestId, previousHash, currentHash, now, 0L, result);
        // chainPosition == 0 is a placeholder — the database assigns the real
        // value via DEFAULT nextval('admin_audit_events_chain_seq') on INSERT.
        repository.insert(event);

        // Zero-fill temporary arrays. previousHash is always a fresh array
        // (either a clone from currentEventHash() or a clone of GENESIS_HASH).
        Arrays.fill(previousHash, (byte) 0);
    }

    /**
     * Bound a caller-supplied correlation id to the width of
     * {@code admin_audit_events.admin_request_id} (#1328).
     *
     * <p>
     * The id is decoration: it is not an input to the audited operation and appears
     * in no validation contract. Its length must therefore never decide whether an
     * administrative action succeeds, and never decide whether that action leaves
     * an audit trail. Before this bound existed, an over-long {@code X-Request-Id}
     * made the audit INSERT raise {@code DataIntegrityViolationException} ("value
     * too long for type character varying(64)"): callers inside a transaction were
     * rolled back entirely while callers outside one (e.g.
     * {@code AlertRuleService.create}) had already committed — the action landed
     * with no audit row, and the response claimed a {@code 409 RESOURCE_CONFLICT}
     * about a configuration conflict that did not exist.
     * </p>
     *
     * <p>
     * Runs <b>before</b> {@link #computeEventHash}, so the stored hash still
     * reproduces from the stored row — {@code AuditChainIntegrityTest} recomputes
     * every link from genesis. Truncating at INSERT time instead would leave the
     * value and the hash disagreeing and make the whole chain unverifiable, which
     * would be worse than the defect.
     * </p>
     */
    static String boundRequestId(String requestId) {
        if (requestId == null || requestId.codePointCount(0, requestId.length()) <= REQUEST_ID_MAX_CODE_POINTS) {
            return requestId;
        }
        // offsetByCodePoints cannot land inside a surrogate pair, so the result
        // is always well-formed UTF-16 (a split pair would not survive the
        // UTF-8 encode in computeEventHash).
        String bounded = requestId.substring(0, requestId.offsetByCodePoints(0, REQUEST_ID_MAX_CODE_POINTS));
        // Lengths only: the value is caller-supplied and must not reach a log line
        // unescaped (#1303 / #1313).
        LOG.warn(
                "Bound the caller-supplied admin_request_id to the {}-character audit column: {} code points"
                        + " supplied, {} stored",
                REQUEST_ID_MAX_CODE_POINTS, requestId.codePointCount(0, requestId.length()),
                bounded.codePointCount(0, bounded.length()));
        return bounded;
    }

    /**
     * Compute a deterministic SHA-256 hash over all security-relevant immutable
     * event fields plus the previous hash. The canonical encoding is: previousHash
     * (32 bytes) || id (16 bytes, MSB) || tenantId (16 bytes, MSB) || actorId (16
     * bytes MSB, or zeros) || action (UTF-8) || targetType (UTF-8) || targetId (16
     * bytes MSB, or zeros) || changeSummary (UTF-8) || adminRequestId (UTF-8) ||
     * createdAt (epoch millis, 8 bytes BE).
     */
    public static byte[] computeEventHash(UUID id, UUID tenantId, UUID actorId, String action, String targetType,
            UUID targetId, String changeSummary, String adminRequestId, Instant createdAt, byte[] previousHash) {

        byte[] actionBytes = (action != null) ? action.getBytes(StandardCharsets.UTF_8) : new byte[0];
        byte[] targetTypeBytes = (targetType != null) ? targetType.getBytes(StandardCharsets.UTF_8) : new byte[0];
        byte[] changeSummaryBytes = (changeSummary != null)
                ? changeSummary.getBytes(StandardCharsets.UTF_8)
                : new byte[0];
        byte[] adminRequestIdBytes = (adminRequestId != null)
                ? adminRequestId.getBytes(StandardCharsets.UTF_8)
                : new byte[0];

        byte[] idBytes = uuidToBytes(id);
        byte[] tenantIdBytes = uuidToBytes(tenantId);
        byte[] actorIdBytes = uuidToBytes(actorId != null ? actorId : new UUID(0, 0));
        byte[] targetIdBytes = uuidToBytes(targetId != null ? targetId : new UUID(0, 0));

        int exactSize = previousHash.length + idBytes.length + tenantIdBytes.length + actorIdBytes.length + 4
                + actionBytes.length + 4 + targetTypeBytes.length + targetIdBytes.length + 4 + changeSummaryBytes.length
                + 4 + adminRequestIdBytes.length + 8;

        ByteBuffer buf = ByteBuffer.allocate(exactSize);

        buf.put(previousHash);
        buf.put(idBytes);
        buf.put(tenantIdBytes);
        buf.put(actorIdBytes);
        buf.putInt(actionBytes.length);
        buf.put(actionBytes);
        buf.putInt(targetTypeBytes.length);
        buf.put(targetTypeBytes);
        buf.put(targetIdBytes);
        buf.putInt(changeSummaryBytes.length);
        buf.put(changeSummaryBytes);
        buf.putInt(adminRequestIdBytes.length);
        buf.put(adminRequestIdBytes);
        buf.putLong(createdAt.toEpochMilli());

        byte[] result = sha256(buf.array());
        Arrays.fill(buf.array(), (byte) 0);
        return result;
    }

    private static byte[] uuidToBytes(UUID uuid) {
        ByteBuffer bb = ByteBuffer.wrap(new byte[16]);
        bb.putLong(uuid.getMostSignificantBits());
        bb.putLong(uuid.getLeastSignificantBits());
        return bb.array();
    }

    static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}
