package io.github.dvchinx.countersign.core.receipt;

import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.ARGS_HMAC;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.CLOCK;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.KEYS;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.OTHER_KEYS;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.needsApproval;
import static io.github.dvchinx.countersign.core.receipt.ReceiptFixtures.transfer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.receipt.VerificationResult.Invalid;
import io.github.dvchinx.countersign.core.receipt.VerificationResult.Problem;
import io.github.dvchinx.countersign.core.receipt.VerificationResult.Valid;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Verifying an audit store signed by more than one key (ADR 0018). */
class KeyRotationTest {

    private static final KeyPair THIRD_KEYS = ReceiptFixtures.generateKeys();

    private static ReceiptChain chain(String streamId, KeyPair keys) {
        return ReceiptChain.start(streamId, new Ed25519ReceiptSigner(keys.getPrivate()), ARGS_HMAC, CLOCK);
    }

    private static List<Receipt> append(ReceiptChain chain, int count) {
        List<Receipt> receipts = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            receipts.add(chain.append(transfer("inv-" + i, i), needsApproval()));
        }
        return receipts;
    }

    @Test
    void verifiesStreamsSignedWithDifferentKeysWithOneVerifier() {
        List<Receipt> before = append(chain("before-rotation", KEYS), 2);
        List<Receipt> after = append(chain("after-rotation", OTHER_KEYS), 2);
        ReceiptVerifier verifier = new ReceiptVerifier(List.of(KEYS.getPublic(), OTHER_KEYS.getPublic()));

        assertThat(verifier.verify(before)).isEqualTo(new Valid(2));
        assertThat(verifier.verify(after)).isEqualTo(new Valid(2));
    }

    @Test
    void acceptsAStreamWhoseSignerChangesKeyMidway() {
        // A KMS-backed signer can rotate while the application runs.
        AtomicReference<KeyPair> current = new AtomicReference<>(KEYS);
        ReceiptChain chain = ReceiptChain.start(
                "stream-1", hash -> new Ed25519ReceiptSigner(current.get().getPrivate()).sign(hash), ARGS_HMAC, CLOCK);
        List<Receipt> receipts = new ArrayList<>(append(chain, 2));
        current.set(OTHER_KEYS);
        receipts.add(chain.append(transfer("inv-3", 3), needsApproval()));
        Checkpoint checkpoint = chain.checkpoint();
        current.set(KEYS);
        receipts.add(chain.append(transfer("inv-4", 4), needsApproval()));

        ReceiptVerifier both = new ReceiptVerifier(List.of(KEYS.getPublic(), OTHER_KEYS.getPublic()));
        assertThat(both.verify("stream-1", receipts, List.of(checkpoint))).isEqualTo(new Valid(4));
        assertThat(new ReceiptVerifier(KEYS.getPublic()).verify(receipts))
                .isEqualTo(new Invalid(2, 3, Problem.BAD_SIGNATURE));
    }

    @Test
    void rejectsASignatureNoTrustedKeyMatches() {
        List<Receipt> receipts = append(chain("stream-1", THIRD_KEYS), 1);

        assertThat(new ReceiptVerifier(List.of(KEYS.getPublic(), OTHER_KEYS.getPublic())).verify(receipts))
                .isEqualTo(new Invalid(0, 1, Problem.BAD_SIGNATURE));
    }

    @Test
    void aLeakedKeyStillTrustedCannotRewriteReceiptsACheckpointPinned() {
        ReceiptChain original = chain("stream-1", KEYS);
        append(original, 3);
        Checkpoint pinned = original.checkpoint();
        // Whoever holds the leaked key rebuilds the stream with other amounts; every receipt is validly signed.
        ReceiptChain forger = chain("stream-1", KEYS);
        List<Receipt> forged = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            forged.add(forger.append(transfer("inv-" + i, 1_000_000L), needsApproval()));
        }
        ReceiptVerifier verifier = new ReceiptVerifier(List.of(OTHER_KEYS.getPublic(), KEYS.getPublic()));

        assertThat(verifier.verify(forged)).isEqualTo(new Valid(3));
        assertThat(verifier.verify("stream-1", forged, List.of(pinned)))
                .isEqualTo(new Invalid(2, 3, Problem.CHECKPOINT_MISMATCH));
    }

    @Test
    void readsSeveralKeysFromBase64() {
        List<Receipt> before = append(chain("before-rotation", KEYS), 1);
        List<Receipt> after = append(chain("after-rotation", OTHER_KEYS), 1);
        ReceiptVerifier verifier =
                ReceiptVerifier.fromX509Base64(base64(KEYS.getPublic()), base64(OTHER_KEYS.getPublic()));

        assertThat(verifier.verify(before).isValid()).isTrue();
        assertThat(verifier.verify(after).isValid()).isTrue();
        assertThat(ReceiptVerifier.publicKey(base64(KEYS.getPublic()))).isEqualTo(KEYS.getPublic());
    }

    @Test
    void refusesAnEmptyKeySetAndKeysThatAreNotEd25519() throws Exception {
        PublicKey rsa = KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic();

        assertThatThrownBy(() -> new ReceiptVerifier(List.of())).isInstanceOf(ReceiptException.class);
        assertThatThrownBy(() -> ReceiptVerifier.fromX509Base64(new String[0])).isInstanceOf(ReceiptException.class);
        assertThatThrownBy(() -> new ReceiptVerifier(List.of(KEYS.getPublic(), rsa)))
                .isInstanceOf(ReceiptException.class);
        assertThatThrownBy(() -> ReceiptVerifier.fromX509Base64(base64(KEYS.getPublic()), "not a key"))
                .isInstanceOf(ReceiptException.class);
    }

    @Test
    void namesAKeyByTheStartOfTheSha256OfItsX509Encoding() throws Exception {
        String fingerprint = ReceiptVerifier.fingerprint(KEYS.getPublic());
        byte[] sha256 =
                MessageDigest.getInstance("SHA-256").digest(KEYS.getPublic().getEncoded());

        assertThat(fingerprint)
                .hasSize(16)
                .isEqualTo(HexFormat.of().formatHex(sha256).substring(0, 16));
        assertThat(ReceiptVerifier.fingerprint(OTHER_KEYS.getPublic())).isNotEqualTo(fingerprint);
    }

    private static String base64(PublicKey key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }
}
