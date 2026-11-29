# 16. Monitor mode: evaluate and record policies without enforcing them

- Status: Accepted
- Date: 2026-11-29

## Context

Countersign fails closed, and its default decision is `deny` (ADR 0007). That is the right default for a guard, but
it makes the first production rollout hard: a team cannot know whether its policies are right until real traffic
goes through them, and a wrong policy in production blocks real users. The same problem comes back every time a
team adds a policy to an application that is already guarded: a new `deny` with a condition that is too broad
breaks the agent the day it ships.

Policy engines that guard production traffic solve this with a mode that evaluates and records but does not block
(OPA Gatekeeper's `dryrun`, Kyverno's `Audit`). Teams roll out in that mode, read what would have been blocked, fix
their policies, and then switch to enforcing.

Four things are fixed and constrain the design:

1. **Fail closed** (design principle 1). Any error in evaluation, approval, signing or audit refuses the call.
2. **Receipts tell the truth.** A receipt says what happened to the call, and an auditor reads it to answer "who
   allowed this?". Receipts already stored, and tools already reading them, must not be misled.
3. **Configuration cannot weaken what the code requires.** `@RequiresApproval` is a mandatory policy, and no
   configured policy can remove it (ADR 0009).
4. **Released receipts keep verifying.** Fields added after 0.1.0 are left out of the hashed JSON when empty
   (ADR 0015).

## Options

### Scope: what can be monitored

- **A. One global switch.** `countersign.mode: monitor` turns every policy into an observation. This covers the
  first rollout, but not the second case: a team that already enforces ten policies cannot try an eleventh without
  turning the other ten off.
- **B. Per policy only.** Each policy can be marked `mode: monitor`. This covers adding a policy, but the first
  rollout needs every policy marked, and the default decision (`deny`) would still block every call no policy
  matches, which is what a first rollout is most likely to get wrong.
- **C. A global mode that is the default for each policy (recommended).** `countersign.mode` sets the mode of the
  default decision and of every policy that does not set its own. A policy can set `mode: monitor` under a global
  `enforce`, to try it out, or `mode: enforce` under a global `monitor`, to turn policies on one at a time.

### Recording: what the receipt says

- **Reuse the existing fields.** Write the decision the policies made (`DENY`) in `decision`, and add a flag that
  says it was not enforced. Every tool that reads receipts today, including SQL queries over `countersign_receipt`
  and the receipts already in audit stores, would read `DENY` for a call that ran. That breaks constraint 2.
- **Record the enforced decision, and add what would have been decided (recommended).** `decision`, `basis` and
  `matchedPolicies` keep meaning what was enforced. A new, optional field records the decision that enforcing every
  policy would have made, only when it differs. A reader that does not know the new field still reads the truth.

## Decision

Options C and "record the enforced decision".

### Configuration

```yaml
countersign:
  mode: monitor                 # enforce (default) | monitor
  default-decision: deny
  policies:
    - id: no-destructive-sql
      tools: ["db_*"]
      when: "#args['query'] matches '(?i).*\\b(drop|truncate|delete)\\b.*'"
      decision: deny
      mode: enforce             # enforced even in monitor mode
    - id: transfers-need-approval
      tools: ["payments_transfer"]
      when: "#args['amount'] > 1000"
      decision: require-approval   # inherits monitor: recorded, never asked
```

- `countersign.mode` defaults to `enforce`, so nothing changes for applications that do not set it.
- `Policy` gains a mode (`ENFORCE` or `MONITOR`), or no mode to inherit the global one. Its existing constructor is
  kept, so `Policy` beans written for 0.2.0 still compile and inherit the global mode.
- **Mandatory policies are always enforced.** `@RequiresApproval` is a requirement written in the code, and a
  configuration switch must not turn it off (constraint 3). A mandatory policy with a mode of `MONITOR` is rejected
  when it is built.
- In `monitor` mode, the default decision is observed, not enforced: a call that no enforced policy matches runs.

### Two results per call

`PolicyEngine.evaluate` returns two results:

- **Enforced**: what decides whether the tool runs. Monitored policies are skipped, as if they did not exist. When
  no enforced policy matches, the default decision applies in `enforce` mode, and `allow` in `monitor` mode.
  Mandatory policies combine with it as before (ADR 0009).
- **Observed**: what `enforce` mode would have decided, with every policy and the configured default decision
  enforced. It is the answer to "what happens if I switch this to enforce?".

Both come from one pass over the policies; each condition is evaluated at most once per call. When there is no
monitored policy and the mode is `enforce`, the two results are the same and nothing new is recorded or published.
`EvaluationResult` and its `Basis` do not change: no enum constant is added, so no `switch` in user code breaks.

### What a call goes through

`ToolCallGuard` acts on the enforced result exactly as it does today. Approval, redaction (ADR 0015), the receipt,
the audit sink and listeners all follow the enforced decision. In particular:

- An observed `REQUIRE_APPROVAL` asks no one. A monitored policy must never make a user wait.
- Redaction rules match and apply whenever the call runs, as before. Monitor mode is about access decisions;
  redaction rules have no mode.
- On Spring AI 2.1 tool call confirmation (ADR 0013), a monitored `deny` does not override a person's `allow`.

### Fail closed in monitor mode

Monitor mode relaxes what monitored policies *decide*, never the integrity of the call or of its record:

| Failure | `enforce` | Monitored policy |
| --- | --- | --- |
| A policy condition throws | refused, `EVALUATION_FAILED` | runs; observed `EVALUATION_FAILED`, logged and counted |
| Arguments are not a JSON object | refused | refused |
| The principal resolver throws | refused | refused |
| A redaction rule fails | refused | refused |
| `@RequiresApproval` and the approval fails | refused | refused |
| The receipt cannot be hashed or signed | refused | refused |
| The audit sink fails | logged; refused if strict | logged; refused if strict |

The first row is a deliberate exception to "any error in policy evaluation results in DENY". Fail closed exists so
that a tool never runs on a decision Countersign does not know. Here the decision is known: the operator chose to
run calls that monitored policies would block, and a monitored policy that throws can only produce a block. Refusing
the call would make monitor mode break production on exactly the policy bugs it exists to find. The failure is not
silent: it is logged as a warning (policy id and exception type, never argument values), recorded in the receipt
and counted. A policy that throws under `enforce` still denies, as before, including an enforced policy in
`monitor` mode.

### Receipts

A new optional field, `observed`, with the decision type, basis, policy id and reason that enforcing every policy
would have produced. It is written only when it differs from the enforced result, and left out of the hashed JSON
when absent, so receipts from 0.1.0 and 0.2.0 keep verifying with no version field (ADR 0015's format rule). It is a
new record in `core.model`; `Receipt` keeps its current constructors.

```json
{
  "decision": "ALLOW",
  "basis": "DEFAULT_DECISION",
  "matchedPolicies": [],
  "observed": {
    "decision": "REQUIRE_APPROVAL",
    "basis": "POLICY_MATCHED",
    "policy": "transfers-need-approval",
    "reason": "..."
  }
}
```

`countersign-audit-jdbc` adds four nullable columns (`observed_decision`, `observed_basis`, `observed_policy`,
`observed_reason`). The schema script adds them to an existing table with `ALTER TABLE ... ADD COLUMN IF NOT
EXISTS`; applications that manage the schema with Flyway or Liquibase need a migration, listed under "Breaking"
as in 0.2.0. `AuditSinkContract` checks that a sink stores and returns the field.

### Observability

- `DecisionEvent` gains the observed result (nullable), with its 0.2.0 constructor kept.
- A new counter, `countersign.monitored` (tags `tool`, `decision`, `policy`, `basis`), counts calls whose observed
  result differs from the enforced one. It is the metric a team watches before switching to `enforce`: "how often,
  and by which policy, would we have blocked or asked?". Tags stay bounded: policy ids come from configuration.
- `countersign.decisions` does not change: it keeps counting what was enforced.

### Startup

The startup line states the mode. In `monitor` mode a warning is logged at every startup, as for a non-default
`default-decision` (ADR 0007): which policies are only observed and which are still enforced (`mode: enforce` and
`@RequiresApproval`). A team must never think it is protected when it is only observing.

### Not in this ADR

- A mode for redaction rules ("record what would have been redacted"). Redaction changes data, not access; it can
  be added with the same `mode` property if teams ask.
- Comparing two policy sets on the same traffic (a candidate set observed next to the active one). The observed
  result already answers the per-policy question; a second engine is a larger change.
- Asking an approver in monitor mode to measure how often approval would be needed. The counter answers that
  without making anyone wait.

## Consequences

- A team can put Countersign in production with no risk of blocking a call, read `countersign.monitored` and the
  receipts, fix its policies, and turn them on one at a time with `mode: enforce`. Adding a policy to a guarded
  application no longer has to be a leap.
- Monitor mode is a way to run without protection, and it is a single property. The warning at startup, the mode in
  the startup line and `observed` in every receipt keep that visible. Mandatory policies stay enforced, so code that
  requires approval keeps getting it.
- Design principle 1 in CLAUDE.md gains one sentence: a monitored policy that throws is recorded, not enforced.
  Every other failure still refuses the call in both modes.
- Policy evaluation can do more work in monitor mode: a monitored policy that matches no longer stops the scan, so
  later conditions are evaluated too. It is still in memory, with no I/O.
- JDBC users who manage the schema themselves add four columns before upgrading. Without them inserts fail, as for
  any sink failure.
- `Policy`, `Receipt` and `DecisionEvent` gain a component each and keep their previous constructors; only record
  deconstruction patterns over them need the new component (the same trade-off as ADR 0015).
- The README quickstart gains one optional line, and a short "Rolling out" section explains monitor, then per-policy
  enforce, then enforce.

## Implementation notes

- The mode is `core.policy.EnforcementMode` (`ENFORCE`, `MONITOR`), used both for `countersign.mode` and for
  `Policy.mode()`, where `null` means "use the engine's mode". `PolicyEngine.assess` returns
  `PolicyEngine.Assessment(enforced, observed)`, with `observed` set to `null` when it equals `enforced`;
  `PolicyEngine.evaluate` returns the enforced result, so code that calls it keeps its meaning.
- The observed result is defined as what the same engine in `enforce` mode would return, and a parameterized test
  checks exactly that over several policy sets. A monitored policy is not evaluated once the observed result is
  settled, because it can no longer change either result.
- The README quickstart was left as it is: its ten lines are the first thing people copy, and the mode has its own
  section ("Rolling out with monitor mode"), whose YAML a starter test reads from the file.
- When an argument redaction fails, the enforced result becomes `EVALUATION_FAILED` for the rule, as before. The
  observed result is kept only if it is a `deny`, which would have stopped the call before any redaction; otherwise
  enforcing every policy would have failed the same way, and nothing is observed.
- The approval warning at startup counts only enforced `require-approval` policies, since monitored ones ask nobody.
