package io.github.dvchinx.countersign.test;

import static io.github.dvchinx.countersign.test.TestReceipts.allow;
import static io.github.dvchinx.countersign.test.TestReceipts.invocation;
import static io.github.dvchinx.countersign.test.TestReceipts.newChain;
import static io.github.dvchinx.countersign.test.TestReceipts.verifier;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.receipt.ReceiptChain;
import io.github.dvchinx.countersign.core.receipt.VerificationResult;
import io.github.dvchinx.countersign.core.spi.CheckpointSink;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * The tests every {@link CheckpointSink} must pass. Passing them is the bar for merging a new sink.
 *
 * <p>Extend this class in your sink's test suite and implement {@link #sink()} and {@link #storedCheckpoints(String)}.
 * The contract checks that a checkpoint reads back unchanged, field for field, and that what the sink keeps lets
 * {@code ReceiptVerifier} detect a stream whose last receipts were deleted (ADR 0017). It cannot check that the store
 * is out of reach of whoever can change the audit store; that is what makes a sink worth using, and the reason to
 * write one.
 *
 * <p>Every test uses its own random stream ids, so the sink may be shared between tests.
 */
public abstract class CheckpointSinkContract {

    /** For subclasses. */
    protected CheckpointSinkContract() {}

    /**
     * Returns the sink under test.
     *
     * @return the sink; it may be the same instance for every test
     */
    protected abstract CheckpointSink sink();

    /**
     * Reads back the checkpoints the sink kept for one stream, the way an auditor would before verifying it.
     *
     * @param streamId the stream
     * @return the stream's checkpoints, in any order; empty if none were kept
     */
    protected abstract List<Checkpoint> storedCheckpoints(String streamId);

    @Test
    void storesEveryFieldOfACheckpoint() {
        ReceiptChain chain = newChain();
        Checkpoint start = chain.checkpoint();
        chain.append(invocation("accounts.balance", "alice", "c1"), allow("read-only"));
        Checkpoint head = chain.checkpoint();

        sink().publish(start);
        sink().publish(head);

        assertThat(storedCheckpoints(chain.streamId())).containsExactlyInAnyOrder(start, head);
    }

    @Test
    void keepsWhatTheVerifierNeedsToDetectDeletedReceipts() {
        ReceiptChain chain = newChain();
        sink().publish(chain.checkpoint());
        List<Receipt> receipts = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            receipts.add(chain.append(invocation("accounts.balance", "alice", "c1"), allow("read-only")));
        }
        sink().publish(chain.checkpoint());

        List<Checkpoint> stored = storedCheckpoints(chain.streamId());

        assertThat(verifier().verify(chain.streamId(), receipts, stored)).isEqualTo(new VerificationResult.Valid(3));
        assertThat(verifier().verify(chain.streamId(), receipts.subList(0, 2), stored))
                .isEqualTo(new VerificationResult.Invalid(2, 3, VerificationResult.Problem.TRUNCATED));
        assertThat(verifier().verify(chain.streamId(), List.of(), stored))
                .isEqualTo(new VerificationResult.Invalid(0, 3, VerificationResult.Problem.TRUNCATED));
    }

    @Test
    void keepsCheckpointsPublishedConcurrentlyForManyStreams() throws Exception {
        List<ReceiptChain> chains =
                IntStream.range(0, 20).mapToObj(i -> newChain()).toList();
        List<Checkpoint> published = new ArrayList<>();
        for (ReceiptChain chain : chains) {
            chain.append(invocation("accounts.balance", "alice", "c1"), allow("read-only"));
            published.add(chain.checkpoint());
        }

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (Checkpoint checkpoint : published) {
                executor.submit(() -> sink().publish(checkpoint));
            }
        }

        for (int i = 0; i < chains.size(); i++) {
            assertThat(storedCheckpoints(chains.get(i).streamId())).containsExactly(published.get(i));
        }
    }
}
