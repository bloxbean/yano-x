package org.yanoproject.x.roles.contracts.internal;

import com.bloxbean.cardano.client.crypto.api.SigningProvider;
import com.bloxbean.cardano.client.crypto.api.impl.BouncyCastleEd25519Verifier;
import com.bloxbean.cardano.client.crypto.api.impl.EdDSASigningProvider;
import org.yanoproject.x.roles.contracts.RoleWorkflowException;
import org.yanoproject.x.roles.contracts.RoleWorkflowResultCode;

/**
 * Pinned, strict and total Ed25519 profile for the frozen role-workflow v1 contract, the same rule
 * as {@code WalletEd25519} (ADR-059 D13 §1): {@code S < L}; neither {@code R} nor {@code A} one of
 * libsodium's small-order encodings; {@code A} the canonical encoding of a curve point; and the
 * encoding of {@code SB - kA} equal to {@code R} byte for byte (cofactorless). CCL's
 * {@link BouncyCastleEd25519Verifier} decides it, pinned rather than read from the replaceable
 * global {@code CryptoConfiguration} verifier. Under CCL's default configuration it accepts
 * exactly what the earlier dual profile (the JDK's SunEC verifier and CCL's global verifier both
 * accepting) accepted; the differential test in this module's tests checks the two against each
 * other.
 */
public final class RoleWorkflowEd25519 {
    private static final SigningProvider ED25519 = new EdDSASigningProvider(new BouncyCastleEd25519Verifier());

    private RoleWorkflowEd25519() {
    }

    public static byte[] sign(byte[] message, byte[] privateSeed) {
        if (message == null || privateSeed == null || privateSeed.length != 32) {
            throw new RoleWorkflowException(RoleWorkflowResultCode.INVALID_SIGNATURE);
        }
        try {
            return ED25519.sign(message.clone(), privateSeed.clone());
        } catch (RuntimeException failure) {
            throw new RoleWorkflowException(RoleWorkflowResultCode.INVALID_SIGNATURE);
        }
    }

    public static boolean verify(byte[] signature, byte[] message, byte[] publicKey) {
        if (signature == null || signature.length != 64 || message == null
                || publicKey == null || publicKey.length != 32) {
            return false;
        }
        try {
            return ED25519.verify(signature.clone(), message.clone(), publicKey.clone());
        } catch (Exception | LinkageError failure) {
            return false;
        }
    }
}
