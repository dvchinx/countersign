package io.github.dvchinx.countersign.autoconfigure;

import io.github.dvchinx.countersign.core.model.CountersignException;
import io.github.dvchinx.countersign.core.policy.InvalidPolicyException;
import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/**
 * Turns a Countersign configuration error at startup into a short report that says what to fix, instead of a long
 * bean-creation stack trace.
 */
class CountersignFailureAnalyzer extends AbstractFailureAnalyzer<CountersignException> {

    @Override
    protected FailureAnalysis analyze(Throwable rootFailure, CountersignException cause) {
        String message = cause.getMessage();
        if (cause instanceof InvalidPolicyException && message != null && message.startsWith("countersign.redact")) {
            return new FailureAnalysis(
                    "Countersign could not load its redaction rules: " + message,
                    "Fix the property named above. Each entry under countersign.redactors needs either 'pattern' (a"
                            + " valid regular expression that cannot match empty text) or 'fields'. Each rule under"
                            + " countersign.redactions needs a unique id, at least one tool pattern, a 'target' (args, result or both)"
                            + " and the names of known redactors; 'when' must be a valid SpEL expression.",
                    cause);
        }
        if (message != null && message.startsWith(ReceiptKeys.REQUIRE_KEYS)) {
            return new FailureAnalysis(
                    "Countersign could not start: " + message,
                    "Set the missing key, usually from a secret: countersign.receipts.signing-key is an Ed25519 private"
                            + " key (openssl genpkey -algorithm ed25519 -outform DER | base64 -w0) and"
                            + " countersign.receipts.args-hmac-key is 32+ random bytes (openssl rand -base64 32). A"
                            + " ReceiptSigner or ArgumentsHmac bean of your own also counts. For a local run, set "
                            + ReceiptKeys.REQUIRE_KEYS
                            + "=false to use keys generated at startup.",
                    cause);
        }
        if (message != null && message.startsWith("countersign.receipts.checkpoints")) {
            return new FailureAnalysis(
                    "Countersign could not start: " + message,
                    "Set countersign.receipts.checkpoints.interval to a positive duration, such as 1m, or turn"
                            + " checkpoints off with countersign.receipts.checkpoints.enabled=false.",
                    cause);
        }
        if (cause instanceof InvalidPolicyException && message != null && message.startsWith("@ToolPolicy")) {
            return new FailureAnalysis(
                    "Countersign could not bind a tool to its policy: " + message,
                    "Make the id in @ToolPolicy match a policy under countersign.policies or a Policy bean, and put"
                            + " @ToolPolicy only on @Tool methods. If a policy was renamed, update the annotation; to"
                            + " keep a policy but stop it from blocking, set its mode to monitor instead of removing"
                            + " it. A PolicyEngine bean of your own must be built from ToolPolicyBindings.apply.",
                    cause);
        }
        if (cause instanceof InvalidPolicyException) {
            return new FailureAnalysis(
                    "Countersign could not load its policies: " + cause.getMessage(),
                    "Fix the policy under countersign.policies. Each policy needs an id, at least one tool pattern"
                            + " (in 'tools', or from a @ToolPolicy on a tool method) and"
                            + " a decision (allow, deny or require-approval); 'when' must be a valid SpEL expression.",
                    cause);
        }
        return new FailureAnalysis(
                "Countersign could not start: " + cause.getMessage(),
                "Check the countersign.receipts.* keys: signing-key must be an Ed25519 private key (PKCS#8, Base64),"
                        + " verification-key, if set, its public key (X.509, Base64), and args-hmac-key at least 32"
                        + " random bytes (Base64).",
                cause);
    }
}
