# 21. Requiring receipt keys at startup

- Status: Accepted
- Date: 2026-12-13
- Amends: [ADR 0007](0007-starter-defaults.md) (missing keys are generated)

## Context

ADR 0007 keeps the quickstart free of secrets. Without `countersign.receipts.signing-key`, the starter generates an
Ed25519 key pair at startup. Without `countersign.receipts.args-hmac-key`, it generates an HMAC key. Each case logs a
warning. Policies are still enforced and every call still gets a signed receipt, but the generated keys die with the
process. After a restart, nobody can verify the receipts from the earlier run, or match their argument hashes.

A production deployment that forgets its keys, or whose secret did not reach the container, starts normally and
logs one warning among many. The gap shows up only when someone has to verify the audit trail. For a library whose
point is to answer "who allowed this?", that is the worst time to find out.

ADR 0007 named a possible `countersign.receipts.require-keys=true`. This must be settled before 1.0.0: from then on,
changing what happens when keys are missing is a change of default behavior, which needs an ADR and a major release.

The options:

1. **Only a louder warning.** It changes nothing for a deployment whose logs nobody reads at startup, and it gives
   no guarantee a team can rely on.
2. **Fail when a profile named `prod` (or `production`) is active.** Spring has no standard profile names. Teams use
   `prod`, `production`, `live` or none, and one named `prod` that behaves differently is the kind of surprise
   principle 4 forbids. It also couples the library to a naming convention it does not own.
3. **A property, `countersign.receipts.require-keys`, default `true`.** Safe by default, but the quickstart then needs
   three secrets before it runs, which is exactly what ADR 0007 avoided. Every first try would start with a startup
   failure.
4. **A property, `countersign.receipts.require-keys`, default `false`.** The quickstart is unchanged. A team states the
   guarantee once, where it keeps its production configuration.

## Decision

Option 4: add `countersign.receipts.require-keys`, default `false`.

- With `require-keys=true`, the starter never generates a key. Startup fails if it would have to:
  - when `countersign.receipts.signing-key` is unset and the application defines no `ReceiptSigner` bean;
  - when `countersign.receipts.args-hmac-key` is unset and the application defines no `ArgumentsHmac` bean.
  A bean of the application's own (a KMS-backed signer, for example) counts as configured. The property is about
  generated keys, not about where keys come from.
- The failure message names the missing property. The failure analysis says how to generate the key and that
  `require-keys=false` restores the generated keys.
- `verification-key` stays optional. It checks a key; it does not provide one.
- The warnings logged for a generated key now name `require-keys`, so whoever reads them learns how to turn them
  into a guarantee.
- The README's "Keys for production" section recommends setting it in production configuration, for example in
  `application-prod.yml` or as `COUNTERSIGN_RECEIPTS_REQUIRE_KEYS=true` in the deployment.

The default is part of the 1.0 contract. Changing it to `true` later needs an ADR and a major release.

## Consequences

- The quickstart, the examples and existing applications behave as before.
- A team that sets `require-keys=true` cannot deploy an instance whose receipts are unverifiable after a restart.
  The failure comes at startup, before any tool call, not during an audit.
- Teams that do not set it still rely on reading the warning. The README makes the property the documented way to
  run in production, which is as far as a default of `false` can go.
- The property adds one entry to the public API (ADR 0020).
