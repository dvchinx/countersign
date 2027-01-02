package io.github.dvchinx.countersign.autoconfigure.guide;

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
