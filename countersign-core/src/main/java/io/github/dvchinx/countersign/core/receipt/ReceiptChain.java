package io.github.dvchinx.countersign.core.receipt;

import io.github.dvchinx.countersign.core.model.ApprovalOutcome;
import io.github.dvchinx.countersign.core.model.Checkpoint;
import io.github.dvchinx.countersign.core.model.Decision;
import io.github.dvchinx.countersign.core.model.EvaluationResult;
import io.github.dvchinx.countersign.core.model.ObservedDecision;
import io.github.dvchinx.countersign.core.model.Receipt;
import io.github.dvchinx.countersign.core.model.ToolInvocation;
import io.github.dvchinx.countersign.core.spi.ReceiptSigner;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;

/**
 * Creates the receipts of one stream, each linked to the one before it and signed.
 *
 * <p>A stream is one unbroken chain, verified on its own. An application typically keeps one chain per running
 * instance, with a stream id that is unique to that instance, or resumes the chain of its last stored receipt with
 * {@link #resume}.
 *
 * <p>Appending is serialized with a lock, because each receipt needs the hash of the previous one. The lock covers
 * only hashing and signing; the arguments are hashed before it is taken. If hashing or signing fails, {@link #append} throws a
 * {@link ReceiptException} and the chain does not advance, so the next receipt still links to the last good one.
 *
 * <p>Thread-safe. Uses a {@link ReentrantLock} rather than {@code synchronized} so that virtual threads waiting
 * on it are not pinned.
 */
public final class ReceiptChain {

    private static final HexFormat HEX = HexFormat.of();

    private final String streamId;
    private final ReceiptSigner signer;
    private final ArgumentsHmac argumentsHmac;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();

    private long lastSequence;
    private String lastHash;

    private ReceiptChain(
            String streamId,
            ReceiptSigner signer,
            ArgumentsHmac argumentsHmac,
            Clock clock,
            long lastSequence,
            String lastHash) {
        this.streamId = streamId;
        this.signer = Objects.requireNonNull(signer, "signer");
        this.argumentsHmac = Objects.requireNonNull(argumentsHmac, "argumentsHmac");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.lastSequence = lastSequence;
        this.lastHash = lastHash;
    }

    /**
     * Starts a new stream. Its first receipt has sequence 1 and links to {@link Receipt#GENESIS_HASH}.
     *
     * @param streamId an id no other stream uses, for example a UUID per application instance
     * @param signer signs each receipt's hash
     * @param argumentsHmac computes the keyed hash of the arguments stored in each receipt
     * @param clock the source of receipt timestamps
     * @return the chain
     * @throws IllegalArgumentException if {@code streamId} is blank
     */
    public static ReceiptChain start(String streamId, ReceiptSigner signer, ArgumentsHmac argumentsHmac, Clock clock) {
        Objects.requireNonNull(streamId, "streamId");
        if (streamId.isBlank()) {
            throw new IllegalArgumentException("streamId must not be blank");
        }
        return new ReceiptChain(streamId, signer, argumentsHmac, clock, 0, Receipt.GENESIS_HASH);
    }

    /**
     * Continues an existing stream after its last stored receipt, for example after a restart.
     *
     * <p>The caller is responsible for passing the real last receipt of the stream. Verify the stored stream first
     * if it may have been changed; otherwise the new receipts extend a chain that was already broken.
     *
     * @param last the last receipt of the stream
     * @param signer signs each receipt's hash
     * @param argumentsHmac computes the keyed hash of the arguments; use the same key as the stream's earlier
     *     receipts, or argument hashes in one stream stop being comparable
     * @param clock the source of receipt timestamps
     * @return the chain
     */
    public static ReceiptChain resume(Receipt last, ReceiptSigner signer, ArgumentsHmac argumentsHmac, Clock clock) {
        Objects.requireNonNull(last, "last");
        return new ReceiptChain(last.streamId(), signer, argumentsHmac, clock, last.sequence(), last.hash());
    }

    /**
     * Creates, signs and links the receipt for one evaluated invocation.
     *
     * @param invocation the invocation that was evaluated
     * @param result what the policy engine decided
     * @return the signed receipt
     * @throws ReceiptException if hashing or signing fails; the chain does not advance and the call must be denied
     */
    public Receipt append(ToolInvocation invocation, EvaluationResult result) {
        return append(invocation, result, null, null);
    }

    /**
     * Creates, signs and links the receipt for an invocation that went through approval.
     *
     * @param invocation the invocation that was evaluated
     * @param result what the policy engine decided
     * @param approval what happened to the approval; only for a {@link Decision.RequireApproval} decision
     * @param approver who approved or rejected the call; only when somebody answered
     * @return the signed receipt
     * @throws IllegalArgumentException if the approval fields do not fit the decision
     * @throws ReceiptException if hashing or signing fails; the chain does not advance and the call must be denied
     */
    public Receipt append(
            ToolInvocation invocation,
            EvaluationResult result,
            @Nullable ApprovalOutcome approval,
            @Nullable String approver) {
        return append(invocation, result, approval, approver, List.of());
    }

    /**
     * Creates, signs and links the receipt for an invocation, with the redaction rules that apply to it.
     *
     * @param invocation the invocation that was evaluated
     * @param result what the policy engine decided
     * @param approval what happened to the approval; only for a {@link Decision.RequireApproval} decision
     * @param approver who approved or rejected the call; only when somebody answered
     * @param redactions the ids of the redaction rules that apply, in the order they are applied; only for a call
     *     that runs (allowed, or approved)
     * @return the signed receipt
     * @throws IllegalArgumentException if the approval fields do not fit the decision, or redactions are given for a
     *     call that does not run
     * @throws ReceiptException if hashing or signing fails; the chain does not advance and the call must be denied
     */
    public Receipt append(
            ToolInvocation invocation,
            EvaluationResult result,
            @Nullable ApprovalOutcome approval,
            @Nullable String approver,
            List<String> redactions) {
        return append(invocation, result, approval, approver, redactions, null);
    }

    /**
     * Creates, signs and links the receipt for an invocation, with what enforcing every policy would have decided.
     *
     * @param invocation the invocation that was evaluated
     * @param result what the policy engine enforced
     * @param approval what happened to the approval; only for a {@link Decision.RequireApproval} decision
     * @param approver who approved or rejected the call; only when somebody answered
     * @param redactions the ids of the redaction rules that apply, in the order they are applied; only for a call
     *     that runs (allowed, or approved)
     * @param observed what enforcing every policy would have decided, or {@code null} when it is the same as
     *     {@code result} (ADR 0016)
     * @return the signed receipt
     * @throws IllegalArgumentException if the approval fields do not fit the decision, redactions are given for a
     *     call that does not run, or {@code observed} is the same as {@code result}
     * @throws ReceiptException if hashing or signing fails; the chain does not advance and the call must be denied
     */
    public Receipt append(
            ToolInvocation invocation,
            EvaluationResult result,
            @Nullable ApprovalOutcome approval,
            @Nullable String approver,
            List<String> redactions,
            @Nullable ObservedDecision observed) {
        Objects.requireNonNull(invocation, "invocation");
        Objects.requireNonNull(result, "result");
        List<String> applied = List.copyOf(redactions);
        boolean runs = result.decision() instanceof Decision.Allow || approval == ApprovalOutcome.APPROVED;
        if (!applied.isEmpty() && !runs) {
            throw new IllegalArgumentException("redactions are recorded only for a call that runs");
        }
        if (approval != null && !(result.decision() instanceof Decision.RequireApproval)) {
            throw new IllegalArgumentException("approval is only recorded for a require-approval decision");
        }
        boolean answered = approval == ApprovalOutcome.APPROVED || approval == ApprovalOutcome.REJECTED;
        if (answered != (approver != null)) {
            throw new IllegalArgumentException("approver is recorded exactly when somebody approved or rejected");
        }
        if (observed != null && observed.equals(ObservedDecision.of(result))) {
            throw new IllegalArgumentException("observed is recorded only when it differs from the enforced result");
        }
        String argsHmac = argumentsHmac.hex(invocation.arguments());
        List<String> matchedPolicies = result.policyId() == null ? List.of() : List.of(result.policyId());

        lock.lock();
        try {
            ReceiptBody body = new ReceiptBody(
                    streamId,
                    lastSequence + 1,
                    invocation.id(),
                    invocation.toolName(),
                    argsHmac,
                    result.decision().type(),
                    reasonOf(result.decision()),
                    result.basis(),
                    matchedPolicies,
                    applied,
                    observed,
                    approval,
                    approver,
                    invocation.principal(),
                    invocation.conversationId(),
                    // Millisecond precision survives a round trip through any database, so stored receipts still
                    // verify.
                    clock.instant().truncatedTo(ChronoUnit.MILLIS),
                    lastHash);
            byte[] hash = body.sha256();
            String signature = Base64.getEncoder().encodeToString(sign(hash));
            Receipt receipt = body.seal(HEX.formatHex(hash), signature);
            lastSequence = receipt.sequence();
            lastHash = receipt.hash();
            return receipt;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Takes a signed checkpoint of the stream's head: its last sequence and that receipt's hash, or sequence
     * {@code 0} and {@link Receipt#GENESIS_HASH} before the first receipt (ADR 0017).
     *
     * <p>The head is read under the chain's lock, and signed after it is released, so a slow signer (a remote KMS)
     * never holds up a tool call. Receipts appended meanwhile are covered by the next checkpoint.
     *
     * @return the signed checkpoint
     * @throws ReceiptException if signing fails
     */
    public Checkpoint checkpoint() {
        long sequence;
        String hash;
        lock.lock();
        try {
            sequence = lastSequence;
            hash = lastHash;
        } finally {
            lock.unlock();
        }
        Instant timestamp = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        byte[] signed = CheckpointJson.sha256(streamId, sequence, hash, timestamp);
        String signature = Base64.getEncoder().encodeToString(sign(signed));
        return new Checkpoint(streamId, sequence, hash, timestamp, signature);
    }

    /**
     * Returns the sequence of the stream's last receipt, so that a caller can tell whether the head has moved
     * without signing a checkpoint.
     *
     * @return the last sequence, or {@code 0} before the first receipt
     */
    public long sequence() {
        lock.lock();
        try {
            return lastSequence;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the id of this chain's stream.
     *
     * @return the stream id
     */
    public String streamId() {
        return streamId;
    }

    private byte[] sign(byte[] hash) {
        byte[] signature;
        try {
            signature = signer.sign(hash.clone());
        } catch (RuntimeException e) {
            throw new ReceiptException("Signing failed", e);
        }
        if (signature == null || signature.length == 0) {
            throw new ReceiptException("The signer returned no signature");
        }
        return signature;
    }

    private static @Nullable String reasonOf(Decision decision) {
        return switch (decision) {
            case Decision.Allow allow -> null;
            case Decision.Deny deny -> deny.reason();
            case Decision.RequireApproval approval -> approval.reason();
        };
    }
}
