package io.github.dvchinx.countersign.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dvchinx.countersign.autoconfigure.payments.PaymentTools;
import io.github.dvchinx.countersign.autoconfigure.payments.PaymentsApplication;
import io.github.dvchinx.countersign.core.audit.InMemoryAuditSink;
import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.policy.InvalidPolicyException;
import io.github.dvchinx.countersign.core.policy.Policy;
import io.github.dvchinx.countersign.core.policy.PolicyEngine;
import io.github.dvchinx.countersign.springai.annotation.ToolPolicyBindings;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;

/**
 * {@code @ToolPolicy} on a tool in the application's package, passed to a ChatClient as a plain object (never a
 * bean). The policy it names has no {@code tools} of its own: the annotation is the only link to the renamed tool.
 */
@ExtendWith(OutputCaptureExtension.class)
class ToolPolicyAutoConfigurationTest {

    private final PaymentTools tools = new PaymentTools();

    private ApplicationContextRunner bare(ScriptedChatModel model) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        ToolCallingAutoConfiguration.class,
                        ChatClientAutoConfiguration.class,
                        CountersignAutoConfiguration.class))
                .withUserConfiguration(PaymentsApplication.class)
                .withPropertyValues(
                        "countersign.policies[0].id=allow-everything",
                        "countersign.policies[0].tools=*",
                        "countersign.policies[0].decision=allow",
                        "countersign.policies[0].priority=100")
                .withBean(ChatModel.class, () -> model);
    }

    private ApplicationContextRunner runner(ScriptedChatModel model) {
        return bare(model)
                .withPropertyValues(
                        "countersign.policies[1].id=transfers-need-approval",
                        "countersign.policies[1].when=#args['amount'] > 1000",
                        "countersign.policies[1].decision=require-approval",
                        "countersign.policies[1].reason=Moves real money");
    }

    private void ask(ApplicationContext context) {
        context.getBean(ChatClient.Builder.class)
                .build()
                .prompt("go")
                .tools(tools)
                .call()
                .content();
    }

    private static Receipt onlyReceipt(ApplicationContext context) {
        return context.getBean(InMemoryAuditSink.class).receipts().getFirst();
    }

    private static ScriptedChatModel send(int amount) {
        return new ScriptedChatModel("payments.send", "{\"to\":\"ACME\",\"amount\":" + amount + "}");
    }

    @Test
    void refusesALargeTransferThroughTheToolBoundToAPolicyWithNoToolsOfItsOwn(CapturedOutput output) {
        ScriptedChatModel model = send(5000);

        runner(model).run(context -> {
            ask(context);

            assertThat(tools.sends).isZero();
            assertThat(model.toolResult()).contains("REFUSED", "Moves real money");
            assertThat(onlyReceipt(context).matchedPolicies()).containsExactly("transfers-need-approval");
            assertThat(output).contains("2 policies (0 from @RequiresApproval, 1 bound by @ToolPolicy)");
        });
    }

    @Test
    void keepsTheConfiguredConditionSoASmallTransferRuns() {
        runner(send(50)).run(context -> {
            ask(context);

            assertThat(tools.sends).isEqualTo(1);
            assertThat(onlyReceipt(context).matchedPolicies()).containsExactly("allow-everything");
        });
    }

    @Test
    void leavesToolsWithoutTheAnnotationAlone() {
        runner(new ScriptedChatModel("payments.history", "{\"account\":\"A-1\"}"))
                .run(context -> {
                    ask(context);

                    assertThat(tools.histories).isEqualTo(1);
                    assertThat(onlyReceipt(context).matchedPolicies()).containsExactly("allow-everything");
                });
    }

    @Test
    void bindsTheToolToAPolicyBean() {
        ScriptedChatModel model = send(50);

        bare(model)
                .withBean(
                        Policy.class,
                        () -> Policy.builder("transfers-need-approval")
                                .tools("payments.transfer")
                                .decision(Decision.deny("Transfers are paused"))
                                .build())
                .run(context -> {
                    ask(context);

                    assertThat(tools.sends).isZero();
                    assertThat(model.toolResult()).contains("Transfers are paused");
                    assertThat(context.getBean(PolicyEngine.class).policies())
                            .filteredOn(policy -> policy.id().equals("transfers-need-approval"))
                            .singleElement()
                            .satisfies(policy ->
                                    assertThat(policy.targets("payments.send")).isTrue());
                });
    }

    @Test
    void refusesToStartWhenTheNamedPolicyDoesNotExist() {
        bare(send(50))
                .run(context -> assertThat(context.getStartupFailure())
                        .rootCause()
                        .isInstanceOf(InvalidPolicyException.class)
                        .hasMessageContaining("@ToolPolicy(id = \"transfers-need-approval\")")
                        .hasMessageContaining(PaymentTools.class.getName() + ".send()"));
    }

    @Test
    void refusesToStartWhenTheAnnotationIsOnAMethodThatIsNotATool() {
        runner(send(50))
                .withPropertyValues(
                        "countersign.annotation-packages=io.github.dvchinx.countersign.autoconfigure.misplacedtoolpolicy")
                .run(context -> assertThat(context.getStartupFailure())
                        .rootCause()
                        .isInstanceOf(InvalidPolicyException.class)
                        .hasMessageContaining("@ToolPolicy on")
                        .hasMessageContaining("NotATool.send()"));
    }

    @Test
    void refusesToStartWhenAConfiguredPolicyHasNeitherToolsNorABinding() {
        runner(send(50))
                .withPropertyValues("countersign.policies[2].id=orphan", "countersign.policies[2].decision=deny")
                .run(context -> assertThat(context.getStartupFailure())
                        .isNotNull()
                        .hasStackTraceContaining(
                                "countersign.policies[2]: policy 'orphan' needs 'tools', or a @ToolPolicy(id = \"orphan\")")
                        .rootCause()
                        .isInstanceOf(InvalidPolicyException.class));
    }

    @Test
    void refusesToStartWhenAnOwnPolicyEngineDoesNotApplyTheBindings() {
        List<Policy> policies = List.of(Policy.builder("transfers-need-approval")
                .tools("payments.transfer")
                .decision(Decision.deny("Transfers are paused"))
                .build());

        bare(send(50))
                .withBean(PolicyEngine.class, () -> new PolicyEngine(policies, Decision.deny("No policy")))
                .run(context -> assertThat(context.getStartupFailure())
                        .isInstanceOf(InvalidPolicyException.class)
                        .hasMessageContaining("is not applied")
                        .hasMessageContaining("ToolPolicyBindings.apply"));
    }

    @Test
    void startsWithAnOwnPolicyEngineThatAppliesTheBindings() {
        List<Policy> policies = List.of(Policy.builder("transfers-need-approval")
                .tools("payments.transfer")
                .decision(Decision.deny("Transfers are paused"))
                .build());
        ScriptedChatModel model = send(50);

        bare(model)
                .withBean(
                        PolicyEngine.class,
                        () -> new PolicyEngine(
                                ToolPolicyBindings.apply(policies, ToolPolicyBindings.from(PaymentTools.class)),
                                Decision.deny("No policy")))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ask(context);

                    assertThat(tools.sends).isZero();
                    assertThat(model.toolResult()).contains("Transfers are paused");
                });
    }

    @Test
    void explainsABindingErrorWithoutAStackTrace() {
        FailureAnalysis analysis = new CountersignFailureAnalyzer()
                .analyze(new IllegalStateException(
                        "wrapper",
                        new InvalidPolicyException(
                                "@ToolPolicy(id = \"gone\") on com.example.Tools.send() names no policy")));

        assertThat(analysis.getDescription()).contains("com.example.Tools.send()");
        assertThat(analysis.getAction()).contains("countersign.policies", "monitor", "ToolPolicyBindings.apply");
    }
}
