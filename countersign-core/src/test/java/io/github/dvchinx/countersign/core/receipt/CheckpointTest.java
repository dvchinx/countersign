package io.github.dvchinx.countersign.core.receipt;

import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.ARGS_HMAC;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.CLOCK;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.KEYS;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.needsApproval;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.newChain;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.transfer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dvchinx.countersign.core.internal.CanonicalJson;
import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.model.Receipt;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Taking checkpoints of a chain, and their format (ADR 0017). */
class CheckpointTest {

    @Test
    void recordsThatAStreamExistsBeforeItsFirstReceipt() {
        ReceiptChain chain = newChain();

        Checkpoint start = chain.checkpoint();

        assertThat(start.streamId()).isEqualTo("stream-1");
        assertThat(start.sequence()).isZero();
        assertThat(start.hash()).isEqualTo(Receipt.GENESIS_HASH);
        assertThat(start.timestamp()).isEqualTo(Instant.parse("2026-11-18T14:02:11.482Z"));
        assertThat(chain.sequence()).isZero();
    }

    @Test
    void pinsTheLastReceiptOfTheStream() {
        ReceiptChain chain = newChain();
        chain.append(transfer("inv-1", 1), needsApproval());
        Receipt last = chain.append(transfer("inv-2", 2), needsApproval());

        Checkpoint checkpoint = chain.checkpoint();

        assertThat(checkpoint.sequence()).isEqualTo(2);
        assertThat(checkpoint.hash()).isEqualTo(last.hash());
        assertThat(chain.sequence()).isEqualTo(2);
    }

    @Test
    void doesNotMoveTheChain() {
        ReceiptChain chain = newChain();
        Receipt first = chain.append(transfer("inv-1", 1), needsApproval());

        chain.checkpoint();
        Receipt second = chain.append(transfer("inv-2", 2), needsApproval());

        assertThat(second.sequence()).isEqualTo(2);
        assertThat(second.previousHash()).isEqualTo(first.hash());
    }

    @Test
    void throwsWhenSigningFailsAndLeavesTheChainUsable() {
        AtomicBoolean signerDown = new AtomicBoolean(false);
        Ed25519ReceiptSigner realSigner = new Ed25519ReceiptSigner(KEYS.getPrivate());
        ReceiptChain chain = ReceiptChain.start(
                "stream-1",
                hash -> {
                    if (signerDown.get()) {
                        throw new IllegalStateException("KMS unreachable");
                    }
                    return realSigner.sign(hash);
                },
                ARGS_HMAC,
                CLOCK);

        signerDown.set(true);
        assertThatThrownBy(chain::checkpoint)
                .isInstanceOf(ReceiptException.class)
                .hasCauseInstanceOf(IllegalStateException.class);

        signerDown.set(false);
        assertThat(chain.append(transfer("inv-1", 1), needsApproval()).sequence())
                .isEqualTo(1);
        assertThat(chain.checkpoint().sequence()).isEqualTo(1);
    }

    @Test
    void rejectsASignerThatReturnsNoSignature() {
        ReceiptChain chain = ReceiptChain.start("stream-1", hash -> new byte[0], ARGS_HMAC, CLOCK);

        assertThatThrownBy(chain::checkpoint).isInstanceOf(ReceiptException.class);
    }

    /** The signed text is part of the format: changing it would stop stored checkpoints from verifying. */
    @Test
    void signsTheCanonicalJsonOfItsFieldsWithAType() {
        Checkpoint checkpoint =
                new Checkpoint("stream-1", 42, "ab".repeat(32), Instant.parse("2026-12-04T10:15:00Z"), "c2ln");
        String signed = "{\"hash\":\"" + "ab".repeat(32) + "\",\"sequence\":42,\"streamId\":\"stream-1\","
                + "\"timestamp\":\"2026-12-04T10:15:00.000Z\",\"type\":\"checkpoint\"}";

        assertThat(CheckpointJson.sha256(checkpoint))
                .isEqualTo(CanonicalJson.sha256(signed.getBytes(StandardCharsets.UTF_8)));
        assertThat(CheckpointJson.write(checkpoint))
                .isEqualTo("{\"hash\":\"" + "ab".repeat(32) + "\",\"sequence\":42,\"signature\":\"c2ln\","
                        + "\"streamId\":\"stream-1\",\"timestamp\":\"2026-12-04T10:15:00.000Z\","
                        + "\"type\":\"checkpoint\"}");
    }

    @Test
    void rejectsANegativeSequenceAndAStartThatIsNotGenesis() {
        Instant now = Instant.parse("2026-12-04T10:15:00Z");

        assertThatThrownBy(() -> new Checkpoint("s", -1, Receipt.GENESIS_HASH, now, "c2ln"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Checkpoint("s", 0, "ab".repeat(32), now, "c2ln"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
