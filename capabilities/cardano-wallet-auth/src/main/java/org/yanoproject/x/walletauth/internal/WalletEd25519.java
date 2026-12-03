package org.yanoproject.x.walletauth.internal;

import com.bloxbean.cardano.client.crypto.api.SigningProvider;
import com.bloxbean.cardano.client.crypto.api.impl.BouncyCastleEd25519Verifier;
import com.bloxbean.cardano.client.crypto.api.impl.EdDSASigningProvider;

import java.util.Arrays;
import java.util.Map;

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
 * replaceable global {@code CryptoConfiguration} verifier. Under CCL's default configuration
 * (which the earlier code read, and no production code here changes) this is the acceptance of the
 * earlier dual profile, which also required the JDK's SunEC verifier to accept: SunEC's checks (S below
 * L, canonical {@code y} for {@code A} and {@code R}, no {@code x = 0} with the sign bit set, and
 * the cofactorless equation) are each implied by the rule above, so the second pass never
 * rejected a signature this rule accepts. The differential test in this module's tests checks
 * the two against each other. Every node runs the same rule, so verification is deterministic.
 */
public final class WalletEd25519 {
    private static final SigningProvider ED25519 = new EdDSASigningProvider(new BouncyCastleEd25519Verifier());
    /** Outcomes of this rule computed ahead of the ordered checks, visible to {@link #verify} on the bound thread. */
    private static final ScopedValue<Map<Check, Boolean>> AHEAD = ScopedValue.newInstance();

    /**
     * One signature check, compared by the contents of its three byte arrays. Its order (lexicographic over the
     * signature, then the message, then the key) is consistent with {@code equals}, so a hash map holding checks
     * whose hashes collide stays logarithmic per lookup.
     */
    public record Check(byte[] signature, byte[] message, byte[] publicKey) implements Comparable<Check> {
        @Override
        public int compareTo(Check other) {
            int bySignature = Arrays.compare(signature, other.signature);
            if (bySignature != 0) return bySignature;
            int byMessage = Arrays.compare(message, other.message);
            return byMessage != 0 ? byMessage : Arrays.compare(publicKey, other.publicKey);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Check check && Arrays.equals(signature, check.signature)
                    && Arrays.equals(message, check.message) && Arrays.equals(publicKey, check.publicKey);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * Arrays.hashCode(signature) + Arrays.hashCode(message)) + Arrays.hashCode(publicKey);
        }
    }

    private WalletEd25519() {
    }

    /**
     * Whether the rule accepts the signature. Inside {@link #withOutcomes} an outcome computed ahead for exactly these
     * bytes is returned instead of computing it again; it is the same outcome, because the rule is a pure function of
     * the bytes.
     */
    public static boolean verify(byte[] signature, byte[] message, byte[] publicKey) {
        if (signature == null || signature.length != 64 || message == null
                || publicKey == null || publicKey.length != 32) {
            return false;
        }
        if (AHEAD.isBound()) {
            Boolean ahead = AHEAD.get().get(new Check(signature, message, publicKey));
            if (ahead != null) return ahead;
        }
        return verifyNow(signature, message, publicKey);
    }

    /**
     * Runs {@code action} on this thread with {@code outcomes} (each a verdict {@link #verifyOrThrow} returned for its
     * check) visible to {@link #verify}. The map must not change while {@code action} runs.
     */
    public static void withOutcomes(Map<Check, Boolean> outcomes, Runnable action) {
        ScopedValue.where(AHEAD, outcomes).run(action);
    }

    /** {@link #verify}, never answered from outcomes computed ahead. */
    public static boolean verifyNow(byte[] signature, byte[] message, byte[] publicKey) {
        try {
            return verifyOrThrow(signature, message, publicKey);
        } catch (Exception | LinkageError failure) {
            return false;
        }
    }

    /**
     * {@link #verifyNow}, except that an exception from the verifier propagates instead of counting as a rejection.
     * Only a verdict this returns may be reused by {@link #withOutcomes}: an exception is no verdict on the bytes.
     */
    public static boolean verifyOrThrow(byte[] signature, byte[] message, byte[] publicKey) {
        if (signature == null || signature.length != 64 || message == null
                || publicKey == null || publicKey.length != 32) {
            return false;
        }
        return ED25519.verify(signature.clone(), message.clone(), publicKey.clone());
    }

    public static byte[] sign(byte[] message, byte[] privateSeed) {
        if (message == null || privateSeed == null || privateSeed.length != 32) {
            throw new IllegalArgumentException("a 32-byte seed and a message are required");
        }
        return ED25519.sign(message.clone(), privateSeed.clone());
    }
}
