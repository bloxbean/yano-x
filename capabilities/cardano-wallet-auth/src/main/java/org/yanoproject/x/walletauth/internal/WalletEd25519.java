package org.yanoproject.x.walletauth.internal;

import com.bloxbean.cardano.client.crypto.api.SigningProvider;
import com.bloxbean.cardano.client.crypto.api.impl.BouncyCastleEd25519Verifier;
import com.bloxbean.cardano.client.crypto.api.impl.EdDSASigningProvider;

/**
 * The pinned Ed25519 acceptance rule for wallet and session signatures (ADR-059 D13 §1), the same
 * rule as {@code RoleWorkflowEd25519}. A signature is accepted exactly when, with a 64-byte
 * signature {@code R || S} and a 32-byte key {@code A}:
 * <ul>
 *   <li>{@code S < L};</li>
 *   <li>neither {@code R} nor {@code A} is one of libsodium's small-order encodings;</li>
 *   <li>{@code A} is the canonical encoding ({@code y < p}) of a curve point;</li>
 *   <li>the encoding of {@code SB - kA}, with {@code k = SHA-512(R || A || M) mod L}, equals
 *       {@code R} byte for byte (the cofactorless equation, so {@code R} is canonical too).</li>
 * </ul>
 * CCL's {@link BouncyCastleEd25519Verifier} decides it, pinned rather than read from the
 * replaceable global {@code CryptoConfiguration} verifier. This is the acceptance of the earlier
 * dual profile, which also required the JDK's SunEC verifier to accept: SunEC's checks (S below
 * L, canonical {@code y} for {@code A} and {@code R}, no {@code x = 0} with the sign bit set, and
 * the cofactorless equation) are each implied by the rule above, so the second pass never
 * rejected a signature this rule accepts. The differential test in this module's tests checks
 * the two against each other. Every node runs the same rule, so verification is deterministic.
 */
public final class WalletEd25519 {
    private static final SigningProvider ED25519 = new EdDSASigningProvider(new BouncyCastleEd25519Verifier());

    private WalletEd25519() {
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

    public static byte[] sign(byte[] message, byte[] privateSeed) {
        if (message == null || privateSeed == null || privateSeed.length != 32) {
            throw new IllegalArgumentException("a 32-byte seed and a message are required");
        }
        return ED25519.sign(message.clone(), privateSeed.clone());
    }
}
