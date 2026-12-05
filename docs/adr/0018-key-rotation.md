# 18. Key rotation: verifying receipts with several public keys

- Status: Accepted
- Date: 2026-12-04
- Closes: the key rotation limit of [ADR 0003](0003-receipt-format-and-chaining.md)

## Context

ADR 0003 left key rotation out: `ReceiptVerifier` takes one public key, and "rotating keys means starting a new
stream". Since then, the starter has started a new stream at every startup (one stream per running instance), so
changing `countersign.receipts.signing-key` and restarting already gives each stream a single key. What is missing is
on the other side: **an auditor cannot verify the audit store as a whole once more than one key has signed it.**
They have to know which key signed which stream, and nothing records that.

Teams rotate keys on a schedule (many security policies require it), when someone who had access to a key leaves,
and when a key may have leaked. A signer backed by a KMS (`ReceiptSigner` is a port for that reason) can also rotate
on its own while the application runs, so a single stream may be signed by two keys.

A leaked key is the hard case. Whoever has it can sign anything, so receipts signed with it prove nothing by their
signature alone. Old receipts must still be verifiable: they are the audit trail of the time before the leak.

Constraints: released receipts keep verifying, the receipt format changes only with good reason (ADR 0003), and
`ReceiptSigner` keeps its single method.

## Options

- **A. A key id in every receipt.** The receipt names its key (for example a fingerprint of the public key), and the
  verifier looks it up. This changes the receipt format and the JDBC schema, and `ReceiptSigner` has to report which
  key it used, so the port gains a second method. A key id is not trusted information either: it is part of the
  data being verified, so the verifier has to check the signature against that key anyway.
- **B. Validity dates per key.** Each trusted key has a "not before" and "not after", compared with the receipt's
  timestamp. Whoever holds a leaked key also writes the timestamp, so the dates stop nothing in the one case they are
  meant for.
- **C. A set of trusted keys (recommended).** The verifier accepts several public keys, and each receipt and
  checkpoint must be signed by one of them. No format change and no port change. Trying more than one key costs one
  extra signature check per key, only when the key changes: the verifier tries the key that verified the previous
  receipt first.

The leaked key case is handled by checkpoints (ADR 0017), not by the key set. A checkpoint published before the
leak pins every receipt up to its sequence, and it is kept by a witness the key holder cannot change. Rewriting
those receipts with the leaked key makes them fail as `CHECKPOINT_MISMATCH`.

## Decision

- `ReceiptVerifier` accepts several Ed25519 public keys: `new ReceiptVerifier(Collection<PublicKey>)` and
  `ReceiptVerifier.fromX509Base64(String...)`. The single-key constructor stays. Every key must be an Ed25519 key,
  or the constructor throws, as today; an empty set is rejected.
- A receipt or checkpoint verifies when its signature is valid for any of the trusted keys. A stream may change key
  at any receipt. `Problem.BAD_SIGNATURE` keeps its meaning: no trusted key matches.
- The starter logs, at startup, a fingerprint of the signing key's public key (the first 16 hex characters of the
  SHA-256 of its X.509 encoding), so an operator can tell which key an instance uses without looking at the key.
  For a configured key this needs the public key: a new, optional property,
  `countersign.receipts.verification-key` (X.509, Base64), is checked at startup to match the signing key, and is
  logged with its fingerprint. A mismatch fails startup, because receipts signed with an unexpected key are
  receipts no auditor can verify.

### Rotating a key

Documented in the README:

1. Generate a new key pair. Give the new public key to whoever verifies receipts, who adds it to their trusted set.
2. Deploy with the new `signing-key` (and `verification-key`). New streams are signed with it.
3. Keep the old public key in the trusted set as long as receipts it signed are kept.

### When a key may have leaked

1. Rotate as above, at once.
2. For the leaked key, trust only checkpoints the witness received before the leak. The witness's own receive time
   (when the log line was ingested, when the object was written) is the reference; a checkpoint's `timestamp` is
   written by the signer and proves nothing here.
3. Receipts covered by those checkpoints are still proven. Receipts signed with the leaked key after the last such
   checkpoint, and any stream that has no such checkpoint, cannot be told apart from forgeries; the audit report has
   to say so.

### Not in this ADR

- A key id field in receipts (option A). If it is ever needed, for example to verify very large stores faster, it
  can be added under the format rule of ADR 0015 (left out when absent), with its own ADR.
- Loading the trusted set from a JWKS endpoint or a KMS. The verifier takes `PublicKey` objects; where they come
  from is the caller's choice.

## Consequences

- An auditor verifies the whole audit store with one verifier holding every key that has signed it, whatever the
  rotation history, including a key change in the middle of a stream.
- Receipts and the `ReceiptSigner` port do not change. Receipts signed by 0.1.0 and 0.2.0 verify against a key set
  that contains their key.
- A trusted set is only as good as its weakest key: a leaked key that stays in the set lets its holder add receipts
  that verify. The procedure above, and checkpoints, are what limit that; the README says so plainly.
- Verifying a stream with many keys costs at most one failed check per key at each point where the key changes, so
  normal verification speed does not change.
- `countersign.receipts.verification-key` is a new, optional property. Without it, startup behaves as today, minus
  the fingerprint for a configured key.

## Implementation notes

- `ReceiptVerifier.fingerprint(PublicKey)` computes the fingerprint, and `ReceiptVerifier.publicKey(String)` reads an
  X.509 Base64 key, so auditors name and load keys the same way the starter does.
- The verifier remembers which key matched last for the length of one `verify` call only, so a single instance stays
  safe to share between threads.
- The startup check signs one random 32-byte challenge with the application's `ReceiptSigner` bean, whatever it is,
  and verifies it with `verification-key`. A signer that fails the check (a KMS that does not answer) fails startup
  too, but only when `verification-key` is set.
