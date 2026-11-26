package com.miqroera.miqrokey.controlplane.dto;

/**
 * Outcome of one price-basis backfill pass (#710 / F21-A).
 *
 * <p>
 * {@code unavailable} is reported separately from {@code complete} on purpose:
 * an operator needs to see how much history is genuinely unreconstructable,
 * rather than having it folded into a success count. Those rows keep NULL
 * prices — a silent zero would read as "free" instead of "price unknown".
 * </p>
 *
 * @param scanned
 *            rows that had never been evaluated and were stamped by this pass
 * @param complete
 *            every dimension that took part was priced
 * @param partial
 *            some dimensions priced, others had no price in force
 * @param unavailable
 *            no dimension could be priced — the event predates any price we
 *            hold, or its participating prices span more than one currency
 * @param mixedCurrency
 *            the subset of {@code unavailable} that was rejected because the
 *            selected price rows carried two or more different currencies
 *            (ADR-0028 D6). Counted separately so the operator can see why
 *            history is unpriced, but still part of {@code unavailable}: those
 *            rows kept every price column NULL and were not converted
 * @param baseCostFilled
 *            rows that already held a price basis but no frozen amount, and
 *            whose amount this pass completed (#771). Counted apart from
 *            {@code scanned} because nothing was re-evaluated for them
 * @param reclassified
 *            rows whose stored verdict the rule in force now disagrees with
 *            (#777). Also separate from {@code scanned}: the verdict was
 *            recomputed from the prices the row already froze, so no decision
 *            was revised — only a label brought up to date
 */
public record UsagePriceBackfillResult(long scanned, long complete, long partial, long unavailable, long mixedCurrency,
        long baseCostFilled, long reclassified) {
}
