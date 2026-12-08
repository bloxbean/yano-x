package org.yanoproject.x.walletauth.internal;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link WalletEd25519#verifyingEachOnce}: each signature verified once in the scope, with the verdicts of the rule. */
class WalletEd25519VerifyOnceTest {
    final byte[] seed = new byte[32];
    final byte[] message = {1, 2, 3};
    final byte[] key;
    final byte[] signature;

    WalletEd25519VerifyOnceTest() {
        seed[0] = 7;
        key = KeyGenUtil.getPublicKeyFromPrivateKey(seed);
        signature = WalletEd25519.sign(message, seed);
    }

    byte[] bad() {
        byte[] out = signature.clone();
        out[0] ^= 1;
        return out;
    }

    @Test
    void eachSignatureIsVerifiedOnceWithTheRulesVerdict() {
        AtomicInteger calls = new AtomicInteger();
        List<Boolean> verdicts = WalletEd25519.verifyingEachOnce(() -> List.of(
                WalletEd25519.verify(signature, message, key), WalletEd25519.verify(signature.clone(), message, key),
                WalletEd25519.verify(bad(), message, key), WalletEd25519.verify(bad(), message, key)),
                (s, m, k) -> {
                    calls.incrementAndGet();
                    return WalletEd25519.verifyOrThrow(s, m, k);
                });
        assertThat(verdicts).containsExactly(true, true, false, false);
        assertThat(calls.get()).isEqualTo(2);
        // The same answers as checking each time, outside any scope.
        assertThat(WalletEd25519.verify(signature, message, key)).isTrue();
        assertThat(WalletEd25519.verify(bad(), message, key)).isFalse();
    }

    @Test
    void anExceptionIsARejectionAndIsNeverKept() {
        AtomicInteger calls = new AtomicInteger();
        List<Boolean> verdicts = WalletEd25519.verifyingEachOnce(() -> List.of(
                WalletEd25519.verify(signature, message, key), WalletEd25519.verify(signature, message, key),
                WalletEd25519.verify(signature, message, key)),
                (s, m, k) -> {
                    if (calls.getAndIncrement() == 0) throw new IllegalStateException("unavailable");
                    return WalletEd25519.verifyOrThrow(s, m, k);
                });
        // The first check threw: refused, as without the scope, and checked again by the next rule.
        assertThat(verdicts).containsExactly(false, true, true);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void whatTheActionThrowsPropagatesUnchanged() {
        RuntimeException store = new IllegalStateException("store unavailable");
        assertThatThrownBy(() -> WalletEd25519.verifyingEachOnce(() -> {
            WalletEd25519.verify(signature, message, key);
            throw store;
        })).isSameAs(store);
    }

    @Test
    void anInnerScopeUsesTheEnclosingVerdicts() {
        List<String> calls = new ArrayList<>();
        WalletEd25519.verifyingEachOnce(() -> {
            WalletEd25519.verify(signature, message, key);
            return WalletEd25519.verifyingEachOnce(() -> WalletEd25519.verify(signature, message, key),
                    (s, m, k) -> {
                        calls.add("inner");
                        return true;
                    });
        }, (s, m, k) -> {
            calls.add("outer");
            return WalletEd25519.verifyOrThrow(s, m, k);
        });
        assertThat(calls).containsExactly("outer");
    }

    @Test
    void aVerdictIsKeptOnlyForTheExactBytesItWasComputedOn() {
        List<String> computed = new ArrayList<>();
        byte[] callerSignature = signature.clone();
        byte[] otherKey = KeyGenUtil.getPublicKeyFromPrivateKey(new byte[32]);
        List<Boolean> verdicts = WalletEd25519.verifyingEachOnce(() -> {
            List<Boolean> out = new ArrayList<>();
            out.add(WalletEd25519.verify(callerSignature, message, key));
            out.add(WalletEd25519.verify(signature, new byte[] {1, 2, 4}, key)); // only the message differs
            out.add(WalletEd25519.verify(signature, message, otherKey)); // only the key differs
            callerSignature[0] ^= 1; // the caller changes its array after the verdict was kept
            out.add(WalletEd25519.verify(callerSignature, message, key));
            out.add(WalletEd25519.verify(signature, message, key)); // the original bytes: the kept verdict
            return out;
        }, (s, m, k) -> {
            computed.add(java.util.HexFormat.of().formatHex(s) + ":" + java.util.HexFormat.of().formatHex(m) + ":"
                    + java.util.HexFormat.of().formatHex(k));
            return WalletEd25519.verifyOrThrow(s, m, k);
        });
        assertThat(verdicts).containsExactly(true, false, false, false, true);
        assertThat(computed).hasSize(4).doesNotHaveDuplicates();
    }
}
