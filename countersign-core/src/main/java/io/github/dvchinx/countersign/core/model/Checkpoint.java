package io.github.dvchinx.countersign.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * A signed record of how far a receipt stream had got at one moment: its last sequence and that receipt's hash
 * (ADR 0017).
 *
 * <p>A receipt stream on its own cannot show that its last receipts, or the whole stream, were deleted: what is left
 * still verifies. A checkpoint kept somewhere the audit store's writers cannot change (a log pipeline, a bucket with
 * object lock) closes that gap. Because receipts are chained, a checkpoint at sequence N pins every receipt from 1 to
 * N, and {@code ReceiptVerifier} reports a stream that no longer reaches it, or that has another receipt there.
 *
 * <p>A checkpoint holds no argument, principal or tool name, so it can be stored with weaker access controls than
 * receipts. Checkpoints are created by {@code ReceiptChain#checkpoint()}; build one by hand only when reading it back.
 *
 * @param streamId the stream the checkpoint is about
 * @param sequence the sequence of the stream's last receipt, or {@code 0} when the stream had none yet
 * @param hash the hash of that receipt, or {@link Receipt#GENESIS_HASH} when {@code sequence} is {@code 0}
 * @param timestamp when the checkpoint was taken, to the millisecond. Written by the signer, so it proves nothing
 *     about when the checkpoint was stored; a witness's own receive time does
 * @param signature signature over the SHA-256 of the checkpoint's canonical JSON, Base64; see
 *     {@code CheckpointJson}
 */
public record Checkpoint(String streamId, long sequence, String hash, Instant timestamp, String signature) {

    /**
     * Creates a checkpoint.
     *
     * @throws IllegalArgumentException if {@code sequence} is negative, or is {@code 0} with a hash other than
     *     {@link Receipt#GENESIS_HASH}
     */
    public Checkpoint {
        Objects.requireNonNull(streamId, "streamId");
        if (sequence < 0) {
            throw new IllegalArgumentException("sequence must not be negative");
        }
        Objects.requireNonNull(hash, "hash");
        if (sequence == 0 && !Receipt.GENESIS_HASH.equals(hash)) {
            throw new IllegalArgumentException("a checkpoint at sequence 0 must have the genesis hash");
        }
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(signature, "signature");
    }
}
