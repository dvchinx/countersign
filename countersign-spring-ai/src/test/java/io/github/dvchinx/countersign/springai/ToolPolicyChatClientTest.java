package io.github.dvchinx.countersign.springai;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dvchinx.countersign.core.guard.ToolCallGuard;
import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.policy.Policy;
import io.github.dvchinx.countersign.core.policy.PolicyEngine;
import io.github.dvchinx.countersign.core.receipt.ArgumentsHmac;
import io.github.dvchinx.countersign.core.receipt.Ed25519ReceiptSigner;
import io.github.dvchinx.countersign.core.receipt.ReceiptChain;
import io.github.dvchinx.countersign.springai.annotation.ToolPolicy;
import io.github.dvchinx.countersign.springai.annotation.ToolPolicyBindings;
import io.github.dvchinx.countersign.springai.spel.SpelCondition;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.annotation.Tool;

/**
 * {@code @ToolPolicy} through a real ChatClient tool call: the transfer tool was renamed from {@code payments.transfer}
 * to {@code payments.send}, and the policy still written for the old name keeps covering it through the annotation.
 */
class ToolPolicyChatClientTest {

    /** The renamed tool, bound to the policy from its code. */
    static class PaymentTools {
        int sends;

        @Tool(name = "payments.send", description = "Send money to another account")
        @ToolPolicy(id = "transfers-need-approval")
        public String send(String to, BigDecimal amount) {
            sends++;
            return "Sent " + amount + " to " + to;
        }
    }

    private final PaymentTools tools = new PaymentTools();
    private final List<Receipt> receipts = new ArrayList<>();

    /** Written for the old tool name; nobody updated the glob when the tool was renamed. */
    private static List<Policy> policies() {
        return List.of(
                Policy.builder("transfers-need-approval")
                        .tools("payments.transfer")
                        .when(SpelCondition.parse("#args['amount'] > 1000"))
                        .decision(Decision.requireApproval("Moves real money"))
                        .build(),
                Policy.builder("allow-everything")
                        .tools("*")
                        .decision(Decision.allow())
                        .priority(100)
                        .build());
    }

    private String ask(ScriptedChatModel model, PolicyEngine engine) {
        ToolCallGuard guard = ToolCallGuard.builder(
                        engine,
                        ReceiptChain.start(
                                "payments-1",
                                new Ed25519ReceiptSigner(BankPolicies.KEYS.getPrivate()),
                                new ArgumentsHmac(new byte[32]),
                                Clock.systemUTC()),
                        receipts::add)
                .build();
        return ChatClient.create(model)
                .prompt("send it")
                .tools((Object[]) GuardedToolCallback.guardAll(guard, ToolCallbacks.from(tools)))
                .call()
                .content();
    }

    @Test
    void refusesALargeTransferThroughTheRenamedToolBoundByTheAnnotation() {
        ScriptedChatModel model = new ScriptedChatModel("payments.send", "{\"to\":\"ACME\",\"amount\":5000}");
        PolicyEngine engine = new PolicyEngine(
                ToolPolicyBindings.apply(policies(), ToolPolicyBindings.from(PaymentTools.class)),
                Decision.deny("No policy allows this call"));

        assertThat(ask(model, engine)).isEqualTo("done");

        assertThat(tools.sends).isZero();
        assertThat(model.toolResult()).contains("\"status\":\"REFUSED\"", "Moves real money");
        assertThat(receipts).singleElement().satisfies(receipt -> {
            assertThat(receipt.decision()).isEqualTo(Decision.Type.REQUIRE_APPROVAL);
            assertThat(receipt.matchedPolicies()).containsExactly("transfers-need-approval");
        });
    }

    @Test
    void keepsTheConfiguredConditionSoASmallTransferRuns() {
        ScriptedChatModel model = new ScriptedChatModel("payments.send", "{\"to\":\"ACME\",\"amount\":50}");
        PolicyEngine engine = new PolicyEngine(
                ToolPolicyBindings.apply(policies(), ToolPolicyBindings.from(PaymentTools.class)),
                Decision.deny("No policy allows this call"));

        ask(model, engine);

        assertThat(tools.sends).isEqualTo(1);
        assertThat(receipts.getFirst().matchedPolicies()).containsExactly("allow-everything");
    }

    @Test
    void withoutTheBindingTheRenamedToolEscapesThePolicy() {
        // What ADR 0019 fixes: the glob still names the old tool, so the large transfer runs unchecked.
        ScriptedChatModel model = new ScriptedChatModel("payments.send", "{\"to\":\"ACME\",\"amount\":5000}");

        ask(model, new PolicyEngine(policies(), Decision.deny("No policy allows this call")));

        assertThat(tools.sends).isEqualTo(1);
        assertThat(receipts.getFirst().matchedPolicies()).containsExactly("allow-everything");
    }
}
