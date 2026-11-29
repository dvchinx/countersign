package io.github.dvchinx.countersign.core.model;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * What enforcing every policy would have decided about a call, when that differs from what was enforced (ADR 0016).
 *
 * <p>Recorded next to the enforced decision, never instead of it: a receipt's {@code decision} always says what
 * happened to the call, so a reader that does not know this type is never told that a call that ran was denied. An
 * observed decision shows up when a monitored policy, or a monitored default decision, would have decided otherwise,
 * and answers "what happens if I switch this to enforce?".
 *
 * @param decision the kind of decision enforcing every policy would have made
 * @param basis why it would have been reached
 * @param policyId the policy that would have decided, or {@code null} for the default decision
 * @param reason the decision's reason, or {@code null} for {@link Decision.Type#ALLOW}
 */
public record ObservedDecision(
        Decision.Type decision,
        EvaluationResult.Basis basis,
        @Nullable String policyId,
        @Nullable String reason) {

    /**
     * Creates an observed decision.
     *
     * @throws IllegalArgumentException if a policy id is missing or present where it should not be
     */
    public ObservedDecision {
        Objects.requireNonNull(decision, "decision");
        Objects.requireNonNull(basis, "basis");
        boolean policyDecided =
                basis == EvaluationResult.Basis.POLICY_MATCHED || basis == EvaluationResult.Basis.EVALUATION_FAILED;
        if (policyDecided != (policyId != null)) {
            throw new IllegalArgumentException("policyId is required exactly when a policy decided");
        }
    }

    /**
     * Records an evaluation result as an observed decision.
     *
     * @param result what enforcing every policy would have decided
     * @return the observed decision
     */
    public static ObservedDecision of(EvaluationResult result) {
        Objects.requireNonNull(result, "result");
        return new ObservedDecision(
                result.decision().type(), result.basis(), result.policyId(), reasonOf(result.decision()));
    }

    private static @Nullable String reasonOf(Decision decision) {
        return switch (decision) {
            case Decision.Allow allow -> null;
            case Decision.Deny deny -> deny.reason();
            case Decision.RequireApproval approval -> approval.reason();
        };
    }
}
