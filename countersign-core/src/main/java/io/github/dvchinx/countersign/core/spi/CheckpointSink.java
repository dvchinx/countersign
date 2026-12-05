package io.github.dvchinx.countersign.core.spi;

import io.github.dvchinx.countersign.core.model.Checkpoint;

/**
 * Publishes checkpoints to a witness: a store that whoever can change the audit store cannot change (ADR 0017).
 *
 * <p>A port because the right witness depends on who runs what: a log pipeline kept by other people, a bucket with
 * object lock, a SIEM, a second database with different credentials. Storing checkpoints next to the receipts they
 * protect defeats their purpose, since both would be deleted together.
 *
 * <p>Publishing is never on a tool call's path. If {@link #publish} throws, the failure is logged and counted, and
 * the head of the stream is published again at the next interval. Implementations must be thread-safe.
 */
@FunctionalInterface
public interface CheckpointSink {

    /**
     * Publishes one checkpoint.
     *
     * @param checkpoint the checkpoint, already signed
     */
    void publish(Checkpoint checkpoint);
}
