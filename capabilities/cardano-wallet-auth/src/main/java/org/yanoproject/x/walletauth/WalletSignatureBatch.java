package org.yanoproject.x.walletauth;

import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * A block's wallet and session signatures, verified in parallel ahead of the ordered per-message rules, which still
 * decide in order. A signature here is only checked, never accepted: the ordered rules call
 * {@link CoseSign1Verifier#verify} and {@link WalletAuthorizer#authorizeSession} as before, and when one of those
 * verifies exactly the bytes checked here, it reads the outcome instead of computing it again. The rule is a pure
 * function of the bytes, so every outcome, and so the block's result, is the same as checking one by one, whatever
 * order the parallel checks finish in. A signature queued with other bytes than the ordered rules end up verifying
 * (a grant replaced earlier in the block, say) is simply verified again there, and so is one whose check ahead
 * threw: an exception is not a verdict, so it is never reused.
 */
public final class WalletSignatureBatch {
    /** Below this many signatures they are checked by the ordered rules alone. */
    public static final int PARALLEL_THRESHOLD = 64;

    /** The check run ahead; it may throw, and then the signature is left to the ordered rules. */
    @FunctionalInterface
    interface Verifier {
        boolean verify(byte[] signature, byte[] message, byte[] publicKey);
    }

    private final List<WalletEd25519.Check> checks = new ArrayList<>();
    private final Verifier verifier;

    public WalletSignatureBatch() {
        this(WalletEd25519::verifyOrThrow);
    }

    /** With another check run ahead, for tests that make it fail. */
    WalletSignatureBatch(Verifier verifier) {
        this.verifier = verifier;
    }

    /** Queues the signature of a CIP-30 {@code signData} result; one that fails any other check is left out. */
    public void addCose(byte[] coseSign1, byte[] coseKey) {
        try {
            CoseSign1Verifier.Parsed parsed = CoseSign1Verifier.parse(coseSign1, coseKey);
            checks.add(new WalletEd25519.Check(parsed.signature(), parsed.toVerify(), parsed.publicKey()));
        } catch (RuntimeException malformed) {
            // The ordered rules refuse it the same way.
        }
    }

    /** Queues a session signature over an intent envelope under the grant's session key. */
    public void addSession(byte[] envelope, byte[] signature, byte[] sessionKey) {
        if (envelope == null || signature == null || sessionKey == null) return;
        checks.add(new WalletEd25519.Check(signature.clone(), envelope.clone(), sessionKey.clone()));
    }

    /**
     * Runs {@code action} so that each wallet or session signature it checks is verified once, however many of its rules
     * check the same bytes (an admission that checks a message's structure and then authorizes it, say). The outcome is
     * the one of checking each time: the rule is a pure function of the bytes, and an exception is never kept as a
     * verdict. Whatever {@code action} throws propagates unchanged.
     */
    public static <T> T verifyEachOnce(Supplier<T> action) {
        return WalletEd25519.verifyingEachOnce(action);
    }

    public int size() {
        return checks.size();
    }

    /**
     * Verifies every queued signature, in parallel from {@link #PARALLEL_THRESHOLD} on, then runs {@code ordered} on
     * this thread with the verdicts available to it.
     */
    public void verifyThenRun(Runnable ordered) {
        if (checks.size() < PARALLEL_THRESHOLD) {
            ordered.run();
            return;
        }
        Boolean[] verdicts = new Boolean[checks.size()];
        IntStream.range(0, checks.size()).parallel().forEach(i -> {
            WalletEd25519.Check check = checks.get(i);
            try {
                verdicts[i] = verifier.verify(check.signature(), check.message(), check.publicKey());
            } catch (Exception | LinkageError failure) {
                // A verifier exception is no verdict and is not reused: the ordered rules verify this signature.
            }
        });
        Map<WalletEd25519.Check, Boolean> outcomes = new HashMap<>(checks.size() * 2);
        for (int i = 0; i < verdicts.length; i++) {
            if (verdicts[i] != null) outcomes.put(checks.get(i), verdicts[i]);
        }
        WalletEd25519.withOutcomes(outcomes, ordered);
    }
}
