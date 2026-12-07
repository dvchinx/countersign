package io.github.dvchinx.countersign.springai.annotation;

import io.github.dvchinx.countersign.core.policy.InvalidPolicyException;
import io.github.dvchinx.countersign.core.policy.Policy;
import io.github.dvchinx.countersign.core.policy.ToolPattern;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.MergedAnnotation;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.core.type.MethodMetadata;
import org.springframework.util.ReflectionUtils;
import org.springframework.util.StringUtils;

/**
 * Finds {@link ToolPolicy} bindings and adds their tools to the policies they name (ADR 0019).
 *
 * <p>The Countersign starter does this for you. Applications that build a {@code PolicyEngine} themselves find the
 * bindings with {@link #scan} or {@link #from}, and pass their policies through {@link #apply} before building the
 * engine:
 *
 * <pre>{@code
 * List<ToolPolicyBinding> bindings = ToolPolicyBindings.from(BankTools.class);
 * PolicyEngine engine = new PolicyEngine(ToolPolicyBindings.apply(policies, bindings), defaultDecision);
 * }</pre>
 */
public final class ToolPolicyBindings {

    private static final String ANNOTATION = "@ToolPolicy";

    private ToolPolicyBindings() {}

    /**
     * Finds bindings in packages, reading class files without loading the classes.
     *
     * <p>This is how the starter finds tools that are never Spring beans.
     *
     * @param basePackages the packages to scan, sub-packages included
     * @param classLoader the class loader whose class path is scanned
     * @return one binding per policy id and tool, in the order found
     * @throws InvalidPolicyException if {@code @ToolPolicy} is on a method without {@code @Tool}, or has a blank id
     */
    public static List<ToolPolicyBinding> scan(Collection<String> basePackages, ClassLoader classLoader) {
        Set<ToolPolicyBinding> bindings = new LinkedHashSet<>();
        ToolMethods.scan(
                basePackages,
                classLoader,
                ANNOTATION,
                List.of(ToolPolicy.class, ToolPolicy.List.class),
                method -> addAll(bindings, method));
        return dedupe(bindings);
    }

    /**
     * Finds bindings in the given classes, by reflection.
     *
     * <p>For applications that list their tool classes explicitly, outside the starter.
     *
     * @param toolClasses classes with {@code @Tool} methods
     * @return one binding per policy id and tool, in the order found
     * @throws InvalidPolicyException if {@code @ToolPolicy} is on a method without {@code @Tool}, or has a blank id
     */
    public static List<ToolPolicyBinding> from(Class<?>... toolClasses) {
        Set<ToolPolicyBinding> bindings = new LinkedHashSet<>();
        for (Class<?> toolClass : toolClasses) {
            for (Method method : ReflectionUtils.getDeclaredMethods(toolClass)) {
                Set<ToolPolicy> annotations =
                        AnnotatedElementUtils.findMergedRepeatableAnnotations(method, ToolPolicy.class);
                if (annotations.isEmpty()) {
                    continue;
                }
                String where = ToolMethods.where(toolClass, method);
                String toolName = ToolMethods.toolName(toolClass, method, ANNOTATION);
                for (ToolPolicy annotation : annotations) {
                    bindings.add(binding(annotation.id(), toolName, where));
                }
            }
        }
        return dedupe(bindings);
    }

    /**
     * Returns the policies with every bound tool added to the targets of the policy it names, as if its name were in
     * the policy's tool globs. Everything else about each policy is kept, and policies no binding names are returned
     * unchanged, in the same order.
     *
     * @param policies the policies, from configuration and code; not the mandatory ones from
     *     {@link RequiresApproval}
     * @param bindings the bindings found by {@link #scan} or {@link #from}
     * @return the policies with their bound tools
     * @throws InvalidPolicyException if a binding names no policy, or names a policy from {@link RequiresApproval}:
     *     the tool would silently lose a rule its developer relied on
     */
    public static List<Policy> apply(Collection<Policy> policies, Collection<ToolPolicyBinding> bindings) {
        Map<String, List<ToolPattern>> extraTargets = new LinkedHashMap<>();
        for (ToolPolicyBinding binding : bindings) {
            String id = binding.policyId();
            if (policies.stream().noneMatch(policy -> policy.id().equals(id))) {
                throw unknownPolicy(binding, policies);
            }
            extraTargets.computeIfAbsent(id, ignored -> new ArrayList<>()).add(ToolPattern.of(binding.toolName()));
        }
        List<Policy> result = new ArrayList<>(policies.size());
        for (Policy policy : policies) {
            List<ToolPattern> extra = extraTargets.get(policy.id());
            if (extra == null) {
                result.add(policy);
                continue;
            }
            Set<ToolPattern> tools = new LinkedHashSet<>(policy.tools());
            tools.addAll(extra);
            result.add(new Policy(
                    policy.id(),
                    List.copyOf(tools),
                    policy.condition(),
                    policy.decision(),
                    policy.priority(),
                    policy.mode()));
        }
        return List.copyOf(result);
    }

    private static void addAll(Set<ToolPolicyBinding> bindings, MethodMetadata method) {
        String where = ToolMethods.where(method);
        String toolName = ToolMethods.toolName(method, ANNOTATION);
        MergedAnnotations annotations = method.getAnnotations();
        MergedAnnotation<ToolPolicy> single = annotations.get(ToolPolicy.class);
        if (single.isPresent()) {
            bindings.add(binding(single.getString("id"), toolName, where));
        }
        MergedAnnotation<ToolPolicy.List> repeated = annotations.get(ToolPolicy.List.class);
        if (repeated.isPresent()) {
            for (MergedAnnotation<ToolPolicy> each : repeated.getAnnotationArray("value", ToolPolicy.class)) {
                bindings.add(binding(each.getString("id"), toolName, where));
            }
        }
    }

    private static ToolPolicyBinding binding(String id, String toolName, String where) {
        if (!StringUtils.hasText(id)) {
            throw new InvalidPolicyException(ANNOTATION + " on " + where + " has a blank id");
        }
        return new ToolPolicyBinding(id, toolName, where);
    }

    /** One binding per policy and tool: overloads of a tool method, or a tool declared twice, bind it once. */
    private static List<ToolPolicyBinding> dedupe(Collection<ToolPolicyBinding> bindings) {
        Map<List<String>, ToolPolicyBinding> unique = new LinkedHashMap<>();
        for (ToolPolicyBinding binding : bindings) {
            unique.putIfAbsent(List.of(binding.policyId(), binding.toolName()), binding);
        }
        return List.copyOf(unique.values());
    }

    private static InvalidPolicyException unknownPolicy(ToolPolicyBinding binding, Collection<Policy> policies) {
        String where = ANNOTATION + "(id = \"" + binding.policyId() + "\") on " + binding.method();
        if (binding.policyId().startsWith(RequiresApprovalPolicies.ID_PREFIX)) {
            return new InvalidPolicyException(where + " names a policy from @RequiresApproval, which comes from code"
                    + " already: use @RequiresApproval on the method instead");
        }
        List<String> ids = policies.stream().map(Policy::id).toList();
        return new InvalidPolicyException(where + " names no policy; the policies are " + ids
                + ". If the policy was renamed, update the annotation; to keep it but stop it from blocking, set its"
                + " mode to monitor");
    }
}
