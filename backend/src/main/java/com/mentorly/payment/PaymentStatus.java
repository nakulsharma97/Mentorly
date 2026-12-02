package com.mentorly.payment;

/**
 * Enumerates payment status.
 */
public enum PaymentStatus {
    PENDING,
    INITIATED,
    ESCROWED,
    RELEASED,
    COMPLETED,
    REFUNDED,
    FAILED;

    /**
     * @deprecated access decisions must use {@link #grantsSessionAccess()}: no
     *             flow assigns {@code COMPLETED}, so comparing against it denied
     *             every paid learner.
     */
    @Deprecated
    public boolean isCompleted() {
        return this == COMPLETED;
    }

    /**
     * Whether money for this session is held or has been settled, i.e. the
     * learner has paid. {@code ESCROWED} is the normal paid state (funds held),
     * {@code RELEASED}/{@code COMPLETED} mean the payout already happened.
     *
     * <p>Free sessions have no payment at all and are handled by the caller.
     */
    public boolean grantsSessionAccess() {
        return this == ESCROWED || this == RELEASED || this == COMPLETED;
    }

    public static boolean isTerminal(PaymentStatus status) {
        return status == ESCROWED || status == RELEASED
                || status == COMPLETED || status == REFUNDED;
    }
}
