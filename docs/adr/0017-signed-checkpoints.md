# 17. Signed checkpoints: detecting truncated and deleted streams

- Status: Accepted
- Date: 2026-12-04
- Closes: the tail truncation limit of [ADR 0003](0003-receipt-format-and-chaining.md)

## Context

A receipt stream detects any edited, inserted, reordered or deleted receipt, except one case that ADR 0003 left
open: **removing the last receipts of a stream leaves a shorter stream that still verifies.** Removing a whole
stream leaves nothing to verify at all. Both look like an instance that simply did less work.

This is the change an attacker most wants to make. The receipts that matter in an incident are the latest ones, and
deleting them needs no signing key, only write access to the audit store. The JDBC sink rejects `DELETE` and
`TRUNCATE` with triggers (ADR 0010), but whoever can disable a trigger can delete rows: a DBA, a migration, an
attacker with the application's database credentials.

The chain cannot detect this on its own: whatever is stored next to the receipts can be deleted with them. Detecting
it needs a reference to the head of each stream, kept somewhere the audit store's writers cannot change. Certificate
Transparency solves the same problem with signed tree heads that witnesses keep.

The threat model, so that the decision can be checked against it:

- **In scope:** someone who can change or delete rows in the audit store, but does not hold the receipt signing key
  and cannot change the witness (defined below).
- **Out of scope:** someone in control of the running application. They hold the signing key and choose what is
  recorded in the first place; no audit trail written by the application survives that.

Constraints:

1. **Fail closed** (design principle 1) applies to the decision path. Publishing a reference to the head is not on
   that path: by the time it happens, the calls it covers have already been decided and recorded.
2. **Low overhead** (design principle 6). No I/O per tool call beyond what exists today.
3. **Released receipts keep verifying.** The receipt format does not change.
4. **Core stays framework-free**, and SPIs keep one method.

## Options

### What to keep outside the audit store

- **A. Every receipt hash.** A second copy of the chain. Exact, but it doubles the audit writes and puts a second
  store on the path of every tool call, which then has to fail closed too.
- **B. A signed checkpoint of the head, from time to time (recommended).** A small record (stream id, sequence, hash
  of the receipt at that sequence, time) signed with the receipt key. Because receipts are chained, a checkpoint at
  sequence N pins every receipt from 1 to N: none of them can be removed or changed without the checkpoint failing
  to match. Receipts newer than the last checkpoint are not protected, so the interval bounds what can be lost.
- **C. A "stream closed" receipt at shutdown.** A receipt in the chain marking its end. It is deleted with the tail
  it protects, so it proves nothing on its own, and a crashed instance never writes it.

### Where checkpoints go

- **Into the audit store.** Rejected: deleted along with the receipts.
- **A port, `CheckpointSink`, with the application log as the default (recommended).** Logs usually go to a
  pipeline with other administrators and other retention than the application's database, which is exactly the
  separation needed. Teams that want more (an S3 bucket with object lock, a SIEM, a second database with different
  credentials) implement one method.

### When to publish

Every N receipts makes the unprotected window depend on traffic: a quiet instance could leave its last receipts
unprotected for hours. A time interval bounds it in time, which is what an incident review asks ("what could be
missing from the last minute?"). Publishing is skipped when the head has not moved, so an idle instance writes
nothing.

## Decision

### The checkpoint

`core.model.Checkpoint` (record): `streamId`, `sequence`, `hash`, `timestamp`, `signature`.

- `sequence` and `hash` are those of the stream's last receipt when the checkpoint was taken. A checkpoint of a
  stream with no receipts has sequence `0` and `Receipt.GENESIS_HASH`: it records that the stream exists.
- It is signed like a receipt (ADR 0003): Ed25519 over the SHA-256 of its canonical JSON, through the same
  `ReceiptSigner`. The canonical JSON is

  ```json
  {"hash":"…","sequence":42,"streamId":"…","timestamp":"2026-12-04T10:15:00.000Z","type":"checkpoint"}
  ```

  `type` keeps a checkpoint's signed bytes from ever being read as a receipt's; receipts have no `type` field.
- It contains no argument, principal or tool name, so it can go to logs and other stores with weaker access
  controls than the audit store.

`ReceiptChain.checkpoint()` takes the head under the chain's lock, then signs outside it, so it never holds up a
tool call while a remote signer (a KMS) answers.

### Publishing

`core.spi.CheckpointSink`, one method: `void publish(Checkpoint checkpoint)`.

The starter publishes:

- one checkpoint when the chain starts (sequence 0), so that deleting a whole stream is detected;
- one every `countersign.receipts.checkpoints.interval` (default `1m`) when the head has moved;
- one at graceful shutdown, so an instance that stops cleanly leaves no unprotected receipts.

Publishing runs on its own thread, never on a tool call's. The default sink logs the canonical JSON and the
signature at `INFO` to the logger `io.github.dvchinx.countersign.checkpoint`, so it can be routed on its own. A
`CheckpointSink` bean replaces it. `countersign.receipts.checkpoints.enabled=false` turns publishing off, and startup
then warns that truncation is not detected.

If signing or publishing a checkpoint fails, the failure is logged, counted in a new counter,
`countersign.checkpoints` (tag `outcome`: `published` or `failed`), and retried at the next interval. Tool calls are
not refused: the calls a checkpoint covers were already decided, refused or not, and their receipts are stored. A
sink that keeps failing leaves the window growing, which is what the counter is for.

### Verifying

`ReceiptVerifier.verify(String streamId, List<Receipt> stream, List<Checkpoint> checkpoints)` checks the stream as
today, then each checkpoint of that stream id (others are ignored). The stream id is a parameter, not read from the
first receipt, because a deleted stream is an empty list:

- its signature must be valid, or the result is `Problem.BAD_CHECKPOINT_SIGNATURE`;
- the stream must reach its sequence, or the result is `Problem.TRUNCATED`;
- the receipt at its sequence must have its hash, or the result is `Problem.CHECKPOINT_MISMATCH` (the stream was
  rewritten, which needs the signing key; see ADR 0018).

`verify(List<Receipt>)` keeps its meaning: with no checkpoints, nothing beyond the chain is checked.

An auditor verifies every stream id found **in the checkpoints**, not only those in the audit store: a stream
deleted from the store is then an empty list against a checkpoint, and fails as `TRUNCATED`.

### Not in this ADR

- A checkpoint sink for a specific store (S3, Kafka, a SIEM). Each is a natural first contribution, in its own
  module.
- Reading checkpoints back from logs. The logged line is the canonical JSON plus the signature; turning it back into
  a `Checkpoint` belongs to the tool that reads the logs.
- Anchoring checkpoints in a public transparency log or a timestamping authority (RFC 3161).

## Consequences

- Removing receipts older than the last checkpoint, or a whole stream, is detected. With the default interval, an
  instance that crashes can lose at most its last minute of receipts without detection; one that stops cleanly loses
  none. The README says so, instead of only "tamper-evident".
- Protection depends on the witness being out of reach of whoever can change the audit store. The default (the
  application log) is good enough only when logs leave the host and are kept by other people; the README says to
  choose the sink with that in mind.
- No change to the receipt format or to the decision path. A tool call pays nothing; the starter signs about one
  checkpoint a minute per active instance.
- `VerificationResult.Problem` gains three constants. An exhaustive `switch` over it in user code stops compiling;
  this is listed under "Breaking".
- `Checkpoint` and `CheckpointSink` are new public API, small enough to implement with a lambda.

## Implementation notes

- The checkpoint body is built and hashed by `CheckpointJson`, next to `ReceiptBody`, so the chain and the verifier
  share one definition of the signed bytes, as they do for receipts. Its one public method, `write`, gives the JSON
  line with the signature that the default sink logs; removing `signature` from it leaves the signed text.
- The verifier reports the first problem found, in sequence order, like today: a `TRUNCATED` checkpoint reports
  `index = stream.size()` and the checkpoint's sequence.
- The starter's publisher is a `SmartLifecycle` bean that runs a single virtual-thread scheduler, so the shutdown
  checkpoint is published after tool calls have stopped.
