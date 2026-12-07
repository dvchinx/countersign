package io.github.dvchinx.countersign.springai;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dvchinx.countersign.core.guard.ToolCallGuard;
import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.model.EvaluationResult.Basis;
import io.github.dvchinx.countersign.core.model.ObservedDecision;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.policy.EnforcementMode;
import io.github.dvchinx.countersign.core.policy.Policy;
import io.github.dvchinx.countersign.core.policy.PolicyEngine;
import io.github.dvchinx.countersign.core.receipt.ArgumentsHmac;
import io.github.dvchinx.countersign.core.receipt.Ed25519ReceiptSigner;
import io.github.dvchinx.countersign.core.receipt.ReceiptChain;
import io.github.dvchinx.countersign.core.receipt.ReceiptVerifier;
import io.github.dvchinx.countersign.core.receipt.VerificationResult;
import io.github.dvchinx.countersign.springai.internal.CountersignToolCallingBeanPostProcessor;
import io.github.dvchinx.countersign.springai.micrometer.MicrometerDecisionListener;
import io.github.dvchinx.countersign.springai.spel.SpelCondition;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Monitor mode (ADR 0016) through a real {@link ChatClient} tool call: the banking policies are only observed, except
 * the one about destructive SQL, which stays enforced.
 */
class MonitorModeChatClientTest {

    private final BankTools bank = new BankTools();
    private final List<Receipt> receipts = new CopyOnWriteArrayList<>();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private static PolicyEngine engine(Policy... extra) {
        List<Policy> policies = new ArrayList<>();
        policies.add(Policy.builder("no-destructive-sql")
                .tools("db.*")
                .when(SpelCondition.parse("#args['sql'] matches '(?i).*\\b(drop|truncate|delete)\\b.*'"))
                .decision(Decision.deny("Destructive SQL is not allowed from agents"))
                .mode(EnforcementMode.ENFORCE)
                .build());
        policies.addAll(List.of(extra));
        policies.add(Policy.builder("transfers-need-approval")
                .tools("payments.transfer")
                .when(SpelCondition.parse("#args['amount'] > 1000"))
                .decision(Decision.requireApproval("Moves real money"))
                .build());
        return new PolicyEngine(
                policies, List.of(), Decision.deny("No policy allows this call"), EnforcementMode.MONITOR);
    }

    private ToolCallGuard guard(PolicyEngine engine) {
        // No approval gateway: in enforce mode, every transfer above the limit would be refused.
        return ToolCallGuard.builder(
                        engine,
                        ReceiptChain.start(
                                "bank-monitor",
                                new Ed25519ReceiptSigner(BankPolicies.KEYS.getPrivate()),
                                new ArgumentsHmac(new byte[32]),
                                Clock.systemUTC()),
                        receipts::add)
                .listener(new MicrometerDecisionListener(meters))
                .build();
    }

    /** What the starter registers, written by hand here. */
    @Configuration(proxyBeanMethods = false)
    static class Countersign {

        @Bean
        static CountersignToolCallingBeanPostProcessor countersignToolCallingBeanPostProcessor(
                ObjectProvider<ToolCallGuard> guard) {
            return new CountersignToolCallingBeanPostProcessor(guard);
        }
    }

    private String ask(PolicyEngine engine, String toolName, String arguments) {
        List<String> reply = new ArrayList<>();
        new ApplicationContextRunner()
                .withConfiguration(
                        AutoConfigurations.of(ToolCallingAutoConfiguration.class, ChatClientAutoConfiguration.class))
                .withUserConfiguration(Countersign.class)
                .withBean(ToolCallGuard.class, () -> guard(engine))
                .withBean(ChatModel.class, () -> new ScriptedChatModel(toolName, arguments))
                .run(context -> reply.add(context.getBean(ChatClient.Builder.class)
                        .build()
                        .prompt("do it")
                        .tools(bank)
                        .call()
                        .content()));
        return reply.getFirst();
    }

    @Test
    void runsATransferThatWouldNeedApprovalAndRecordsWhatWouldHaveHappened() {
        ask(engine(), "payments.transfer", "{\"to\":\"ACME\",\"amount\":5000}");

        assertThat(bank.transfers).isEqualTo(1);
        Receipt receipt = receipts.getFirst();
        assertThat(receipt.decision()).isEqualTo(Decision.Type.ALLOW);
        assertThat(receipt.approval()).isNull();
        assertThat(receipt.observed())
                .isEqualTo(new ObservedDecision(
                        Decision.Type.REQUIRE_APPROVAL,
                        Basis.POLICY_MATCHED,
                        "transfers-need-approval",
                        "Moves real money"));
        assertThat(meters.counter(
                                MicrometerDecisionListener.MONITORED,
                                "tool",
                                "payments.transfer",
                                "decision",
                                "require-approval",
                                "policy",
                                "transfers-need-approval",
                                "basis",
                                "policy-matched")
                        .count())
                .isEqualTo(1);
        assertThat(meters.counter(
                                MicrometerDecisionListener.DECISIONS,
                                "tool",
                                "payments.transfer",
                                "decision",
                                "allow",
                                "policy",
                                "none",
                                "basis",
                                "default-decision",
                                "outcome",
                                "proceed",
                                "approval",
                                "none")
                        .count())
                .isEqualTo(1);
        assertThat(new ReceiptVerifier(BankPolicies.KEYS.getPublic()).verify(receipts))
                .isEqualTo(new VerificationResult.Valid(1));
    }

    @Test
    void runsACallThatNoPolicyAllowsAndRecordsTheDefaultDenial() {
        ask(engine(), "db.query", "{\"sql\":\"SELECT * FROM accounts\"}");

        assertThat(bank.queries).isEqualTo(1);
        assertThat(receipts.getFirst().observed())
                .isEqualTo(new ObservedDecision(
                        Decision.Type.DENY, Basis.DEFAULT_DECISION, null, "No policy allows this call"));
    }

    @Test
    void stillBlocksAPolicyThatIsEnforcedInMonitorMode() {
        String reply = ask(engine(), "db.query", "{\"sql\":\"DROP TABLE accounts\"}");

        assertThat(bank.queries).isZero();
        assertThat(receipts.getFirst().decision()).isEqualTo(Decision.Type.DENY);
        assertThat(receipts.getFirst().observed()).isNull();
        assertThat(reply).isNotBlank();
    }

    @Test
    void runsTheCallWhenAMonitoredConditionThrows() {
        Policy broken = Policy.builder("broken-limit")
                .tools("payments.transfer")
                .when(invocation -> {
                    throw new IllegalStateException("bug in the condition");
                })
                .decision(Decision.deny("Never reached"))
                .build();

        ask(engine(broken), "payments.transfer", "{\"to\":\"ACME\",\"amount\":50}");

        assertThat(bank.transfers).isEqualTo(1);
        assertThat(receipts.getFirst().observed().basis()).isEqualTo(Basis.EVALUATION_FAILED);
        assertThat(receipts.getFirst().observed().policyId()).isEqualTo("broken-limit");
    }
}
