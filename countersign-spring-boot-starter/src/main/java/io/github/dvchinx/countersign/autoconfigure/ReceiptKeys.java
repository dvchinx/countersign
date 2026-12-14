package io.github.dvchinx.countersign.autoconfigure;

import io.github.dvchinx.countersign.core.receipt.ArgumentsHmac;
import io.github.dvchinx.countersign.core.receipt.Ed25519ReceiptSigner;
import io.github.dvchinx.countersign.core.receipt.ReceiptException;
import io.github.dvchinx.countersign.core.receipt.ReceiptVerifier;
import io.github.dvchinx.countersign.core.spi.ReceiptSigner;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.Base64;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads the configured receipt keys, or generates throwaway ones so that an application with no key configured still
 * starts (the README quickstart has none). Generated keys are announced with a warning, because receipts signed with
 * them cannot be verified, and argument hashes cannot be matched, after a restart. With
 * {@code countersign.receipts.require-keys=true} a missing key stops the application instead (ADR 0021).
 */
final class ReceiptKeys {

    private static final Logger LOG = LoggerFactory.getLogger(ReceiptKeys.class);

    /** The property that turns a missing key into a startup failure (ADR 0021). */
    static final String REQUIRE_KEYS = "countersign.receipts.require-keys";

    private ReceiptKeys() {}

    static Ed25519ReceiptSigner signer(@Nullable String configuredKey, boolean requireKeys) {
        if (configuredKey != null && !configuredKey.isBlank()) {
            return Ed25519ReceiptSigner.fromPkcs8Base64(configuredKey);
        }
        if (requireKeys) {
            throw new ReceiptException(REQUIRE_KEYS + " is true but countersign.receipts.signing-key is not set and"
                    + " there is no ReceiptSigner bean: receipts would be signed with a key that dies with this"
                    + " process");
        }
        KeyPair keys = generateEd25519();
        LOG.warn("countersign.receipts.signing-key is not set: receipts are signed with a key generated at startup and"
                + " cannot be verified after a restart. Set it (Ed25519, PKCS#8, Base64) in production, and set "
                + REQUIRE_KEYS + "=true so that a missing key stops startup.");
        // A public key is not secret; logging it lets a developer verify receipts from this run.
        LOG.info(
                "Countersign receipt verification key for this run (X.509, Base64, fingerprint {}): {}",
                ReceiptVerifier.fingerprint(keys.getPublic()),
                Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()));
        return new Ed25519ReceiptSigner(keys.getPrivate());
    }

    /**
     * Checks that the configured verification key verifies what the signer signs, and logs its fingerprint (ADR
     * 0018). Works with any {@link ReceiptSigner}, a KMS-backed one included: it signs one random challenge.
     *
     * @throws ReceiptException if the key cannot be read, or does not match the signer
     */
    static void checkVerificationKey(ReceiptSigner signer, @Nullable String configuredKey) {
        if (configuredKey == null || configuredKey.isBlank()) {
            return;
        }
        PublicKey publicKey;
        try {
            publicKey = ReceiptVerifier.publicKey(configuredKey);
        } catch (ReceiptException e) {
            throw new ReceiptException(
                    "countersign.receipts.verification-key is not a valid Ed25519 public key (X.509, Base64)", e);
        }
        byte[] challenge = new byte[32];
        new SecureRandom().nextBytes(challenge);
        byte[] signed;
        try {
            signed = signer.sign(challenge.clone());
        } catch (RuntimeException e) {
            throw new ReceiptException(
                    "countersign.receipts.verification-key could not be checked: the receipt signer failed", e);
        }
        if (signed == null || !matches(publicKey, challenge, signed)) {
            throw new ReceiptException("countersign.receipts.verification-key does not match the key that signs"
                    + " receipts: no auditor holding it could verify them. Set it to the signing key's public key");
        }
        LOG.info(
                "Countersign receipts are signed with the key whose fingerprint is {}",
                ReceiptVerifier.fingerprint(publicKey));
    }

    private static boolean matches(PublicKey publicKey, byte[] challenge, byte[] signed) {
        try {
            Signature signature = Signature.getInstance("Ed25519");
            signature.initVerify(publicKey);
            signature.update(challenge);
            return signature.verify(signed);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    static ArgumentsHmac argumentsHmac(@Nullable String configuredKey, boolean requireKeys) {
        if (configuredKey != null && !configuredKey.isBlank()) {
            return ArgumentsHmac.fromBase64(configuredKey);
        }
        if (requireKeys) {
            throw new ReceiptException(REQUIRE_KEYS + " is true but countersign.receipts.args-hmac-key is not set and"
                    + " there is no ArgumentsHmac bean: argument hashes would use a key that dies with this process");
        }
        byte[] key = new byte[ArgumentsHmac.MIN_KEY_BYTES];
        new SecureRandom().nextBytes(key);
        LOG.warn("countersign.receipts.args-hmac-key is not set: argument hashes use a key generated at startup and"
                + " cannot be matched after a restart. Set it (32+ random bytes, Base64) in production, and set "
                + REQUIRE_KEYS + "=true so that a missing key stops startup.");
        return new ArgumentsHmac(key);
    }

    private static KeyPair generateEd25519() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new ReceiptException("This JVM cannot generate Ed25519 keys", e);
        }
    }
}
