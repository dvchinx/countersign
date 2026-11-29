package io.github.dvchinx.countersign.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dvchinx.countersign.core.audit.InMemoryAuditSink;
import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.model.EvaluationResult.Basis;
import io.github.dvchinx.countersign.core.model.ObservedDecision;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.policy.EnforcementMode;
import io.github.dvchinx.countersign.core.policy.PolicyEngine;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.ByteArrayResource;

/** {@code countersign.mode} and {@code countersign.policies[n].mode} (ADR 0016). */
@ExtendWith(OutputCaptureExtension.class)
class MonitorModeAutoConfigurationTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(CountersignAutoConfiguration.class));

    /** The monitor mode example from README.md, read from the file so the two cannot drift apart. */
    private static String readmeMonitorYaml() throws IOException {
        String readme = Files.readString(Path.of("..", "README.md"));
        int section = readme.indexOf("**Rolling out with monitor mode.**");
        int start = readme.indexOf("```yaml\n", section) + "```yaml\n".length();
        return readme.substring(start, readme.indexOf("```", start));
    }

    private static ApplicationContextRunner withReadmeExample(ApplicationContextRunner runner) {
        return runner.withInitializer(context -> {
            try {
                new YamlPropertySourceLoader()
                        .load(
                                "README monitor mode",
                                new ByteArrayResource(readmeMonitorYaml().getBytes()))
                        .forEach(context.getEnvironment().getPropertySources()::addFirst);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static Receipt ask(ApplicationContextRunner runner, DemoTools tools, String tool, String arguments) {
        Receipt[] receipt = new Receipt[1];
        withReadmeExample(runner)
                .withConfiguration(AutoConfigurations.of(
                        ToolCallingAutoConfiguration.class,
                        ChatClientAutoConfiguration.class,
                        CountersignAutoConfiguration.class))
                .withBean(ChatModel.class, () -> new ScriptedChatModel(tool, arguments))
                .run(context -> {
                    context.getBean(ChatClient.Builder.class)
                            .build()
                            .prompt("do it")
                            .tools(tools)
                            .call()
                            .content();
                    receipt[0] =
                            context.getBean(InMemoryAuditSink.class).receipts().getFirst();
                });
        return receipt[0];
    }

    @Test
    void theReadmeExampleRunsATransferThatWouldNeedApprovalAndRecordsIt() {
        DemoTools tools = new DemoTools();

        Receipt receipt =
                ask(new ApplicationContextRunner(), tools, "payments_transfer", "{\"to\":\"ACME\",\"amount\":5000}");

        assertThat(tools.transfers).isEqualTo(1);
        assertThat(receipt.decision()).isEqualTo(Decision.Type.ALLOW);
        assertThat(receipt.observed())
                .isEqualTo(new ObservedDecision(
                        Decision.Type.REQUIRE_APPROVAL,
                        Basis.POLICY_MATCHED,
                        "transfers-need-approval",
                        "Policy 'transfers-need-approval' requires human approval"));
    }

    @Test
    void theReadmeExampleStillBlocksTheEnforcedPolicy() {
        DemoTools tools = new DemoTools();

        Receipt receipt = ask(new ApplicationContextRunner(), tools, "db_query", "{\"query\":\"DROP TABLE accounts\"}");

        assertThat(tools.queries).isZero();
        assertThat(receipt.decision()).isEqualTo(Decision.Type.DENY);
        assertThat(receipt.matchedPolicies()).containsExactly("no-destructive-sql");
    }

    @Test
    void theReadmeExampleRunsWhatTheDefaultWouldDenyAndWarnsAtStartup(CapturedOutput output) {
        DemoTools tools = new DemoTools();

        Receipt receipt =
                ask(new ApplicationContextRunner(), tools, "db_query", "{\"query\":\"SELECT * FROM accounts\"}");

        assertThat(tools.queries).isEqualTo(1);
        assertThat(receipt.observed().decision()).isEqualTo(Decision.Type.DENY);
        assertThat(receipt.observed().basis()).isEqualTo(Basis.DEFAULT_DECISION);
        assertThat(output)
                .contains("Countersign is active in MONITOR mode")
                .contains("tool calls are evaluated and recorded but NOT blocked")
                .contains("Monitored: [transfers-need-approval], and the default decision DENY")
                .contains("Still enforced: [no-destructive-sql] and 0 from @RequiresApproval")
                // A monitored require-approval asks nobody, so there is nothing to warn about.
                .doesNotContain("no ApprovalGateway bean is defined");
    }

    @Test
    void enforcesByDefaultAndWarnsAboutAMonitoredPolicy(CapturedOutput output) {
        runner.withPropertyValues(
                        "countersign.policies[0].id=new-limit",
                        "countersign.policies[0].tools=payments_*",
                        "countersign.policies[0].decision=deny",
                        "countersign.policies[0].mode=monitor")
                .run(context -> {
                    PolicyEngine engine = context.getBean(PolicyEngine.class);
                    assertThat(engine.mode()).isEqualTo(EnforcementMode.ENFORCE);
                    assertThat(engine.policies().getFirst().mode()).isEqualTo(EnforcementMode.MONITOR);
                    assertThat(output)
                            .contains("Countersign is active in ENFORCE mode")
                            .contains("Countersign policies [new-limit] are only monitored");
                });
    }

    @Test
    void saysNothingAboutMonitoringWhenNothingIsMonitored(CapturedOutput output) {
        runner.withPropertyValues(
                        "countersign.policies[0].id=reads",
                        "countersign.policies[0].tools=db_*",
                        "countersign.policies[0].decision=allow")
                .run(context -> assertThat(output).doesNotContain("monitored").doesNotContain("MONITOR mode"));
    }
}
