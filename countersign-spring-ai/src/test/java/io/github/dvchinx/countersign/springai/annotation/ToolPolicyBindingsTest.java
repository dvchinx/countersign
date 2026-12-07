package io.github.dvchinx.countersign.springai.annotation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.policy.Condition;
import io.github.dvchinx.countersign.core.policy.EnforcementMode;
import io.github.dvchinx.countersign.core.policy.InvalidPolicyException;
import io.github.dvchinx.countersign.core.policy.Policy;
import io.github.dvchinx.countersign.core.policy.ToolPattern;
import io.github.dvchinx.countersign.springai.annotation.misplaced.MisplacedToolPolicy;
import io.github.dvchinx.countersign.springai.annotation.tools.BoundTools;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

class ToolPolicyBindingsTest {

    private static final String TOOLS_PACKAGE = "io.github.dvchinx.countersign.springai.annotation.tools";

    private static final Condition LARGE = invocation -> true;

    private static final Policy TRANSFERS = new Policy(
            "transfers-need-approval",
            List.of(ToolPattern.of("payments.transfer")),
            LARGE,
            Decision.requireApproval("Moves real money"),
            5,
            EnforcementMode.MONITOR);

    private static final Policy OFFICE_HOURS = Policy.builder("office-hours")
            .tools("payments.transfer")
            .decision(Decision.deny("Outside office hours"))
            .build();

    private static final Policy READS = Policy.builder("reads")
            .tools("payments.history")
            .decision(Decision.allow())
            .build();

    private static void assertBindingsForBoundTools(List<ToolPolicyBinding> bindings) {
        assertThat(bindings)
                .extracting(ToolPolicyBinding::policyId, ToolPolicyBinding::toolName)
                .containsExactlyInAnyOrder(
                        tuple("transfers-need-approval", "payments.send"),
                        tuple("transfers-need-approval", "scheduleTransfer"),
                        tuple("office-hours", "scheduleTransfer"));
        assertThat(bindings)
                .filteredOn(binding -> binding.toolName().equals("scheduleTransfer"))
                .extracting(ToolPolicyBinding::method)
                .containsOnly(BoundTools.class.getName() + ".scheduleTransfer()");
    }

    @Test
    void scansPackagesForBindingsWithoutNeedingBeans() {
        assertBindingsForBoundTools(
                ToolPolicyBindings.scan(List.of(TOOLS_PACKAGE), getClass().getClassLoader()));
    }

    @Test
    void readsBindingsFromClasses() {
        assertBindingsForBoundTools(ToolPolicyBindings.from(BoundTools.class));
    }

    @Test
    void addsTheBoundToolToTheNamedPolicyAndKeepsEverythingElse() {
        List<Policy> policies = ToolPolicyBindings.apply(
                List.of(TRANSFERS, OFFICE_HOURS, READS), ToolPolicyBindings.from(BoundTools.class));

        Policy transfers = policies.getFirst();
        assertThat(transfers.tools())
                .extracting(ToolPattern::glob)
                .containsExactlyInAnyOrder("payments.transfer", "payments.send", "scheduleTransfer")
                .startsWith("payments.transfer");
        assertThat(transfers.condition()).isSameAs(LARGE);
        assertThat(transfers.decision()).isEqualTo(Decision.requireApproval("Moves real money"));
        assertThat(transfers.priority()).isEqualTo(5);
        assertThat(transfers.mode()).isEqualTo(EnforcementMode.MONITOR);
        assertThat(policies.get(1).targets("scheduleTransfer")).isTrue();
        assertThat(policies.get(1).targets("payments.send")).isFalse();
        assertThat(policies.get(2)).isSameAs(READS);
    }

    @Test
    void bindsAToolTheExactNameOnly() {
        Policy transfers = ToolPolicyBindings.apply(
                        List.of(TRANSFERS, OFFICE_HOURS), ToolPolicyBindings.from(BoundTools.class))
                .getFirst();

        assertThat(transfers.targets("payments.send")).isTrue();
        assertThat(transfers.targets("payments.sendAll")).isFalse();
        assertThat(transfers.targets("payments.history")).isFalse();
    }

    @Test
    void bindsAToolOnceWhenItsGlobAlreadyNamesItOrItHasOverloads() {
        Policy alreadyNamed = Policy.builder("transfers-need-approval")
                .tools("payments.send", "scheduleTransfer")
                .decision(Decision.allow())
                .build();

        Policy result = ToolPolicyBindings.apply(
                        List.of(alreadyNamed, OFFICE_HOURS), ToolPolicyBindings.from(BoundTools.class))
                .getFirst();

        assertThat(result.tools()).extracting(ToolPattern::glob).containsExactly("payments.send", "scheduleTransfer");
    }

    @Test
    void refusesToStartWhenTheNamedPolicyDoesNotExist() {
        List<ToolPolicyBinding> bindings = ToolPolicyBindings.from(BoundTools.class);

        assertThatThrownBy(() -> ToolPolicyBindings.apply(List.of(TRANSFERS, READS), bindings))
                .isInstanceOf(InvalidPolicyException.class)
                .hasMessageContaining("@ToolPolicy(id = \"office-hours\")")
                .hasMessageContaining(BoundTools.class.getName() + ".scheduleTransfer()")
                .hasMessageContaining("[transfers-need-approval, reads]")
                .hasMessageContaining("monitor");
    }

    @Test
    void refusesToBindAPolicyFromRequiresApproval() {
        List<ToolPolicyBinding> bindings =
                List.of(new ToolPolicyBinding("requires-approval.payments.transfer", "payments.send", "Tools.send()"));

        assertThatThrownBy(() -> ToolPolicyBindings.apply(List.of(TRANSFERS), bindings))
                .isInstanceOf(InvalidPolicyException.class)
                .hasMessageContaining("Tools.send()")
                .hasMessageContaining("use @RequiresApproval");
    }

    @Test
    void refusesAnAnnotationThatWouldHaveNoEffect() {
        assertThatThrownBy(() -> ToolPolicyBindings.from(MisplacedToolPolicy.class))
                .isInstanceOf(InvalidPolicyException.class)
                .hasMessageContaining("@ToolPolicy on " + MisplacedToolPolicy.class.getName() + ".send()")
                .hasMessageContaining("not a @Tool");
        assertThatThrownBy(() -> ToolPolicyBindings.scan(
                        List.of("io.github.dvchinx.countersign.springai.annotation.misplaced"),
                        getClass().getClassLoader()))
                .isInstanceOf(InvalidPolicyException.class)
                .hasMessageContaining("@ToolPolicy on");
    }

    static class BlankId {
        @Tool(description = "Send money")
        @ToolPolicy(id = " ")
        public String send() {
            return "sent";
        }
    }

    @Test
    void refusesABlankId() {
        assertThatThrownBy(() -> ToolPolicyBindings.from(BlankId.class))
                .isInstanceOf(InvalidPolicyException.class)
                .hasMessageContaining("BlankId.send()")
                .hasMessageContaining("blank id");
    }

    @Test
    void findsNothingWhereThereIsNothing() {
        assertThat(ToolPolicyBindings.scan(
                        List.of("io.github.dvchinx.countersign.nothing.here"),
                        getClass().getClassLoader()))
                .isEmpty();
        assertThat(ToolPolicyBindings.from(String.class)).isEmpty();
        assertThat(ToolPolicyBindings.apply(List.of(READS), List.of())).containsExactly(READS);
    }
}
