package io.github.dvchinx.countersign.core.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.model.EvaluationResult;
import io.github.dvchinx.countersign.core.model.JsonNumber;
import io.github.dvchinx.countersign.core.model.JsonObject;
import io.github.dvchinx.countersign.core.model.ToolInvocation;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Monitor mode in the engine (ADR 0016): what is enforced, and what is only observed. */
class MonitorModeTest {

    private static final Decision FAIL_CLOSED = Decision.deny("No policy allows this call");
    private static final Decision MOVES_MONEY = Decision.requireApproval("Moves real money");
    private static final Decision TOO_MUCH = Decision.deny("Too much");

    private static final Condition AMOUNT_ABOVE_1000 = invocation -> {
        JsonNumber amount = (JsonNumber) invocation.arguments().get("amount");
        return amount != null && amount.value().compareTo(BigDecimal.valueOf(1000)) > 0;
    };

    private static final Condition THROWS = invocation -> {
        throw new IllegalStateException("broken condition");
    };

    private static ToolInvocation transfer(long amount) {
        return ToolInvocation.of(
                "payments.transfer", JsonObject.builder().put("amount", amount).build());
    }

    private static Policy.Builder policy(String id) {
        return Policy.builder(id).tools("payments.*");
    }

    @Test
    void monitorModeLetsThroughWhatTheDefaultWouldDenyAndObservesTheDenial() {
        PolicyEngine engine = new PolicyEngine(List.of(), List.of(), FAIL_CLOSED, EnforcementMode.MONITOR);

        PolicyEngine.Assessment assessment = engine.assess(transfer(10));

        assertThat(assessment.enforced()).isEqualTo(EvaluationResult.defaultDecision(Decision.allow()));
        assertThat(assessment.observed()).isEqualTo(EvaluationResult.defaultDecision(FAIL_CLOSED));
        assertThat(engine.evaluate(transfer(10))).isEqualTo(assessment.enforced());
    }

    @Test
    void monitorModeObservesAnApprovalWithoutRequiringIt() {
        PolicyEngine engine = new PolicyEngine(
                List.of(policy("transfers-need-approval")
                        .when(AMOUNT_ABOVE_1000)
                        .decision(MOVES_MONEY)
                        .build()),
                List.of(),
                FAIL_CLOSED,
                EnforcementMode.MONITOR);

        PolicyEngine.Assessment assessment = engine.assess(transfer(5000));

        assertThat(assessment.enforced().decision()).isEqualTo(Decision.allow());
        assertThat(assessment.observed()).isEqualTo(EvaluationResult.matched("transfers-need-approval", MOVES_MONEY));
    }

    @Test
    void aMonitoredPolicyIsSkippedForTheEnforcedDecision() {
        PolicyEngine engine = new PolicyEngine(
                List.of(
                        policy("new-limit")
                                .when(AMOUNT_ABOVE_1000)
                                .decision(TOO_MUCH)
                                .mode(EnforcementMode.MONITOR)
                                .build(),
                        policy("payments-allowed").decision(Decision.allow()).build()),
                FAIL_CLOSED);

        PolicyEngine.Assessment assessment = engine.assess(transfer(5000));

        assertThat(assessment.enforced()).isEqualTo(EvaluationResult.matched("payments-allowed", Decision.allow()));
        assertThat(assessment.observed()).isEqualTo(EvaluationResult.matched("new-limit", TOO_MUCH));
    }

    @Test
    void aMonitoredPolicyThatThrowsDoesNotDenyAndIsObservedAsFailed() {
        PolicyEngine engine = new PolicyEngine(
                List.of(
                        policy("broken").when(THROWS).decision(TOO_MUCH).build(),
                        policy("payments-allowed")
                                .decision(Decision.allow())
                                .mode(EnforcementMode.ENFORCE)
                                .build()),
                List.of(),
                FAIL_CLOSED,
                EnforcementMode.MONITOR);

        PolicyEngine.Assessment assessment = engine.assess(transfer(5000));

        assertThat(assessment.enforced()).isEqualTo(EvaluationResult.matched("payments-allowed", Decision.allow()));
        assertThat(assessment.observed()).isEqualTo(EvaluationResult.failed("broken"));
    }

    @Test
    void anEnforcedPolicyThatThrowsStillDeniesInMonitorMode() {
        PolicyEngine engine = new PolicyEngine(
                List.of(
                        policy("observed-allow").decision(Decision.allow()).build(),
                        policy("broken")
                                .when(THROWS)
                                .decision(TOO_MUCH)
                                .mode(EnforcementMode.ENFORCE)
                                .build()),
                List.of(),
                FAIL_CLOSED,
                EnforcementMode.MONITOR);

        PolicyEngine.Assessment assessment = engine.assess(transfer(5000));

        assertThat(assessment.enforced()).isEqualTo(EvaluationResult.failed("broken"));
        assertThat(assessment.observed()).isEqualTo(EvaluationResult.matched("observed-allow", Decision.allow()));
    }

    @Test
    void aPolicyCanBeEnforcedUnderAGlobalMonitorMode() {
        PolicyEngine engine = new PolicyEngine(
                List.of(policy("no-big-transfers")
                        .when(AMOUNT_ABOVE_1000)
                        .decision(TOO_MUCH)
                        .mode(EnforcementMode.ENFORCE)
                        .build()),
                List.of(),
                FAIL_CLOSED,
                EnforcementMode.MONITOR);

        assertThat(engine.assess(transfer(5000)))
                .isEqualTo(new PolicyEngine.Assessment(EvaluationResult.matched("no-big-transfers", TOO_MUCH), null));
        assertThat(engine.assess(transfer(10)).enforced().decision()).isEqualTo(Decision.allow());
    }

    @Test
    void mandatoryPoliciesStayEnforcedInMonitorMode() {
        PolicyEngine engine = new PolicyEngine(
                List.of(policy("observed-deny").decision(TOO_MUCH).build()),
                List.of(Policy.builder("requires-approval.payments.transfer")
                        .tools("payments.transfer")
                        .decision(MOVES_MONEY)
                        .build()),
                FAIL_CLOSED,
                EnforcementMode.MONITOR);

        PolicyEngine.Assessment assessment = engine.assess(transfer(10));

        assertThat(assessment.enforced())
                .isEqualTo(EvaluationResult.matched("requires-approval.payments.transfer", MOVES_MONEY));
        assertThat(assessment.observed()).isEqualTo(EvaluationResult.matched("observed-deny", TOO_MUCH));
    }

    @Test
    void aMandatoryPolicyThatThrowsDeniesInMonitorMode() {
        PolicyEngine engine = new PolicyEngine(
                List.of(),
                List.of(Policy.builder("requires-approval.payments.transfer")
                        .tools("payments.transfer")
                        .when(THROWS)
                        .decision(MOVES_MONEY)
                        .build()),
                FAIL_CLOSED,
                EnforcementMode.MONITOR);

        assertThat(engine.assess(transfer(10)))
                .isEqualTo(new PolicyEngine.Assessment(
                        EvaluationResult.failed("requires-approval.payments.transfer"), null));
    }

    @Test
    void rejectsAMonitoredMandatoryPolicy() {
        Policy monitored = Policy.builder("requires-approval.payments.transfer")
                .tools("payments.transfer")
                .decision(MOVES_MONEY)
                .mode(EnforcementMode.MONITOR)
                .build();

        assertThatThrownBy(() -> new PolicyEngine(List.of(), List.of(monitored), FAIL_CLOSED))
                .isInstanceOf(InvalidPolicyException.class)
                .hasMessageContaining("cannot be monitored");
    }

    @Test
    void observesNothingWhenNothingIsMonitored() {
        PolicyEngine engine = new PolicyEngine(
                List.of(policy("no-big-transfers")
                        .when(AMOUNT_ABOVE_1000)
                        .decision(TOO_MUCH)
                        .build()),
                FAIL_CLOSED);

        assertThat(engine.assess(transfer(5000)).observed()).isNull();
        assertThat(engine.assess(transfer(10)).observed()).isNull();
    }

    @Test
    void observesNothingWhenTheMonitoredResultAgreesWithTheEnforcedOne() {
        PolicyEngine engine = new PolicyEngine(List.of(), List.of(), Decision.allow(), EnforcementMode.MONITOR);

        assertThat(engine.assess(transfer(10)))
                .isEqualTo(new PolicyEngine.Assessment(EvaluationResult.defaultDecision(Decision.allow()), null));
    }

    @Test
    void evaluatesEachConditionAtMostOnce() {
        AtomicInteger monitoredCalls = new AtomicInteger();
        AtomicInteger enforcedCalls = new AtomicInteger();
        AtomicInteger skippedCalls = new AtomicInteger();
        PolicyEngine engine = new PolicyEngine(
                List.of(
                        policy("monitored")
                                .when(counting(monitoredCalls, true))
                                .decision(TOO_MUCH)
                                .mode(EnforcementMode.MONITOR)
                                .build(),
                        // Cannot change either result: the observed one is settled, and it is not enforced.
                        policy("also-monitored")
                                .when(counting(skippedCalls, true))
                                .decision(Decision.allow())
                                .mode(EnforcementMode.MONITOR)
                                .build(),
                        policy("enforced")
                                .when(counting(enforcedCalls, true))
                                .decision(Decision.allow())
                                .build()),
                FAIL_CLOSED);

        engine.assess(transfer(5000));

        assertThat(monitoredCalls).hasValue(1);
        assertThat(enforcedCalls).hasValue(1);
        assertThat(skippedCalls).hasValue(0);
    }

    static Stream<List<Policy>> policySets() {
        Policy needsApproval = policy("needs-approval")
                .when(AMOUNT_ABOVE_1000)
                .decision(MOVES_MONEY)
                .build();
        Policy broken = policy("broken").when(THROWS).decision(Decision.allow()).build();
        Policy allowSmall = policy("allow-small")
                .when(invocation -> !AMOUNT_ABOVE_1000.matches(invocation))
                .decision(Decision.allow())
                .build();
        Policy denyAll = policy("deny-all").decision(TOO_MUCH).priority(10).build();
        return Stream.of(
                List.of(),
                List.of(needsApproval),
                List.of(needsApproval, allowSmall),
                List.of(allowSmall, broken),
                List.of(broken, needsApproval),
                List.of(needsApproval, allowSmall, denyAll));
    }

    @ParameterizedTest
    @MethodSource("policySets")
    void theObservedResultIsWhatEnforcingEveryPolicyWouldDecide(List<Policy> policies) {
        List<Policy> mandatory = List.of(Policy.builder("requires-approval.payments.transfer")
                .tools("payments.transfer")
                .when(invocation -> invocation.arguments().get("amount") instanceof JsonNumber n
                        && n.value().compareTo(BigDecimal.valueOf(9000)) > 0)
                .decision(MOVES_MONEY)
                .build());
        PolicyEngine enforcing = new PolicyEngine(policies, mandatory, FAIL_CLOSED, EnforcementMode.ENFORCE);
        PolicyEngine monitoring = new PolicyEngine(policies, mandatory, FAIL_CLOSED, EnforcementMode.MONITOR);

        for (long amount : new long[] {10, 5000, 10_000}) {
            PolicyEngine.Assessment assessment = monitoring.assess(transfer(amount));
            EvaluationResult observed = assessment.observed() != null ? assessment.observed() : assessment.enforced();

            assertThat(observed).as("amount %d", amount).isEqualTo(enforcing.evaluate(transfer(amount)));
        }
    }

    private static Condition counting(AtomicInteger calls, boolean result) {
        return invocation -> {
            calls.incrementAndGet();
            return result;
        };
    }
}
