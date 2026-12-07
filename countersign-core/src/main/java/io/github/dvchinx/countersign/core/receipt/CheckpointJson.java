package io.github.dvchinx.countersign.core.receipt;

import io.github.dvchinx.countersign.core.internal.CanonicalJson;
import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.model.JsonNumber;
import io.github.dvchinx.countersign.core.model.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;

/**
 * The JSON form of a {@link Checkpoint}, and the bytes its signature covers (ADR 0017).
 *
 * <p>A checkpoint is signed like a receipt: Ed25519 over the SHA-256 of its canonical JSON (ADR 0003), which is
 *
 * <pre>{@code
 * {"hash":"…","sequence":42,"streamId":"…","timestamp":"2026-12-04T10:15:00.000Z","type":"checkpoint"}
 * }</pre>
 *
 * <p>The {@code type} member keeps the signed bytes of a checkpoint from ever being read as a receipt's; receipts have
 * no {@code type}. {@link ReceiptChain} signs these bytes and {@link ReceiptVerifier} checks them, both through this
 * class, so the two cannot disagree.
 *
 * <p>{@link #write} adds the signature, for sinks that store text such as logs: removing the {@code signature} member
 * from its output leaves exactly the signed text, so anyone holding the line can check it.
 */
public final class CheckpointJson {

    private static final String TYPE = "checkpoint";

    private CheckpointJson() {}

    /**
     * Writes a checkpoint as one line of canonical JSON, signature included.
     *
     * @param checkpoint the checkpoint
     * @return the JSON text, with no line breaks
     */
    public static String write(Checkpoint checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        return CanonicalJson.write(
                body(checkpoint.streamId(), checkpoint.sequence(), checkpoint.hash(), checkpoint.timestamp())
                        .put("signature", checkpoint.signature())
                        .build());
    }

    /** The SHA-256 of the signed text of a checkpoint with these fields. */
    static byte[] sha256(String streamId, long sequence, String hash, Instant timestamp) {
        String json =
                CanonicalJson.write(body(streamId, sequence, hash, timestamp).build());
        return CanonicalJson.sha256(json.getBytes(StandardCharsets.UTF_8));
    }

    /** The SHA-256 of the signed text of a checkpoint. */
    static byte[] sha256(Checkpoint checkpoint) {
        return sha256(checkpoint.streamId(), checkpoint.sequence(), checkpoint.hash(), checkpoint.timestamp());
    }

    private static JsonObject.Builder body(String streamId, long sequence, String hash, Instant timestamp) {
        return JsonObject.builder()
                .put("type", TYPE)
                .put("streamId", streamId)
                .put("sequence", JsonNumber.of(sequence))
                .put("hash", hash)
                .put("timestamp", ReceiptBody.timestamp(timestamp));
    }
}
