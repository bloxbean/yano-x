package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.commitBlock;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.metaPutBytes;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.openStore;

/**
 * The startup tip check (ADR-068 D6) verifies the tip certificate at its certifying view, against the
 * membership in effect at the tip's height, and rejects the whole certificate on any invalid, duplicate
 * or non-member signature, as every other certificate verifier does.
 */
@Timeout(90)
class AppChainTipCertificateViewTest {
    private static final Logger log = LoggerFactory.getLogger(AppChainTipCertificateViewTest.class);
    private static final String CHAIN_ID = "tip-cert-view";
    private static final byte[] KEY_A = seed(161);
    private static final byte[] KEY_B = seed(162);
    private static final byte[] KEY_C = seed(163);
    private static final byte[] OUTSIDER = seed(164);
    private static final String MEMBER_A = publicKey(KEY_A);
    private static final String REFUSED = "invalid, duplicate or non-member signature";

    @TempDir
    Path tempDir;

    private Path base;
    private long tip;
    private StateCommitmentIdentity identity;

    /**
     * A single-member chain (A, threshold 1) finalizes the tip. Its persisted epoch history is then set
     * so that the tip's height lies in an epoch of A, B and C at threshold 2, and the current epoch, from
     * tip + 1, is A alone: B and C are members at the tip's height but not today.
     */
    @BeforeEach
    void finalizeTipThenRemoveBAndC() throws Exception {
        base = tempDir.resolve("ledger");
        AppChainSubsystem first = subsystem();
        try {
            first.start();
            first.submit("t", "recovered".getBytes(StandardCharsets.UTF_8));
            awaitTrue("first block finalized", () -> first.tipHeight() >= 1);
            tip = first.tipHeight();
            identity = first.stateCommitmentIdentity().orElseThrow();
        } finally {
            first.close();
        }
        AppLedgerStore store = openStore(base.resolve(CHAIN_ID).toString(), log, identity);
        try {
            metaPutBytes(store, "member_epochs", ("0|2|" + String.join(",", MEMBER_A, publicKey(KEY_B),
                    publicKey(KEY_C)) + ";" + (tip + 1) + "|1|" + MEMBER_A).getBytes(StandardCharsets.UTF_8));
        } finally {
            store.close();
        }
    }

    @Test
    void startsOnATipCertifiedInALaterViewByAMemberRemovedAfterIt() {
        AppBlock stored = rewriteTip(1, signed -> List.of(sign(KEY_A, signed), sign(KEY_B, signed)), 1);
        // Under today's membership (A alone) B would be a non-member and the start would be refused.
        AppChainSubsystem restarted = subsystem();
        try {
            restarted.start();
            assertThat(restarted.tipHeight()).isEqualTo(tip);
            assertThat(restarted.members()).containsExactly(MEMBER_A);
            FinalityCert cert = restarted.block(tip).orElseThrow().cert();
            assertThat(cert.scheme()).isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
            assertThat(cert.view()).isEqualTo(stored.view() + 1);
            assertThat(cert.signatures()).hasSize(2);
        } finally {
            restarted.close();
        }
    }

    @Test
    void refusesSignaturesOfAnotherViewThanTheCertificateClaims() {
        rewriteTip(1, signed -> List.of(sign(KEY_A, signed), sign(KEY_B, signed)), 0);
        assertRefused();
    }

    @Test
    void refusesANonMemberSignatureEvenWhenTheValidMembersMeetTheThreshold() {
        rewriteTip(0, signed -> List.of(sign(KEY_A, signed), sign(KEY_B, signed), sign(OUTSIDER, signed)), 0);
        assertRefused();
    }

    @Test
    void refusesADuplicateSignatureEvenWhenTheValidMembersMeetTheThreshold() {
        rewriteTip(0, signed -> List.of(sign(KEY_A, signed), sign(KEY_B, signed), sign(KEY_A, signed)), 0);
        assertRefused();
    }

    @Test
    void refusesAnInvalidSignatureEvenWhenTheValidMembersMeetTheThreshold() {
        rewriteTip(0, signed -> {
            List<FinalityCert.Signature> signatures = new ArrayList<>(List.of(sign(KEY_A, signed),
                    sign(KEY_B, signed)));
            byte[] forged = sign(KEY_C, signed).signature();
            forged[0] ^= 1;
            signatures.add(new FinalityCert.Signature(KeyGenUtil.getPublicKeyFromPrivateKey(KEY_C), forged));
            return signatures;
        }, 0);
        assertRefused();
    }

    private void assertRefused() {
        AppChainSubsystem refused = subsystem();
        try {
            assertThatThrownBy(refused::start).hasStackTraceContaining(REFUSED);
        } finally {
            refused.close();
        }
    }

    /**
     * Re-certifies the stored tip at {@code header view + certifyingViewOffset} with the given signatures,
     * signed over the commit digest of {@code header view + signedViewOffset}.
     */
    private AppBlock rewriteTip(long certifyingViewOffset,
                               java.util.function.Function<byte[], List<FinalityCert.Signature>> signatures,
                               long signedViewOffset) {
        AppLedgerStore store = openStore(base.resolve(CHAIN_ID).toString(), log, identity);
        try {
            AppBlock block = store.block(tip).orElseThrow();
            byte[] digest = ConsensusDigests.commit(block, block.view() + signedViewOffset);
            FinalityCert cert = FinalityCert.of(block.view(), block.view() + certifyingViewOffset,
                    signatures.apply(digest));
            AppBlock recertified = block.withCert(cert);
            byte[] hash = AppBlockCodec.blockHash(recertified);
            assertThat(hash).isEqualTo(AppBlockCodec.blockHash(block));
            try (WriteBatch batch = new WriteBatch()) {
                commitBlock(store, recertified, hash, block.stateRoot(), batch);
            }
            return recertified;
        } finally {
            store.close();
        }
    }

    private static FinalityCert.Signature sign(byte[] key, byte[] digest) {
        return new FinalityCert.Signature(KeyGenUtil.getPublicKeyFromPrivateKey(key),
                CryptoConfiguration.INSTANCE.getSigningProvider().sign(digest, key));
    }

    private AppChainSubsystem subsystem() {
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(KEY_A))
                .memberKeysHex(Set.of(MEMBER_A))
                .proposerKeyHex(MEMBER_A)
                .threshold(1)
                .blockIntervalMs(200)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        return new AppChainSubsystem(config, 42, null, null, base.toString(), null, log);
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static String publicKey(byte[] seed) {
        return HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }
}
