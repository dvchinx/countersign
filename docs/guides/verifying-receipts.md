# Verifying receipts as an auditor

Countersign writes a signed receipt for every tool call an agent proposes. This guide is for whoever has to check those
receipts later: an auditor, a security team, or an engineer after an incident. It covers receipts stored in PostgreSQL
with `countersign-audit-jdbc`. The same checks work for any store that gives the receipts back.

You need three things, and none of them is a secret:

| What | Where it comes from |
|---|---|
| The public keys that signed the receipts | The team that runs the application ([step 1](#1-get-the-public-key)) |
| Read access to the `countersign_receipt` table | The database administrator |
| The checkpoints | A place the database's administrators cannot change, usually a log archive |

- [What verification proves](#what-verification-proves)
- [1. Get the public key](#1-get-the-public-key)
- [2. Verify the whole store](#2-verify-the-whole-store)
- [3. Read a failure](#3-read-a-failure)
- [Verifying a store that is in use](#verifying-a-store-that-is-in-use)
- [Checking what the arguments were](#checking-what-the-arguments-were)
- [What verification cannot tell you](#what-verification-cannot-tell-you)

## What verification proves

Each application instance writes its own **stream** of receipts, numbered from 1. Each receipt contains the hash of the
one before it and is signed with the application's private key. So, in a stream that verifies:

- no receipt was edited, inserted or reordered;
- no receipt was deleted before the last one you have;
- every receipt was signed by someone who holds the private key.

The chain alone cannot show that the *last* receipts are missing, because a shorter stream still looks complete. That is
what **checkpoints** are for: small signed records that say "this stream had reached receipt 42, with this hash".
Countersign writes one when an instance starts, every minute while receipts are added, and when it stops. By default
they go to the application log.

## 1. Get the public key

The application signs with a private key, `countersign.receipts.signing-key`. Auditors never need it, and should not
accept it: whoever holds it can write receipts that verify.

The team that runs the application takes the public key from it, and sends you only the output:

```bash
echo "$COUNTERSIGN_SIGNING_KEY" | openssl base64 -d -A | openssl pkey -inform DER -pubout -outform DER | openssl base64 -A
```

If they set `countersign.receipts.verification-key`, that value is the same public key.

To check that you have the right key, compare fingerprints. With `verification-key` set, the application logs its own at
startup (`Countersign receipts are signed with the key whose fingerprint is ...`). Yours is:

```bash
echo "$PUBLIC_KEY" | openssl base64 -d -A | openssl dgst -sha256 -r | cut -c1-16
```

If the key has been [rotated](../../README.md#configuration), ask for every public key used in the period you audit.

If no key was configured, each start of the application generated a new pair, and the public key is only in that run's
log (`Countersign receipt verification key for this run ...`). Without that line, the receipts of that run cannot be
verified.

## 2. Verify the whole store

Ask for a database user that can only read the table:

```sql
GRANT SELECT ON countersign_receipt TO auditor;
```

Get the log lines that contain `Countersign checkpoint` from the log archive, not from the application's server. Each
one ends with the checkpoint as JSON:

```text
Countersign checkpoint {"hash":"7f3a…c91e","sequence":42,"signature":"q3C1…Ag==","streamId":"banking-agent-7c1e","timestamp":"2026-12-05T14:02:00.000Z","type":"checkpoint"}
```

This program reads both and checks every stream. It needs `countersign-audit-jdbc`, the PostgreSQL driver
(`org.postgresql:postgresql`) and Jackson 3 (`tools.jackson.core:jackson-databind`) on the classpath:

```java
import io.github.dvchinx.countersign.audit.jdbc.JdbcAuditException;
import io.github.dvchinx.countersign.audit.jdbc.JdbcAuditSink;
import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.receipt.ReceiptVerifier;
import io.github.dvchinx.countersign.core.receipt.VerificationResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Verifies every receipt stream in a database against the checkpoints found in a log file. */
public final class VerifyReceipts {

    private static final String CHECKPOINT = "Countersign checkpoint ";

    public static void main(String[] args) throws IOException {
        // Read the checkpoints before the receipts: see "Verifying a store that is in use".
        List<Checkpoint> checkpoints = readCheckpoints(Path.of(args[0]));
        JdbcAuditSink store = new JdbcAuditSink(new DriverManagerDataSource(
                System.getenv("AUDIT_DB_URL"), System.getenv("AUDIT_DB_USER"), System.getenv("AUDIT_DB_PASSWORD")));
        // Every public key that has signed receipts in this store, separated by commas.
        ReceiptVerifier verifier = ReceiptVerifier.fromX509Base64(
                System.getenv("COUNTERSIGN_VERIFICATION_KEYS").split(","));

        List<String> report = verifyAll(store, verifier, checkpoints);
        report.forEach(System.out::println);
        System.exit(report.stream().allMatch(line -> line.startsWith("OK")) ? 0 : 1);
    }

    static List<String> verifyAll(JdbcAuditSink store, ReceiptVerifier verifier, List<Checkpoint> checkpoints) {
        // A stream deleted from the database is named only by its checkpoints, so check the ids from both.
        Set<String> streamIds = new LinkedHashSet<>(store.streamIds());
        checkpoints.forEach(checkpoint -> streamIds.add(checkpoint.streamId()));
        return streamIds.stream()
                .map(streamId -> verify(streamId, store, verifier, checkpoints))
                .toList();
    }

    private static String verify(
            String streamId, JdbcAuditSink store, ReceiptVerifier verifier, List<Checkpoint> checkpoints) {
        long covered = checkpoints.stream()
                .filter(checkpoint -> checkpoint.streamId().equals(streamId))
                .mapToLong(Checkpoint::sequence)
                .max()
                .orElse(0);
        try {
            return switch (verifier.verify(streamId, store.stream(streamId), checkpoints)) {
                case VerificationResult.Valid valid ->
                    "OK %s: %d receipts, %d covered by checkpoints"
                            .formatted(streamId, valid.receiptsChecked(), covered);
                case VerificationResult.Invalid invalid ->
                    "FAILED %s: %s at sequence %d".formatted(streamId, invalid.problem(), invalid.sequence());
            };
        } catch (JdbcAuditException e) {
            return "FAILED %s: %s".formatted(streamId, e.getMessage());
        }
    }

    static List<Checkpoint> readCheckpoints(Path log) throws IOException {
        JsonMapper json = new JsonMapper();
        List<Checkpoint> checkpoints = new ArrayList<>();
        for (String line : Files.readAllLines(log)) {
            int start = line.indexOf(CHECKPOINT);
            if (start >= 0) {
                JsonNode node = json.readTree(line.substring(start + CHECKPOINT.length()));
                checkpoints.add(new Checkpoint(
                        node.get("streamId").asString(),
                        node.get("sequence").asLong(),
                        node.get("hash").asString(),
                        Instant.parse(node.get("timestamp").asString()),
                        node.get("signature").asString()));
            }
        }
        return checkpoints;
    }
}
```

If your logs are stored as JSON, take the message out of each entry first. If the application sends checkpoints
somewhere else through its own `CheckpointSink`, replace `readCheckpoints`.

Run it with the log file as its argument, and with `AUDIT_DB_URL`, `AUDIT_DB_USER`, `AUDIT_DB_PASSWORD` and
`COUNTERSIGN_VERIFICATION_KEYS` in the environment. It prints one line per stream, and exits with 1 if any failed:

```text
OK banking-agent-7c1e: 42 receipts, 42 covered by checkpoints
FAILED banking-agent-91d0: TRUNCATED at sequence 17
```

Look at the second number too. `OK` with fewer receipts covered than stored means that deleting the ones after the last
checkpoint would not have been noticed. With `0 covered by checkpoints`, nothing shows whether the end of that stream is
missing.

## 3. Read a failure

Verification stops at the first problem in a stream, so the receipts **before** it are verified and the ones after it
were not checked. Keep a copy of the table and of the checkpoints before anyone repairs anything.

| Problem | What was found | What to do next |
|---|---|---|
| `HASH_MISMATCH` | The receipt's content does not match its hash: a field was edited. | Compare the row with a backup, and find out who can write to the table. |
| `SEQUENCE_GAP` | A number is missing. The sequence reported is the receipt *after* the gap. | First rule out a receipt that was never stored ([see below](#gaps-that-are-not-tampering)). Then look for the row in a backup. |
| `CHAIN_BROKEN` | The receipt does not link to the one before it: a link was edited, or parts of two histories were joined. | Compare both receipts with a backup. |
| `BAD_SIGNATURE` | The content and hash match, but none of your keys signed it. | Check first that you have every public key. If you do, somebody without the key wrote this receipt. |
| `TRUNCATED` | A checkpoint proves that the stream was longer: its last receipts, or all of them, are gone. | Recover the missing receipts from a backup, and verify again. |
| `CHECKPOINT_MISMATCH` | The stream verifies up to here, but this is not the receipt the checkpoint recorded. The stream was rewritten with the signing key. | Treat the signing key as leaked, and [rotate it](../../README.md#configuration). |
| `BAD_CHECKPOINT_SIGNATURE` | None of your keys signed the checkpoint, so it proves nothing. | Check your keys, then how the checkpoints were stored. |
| `STREAM_MISMATCH` | The list has receipts of different streams. | Read one stream at a time. `JdbcAuditSink.stream` already does. |

A message that ends in `is not a valid receipt` means that a column has a value Countersign never writes, so somebody
edited that row.

### Gaps that are not tampering

Unless the application sets `countersign.audit.strict=true`, a tool call goes on when its receipt cannot be stored, for
example because the database is down. The receipt was created and numbered, so its number is missing from the table. The
result is a `SEQUENCE_GAP`, or `TRUNCATED` at the end of a stream.

The application logs an error and counts it in the metric `countersign.audit.failures` with `stage=sink`. Look there for
the time of the gap. If nothing was recorded, treat the gap as a deletion. Either way, the call it belonged to has no
record, and the audit should say so.

## Verifying a store that is in use

While an instance is running, its last receipts may still be on their way to the database, so the end of a stream can
show a `SEQUENCE_GAP` or a `TRUNCATED` that is gone a moment later. Read the checkpoints first and the receipts
afterwards, as the program does, and run it again before you report a failure in the last few receipts. A real one does
not go away.

## Checking what the arguments were

Receipts do not contain the arguments of a call. They contain `argsHmac`, a keyed hash of them ([ADR
0004](../adr/0004-keyed-hash-for-receipt-arguments.md)). You cannot read the arguments from a receipt, but you can
confirm them if you already know what they were, for example from the bank's own records:

```java
JsonObject suspected = JsonObject.builder()
        .put("to", "ACME")
        .put("amount", new BigDecimal("1000.00"))
        .build();
boolean same = ArgumentsHmac.fromBase64(argsHmacKey).hex(suspected).equals(receipt.argsHmac());
```

- You need every argument of the call, with its exact value. The order, and writing `1000` or `1000.00`, make no
  difference.
- `argsHmacKey` is `countersign.receipts.args-hmac-key`, and this key **is** secret: whoever has it and the receipts can
  guess arguments until one matches. Ask the team that runs the application to do this check, instead of asking for the
  key.
- These are the arguments the model proposed. If `redactions` is not empty, the tool may have received less.

Without the key, two receipts with the same `argsHmac` still show that two calls had the same arguments, as long as the
key did not change between them.

## What verification cannot tell you

- **Whether the tool finished.** The receipt is signed before the tool runs. `ALLOW`, or `REQUIRE_APPROVAL` with
  `APPROVED`, means that the call was let through. To know what happened next, look at the system the tool acts on
  ([ADR 0022](../adr/0022-tool-outcome-in-receipts.md)).
- **Whether the last minute is complete after a crash.** An instance that crashes can lose the receipts since its last
  checkpoint without a trace. One that stops normally writes a last checkpoint.
- **Whether the application told the truth.** Receipts show that nobody changed the record afterwards. Whoever controls
  the running application, or its signing key, controls what is recorded.
- **Whether the checkpoints are complete.** If the same person can change the database and the log archive, they can
  delete from both.
- **When something really happened.** Timestamps come from the application's clock. For a checkpoint, trust the time at
  which the log archive received it.

If a key may have leaked, only the receipts covered by a checkpoint that the log archive received *before* the leak are
still proven ([ADR 0018](../adr/0018-key-rotation.md)).
