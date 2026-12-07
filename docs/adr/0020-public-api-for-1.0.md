# 20. The public API that 1.0 freezes

- Status: Accepted
- Date: 2026-12-07

## Context

After `1.0.0`, Semantic Versioning applies: no breaking change to public API within the major (milestone 1.0.0,
issue #35). `CLAUDE.md` defines the public API as `core.model`, `core.spi`, the annotations and the `countersign.*`
properties, and says everything else "should be package-private or live in an `internal` package". The code does not
match that rule:

- `countersign-core` has public types in six other packages (`policy`, `receipt`, `guard`, `redaction`, `approval`,
  `audit`). Users rely on most of them: they build `Policy` beans and `PolicyEngine`s, verify receipts with
  `ReceiptVerifier`, and replace the starter's `ReceiptChain`, `ArgumentsHmac` and `ToolCallGuard` beans.
- `countersign-spring-ai` has a public type that only the starter uses (`CountersignToolCallingBeanPostProcessor`),
  and one that nothing uses since automatic wrapping (ADR 0006): `GuardedToolCallbackProvider`.
  `GuardedToolCallbackResolver` is public too, and users need it: `GuardedToolCallingManager` tells whoever wraps a
  manager by hand to guard its resolver with it. The Spring AI 2.1 variant, `ResumableGuardedToolCallingManager`, is
  already package-private.
- `CanonicalJson` is public because other modules (`countersign-spring-ai`, `countersign-test`) call it, not because
  users should.
- The jars have no `Automatic-Module-Name`, so on the module path their names come from the file names and would
  change with them.

The project has no JPMS descriptors, so a type that another module of the project uses has to be public. The question
is which public types carry the compatibility promise.

Fixed constraints:

1. **Every public type that users need today stays reachable**, with at most a package change listed under
   "Breaking".
2. **The promise must be checkable by a tool** (japicmp, issue #37), so it must follow from package names, not from a
   list someone has to remember.
3. **Released data keeps working** (receipts, the JDBC schema); this ADR changes only Java types.

## Options

### Which rule

- **A. `model` and `spi` only, as `CLAUDE.md` says.** Everything else moves to `internal`. Users would then build
  policies, engines and verifiers from internal types: the promise would not cover what they actually use.
- **B. Every public type outside an `internal` package is API (recommended).** Types that exist only for the project's
  own modules move to `..internal..` packages. The rule is mechanical, so japicmp can enforce it by excluding
  `**.internal.**`, and an ArchUnit test can keep internal types out of API signatures.
- **C. Mark API with an annotation** (`@PublicApi`, like Guava's `@Beta` in reverse). Precise, but easy to forget on
  a new type, and the default for an unmarked public type is ambiguous.

### The guard pipeline

`ToolCallGuard.check` returns `Verdict`, which carries `ResultRedaction`, which throws `ResultWithheldException`.
They exist for adapters: the code that runs a tool call (`GuardedToolCallback`). Keeping them API freezes the adapter
contract; making them internal would also make `ToolCallGuard` internal, but it is a replaceable bean and the type
users pass to `GuardedToolCallingManager.guard(...)` and `GuardedToolCallback.guard(...)`.

- **Keep them API (recommended).** A team that runs tools outside Spring AI's tool calling (its own MCP server
  handler, a scheduled job that calls a tool directly) guards them with `check`. The cost is that `Verdict` and
  `ResultRedaction` must be designed with care before `1.0.0`.
- **Move them to `core.internal`**, with `ToolCallGuard` as an API type that only exposes its builder. Smaller
  contract, but no supported way to guard a tool call that Spring AI does not run.

### `GuardedToolCallbackProvider`

Since ADR 0006, the starter wraps the `ToolCallingManager` and `ToolCallbackResolver`, so every tool a `ChatClient`
runs is guarded and nothing wraps providers any more. For a `ChatClient` built by hand, the README points to
`GuardedToolCallingManager.guard(...)`, which also covers providers.

- **Remove it (recommended).** One less type to keep compatible for the whole major.
- Keep it as API, or move it to `internal`.

## Decision

- **Rule B.** In the published modules (`countersign-core`, `countersign-spring-ai`, `countersign-spring-boot-starter`,
  `countersign-audit-jdbc`, `countersign-test`), every public type outside a package named `internal` is public API,
  with its public and protected members. So are the `countersign.*` properties. Types in `..internal..` packages are
  public only so the project's own modules can call them; they can change in any release.
- **Moved to `internal`** (listed under "Breaking"):
  - `core.receipt.CanonicalJson` → `core.internal.CanonicalJson`;
  - `springai.CountersignToolCallingBeanPostProcessor` → `springai.internal`. It creates managers through a
    package-private factory today, so `GuardedToolCallingManager` gains a public
    `guard(ToolCallingManager, Supplier<ToolCallGuard>)`: the same wrapping as `guard(manager, guard)`, Spring AI 2.1
    variant included, for a guard that does not exist yet when the manager is wrapped, such as a bean resolved on
    first use.
  - `ResumableGuardedToolCallingManager` stays package-private where it is: moving it would force
    `GuardedToolCallingManager` to open members for it.
- **Removed:** `springai.GuardedToolCallbackProvider`.
- **Stays API**, beyond `core.model` and `core.spi`:
  - core: `policy`, `receipt` (but `CanonicalJson`), `guard` (`ToolCallGuard`, `Verdict`, `ResultRedaction`,
    `ResultWithheldException`), `redaction`, `approval`, `audit`;
  - spring-ai: `annotation`, `GuardedToolCallback`, `GuardedToolCallingManager`, `GuardedToolCallbackResolver`,
    `spel.SpelCondition`,
    `security.SpringSecurityPrincipalResolver`, `micrometer.*` (for applications without the starter);
  - `countersign-audit-jdbc`: `JdbcAuditSink` with its SQL constants, `JdbcAuditException`;
  - `countersign-test`: the contracts and `TestReceipts`.
- **The starter** keeps every helper package-private, as today. Its public types are the auto-configuration classes,
  public because Spring Boot loads them: their **names** are API, since applications name them in
  `spring.autoconfigure.exclude`, and nothing else about them is. `CountersignProperties` is public so Spring Boot
  can bind it: the properties are API, not the Java type.
- **Module names:** each published jar sets `Automatic-Module-Name` to its root package:
  `io.github.dvchinx.countersign.core`, `.springai`, `.autoconfigure`, `.audit.jdbc` and `.test`.
- **Enforced by tests:** an ArchUnit test fails when an API type exposes an `internal` type in a public or protected
  signature, and another when a package named `internal` lacks a `package-info.java` that says it is not API. They
  run in the starter, whose test class path holds every published module. japicmp (issue #37) excludes `**.internal.**`.
- `CLAUDE.md` ("Public API rules") and `CONTRIBUTING.md` state the rule.

### Not in this ADR

- Reviewing the shape of each API type (the compatibility constructors are issue #36). This ADR only decides which
  types carry the promise.
- JPMS `module-info.java` descriptors. They would make `internal` truly inaccessible, but they are a larger change to
  the build and the tests; `Automatic-Module-Name` keeps the door open.

## Consequences

- What users use is what the project promises; the promise follows from package names, so a tool can check it.
- A few applications may have imported a moved type, most likely `CanonicalJson`; they change one import.
  Applications that built a `GuardedToolCallbackProvider` use `GuardedToolCallingManager.guard(...)` or the starter
  instead.
- `Verdict` and `ResultRedaction` become part of the 1.x contract; changing them after `1.0.0` needs a new major.
- Adding a public type to an API package is now a decision: if users do not need it, it belongs in `internal`.
