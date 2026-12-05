package io.github.dvchinx.countersign.autoconfigure;

import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.receipt.ReceiptChain;
import io.github.dvchinx.countersign.core.spi.CheckpointSink;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Publishes signed checkpoints of the receipt chain to the {@link CheckpointSink} (ADR 0017): one when the
 * application starts, one at every interval when the stream has moved, and one when it stops.
 *
 * <p>The start checkpoint (sequence 0 for a new stream) records that the stream exists, so deleting the whole stream
 * is detected. The stop checkpoint leaves no unprotected receipts behind an instance that shuts down cleanly.
 *
 * <p>Publishing runs on its own virtual thread, never on a tool call's. A failure to sign or publish is logged,
 * reported to the {@link Listener}s (the {@code countersign.checkpoints} counter) and retried at the next interval;
 * tool calls are not refused, because the calls a checkpoint covers were already decided and recorded.
 */
final class CheckpointPublisher implements SmartLifecycle {

    /**
     * Below the web server's phases ({@code DEFAULT_PHASE - 1024} and {@code - 2048}), so this starts before the
     * server accepts requests and stops after it has finished them: the stop checkpoint then covers every tool call
     * made through it.
     */
    static final int PHASE = SmartLifecycle.DEFAULT_PHASE - 4096;

    private static final Logger LOG = LoggerFactory.getLogger(CheckpointPublisher.class);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    /** Hears whether each attempt to publish a checkpoint worked. */
    @FunctionalInterface
    interface Listener {

        /**
         * Called after each attempt.
         *
         * @param published whether the checkpoint was signed and published
         */
        void onCheckpoint(boolean published);
    }

    private final ReceiptChain chain;
    private final CheckpointSink sink;
    private final Duration interval;
    private final List<Listener> listeners;
    /** Guards {@link #scheduler}. */
    private final ReentrantLock stateLock = new ReentrantLock();
    /** Serializes publishing, which may wait on a remote signer or sink, and guards {@link #publishedSequence}. */
    private final ReentrantLock publishLock = new ReentrantLock();

    private long publishedSequence = -1;
    private @Nullable ScheduledExecutorService scheduler;

    CheckpointPublisher(ReceiptChain chain, CheckpointSink sink, Duration interval, List<Listener> listeners) {
        this.chain = Objects.requireNonNull(chain, "chain");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.interval = Objects.requireNonNull(interval, "interval");
        this.listeners = List.copyOf(listeners);
    }

    @Override
    public void start() {
        stateLock.lock();
        try {
            if (scheduler != null) {
                return;
            }
            ScheduledExecutorService started = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofVirtual().name("countersign-checkpoints").factory());
            started.scheduleWithFixedDelay(this::publishIfMoved, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
            scheduler = started;
        } finally {
            stateLock.unlock();
        }
    }

    @Override
    public void stop() {
        ScheduledExecutorService stopping;
        stateLock.lock();
        try {
            stopping = scheduler;
            scheduler = null;
        } finally {
            stateLock.unlock();
        }
        if (stopping == null) {
            return;
        }
        stopping.shutdown();
        try {
            if (!stopping.awaitTermination(STOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warn(
                        "Countersign checkpoint sink did not answer within {}; publishing the last checkpoint anyway",
                        STOP_TIMEOUT);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        publishIfMoved();
    }

    @Override
    public boolean isRunning() {
        stateLock.lock();
        try {
            return scheduler != null;
        } finally {
            stateLock.unlock();
        }
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    /** Publishes a checkpoint unless the last one published already covers the stream's head. */
    void publishIfMoved() {
        // Serializes the scheduled run and the one at stop, so two checkpoints are never published at once.
        publishLock.lock();
        try {
            if (publishedSequence >= 0 && chain.sequence() == publishedSequence) {
                return;
            }
            Checkpoint checkpoint;
            try {
                checkpoint = chain.checkpoint();
                sink.publish(checkpoint);
            } catch (RuntimeException e) {
                LOG.error(
                        "Countersign could not publish a checkpoint of receipt stream '{}'; retrying in {}. Receipts"
                                + " newer than the last published checkpoint are not protected against deletion",
                        chain.streamId(),
                        interval,
                        e);
                notifyListeners(false);
                return;
            }
            publishedSequence = checkpoint.sequence();
            notifyListeners(true);
        } finally {
            publishLock.unlock();
        }
    }

    private void notifyListeners(boolean published) {
        for (Listener listener : listeners) {
            try {
                listener.onCheckpoint(published);
            } catch (RuntimeException e) {
                // A broken listener must not stop checkpoints: an exception here would cancel the schedule.
                LOG.warn(
                        "Countersign checkpoint listener {} failed",
                        listener.getClass().getName(),
                        e);
            }
        }
    }
}
