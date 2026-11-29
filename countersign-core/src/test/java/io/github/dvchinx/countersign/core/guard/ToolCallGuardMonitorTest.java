package io.github.dvchinx.countersign.core.guard;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dvchinx.countersign.core.model.ApprovalDecision;
import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.model.DecisionEvent;
import io.github.dvchinx.countersign.core.model.EvaluationResult.Basis;
import io.github.dvchinx.countersign.core.model.JsonNumber;
import io.github.dvchinx.countersign.core.model.JsonObject;
import io.github.dvchinx.countersign.core.model.ObservedDecision;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.model.Redaction;
import io.github.dvchinx.countersign.core.model.ToolInvocation;
import io.github.dvchinx.countersign.core.policy.EnforcementMode;
import io.github.dvchinx.countersign.core.policy.Policy;
import io.github.dvchinx.countersign.core.policy.PolicyEngine;
import io.github.dvchinx.countersign.core.receipt.ArgumentsHmac;
import io.github.dvchinx.countersign.core.receipt.Ed25519ReceiptSigner;
import io.github.dvchinx.countersign.core.receipt.ReceiptChain;
import io.github.dvchinx.countersign.core.receipt.ReceiptVerifier;
import io.github.dvchinx.countersign.core.receipt.VerificationResult;
import io.github.dvchinx.countersign.core.redaction.RedactionRule;
import io.github.dvchinx.countersign.core.spi.ApprovalGateway;
import io.github.dvchinx.countersign.core.spi.AuditSink;
import io.github.dvchinx.countersign.core.spi.ReceiptSigner;
import io.github.dvchinx.countersign.core.spi.Redactor;
import java.math.BigDecimal;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Monitor mode through the whole decision path (ADR 0016): monitored policies never block a call or make anyone wait,
 * and every failure that is not a monitored policy's still refuses it.
 */
class ToolCallGuardMonitorTest {

    private static final KeyPair KEYS = keys();
    private static final Decision FAIL_CLOSED = Decision.deny("No policy allows this call");
    private static final Decision MOVES_MONEY = Decision.requireApproval("Moves real money");

    private final List<Receipt> stored = new ArrayList<>();
    private final List<DecisionEvent> events = new ArrayList<>();
    private final AtomicInteger approvalRequests = new AtomicInteger();
    private final ApprovalGateway approvals = request -> {
        approvalRequests.incrementAndGet();
        return CompletableFuture.completedFuture(new ApprovalDecision.Approved("bob"));
    };

    private static final Policy TRANSFERS_NEED_APPROVAL = Policy.builder("transfers-need-approval")
            .tools("payments.transfer")
            .when(invocation ->
                    ((JsonNumber) invocation.arguments().get("amount")).value().compareTo(BigDecimal.valueOf(1000)) > 0)
            .decision(MOVES_MONEY)
            .build();

    private static final Policy BROKEN = Policy.builder("broken")
            .tools("payments.*")
            .when(invocation -> {
                throw new IllegalStateException("bug");
            })
            .decision(Decision.deny("Never reached"))
            .build();

    private static PolicyEngine monitoring(Policy... policies) {
        return new PolicyEngine(List.of(policies), List.of(), FAIL_CLOSED, EnforcementMode.MONITOR);
    }

    private ToolCallGuard.Builder guard(PolicyEngine engine) {
        return guard(engine, new Ed25519ReceiptSigner(KEYS.getPrivate()), stored::add);
    }

    private ToolCallGuard.Builder guard(PolicyEngine engine, ReceiptSigner signer, AuditSink sink) {
        return ToolCallGuard.builder(
                        engine,
                        ReceiptChain.start("stream-1", signer, new ArgumentsHmac(new byte[32]), Clock.systemUTC()),
                        sink)
                .approvals(approvals)
                .listener(events::add);
    }

    private static ToolInvocation transfer(long amount) {
        return ToolInvocation.of(
                "payments.transfer", JsonObject.builder().put("amount", amount).build());
    }

    private static Receipt proceeded(Verdict verdict) {
        assertThat(verdict).isInstanceOf(Verdict.Proceed.class);
        return ((Verdict.Proceed) verdict).receipt();
    }

    @Test
    void runsACallTheDefaultWouldDenyAndRecordsWhatWasObserved() {
        Receipt receipt = proceeded(guard(monitoring()).build().check(transfer(10)));

        assertThat(receipt.decision()).isEqualTo(Decision.Type.ALLOW);
        assertThat(receipt.basis()).isEqualTo(Basis.DEFAULT_DECISION);
        ObservedDecision wouldDeny =
                new ObservedDecision(Decision.Type.DENY, Basis.DEFAULT_DECISION, null, "No policy allows this call");
        assertThat(receipt.observed()).isEqualTo(wouldDeny);
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.proceeds()).isTrue();
            assertThat(event.decision()).isEqualTo(Decision.Type.ALLOW);
            assertThat(event.observed()).isEqualTo(wouldDeny);
        });
        assertThat(new ReceiptVerifier(KEYS.getPublic()).verify(stored)).isEqualTo(new VerificationResult.Valid(1));
    }

    @Test
    void asksNoOneForAMonitoredApproval() {
        Receipt receipt =
                proceeded(guard(monitoring(TRANSFERS_NEED_APPROVAL)).build().check(transfer(5000)));

        assertThat(approvalRequests).hasValue(0);
        assertThat(receipt.approval()).isNull();
        assertThat(receipt.observed())
                .isEqualTo(new ObservedDecision(
                        Decision.Type.REQUIRE_APPROVAL,
                        Basis.POLICY_MATCHED,
                        "transfers-need-approval",
                        "Moves real money"));
    }

    @Test
    void runsTheCallWhenAMonitoredPolicyThrowsAndRecordsTheFailure() {
        Receipt receipt = proceeded(guard(monitoring(BROKEN)).build().check(transfer(10)));

        assertThat(receipt.observed().basis()).isEqualTo(Basis.EVALUATION_FAILED);
        assertThat(receipt.observed().policyId()).isEqualTo("broken");
        assertThat(events.getFirst().observed()).isEqualTo(receipt.observed());
    }

    @Test
    void stillRefusesWhenAnEnforcedPolicyThrows() {
        Policy enforcedBroken = Policy.builder("broken")
                .tools("payments.*")
                .when(BROKEN.condition())
                .decision(Decision.allow())
                .mode(EnforcementMode.ENFORCE)
                .build();

        Verdict verdict = guard(monitoring(enforcedBroken)).build().check(transfer(10));

        assertThat(verdict).isInstanceOfSatisfying(Verdict.Refuse.class, refuse -> {
            assertThat(refuse.receipt().basis()).isEqualTo(Basis.EVALUATION_FAILED);
            assertThat(refuse.receipt().observed()).isNull();
        });
    }

    @Test
    void stillAsksForTheApprovalACodeAnnotationRequires() {
        PolicyEngine engine = new PolicyEngine(
                List.of(),
                List.of(Policy.builder("requires-approval.payments.transfer")
                        .tools("payments.transfer")
                        .decision(MOVES_MONEY)
                        .build()),
                FAIL_CLOSED,
                EnforcementMode.MONITOR);

        Receipt receipt = proceeded(guard(engine).build().check(transfer(10)));

        assertThat(approvalRequests).hasValue(1);
        assertThat(receipt.decision()).isEqualTo(Decision.Type.REQUIRE_APPROVAL);
        assertThat(receipt.approver()).isEqualTo("bob");
    }

    @Test
    void stillRefusesInvalidArguments() {
        Verdict verdict = guard(monitoring())
                .build()
                .refuseInvalidArguments("payments.transfer", "inv-1", "alice", null, Instant.now());

        assertThat(verdict).isInstanceOfSatisfying(Verdict.Refuse.class, refuse -> {
            assertThat(refuse.receipt().basis()).isEqualTo(Basis.INVALID_ARGUMENTS);
            assertThat(refuse.receipt().observed()).isNull();
        });
    }

    @Test
    void stillRefusesWhenThePrincipalCannotBeResolved() {
        Verdict verdict = guard(monitoring())
                .principalResolver(() -> {
                    throw new IllegalStateException("no security context");
                })
                .build()
                .check(transfer(10));

        assertThat(verdict).isInstanceOf(Verdict.Refuse.class);
    }

    @Test
    void stillRefusesWhenTheReceiptCannotBeSigned() {
        ReceiptSigner broken = hash -> {
            throw new IllegalStateException("HSM down");
        };

        Verdict verdict = guard(monitoring(), broken, stored::add).build().check(transfer(10));

        assertThat(verdict)
                .isInstanceOfSatisfying(
                        Verdict.Refuse.class,
                        refuse -> assertThat(refuse.receipt()).isNull());
        assertThat(events.getFirst().observed()).isNotNull();
    }

    @Test
    void stillRefusesWhenTheAuditSinkFailsAndAuditIsStrict() {
        AuditSink down = receipt -> {
            throw new IllegalStateException("database down");
        };

        Verdict verdict = guard(monitoring(), new Ed25519ReceiptSigner(KEYS.getPrivate()), down)
                .strictAudit(true)
                .build()
                .check(transfer(10));

        assertThat(verdict).isInstanceOf(Verdict.Refuse.class);
    }

    @Test
    void stillRefusesWhenARedactionRuleFailsAndKeepsAnObservedDenial() {
        RedactionRule broken = RedactionRule.builder("broken-redaction")
                .tools("payments.*")
                .target(Redaction.Target.ARGS)
                .redactors(value -> {
                    throw new IllegalStateException("bug");
                })
                .build();

        Verdict verdict = guard(monitoring()).redaction(broken).build().check(transfer(10));

        assertThat(verdict).isInstanceOfSatisfying(Verdict.Refuse.class, refuse -> {
            assertThat(refuse.receipt().basis()).isEqualTo(Basis.EVALUATION_FAILED);
            assertThat(refuse.receipt().matchedPolicies()).containsExactly("broken-redaction");
            // Enforcing every policy would have denied before any redaction ran.
            assertThat(refuse.receipt().observed().decision()).isEqualTo(Decision.Type.DENY);
            assertThat(refuse.receipt().observed().basis()).isEqualTo(Basis.DEFAULT_DECISION);
        });
    }

    @Test
    void dropsTheObservedResultWhenEnforcingWouldHaveFailedTheSameRedaction() {
        PolicyEngine engine = new PolicyEngine(
                List.of(TRANSFERS_NEED_APPROVAL), List.of(), Decision.allow(), EnforcementMode.MONITOR);
        RedactionRule broken = RedactionRule.builder("broken-redaction")
                .tools("payments.*")
                .target(Redaction.Target.ARGS)
                .redactors(value -> {
                    throw new IllegalStateException("bug");
                })
                .build();

        Verdict verdict = guard(engine).redaction(broken).build().check(transfer(5000));

        assertThat(verdict)
                .isInstanceOfSatisfying(
                        Verdict.Refuse.class,
                        refuse -> assertThat(refuse.receipt().observed()).isNull());
    }

    @Test
    void appliesRedactionToACallMonitorModeLetsThrough() {
        RedactionRule hideAmount = RedactionRule.builder("hide-amount")
                .tools("payments.*")
                .target(Redaction.Target.ARGS)
                .redactors(Redactor.strings(text -> text))
                .build();
        RedactionRule noAmounts = RedactionRule.builder("no-amounts")
                .tools("payments.*")
                .target(Redaction.Target.ARGS)
                .redactors(value -> JsonObject.empty())
                .build();

        Verdict verdict = guard(monitoring())
                .redaction(hideAmount)
                .redaction(noAmounts)
                .build()
                .check(transfer(10));

        assertThat(verdict).isInstanceOfSatisfying(Verdict.Proceed.class, proceed -> {
            assertThat(proceed.redactedArguments()).isEqualTo(JsonObject.empty());
            assertThat(proceed.receipt().redactions()).containsExactly("hide-amount", "no-amounts");
            assertThat(proceed.receipt().observed()).isNotNull();
        });
    }

    @Test
    void recordsNoObservedResultInEnforceMode() {
        PolicyEngine engine = new PolicyEngine(List.of(TRANSFERS_NEED_APPROVAL), FAIL_CLOSED);

        Receipt receipt = proceeded(guard(engine).build().check(transfer(5000)));

        assertThat(receipt.observed()).isNull();
        assertThat(events.getFirst().observed()).isNull();
    }

    private static KeyPair keys() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
