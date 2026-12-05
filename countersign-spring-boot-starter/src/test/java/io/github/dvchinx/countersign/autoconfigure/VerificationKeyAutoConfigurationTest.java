package io.github.dvchinx.countersign.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dvchinx.countersign.core.receipt.Ed25519ReceiptSigner;
import io.github.dvchinx.countersign.core.receipt.ReceiptChain;
import io.github.dvchinx.countersign.core.receipt.ReceiptException;
import io.github.dvchinx.countersign.core.receipt.ReceiptVerifier;
import io.github.dvchinx.countersign.core.spi.ReceiptSigner;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** {@code countersign.receipts.verification-key} and key fingerprints (ADR 0018). */
@ExtendWith(OutputCaptureExtension.class)
class VerificationKeyAutoConfigurationTest {

    private static final KeyPair KEYS = generateKeys();
    private static final KeyPair OTHER_KEYS = generateKeys();

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CountersignAutoConfiguration.class))
            .withPropertyValues("countersign.receipts.checkpoints.enabled=false");

    private static String privateKey(KeyPair keys) {
        return Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded());
    }

    private static String publicKey(KeyPair keys) {
        return Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
    }

    @Test
    void startsWithAVerificationKeyThatMatchesAndLogsItsFingerprint(CapturedOutput output) {
        runner.withPropertyValues(
                        "countersign.receipts.signing-key=" + privateKey(KEYS),
                        "countersign.receipts.verification-key=" + publicKey(KEYS))
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ReceiptChain.class);
                    assertThat(output)
                            .contains("Countersign receipts are signed with the key whose fingerprint is "
                                    + ReceiptVerifier.fingerprint(KEYS.getPublic()));
                });
    }

    @Test
    void refusesToStartWhenTheVerificationKeyBelongsToAnotherKey() {
        runner.withPropertyValues(
                        "countersign.receipts.signing-key=" + privateKey(KEYS),
                        "countersign.receipts.verification-key=" + publicKey(OTHER_KEYS))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(ReceiptException.class)
                            .hasMessageContaining("countersign.receipts.verification-key does not match");
                });
    }

    @Test
    void refusesToStartWhenTheVerificationKeyIsNotAKey() {
        runner.withPropertyValues(
                        "countersign.receipts.signing-key=" + privateKey(KEYS),
                        "countersign.receipts.verification-key=not-a-key")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining(
                                    "countersign.receipts.verification-key is not a valid Ed25519 public key");
                });
    }

    @Test
    void checksASignerBeanOfTheApplicationsOwnToo() {
        Ed25519ReceiptSigner kms = new Ed25519ReceiptSigner(OTHER_KEYS.getPrivate());

        runner.withBean(ReceiptSigner.class, () -> kms::sign)
                .withPropertyValues("countersign.receipts.verification-key=" + publicKey(OTHER_KEYS))
                .run(context -> assertThat(context).hasNotFailed());
        runner.withBean(ReceiptSigner.class, () -> kms::sign)
                .withPropertyValues("countersign.receipts.verification-key=" + publicKey(KEYS))
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void refusesToStartWhenTheSignerFailsTheCheck() {
        runner.withBean(ReceiptSigner.class, () -> hash -> {
                    throw new IllegalStateException("KMS unreachable");
                })
                .withPropertyValues("countersign.receipts.verification-key=" + publicKey(KEYS))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining(
                                    "verification-key could not be checked: the receipt signer failed");
                });
    }

    @Test
    void logsTheFingerprintOfAKeyGeneratedAtStartup(CapturedOutput output) {
        runner.run(context -> assertThat(output)
                .containsPattern("verification key for this run \\(X\\.509, Base64, fingerprint [0-9a-f]{16}\\)"));
    }

    private static KeyPair generateKeys() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
