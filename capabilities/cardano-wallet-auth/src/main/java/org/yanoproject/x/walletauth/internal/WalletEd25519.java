package org.yanoproject.x.walletauth.internal;

import com.bloxbean.cardano.client.crypto.api.SigningProvider;
import com.bloxbean.cardano.client.crypto.api.impl.BouncyCastleEd25519Verifier;
import com.bloxbean.cardano.client.crypto.api.impl.EdDSASigningProvider;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The pinned Ed25519 acceptance rule for wallet and session signatures (ADR-059 D13 §1), the same
 * rule as {@code RoleWorkflowEd25519}. One pinned verifier, CCL's {@link BouncyCastleEd25519Verifier},
 * decides it; it is not read from CCL's global configuration. Under CCL's default configuration its
 * acceptance is the same as the earlier two-verifier profile, which the differential test in this
 * module's tests checks. Every node runs the same rule, so verification is deterministic.
 */
public final class WalletEd25519 {
    private static final SigningProvider ED25519 = new EdDSASigningProvider(new BouncyCastleEd25519Verifier());
    /** Outcomes of this rule computed ahead of the ordered checks, visible to {@link #verify} on the bound thread. */
    private static final ScopedValue<Map<Check, Boolean>> AHEAD = ScopedValue.newInstance();
    /** Verdicts already computed inside {@link #verifyingEachOnce}, for the rest of that scope on the bound thread. */
    private static final ScopedValue<Memo> MEMO = ScopedValue.newInstance();

    /** One check of the rule; an exception is no verdict. */
    @FunctionalInterface
    public interface Verifier {
        boolean verify(byte[] signature, byte[] message, byte[] publicKey);
    }

    private record Memo(Map<Check, Boolean> verdicts, Verifier verifier) {
    }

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
     * the bytes. Inside {@link #verifyingEachOnce} a verdict computed earlier in the scope for exactly these bytes is
     * returned the same way.
     */
    public static boolean verify(byte[] signature, byte[] message, byte[] publicKey) {
        if (signature == null || signature.length != 64 || message == null
                || publicKey == null || publicKey.length != 32) {
            return false;
        }
        if (MEMO.isBound()) {
            Memo memo = MEMO.get();
            // One snapshot of the bytes is both the key and what is verified, so a verdict is only ever kept under
            // the bytes it was computed on, whatever the caller does with its arrays.
            Check snapshot = new Check(signature.clone(), message.clone(), publicKey.clone());
            Boolean known = memo.verdicts().get(snapshot);
            if (known != null) return known;
            Boolean ahead = AHEAD.isBound() ? AHEAD.get().get(snapshot) : null;
            boolean verdict;
            if (ahead != null) {
                verdict = ahead;
            } else {
                try {
                    verdict = memo.verifier().verify(snapshot.signature().clone(), snapshot.message().clone(),
                            snapshot.publicKey().clone());
                } catch (Exception | LinkageError failure) {
                    return false; // as verifyNow; no verdict, so nothing is kept and a later check computes again
                }
            }
            memo.verdicts().put(snapshot, verdict);
            return verdict;
        }
        if (AHEAD.isBound()) {
            Boolean ahead = AHEAD.get().get(new Check(signature, message, publicKey));
            if (ahead != null) return ahead;
        }
        return verifyNow(signature, message, publicKey);
    }

    /**
     * Runs {@code action} on this thread so that each signature {@link #verify} is asked about is verified once: a
     * verdict, once returned, answers every later check of exactly the same bytes in the scope. Only returned verdicts
     * are kept, never an exception. Whatever {@code action} throws propagates unchanged. Inside an enclosing scope the
     * enclosing verdicts are used.
     */
    public static <T> T verifyingEachOnce(Supplier<T> action) {
        return verifyingEachOnce(action, WalletEd25519::verifyOrThrow);
    }

    /**
     * {@link #verifyingEachOnce(Supplier)} with each check computed by {@code verifier}. This seam exists for tests
     * only. Inside an enclosing scope the enclosing scope's verifier and verdicts are used, and {@code verifier} is
     * ignored.
     */
    public static <T> T verifyingEachOnce(Supplier<T> action, Verifier verifier) {
        if (MEMO.isBound()) return action.get();
        return ScopedValue.where(MEMO, new Memo(new HashMap<>(), verifier)).call(action::get);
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
