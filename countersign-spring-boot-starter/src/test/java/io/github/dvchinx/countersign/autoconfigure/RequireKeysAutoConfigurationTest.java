package io.github.dvchinx.countersign.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dvchinx.countersign.core.receipt.ArgumentsHmac;
import io.github.dvchinx.countersign.core.receipt.Ed25519ReceiptSigner;
import io.github.dvchinx.countersign.core.receipt.ReceiptChain;
import io.github.dvchinx.countersign.core.receipt.ReceiptException;
import io.github.dvchinx.countersign.core.spi.ReceiptSigner;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.diagnostics.FailureAnalysis;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** {@code countersign.receipts.require-keys} (ADR 0021). */
@ExtendWith(OutputCaptureExtension.class)
class RequireKeysAutoConfigurationTest {

    private static final KeyPair KEYS = generateKeys();
    private static final String SIGNING_KEY =
            Base64.getEncoder().encodeToString(KEYS.getPrivate().getEncoded());
    private static final String HMAC_KEY = Base64.getEncoder().encodeToString(new byte[32]);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CountersignAutoConfiguration.class))
            .withPropertyValues("countersign.receipts.checkpoints.enabled=false");

    @Test
    void generatesMissingKeysByDefaultAndPointsAtRequireKeys(CapturedOutput output) {
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ReceiptChain.class);
            assertThat(output)
                    .contains("countersign.receipts.signing-key is not set")
                    .contains("countersign.receipts.args-hmac-key is not set")
                    .contains("set countersign.receipts.require-keys=true so that a missing key stops startup");
        });
    }

    @Test
    void refusesToStartWithoutASigningKeyWhenKeysAreRequired() {
        runner.withPropertyValues(
                        "countersign.receipts.require-keys=true", "countersign.receipts.args-hmac-key=" + HMAC_KEY)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(ReceiptException.class)
                            .hasMessageStartingWith("countersign.receipts.require-keys is true")
                            .hasMessageContaining("countersign.receipts.signing-key is not set");
                });
    }

    @Test
    void refusesToStartWithoutAnArgsHmacKeyWhenKeysAreRequired() {
        runner.withPropertyValues(
                        "countersign.receipts.require-keys=true", "countersign.receipts.signing-key=" + SIGNING_KEY)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(ReceiptException.class)
                            .hasMessageStartingWith("countersign.receipts.require-keys is true")
                            .hasMessageContaining("countersign.receipts.args-hmac-key is not set");
                });
    }

    @Test
    void refusesToStartWhenARequiredKeyIsBlank() {
        runner.withPropertyValues(
                        "countersign.receipts.require-keys=true",
                        "countersign.receipts.signing-key=",
                        "countersign.receipts.args-hmac-key=" + HMAC_KEY)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void startsWhenKeysAreRequiredAndConfigured(CapturedOutput output) {
        runner.withPropertyValues(
                        "countersign.receipts.require-keys=true",
                        "countersign.receipts.signing-key=" + SIGNING_KEY,
                        "countersign.receipts.args-hmac-key=" + HMAC_KEY)
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ReceiptChain.class);
                    assertThat(output).doesNotContain("generated at startup");
                });
    }

    @Test
    void acceptsBeansOfTheApplicationsOwnInPlaceOfKeys() {
        Ed25519ReceiptSigner kms = new Ed25519ReceiptSigner(KEYS.getPrivate());

        runner.withBean(ReceiptSigner.class, () -> kms::sign)
                .withBean(ArgumentsHmac.class, () -> new ArgumentsHmac(new byte[32]))
                .withPropertyValues("countersign.receipts.require-keys=true")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(ReceiptChain.class));
    }

    @Test
    void explainsHowToProvideTheMissingKey() {
        FailureAnalysis analysis = new CountersignFailureAnalyzer()
                .analyze(new IllegalStateException(
                        "wrapper",
                        new ReceiptException("countersign.receipts.require-keys is true but"
                                + " countersign.receipts.signing-key is not set and there is no ReceiptSigner bean")));

        assertThat(analysis.getDescription()).contains("countersign.receipts.signing-key is not set");
        assertThat(analysis.getAction())
                .contains("openssl genpkey", "openssl rand", "countersign.receipts.require-keys=false");
    }

    private static KeyPair generateKeys() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
