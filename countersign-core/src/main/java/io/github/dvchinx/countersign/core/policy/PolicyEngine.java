package io.github.dvchinx.countersign.core.policy;

import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.model.EvaluationResult;
import io.github.dvchinx.countersign.core.model.ToolInvocation;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Decides what to do with a tool call by checking it against an ordered list of policies, then against mandatory
 * policies.
 *
 * <p>Rules, in order:
 *
 * <ol>
 *   <li>Ordered policies are checked in ascending {@linkplain Policy#priority() priority}; ties keep the order given.
 *       A policy applies when one of its tool patterns matches the tool name and its condition holds. The first
 *       policy that applies decides; later ones are not evaluated.
 *   <li>Mandatory policies, such as those declared with {@code @RequiresApproval} on a tool method, are then checked.
 *       All of them are evaluated, and they can only make the outcome stricter, where {@code ALLOW} is less strict
 *       than {@code REQUIRE_APPROVAL}, which is less strict than {@code DENY}. A configured {@code allow} therefore
 *       cannot skip a mandatory approval, and a configured {@code deny} still wins over it. On a tie, the ordered
 *       policy's decision and reason are kept.
 *   <li>If no ordered policy applies, the strictest matching mandatory policy decides; if none matches either, the
 *       default decision applies. A tool that its own code declares as needing approval is therefore usable with
 *       approval even under a default {@code deny}.
 *   <li>If any condition throws, the call is denied at once with {@link EvaluationResult.Basis#EVALUATION_FAILED}.
 *       Skipping the broken policy instead could let a more permissive one allow a call it was meant to block.
 * </ol>
 *
 * <p><b>Monitor mode</b> (ADR 0016). Each ordered policy runs in its own {@linkplain Policy#mode() mode}, or in the
 * engine's {@link #mode()} when it sets none. {@link #assess} returns two results:
 *
 * <ul>
 *   <li>the <em>enforced</em> one, which decides whether the tool runs: monitored policies are skipped as if they did
 *       not exist, and when no enforced policy applies the default decision is used in {@link EnforcementMode#ENFORCE}
 *       mode and {@code allow} in {@link EnforcementMode#MONITOR} mode. A monitored policy whose condition throws
 *       therefore never denies the call;
 *   <li>the <em>observed</em> one: what the engine would decide with every policy and the default decision enforced.
 * </ul>
 *
 * <p>Mandatory policies are always enforced: they are requirements written in the code, and a configuration switch
 * must not turn them off. Both results come from one pass, and each condition is evaluated at most once per call.
 *
 * <p>The engine is immutable and thread-safe, never blocks on I/O, and never throws from {@link #evaluate} or
 * {@link #assess}.
 */
public final class PolicyEngine {

    private static final System.Logger LOG = System.getLogger(PolicyEngine.class.getName());

    private final List<Policy> policies;
    private final List<Policy> mandatoryPolicies;
    private final Decision defaultDecision;
    private final EnforcementMode mode;

    /**
     * Creates an engine with ordered policies only, in {@link EnforcementMode#ENFORCE} mode.
     *
     * @param policies the policies, in any order; they are sorted by priority, keeping the given order for ties
     * @param defaultDecision the decision when no policy applies; use a deny to fail closed
     * @throws InvalidPolicyException if two policies share an id
     */
    public PolicyEngine(List<Policy> policies, Decision defaultDecision) {
        this(policies, List.of(), defaultDecision);
    }

    /**
     * Creates an engine in {@link EnforcementMode#ENFORCE} mode.
     *
     * @param policies the ordered policies; they are sorted by priority, keeping the given order for ties
     * @param mandatoryPolicies policies that apply to every call they match and can only make the outcome stricter;
     *     their decision must be deny or require-approval
     * @param defaultDecision the decision when no policy applies; use a deny to fail closed
     * @throws InvalidPolicyException if two policies share an id, or a mandatory policy allows
     */
    public PolicyEngine(List<Policy> policies, List<Policy> mandatoryPolicies, Decision defaultDecision) {
        this(policies, mandatoryPolicies, defaultDecision, EnforcementMode.ENFORCE);
    }

    /**
     * Creates an engine.
     *
     * @param policies the ordered policies; they are sorted by priority, keeping the given order for ties
     * @param mandatoryPolicies policies that apply to every call they match and can only make the outcome stricter;
     *     their decision must be deny or require-approval, and they are always enforced
     * @param defaultDecision the decision when no policy applies; use a deny to fail closed
     * @param mode the mode of the default decision and of every ordered policy that does not set its own
     * @throws InvalidPolicyException if two policies share an id, or a mandatory policy allows or is monitored
     */
    public PolicyEngine(
            List<Policy> policies, List<Policy> mandatoryPolicies, Decision defaultDecision, EnforcementMode mode) {
        Objects.requireNonNull(policies, "policies");
        Objects.requireNonNull(mandatoryPolicies, "mandatoryPolicies");
        this.defaultDecision = Objects.requireNonNull(defaultDecision, "defaultDecision");
        this.mode = Objects.requireNonNull(mode, "mode");
        Set<String> ids = new HashSet<>();
        Stream.concat(policies.stream(), mandatoryPolicies.stream()).forEach(policy -> {
            if (!ids.add(policy.id())) {
                throw new InvalidPolicyException("Duplicate policy id: '" + policy.id() + "'");
            }
        });
        for (Policy mandatory : mandatoryPolicies) {
            if (mandatory.decision() instanceof Decision.Allow) {
                throw new InvalidPolicyException(
                        "Mandatory policy '" + mandatory.id() + "' must deny or require approval, not allow");
            }
            if (mandatory.mode() == EnforcementMode.MONITOR) {
                throw new InvalidPolicyException("Mandatory policy '" + mandatory.id()
                        + "' cannot be monitored: mandatory policies are always enforced");
            }
        }
        // Stream.sorted is stable on an ordered stream, so policies with the same priority keep the order given.
        this.policies = policies.stream()
                .sorted(Comparator.comparingInt(Policy::priority))
                .toList();
        this.mandatoryPolicies = List.copyOf(mandatoryPolicies);
    }

    /**
     * The two results of evaluating one invocation (ADR 0016).
     *
     * @param enforced what decides whether the tool runs
     * @param observed what the engine would decide with every policy and the default decision enforced, or
     *     {@code null} when that is the same as {@code enforced}
     */
    public record Assessment(
            EvaluationResult enforced, @Nullable EvaluationResult observed) {

        /**
         * Creates an assessment.
         *
         * @throws IllegalArgumentException if {@code observed} equals {@code enforced}; pass {@code null} instead
         */
        public Assessment {
            Objects.requireNonNull(enforced, "enforced");
            if (enforced.equals(observed)) {
                throw new IllegalArgumentException("observed is null when it equals enforced");
            }
        }
    }

    /**
     * Decides what to do with an invocation.
     *
     * @param invocation the invocation to evaluate
     * @return the enforced decision and why it was reached; never {@code null}, never throws for a failing condition
     */
    public EvaluationResult evaluate(ToolInvocation invocation) {
        return assess(invocation).enforced();
    }

    /**
     * Decides what to do with an invocation, and what would have been decided with every policy enforced.
     *
     * @param invocation the invocation to evaluate
     * @return both results; never {@code null}, never throws for a failing condition
     */
    public Assessment assess(ToolInvocation invocation) {
        Objects.requireNonNull(invocation, "invocation");
        EvaluationResult enforcedOrdered = null;
        EvaluationResult observedOrdered = null;
        for (Policy policy : policies) {
            boolean monitored = policy.modeOr(mode) == EnforcementMode.MONITOR;
            if (monitored && observedOrdered != null) {
                // A monitored policy can change only the observed result, and an earlier policy already settled it.
                continue;
            }
            Boolean applies = applies(policy, invocation, monitored);
            if (Boolean.FALSE.equals(applies)) {
                continue;
            }
            EvaluationResult result = applies == null
                    ? EvaluationResult.failed(policy.id())
                    : EvaluationResult.matched(policy.id(), policy.decision());
            if (observedOrdered == null) {
                observedOrdered = result;
            }
            if (!monitored) {
                enforcedOrdered = result;
                break;
            }
        }

        EvaluationResult mandatory = null;
        if (!failed(enforcedOrdered) || !failed(observedOrdered)) {
            mandatory = evaluateMandatory(invocation);
        }
        EvaluationResult enforced = combine(
                enforcedOrdered, mandatory, mode == EnforcementMode.MONITOR ? Decision.allow() : defaultDecision);
        EvaluationResult observed = combine(observedOrdered, mandatory, defaultDecision);
        return new Assessment(enforced, observed.equals(enforced) ? null : observed);
    }

    /** The strictest mandatory policy that applies, the first one that failed, or {@code null} if none applies. */
    private @Nullable EvaluationResult evaluateMandatory(ToolInvocation invocation) {
        Policy strictest = null;
        for (Policy mandatory : mandatoryPolicies) {
            Boolean applies = applies(mandatory, invocation, false);
            if (applies == null) {
                return EvaluationResult.failed(mandatory.id());
            }
            if (applies && (strictest == null || strictness(mandatory.decision()) > strictness(strictest.decision()))) {
                strictest = mandatory;
            }
        }
        return strictest == null ? null : EvaluationResult.matched(strictest.id(), strictest.decision());
    }

    /** Combines the ordered policies' result with the mandatory one, as described in the class comment. */
    private static EvaluationResult combine(
            @Nullable EvaluationResult ordered, @Nullable EvaluationResult mandatory, Decision defaultDecision) {
        if (ordered != null && failed(ordered)) {
            return ordered;
        }
        if (mandatory == null) {
            return ordered != null ? ordered : EvaluationResult.defaultDecision(defaultDecision);
        }
        if (failed(mandatory) || ordered == null || strictness(mandatory.decision()) > strictness(ordered.decision())) {
            return mandatory;
        }
        return ordered;
    }

    private static boolean failed(@Nullable EvaluationResult result) {
        return result != null && result.basis() == EvaluationResult.Basis.EVALUATION_FAILED;
    }

    /** Whether the policy applies: {@code null} if its condition threw. */
    private static @Nullable Boolean applies(Policy policy, ToolInvocation invocation, boolean monitored) {
        if (!policy.targets(invocation.toolName())) {
            return false;
        }
        try {
            return policy.condition().matches(invocation);
        } catch (RuntimeException e) {
            // The exception type is safe to log; the message might quote argument values, so it goes to DEBUG.
            LOG.log(
                    System.Logger.Level.WARNING,
                    "Policy ''{0}'' failed on tool ''{1}'' ({2}); {3}",
                    policy.id(),
                    invocation.toolName(),
                    e.getClass().getName(),
                    monitored
                            ? "the policy is only monitored, so the failure is recorded and does not block the call"
                            : "denying the call");
            LOG.log(System.Logger.Level.DEBUG, "Policy '" + policy.id() + "' failure details", e);
            return null;
        }
    }

    private static int strictness(Decision decision) {
        return switch (decision) {
            case Decision.Allow allow -> 0;
            case Decision.RequireApproval approval -> 1;
            case Decision.Deny deny -> 2;
        };
    }

    /**
     * Returns the ordered policies, in evaluation order.
     *
     * @return an unmodifiable list, sorted by priority
     */
    public List<Policy> policies() {
        return policies;
    }

    /**
     * Returns the mandatory policies.
     *
     * @return an unmodifiable list
     */
    public List<Policy> mandatoryPolicies() {
        return mandatoryPolicies;
    }

    /**
     * Returns the decision used when no policy applies. In {@link EnforcementMode#MONITOR} mode it is observed, not
     * enforced.
     *
     * @return the default decision
     */
    public Decision defaultDecision() {
        return defaultDecision;
    }

    /**
     * Returns the mode of the default decision and of every ordered policy that does not set its own.
     *
     * @return the engine's mode
     */
    public EnforcementMode mode() {
        return mode;
    }
}
