package com.miqroera.miqrokey.controlplane.service.reconciliation;

import com.miqroera.miqrokey.controlplane.service.reconciliation.ReconciliationTypes.AmountCheck;

import java.math.BigDecimal;

/**
 * Amount tolerance for matched bill rows (#715,
 * docs/bill-reconciliation-contract.md 「匹配规则」): a matched row is
 * {@link AmountCheck#OK} when the billed amount and the local frozen event cost
 * ({@code base_cost_amount}, V66) differ by at most
 * {@code max(|bill| × 0.5%, 0.01)} of the billing currency.
 *
 * <p>
 * Pure function, no IO: the engine calls it per matched row and the service
 * only feeds it the columns. The check never changes a {@code Verdict} - a
 * match is established by identity or tokens, and this only flags the money.
 * </p>
 *
 * <p>
 * Deliberate non-comparisons (all {@link AmountCheck#UNCOMPARABLE}), because
 * "no answer" must not read as "agrees":
 * </p>
 * <ul>
 * <li>{@code localAmount} null - the event was never priced or its price is
 * UNAVAILABLE; V66 is explicit that NULL is "no price known", not 0.</li>
 * <li>{@code billAmount} null or not a decimal literal - nothing to compare
 * against. The canonical parser already reports such values as line errors, but
 * the engine is a public surface of its own, so it must not throw there.</li>
 * <li>currencies differ, ignoring case - different money, not a rounding gap.
 * One side null is also UNCOMPARABLE: an unknown currency cannot be shown to be
 * the same currency, and guessing "probably the import currency" would turn a
 * missing price column into a false OK. Conservative by design - an
 * uncomparable row is visible in the report as such instead of silently
 * passing.</li>
 * </ul>
 */
public final class AmountTolerance {

    /** Relative tolerance: 0.5% of the bill amount. */
    static final BigDecimal RELATIVE = new BigDecimal("0.005");

    /**
     * Absolute floor: 0.01 of the currency unit, so small bills are not held to
     * sub-cent precision.
     */
    static final BigDecimal ABSOLUTE_FLOOR = new BigDecimal("0.01");

    private AmountTolerance() {
    }

    /**
     * Null-safe tolerance check. {@code billAmount} is the canonical decimal string
     * exactly as uploaded; {@code localAmount} is the frozen event cost.
     */
    public static AmountCheck check(String billAmount, String billCurrency, BigDecimal localAmount,
            String localCurrency) {
        if (billAmount == null || localAmount == null) {
            return AmountCheck.UNCOMPARABLE;
        }
        if (billCurrency == null || localCurrency == null
                || !billCurrency.trim().equalsIgnoreCase(localCurrency.trim())) {
            return AmountCheck.UNCOMPARABLE;
        }
        BigDecimal bill;
        try {
            bill = new BigDecimal(billAmount.trim());
        } catch (NumberFormatException e) {
            return AmountCheck.UNCOMPARABLE;
        }
        // |bill × 0.5%|, floored at 0.01. compareTo throughout: BigDecimal.equals
        // compares scale too, so 0.005 vs 0.0050 would wrongly differ.
        BigDecimal tolerance = bill.abs().multiply(RELATIVE).max(ABSOLUTE_FLOOR);
        BigDecimal diff = bill.subtract(localAmount).abs();
        return diff.compareTo(tolerance) <= 0 ? AmountCheck.OK : AmountCheck.OUT_OF_TOLERANCE;
    }
}
