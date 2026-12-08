package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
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
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongUnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.commitBlock;
import static org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures.openStore;

/**
 * ADR-068 D6 at the startup tip check: a stored tip whose certificate was signed in a later view than
 * its header view (scheme 1) is verified on that view; signatures of any other view are refused.
 */
@Timeout(60)
class AppChainTipCertificateViewTest {
    private static final Logger log = LoggerFactory.getLogger(AppChainTipCertificateViewTest.class);
    private static final String CHAIN_ID = "tip-cert-view";
    private static final byte[] KEY = seed(161);
    private static final String MEMBER = HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(KEY));

    @TempDir
    Path tempDir;

    @Test
    void startsOnATipCertifiedInALaterViewAndRefusesSignaturesOfAnotherView() throws Exception {
        Path base = tempDir.resolve("ledger");
        AppChainSubsystem first = subsystem(base);
        long tip;
        StateCommitmentIdentity identity;
        try {
            first.start();
            first.submit("t", "recovered".getBytes(StandardCharsets.UTF_8));
            awaitTrue("first block finalized", () -> first.tipHeight() >= 1);
            tip = first.tipHeight();
            identity = first.stateCommitmentIdentity().orElseThrow();
        } finally {
            first.close();
        }

        AppBlock stored = rewriteTipCertificate(base, identity, tip, headerView -> headerView + 1);
        AppChainSubsystem schemeOne = subsystem(base);
        try {
            schemeOne.start();
            assertThat(schemeOne.tipHeight()).isEqualTo(tip);
            FinalityCert cert = schemeOne.block(tip).orElseThrow().cert();
            assertThat(cert.scheme()).isEqualTo(FinalityCert.SCHEME_ED25519_CERTIFIED_VIEW);
            assertThat(cert.view()).isEqualTo(stored.view() + 1);
        } finally {
            schemeOne.close();
        }

        // Scheme 1 claiming view + 1 over signatures of the header view.
        rewriteTipCertificate(base, identity, tip, headerView -> headerView);
        AppChainSubsystem refused = subsystem(base);
        try {
            assertThatThrownBy(refused::start)
                    .hasStackTraceContaining("below threshold");
        } finally {
            refused.close();
        }
    }

    /** Re-certifies the stored tip as scheme 1 (view + 1), with signatures of {@code signedView}. */
    private AppBlock rewriteTipCertificate(Path base, StateCommitmentIdentity identity, long tip,
                                           LongUnaryOperator signedView) {
        AppLedgerStore store = openStore(base.resolve(CHAIN_ID).toString(), log, identity);
        try {
            AppBlock block = store.block(tip).orElseThrow();
            byte[] digest = ConsensusDigests.commit(block, signedView.applyAsLong(block.view()));
            FinalityCert cert = FinalityCert.of(block.view(), block.view() + 1, List.of(new FinalityCert.Signature(
                    KeyGenUtil.getPublicKeyFromPrivateKey(KEY),
                    CryptoConfiguration.INSTANCE.getSigningProvider().sign(digest, KEY))));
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

    private static AppChainSubsystem subsystem(Path base) {
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(KEY))
                .memberKeysHex(Set.of(MEMBER))
                .proposerKeyHex(MEMBER)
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

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }
}
