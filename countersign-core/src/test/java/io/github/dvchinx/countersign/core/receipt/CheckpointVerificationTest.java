package io.github.dvchinx.countersign.core.receipt;

import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.ARGS_HMAC;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.CLOCK;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.OTHER_KEYS;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.needsApproval;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.newChain;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.transfer;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.verifier;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.receipt.VerificationResult.Invalid;
import io.github.dvchinx.countersign.core.receipt.VerificationResult.Problem;
import io.github.dvchinx.countersign.core.receipt.VerificationResult.Valid;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Detecting deleted receipts and streams against checkpoints (ADR 0017). */
class CheckpointVerificationTest {

    private static final String STREAM = "stream-1";

    /** A stream of {@code size} receipts, with a checkpoint taken after each receipt and one before the first. */
    private record Recorded(List<Receipt> receipts, List<Checkpoint> checkpoints) {}

    private static Recorded record(int size) {
        ReceiptChain chain = newChain();
        List<Receipt> receipts = new ArrayList<>();
        List<Checkpoint> checkpoints = new ArrayList<>(List.of(chain.checkpoint()));
        for (int i = 1; i <= size; i++) {
            receipts.add(chain.append(transfer("inv-" + i, i * 1000L), needsApproval()));
            checkpoints.add(chain.checkpoint());
        }
        return new Recorded(receipts, checkpoints);
    }

    @Test
    void acceptsAStreamThatReachesEveryCheckpoint() {
        Recorded recorded = record(3);

        assertThat(verifier().verify(STREAM, recorded.receipts(), recorded.checkpoints()))
                .isEqualTo(new Valid(3));
    }

    @Test
    void acceptsCheckpointsInAnyOrder() {
        Recorded recorded = record(3);
        List<Checkpoint> reversed = new ArrayList<>(recorded.checkpoints()).reversed();

        assertThat(verifier().verify(STREAM, recorded.receipts(), reversed)).isEqualTo(new Valid(3));
    }

    @Test
    void acceptsAStreamWithNoReceiptsWhoseOnlyCheckpointIsItsStart() {
        Checkpoint start = newChain().checkpoint();

        assertThat(start.sequence()).isZero();
        assertThat(verifier().verify(STREAM, List.of(), List.of(start))).isEqualTo(new Valid(0));
    }

    @Test
    void detectsReceiptsDeletedFromTheEndOfAStream() {
        Recorded recorded = record(5);
        List<Receipt> truncated = recorded.receipts().subList(0, 3);

        // Without checkpoints, a shorter stream still verifies: the limit ADR 0017 closes.
        assertThat(verifier().verify(truncated)).isEqualTo(new Valid(3));
        assertThat(verifier().verify(STREAM, truncated, recorded.checkpoints()))
                .isEqualTo(new Invalid(3, 4, Problem.TRUNCATED));
    }

    @Test
    void detectsAWholeStreamDeletedFromTheAuditStore() {
        Recorded recorded = record(2);

        assertThat(verifier().verify(STREAM, List.of(), recorded.checkpoints()))
                .isEqualTo(new Invalid(0, 1, Problem.TRUNCATED));
    }

    @Test
    void detectsAStreamRewrittenWithTheSigningKeyAfterACheckpoint() {
        Recorded recorded = record(3);
        // Whoever holds the key rebuilds the stream with other calls: every receipt verifies on its own.
        ReceiptChain forger = newChain();
        List<Receipt> rewritten = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            rewritten.add(forger.append(transfer("inv-" + i, 1L), needsApproval()));
        }

        assertThat(verifier().verify(rewritten)).isEqualTo(new Valid(3));
        assertThat(verifier().verify(STREAM, rewritten, recorded.checkpoints()))
                .isEqualTo(new Invalid(0, 1, Problem.CHECKPOINT_MISMATCH));
    }

    @Test
    void doesNotTakeATruncationOnTrustFromACheckpointSignedWithAnotherKey() {
        Recorded recorded = record(2);
        ReceiptChain other =
                ReceiptChain.start(STREAM, new Ed25519ReceiptSigner(OTHER_KEYS.getPrivate()), ARGS_HMAC, CLOCK);
        for (int i = 1; i <= 5; i++) {
            other.append(transfer("inv-" + i, i), needsApproval());
        }
        Checkpoint forged = other.checkpoint();

        assertThat(verifier().verify(STREAM, recorded.receipts(), List.of(forged)))
                .isEqualTo(new Invalid(2, 5, Problem.BAD_CHECKPOINT_SIGNATURE));
    }

    @Test
    void rejectsAStartCheckpointSignedWithAnotherKey() {
        Checkpoint forged = ReceiptChain.start(
                        STREAM, new Ed25519ReceiptSigner(OTHER_KEYS.getPrivate()), ARGS_HMAC, CLOCK)
                .checkpoint();

        assertThat(verifier().verify(STREAM, List.of(), List.of(forged)))
                .isEqualTo(new Invalid(0, 0, Problem.BAD_CHECKPOINT_SIGNATURE));
    }

    static Stream<String> checkpointFields() {
        return Stream.of(Checkpoint.class.getRecordComponents())
                .map(RecordComponent::getName)
                .filter(field -> !field.equals("streamId"));
    }

    @ParameterizedTest
    @MethodSource("checkpointFields")
    void detectsAnEditToAnyFieldOfAStoredCheckpoint(String field) {
        Recorded recorded = record(3);
        List<Checkpoint> checkpoints = new ArrayList<>(recorded.checkpoints());
        Checkpoint original = checkpoints.get(2);
        checkpoints.set(2, tamper(original, field, recorded.receipts()));

        VerificationResult result = verifier().verify(STREAM, recorded.receipts(), checkpoints);

        assertThat(result).isInstanceOf(Invalid.class);
        assertThat(((Invalid) result).problem()).isEqualTo(Problem.BAD_CHECKPOINT_SIGNATURE);
    }

    @Test
    void ignoresCheckpointsOfOtherStreams() {
        Recorded recorded = record(2);
        ReceiptChain other = ReceiptChain.start(
                "stream-2", new Ed25519ReceiptSigner(ReceiptFixtures.KEYS.getPrivate()), ARGS_HMAC, CLOCK);
        for (int i = 1; i <= 4; i++) {
            other.append(transfer("inv-" + i, i), needsApproval());
        }
        List<Checkpoint> all = new ArrayList<>(recorded.checkpoints());
        all.add(other.checkpoint());

        assertThat(verifier().verify(STREAM, recorded.receipts(), all)).isEqualTo(new Valid(2));
    }

    @Test
    void reportsAReceiptOfAnotherStreamThanTheOneNamed() {
        Recorded recorded = record(1);

        assertThat(verifier().verify("stream-2", recorded.receipts(), List.of()))
                .isEqualTo(new Invalid(0, 1, Problem.STREAM_MISMATCH));
    }

    @Test
    void reportsABrokenChainBeforeACheckpointFurtherOn() {
        Recorded recorded = record(3);
        List<Receipt> missingMiddle =
                List.of(recorded.receipts().get(0), recorded.receipts().get(2));

        assertThat(verifier().verify(STREAM, missingMiddle, recorded.checkpoints()))
                .isEqualTo(new Invalid(1, 3, Problem.SEQUENCE_GAP));
    }

    private static Checkpoint tamper(Checkpoint checkpoint, String field, List<Receipt> receipts) {
        return switch (field) {
            // Point the checkpoint at another receipt of the stream, so only the signature can tell.
            case "sequence" ->
                new Checkpoint(
                        checkpoint.streamId(),
                        checkpoint.sequence() - 1,
                        receipts.get((int) checkpoint.sequence() - 2).hash(),
                        checkpoint.timestamp(),
                        checkpoint.signature());
            case "hash" ->
                new Checkpoint(
                        checkpoint.streamId(),
                        checkpoint.sequence(),
                        receipts.get((int) checkpoint.sequence() - 2).hash(),
                        checkpoint.timestamp(),
                        checkpoint.signature());
            case "timestamp" ->
                new Checkpoint(
                        checkpoint.streamId(),
                        checkpoint.sequence(),
                        checkpoint.hash(),
                        checkpoint.timestamp().plusMillis(1),
                        checkpoint.signature());
            case "signature" ->
                new Checkpoint(
                        checkpoint.streamId(),
                        checkpoint.sequence(),
                        checkpoint.hash(),
                        checkpoint.timestamp(),
                        (checkpoint.signature().startsWith("A") ? "B" : "A")
                                + checkpoint.signature().substring(1));
            default -> throw new IllegalArgumentException("No tampering rule for " + field);
        };
    }
}
