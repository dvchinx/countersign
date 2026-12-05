package io.github.dvchinx.countersign.autoconfigure;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Counts checkpoint publications in {@value #CHECKPOINTS}, tagged {@code outcome} ({@code published} or
 * {@code failed}), so that a witness that keeps failing, and the growing window of unprotected receipts it leaves,
 * can be alerted on (ADR 0017).
 */
final class CheckpointMetrics implements CheckpointPublisher.Listener {

    /** The counter's name. */
    static final String CHECKPOINTS = "countersign.checkpoints";

    private final Counter published;
    private final Counter failed;

    CheckpointMetrics(MeterRegistry registry) {
        Counter.Builder checkpoints = Counter.builder(CHECKPOINTS)
                .description("Countersign checkpoints of the receipt stream, published or failed");
        this.published = checkpoints.tag("outcome", "published").register(registry);
        this.failed = checkpoints.tag("outcome", "failed").register(registry);
    }

    @Override
    public void onCheckpoint(boolean wasPublished) {
        (wasPublished ? published : failed).increment();
    }
}
