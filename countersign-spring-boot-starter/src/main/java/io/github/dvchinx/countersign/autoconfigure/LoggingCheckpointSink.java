package io.github.dvchinx.countersign.autoconfigure;

import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.receipt.CheckpointJson;
import io.github.dvchinx.countersign.core.spi.CheckpointSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The default checkpoint witness: the application log (ADR 0017).
 *
 * <p>Logs usually leave the host for a pipeline kept by other people, with its own retention, which is the separation
 * a witness needs from the audit store. Each checkpoint is one {@code INFO} line on its own logger,
 * {@value #LOGGER}, so it can be routed and kept apart. The line ends with the checkpoint's JSON from
 * {@link CheckpointJson#write}: removing its {@code signature} member leaves the exact signed text.
 */
final class LoggingCheckpointSink implements CheckpointSink {

    /** The logger checkpoints are written to. */
    static final String LOGGER = "io.github.dvchinx.countersign.checkpoint";

    private static final Logger LOG = LoggerFactory.getLogger(LOGGER);

    @Override
    public void publish(Checkpoint checkpoint) {
        LOG.info("Countersign checkpoint {}", CheckpointJson.write(checkpoint));
    }
}
