package io.github.dvchinx.countersign.test;

import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.spi.CheckpointSink;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Runs the contract against the simplest sink that keeps checkpoints, so the contract itself is known to pass. */
class ListCheckpointSinkContractTest extends CheckpointSinkContract {

    private final List<Checkpoint> kept = new CopyOnWriteArrayList<>();

    @Override
    protected CheckpointSink sink() {
        return kept::add;
    }

    @Override
    protected List<Checkpoint> storedCheckpoints(String streamId) {
        return kept.stream()
                .filter(checkpoint -> checkpoint.streamId().equals(streamId))
                .toList();
    }
}
