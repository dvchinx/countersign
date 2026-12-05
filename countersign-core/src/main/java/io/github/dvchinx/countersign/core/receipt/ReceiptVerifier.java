package io.github.dvchinx.countersign.core.receipt;

import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.receipt.VerificationResult.Invalid;
import io.github.dvchinx.countersign.core.receipt.VerificationResult.Problem;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.EdECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Checks that a stored stream of receipts is complete and unchanged.
 *
 * <p>For each receipt, in order, it checks that:
 *
 * <ol>
 *   <li>it belongs to the same stream as the first one;
 *   <li>its sequence follows the previous one, starting at 1;
 *   <li>its previous hash is the previous receipt's hash, or {@link Receipt#GENESIS_HASH} for the first;
 *   <li>its hash matches its content;
 *   <li>its signature is valid for that hash and the given Ed25519 public key.
 * </ol>
 *
 * <p>Together these detect any edited, deleted, inserted or reordered receipt. Deleting receipts from the end of a
 * stream, or a whole stream, leaves something that still passes these checks; {@link #verify(String, List, List)}
 * detects that too, against checkpoints kept somewhere the audit store's writers cannot change (ADR 0017).
 *
 * <p>Thread-safe.
 */
public final class ReceiptVerifier {

    private static final String ALGORITHM = "Ed25519";
    private static final HexFormat HEX = HexFormat.of();

    private final PublicKey publicKey;

    /**
     * Creates a verifier.
     *
     * @param publicKey the Ed25519 public key matching the signing key
     * @throws ReceiptException if the key is not an Ed25519 key
     */
    public ReceiptVerifier(PublicKey publicKey) {
        Objects.requireNonNull(publicKey, "publicKey");
        if (!(publicKey instanceof EdECPublicKey edKey)
                || !ALGORITHM.equals(edKey.getParams().getName())) {
            throw new ReceiptException("Receipt verification key must be an Ed25519 public key");
        }
        this.publicKey = publicKey;
    }

    /**
     * Creates a verifier from a Base64-encoded X.509 (SubjectPublicKeyInfo) public key.
     *
     * @param base64X509 the public key, X.509 DER encoded as Base64
     * @return the verifier
     * @throws ReceiptException if the text is not a valid Ed25519 public key
     */
    public static ReceiptVerifier fromX509Base64(String base64X509) {
        Objects.requireNonNull(base64X509, "base64X509");
        try {
            byte[] der = Base64.getDecoder().decode(base64X509.strip());
            return new ReceiptVerifier(KeyFactory.getInstance(ALGORITHM).generatePublic(new X509EncodedKeySpec(der)));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw new ReceiptException("Receipt verification key is not a valid Base64 X.509 Ed25519 public key", e);
        }
    }

    /**
     * Verifies one whole stream, from its first receipt, in sequence order.
     *
     * <p>Checks only the chain: a stream whose last receipts were deleted still passes. Use
     * {@link #verify(String, List, List)} with the stream's checkpoints to detect that.
     *
     * @param stream the receipts of one stream, in the order they were created
     * @return {@link VerificationResult.Valid}, or the first receipt that does not check out
     */
    public VerificationResult verify(List<Receipt> stream) {
        Objects.requireNonNull(stream, "stream");
        if (stream.isEmpty()) {
            return new VerificationResult.Valid(0);
        }
        return verify(stream.getFirst().streamId(), stream, List.of());
    }

    /**
     * Verifies one whole stream against the checkpoints published for it (ADR 0017).
     *
     * <p>Besides the chain, checks that each checkpoint of {@code streamId} is signed with this verifier's key, that
     * the stream reaches its sequence, and that the receipt there has the hash it recorded. Checkpoints of other
     * streams are ignored, so an auditor can pass every checkpoint read from the witness.
     *
     * <p>Verify every stream id found in the checkpoints, not only those in the audit store: a stream deleted from
     * the store is then an empty list here, and fails as {@link Problem#TRUNCATED}.
     *
     * @param streamId the stream being verified; a receipt of another stream is {@link Problem#STREAM_MISMATCH}
     * @param stream the receipts of that stream, in sequence order; may be empty
     * @param checkpoints checkpoints published for this stream, and possibly others, in any order
     * @return {@link VerificationResult.Valid}, or the first problem in sequence order
     */
    public VerificationResult verify(String streamId, List<Receipt> stream, List<Checkpoint> checkpoints) {
        Objects.requireNonNull(streamId, "streamId");
        Objects.requireNonNull(stream, "stream");
        Objects.requireNonNull(checkpoints, "checkpoints");
        List<Checkpoint> pinned = checkpoints.stream()
                .filter(checkpoint -> checkpoint.streamId().equals(streamId))
                .sorted(Comparator.comparingLong(Checkpoint::sequence))
                .toList();
        int next = 0;
        // A checkpoint at sequence 0 only records that the stream exists; its hash is the genesis hash by
        // construction, so only its signature is left to check.
        while (next < pinned.size() && pinned.get(next).sequence() == 0) {
            if (!checkpointSigned(pinned.get(next))) {
                return new Invalid(0, 0, Problem.BAD_CHECKPOINT_SIGNATURE);
            }
            next++;
        }
        String expectedPrevious = Receipt.GENESIS_HASH;
        for (int i = 0; i < stream.size(); i++) {
            Receipt receipt = stream.get(i);
            Problem problem = check(receipt, streamId, i + 1L, expectedPrevious);
            if (problem != null) {
                return new Invalid(i, receipt.sequence(), problem);
            }
            while (next < pinned.size() && pinned.get(next).sequence() == receipt.sequence()) {
                Checkpoint checkpoint = pinned.get(next++);
                if (!checkpointSigned(checkpoint)) {
                    return new Invalid(i, checkpoint.sequence(), Problem.BAD_CHECKPOINT_SIGNATURE);
                }
                if (!checkpoint.hash().equals(receipt.hash())) {
                    return new Invalid(i, checkpoint.sequence(), Problem.CHECKPOINT_MISMATCH);
                }
            }
            expectedPrevious = receipt.hash();
        }
        if (next < pinned.size()) {
            Checkpoint beyond = pinned.get(next);
            Problem problem = checkpointSigned(beyond) ? Problem.TRUNCATED : Problem.BAD_CHECKPOINT_SIGNATURE;
            return new Invalid(stream.size(), beyond.sequence(), problem);
        }
        return new VerificationResult.Valid(stream.size());
    }

    private @Nullable Problem check(Receipt receipt, String streamId, long expectedSequence, String expectedPrevious) {
        if (!receipt.streamId().equals(streamId)) {
            return Problem.STREAM_MISMATCH;
        }
        if (receipt.sequence() != expectedSequence) {
            return Problem.SEQUENCE_GAP;
        }
        if (!receipt.previousHash().equals(expectedPrevious)) {
            return Problem.CHAIN_BROKEN;
        }
        byte[] hash = ReceiptBody.of(receipt).sha256();
        // Compare the exact text: parsing would accept uppercase hex, so a changed stored hash could go unnoticed.
        if (!HEX.formatHex(hash).equals(receipt.hash())) {
            return Problem.HASH_MISMATCH;
        }
        if (!signatureMatches(hash, receipt.signature())) {
            return Problem.BAD_SIGNATURE;
        }
        return null;
    }

    private boolean checkpointSigned(Checkpoint checkpoint) {
        return signatureMatches(CheckpointJson.sha256(checkpoint), checkpoint.signature());
    }

    private boolean signatureMatches(byte[] hash, String signatureBase64) {
        try {
            Signature signature = Signature.getInstance(ALGORITHM);
            signature.initVerify(publicKey);
            signature.update(hash);
            return signature.verify(Base64.getDecoder().decode(signatureBase64));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            return false;
        }
    }
}
