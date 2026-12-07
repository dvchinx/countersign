package io.github.dvchinx.countersign.autoconfigure;

import io.github.dvchinx.countersign.core.policy.InvalidPolicyException;
import io.github.dvchinx.countersign.core.policy.Policy;
import io.github.dvchinx.countersign.core.policy.PolicyEngine;
import io.github.dvchinx.countersign.springai.annotation.RequiresApprovalPolicies;
import io.github.dvchinx.countersign.springai.annotation.ToolPolicyBinding;
import io.github.dvchinx.countersign.springai.annotation.ToolPolicyBindings;
import java.util.Collection;
import java.util.List;

/**
 * What the tool methods in the application's packages declare: mandatory policies from {@code @RequiresApproval} and
 * bindings from {@code @ToolPolicy}. Found once at startup and shared by the policy engine and the startup report.
 *
 * @param mandatory one mandatory policy per tool annotated with {@code @RequiresApproval}
 * @param bindings one binding per policy id and tool annotated with {@code @ToolPolicy}
 */
record ToolAnnotations(List<Policy> mandatory, List<ToolPolicyBinding> bindings) {

    ToolAnnotations {
        mandatory = List.copyOf(mandatory);
        bindings = List.copyOf(bindings);
    }

    /**
     * Finds the annotations, reading class files without loading the classes.
     *
     * @throws InvalidPolicyException if an annotation is on a method that is not a {@code @Tool}
     */
    static ToolAnnotations scan(Collection<String> packages, ClassLoader classLoader) {
        return new ToolAnnotations(
                RequiresApprovalPolicies.scan(packages, classLoader), ToolPolicyBindings.scan(packages, classLoader));
    }

    /**
     * Checks that the engine applies every binding, and counts them.
     *
     * <p>The starter's own engine always does. A {@code PolicyEngine} bean of the application's own may have been
     * built without {@link ToolPolicyBindings#apply}; its bound tools would then silently lose the policy their
     * developer relied on, so startup fails instead.
     *
     * @return the number of bindings
     * @throws InvalidPolicyException if the engine has no policy with a binding's id that targets the bound tool
     */
    int verifyAppliedBy(PolicyEngine engine) {
        for (ToolPolicyBinding binding : bindings) {
            boolean applied = engine.policies().stream()
                    .anyMatch(policy -> policy.id().equals(binding.policyId()) && policy.targets(binding.toolName()));
            if (!applied) {
                throw new InvalidPolicyException("@ToolPolicy(id = \"" + binding.policyId() + "\") on "
                        + binding.method() + " is not applied: the PolicyEngine bean has no policy '"
                        + binding.policyId() + "' that targets tool '" + binding.toolName()
                        + "'. Build the engine from ToolPolicyBindings.apply(policies, bindings)");
            }
        }
        return bindings.size();
    }
}
