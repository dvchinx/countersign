package io.github.dvchinx.countersign.core.policy;

/**
 * Whether a policy, or the engine's default decision, decides what happens to a call or is only observed (ADR 0016).
 *
 * <p>Monitoring lets a team see what a policy would do on real traffic before it can block anything: a monitored
 * policy is evaluated and what it would have decided is recorded in the receipt, but the call goes on as if the
 * policy did not exist.
 */
public enum EnforcementMode {
    /** The policy decides: a {@code deny} blocks the call and a {@code require-approval} asks a person. */
    ENFORCE,
    /**
     * The policy is evaluated and recorded, but never blocks a call or makes anyone wait. A monitored policy whose
     * condition throws is recorded as a failure and the call goes on.
     */
    MONITOR
}
