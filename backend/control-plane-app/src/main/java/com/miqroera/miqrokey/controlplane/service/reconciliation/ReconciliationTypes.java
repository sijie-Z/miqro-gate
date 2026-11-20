package com.miqroera.miqrokey.controlplane.service.reconciliation;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Shared records for bill reconciliation (F19 contract draft, 2026-09-09). Pure
 * data; the engine and parser live beside this file. Real provider parsers and
 * the fingerprint level are WAITING_FOR_SAMPLE - this surface is the canonical
 * contract only (docs/bill-reconciliation-contract.md).
 */
public final class ReconciliationTypes {

    /** One canonical bill row (JSONL object, camelCase). */
    public record BillLine(String providerRequestId, Instant occurredAt, String modelId, String providerProductCode,
            Long inputTokens, Long outputTokens, Long cacheReadTokens, String amount, String currency, String status,
            String providerRowRef) {
    }

    /**
     * A local usage row (usage_event projection) used as the match target.
     * {@code amount}/{@code currency} are the frozen event cost
     * ({@code base_cost_amount}/{@code price_currency}, V64/V66) used for the
     * amount tolerance check (#715); both are null when the row was never priced
     * ({@code price_status} NULL/PARTIAL/UNAVAILABLE - "unknown" is not zero).
     */
    public record LocalUsageRow(String localRef, String providerRequestId, Instant occurredAt, String modelId,
            String providerProductCode, Long inputTokens, Long outputTokens, Long cacheReadTokens, boolean success,
            BigDecimal amount, String currency) {

        /** Rows without a frozen cost (pre-#715 construction and unpriced events). */
        public LocalUsageRow(String localRef, String providerRequestId, Instant occurredAt, String modelId,
                String providerProductCode, Long inputTokens, Long outputTokens, Long cacheReadTokens,
                boolean success) {
            this(localRef, providerRequestId, occurredAt, modelId, providerProductCode, inputTokens, outputTokens,
                    cacheReadTokens, success, null, null);
        }
    }

    public enum Verdict {
        MATCHED, PARTIAL, UNMATCHED_PROVIDER, UNMATCHED_LOCAL
    }

    /**
     * Outcome of the per-row amount tolerance check (#715). Deliberately separate
     * from {@link Verdict}: a row whose amount is outside tolerance is still
     * MATCHED - the match was established by identity/tokens, and only the money
     * disagrees. Folding it into {@code Verdict} would change the four-state
     * contract (V42 CHECK, API filters, frontend enum) for what is a flag.
     */
    public enum AmountCheck {
        /** Bill amount and local frozen cost agree within tolerance. */
        OK,
        /** Both sides are comparable but differ by more than the tolerance. */
        OUT_OF_TOLERANCE,
        /**
         * No comparison possible: local amount unknown, or currencies differ/missing.
         */
        UNCOMPARABLE
    }

    /** How a row matched (fingerprint+model+time level is deferred to sample). */
    public enum MatchLevel {
        REQUEST_ID, MODEL_TIME, TOKENS, NONE
    }

    /**
     * Per-bill-row result; UNMATCHED_LOCAL rows are derived locally instead.
     * {@code amountCheck} is null where the check does not apply (no local match,
     * derived rows); {@link BillReconciliationEngine} fills it for levels 1-3.
     */
    public record RowResult(String providerRowRef, Verdict verdict, MatchLevel level, String localRef,
            AmountCheck amountCheck) {

        /** Rows that carry no amount check (bill-unmatched, derived locals). */
        public RowResult(String providerRowRef, Verdict verdict, MatchLevel level, String localRef) {
            this(providerRowRef, verdict, level, localRef, null);
        }
    }

    /**
     * Bucket-level PARTIAL: bill rows without ids share a product + 5-minute
     * bucket.
     */
    public record BucketDiff(String productCode, Instant bucketStart, int providerCount, int localCount) {
    }

    /**
     * Aggregated report. {@code amountDiff} is the sum of UNMATCHED_PROVIDER
     * amounts - the billed-but-unattributed gap (local rows carry no billed amount,
     * so this is the attribution gap, not a per-row delta). {@code amountMismatch}
     * is the count of matched rows whose amount check landed
     * {@link AmountCheck#OUT_OF_TOLERANCE} (#715); it never changes any verdict and
     * is disjoint from {@code amountDiff}.
     */
    public record Report(int total, int matched, int partial, int unmatchedProvider, List<RowResult> unmatchedLocalRows,
            BigDecimal amountDiff, List<RowResult> rows, List<BucketDiff> buckets, int amountMismatch) {

        /** Pre-#715 shape: no amount check ran, so the mismatch count is zero. */
        public Report(int total, int matched, int partial, int unmatchedProvider, List<RowResult> unmatchedLocalRows,
                BigDecimal amountDiff, List<RowResult> rows, List<BucketDiff> buckets) {
            this(total, matched, partial, unmatchedProvider, unmatchedLocalRows, amountDiff, rows, buckets, 0);
        }

        /** Backwards-compatible count accessor (#334 added the row-level list). */
        public int unmatchedLocal() {
            return unmatchedLocalRows.size();
        }
    }

    /** One malformed/missing-field canonical line (parser keeps going). */
    public record LineError(int lineNumber, String code, String detail) {
    }

    public record Parsed(List<BillLine> lines, List<LineError> errors) {
    }

    private ReconciliationTypes() {
    }
}
