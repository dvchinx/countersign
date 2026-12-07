# 19. `@ToolPolicy`: binding a configured policy to a tool from its code

- Status: Accepted
- Date: 2026-12-06

## Context

A configured policy reaches tools only through its `tools` globs:

```yaml
countersign:
  policies:
    - id: transfers-need-approval
      tools: ["payments_transfer"]
      when: "#args['amount'] > 1000"
      decision: require-approval
```

The globs name tools by the text the model sees, which the tool's code owns. When a developer renames
`payments_transfer` to `payments_send`, or adds `payments_schedule` next to it, nothing tells them that a policy
depended on the old name: the policy silently stops covering the tool, and under a default `allow` the tool runs
unchecked. Nobody reviewing the Java change sees the YAML, and nobody reviewing the YAML sees the Java change.

`@RequiresApproval` (ADR 0009) solved this for one rule by putting it next to the code. It cannot express the rest:
a condition on the arguments, a `deny`, a priority, monitor mode. Those belong in configuration, where operators
change them without a release.

The README and CLAUDE.md have promised `@ToolPolicy(id = "...")` since 0.1.0 without saying what it does. Fixed
constraints:

1. **Fail closed** (design principle 1): an annotation that silently does nothing is worse than none, as ADR 0009
   found for `@RequiresApproval` on a method without `@Tool`.
2. **Configuration keeps deciding what a policy does**; the annotation must not become a second way to write
   policies.
3. **No class loading** to find annotations: tool objects are often not beans (ADR 0009).

## Options

### What the annotation means

- **A. The tool joins the policy's targets (recommended).** `@ToolPolicy(id = "transfers-need-approval")` on a
  `@Tool` method adds that tool to the policy's targets, as if its name were in `tools`. The policy keeps its
  condition, decision, reason, priority and mode from configuration. The link follows the method through renames,
  and the YAML can drop the tool name, or `tools` altogether.
- **B. The tool must be covered (an assertion).** The annotation changes nothing at run time; startup fails if the
  policy's globs do not match the tool. Safe and simple, but the tool name is then written twice, and a rename still
  needs a YAML change in the same release.
- **C. The policy becomes mandatory for the tool**, as `@RequiresApproval` does (ADR 0009). A configured `allow`
  could then never apply through it, and an operator could no longer relax a rule that is meant to be tuned. That
  is what `@RequiresApproval` is for; `@ToolPolicy` should not duplicate it.

### When the policy is not there

The id refers to configuration that can change without the code. If a policy is renamed or removed while code
still refers to it, the tool loses a rule its developer relied on. **Startup fails**, naming the method and the id.
Keeping a policy on purpose but disabling it is what monitor mode is for (ADR 0016).

### Where it can go

On methods only, next to `@Tool`. A class-level form (every `@Tool` in the class) saves repetition but makes a new
method in the class silently join the policy; the method-level form keeps each binding visible at the tool. It can
be added later if teams ask.

## Decision

- `@ToolPolicy(id = "...")` in `io.github.dvchinx.countersign.springai.annotation`, on methods, repeatable
  (`@ToolPolicy(id = "a") @ToolPolicy(id = "b")`), runtime retention.
- Each binding adds the tool's name (`@Tool(name = ...)`, or the method name, as for `@RequiresApproval`) as an exact
  target of the named policy. Bindings are found together with `@RequiresApproval`, over the same packages (the
  application's auto-configuration packages plus `countersign.annotation-packages`), by reading class files with the
  same scanning code, so both annotations agree on a tool's name. (Amended with the implementation: this was "in one
  pass". Each annotation reads the class files once, because `RequiresApprovalPolicies.scan` and
  `ToolPolicyBindings.scan` are separate public methods; one pass would need a third public type that returns both.)
- The named policy can be a configured policy (`countersign.policies`) or a `Policy` bean. It keeps everything else.
  A policy may now have no `tools` in configuration if at least one `@ToolPolicy` names it; one with neither stops
  startup, as today.
- Startup fails (`InvalidPolicyException`, with a failure analysis) when:
  - `@ToolPolicy` is on a method without `@Tool`;
  - the id matches no policy;
  - the id is a mandatory policy from `@RequiresApproval` (`requires-approval.*`): those come from code already.
- The startup line counts the bindings (`… 3 policies, 2 bound by @ToolPolicy …`), so a binding that was lost
  shows up as a different number.
- `ToolPolicyBindings.scan(packages, classLoader)` and `ToolPolicyBindings.from(Class...)` return the bindings, and
  `ToolPolicyBindings.apply(policies, bindings)` returns the policies with their extra targets, for applications that
  build a `PolicyEngine` themselves.

### Not in this ADR

- Writing a condition or decision in the annotation. That is a policy in code: use a `Policy` bean, or
  `@RequiresApproval` for an approval that must never be skipped.
- A class-level `@ToolPolicy`.
- MCP tools from a remote server, which have no Java method to annotate; they keep using globs.

## Consequences

- Renaming a tool keeps every policy bound to it. Adding a tool and binding it is one line next to the code a reviewer
  is already reading.
- Removing or renaming a policy that code depends on stops the application at startup instead of weakening a tool in
  production. Operators who want to stop a policy from blocking use `mode: monitor`.
- A policy's targets are no longer all in one place: some are globs in configuration, some are annotations. Receipts
  still name the policy id, and the startup line counts bindings, so the effect stays visible.
- No change to `Policy`, `PolicyEngine` or the receipt format: bindings only add `ToolPattern`s before the engine is
  built.
- `@ToolPolicy` is new public API (an annotation). `countersign.annotation-packages` now also covers it, and its
  description changes.
