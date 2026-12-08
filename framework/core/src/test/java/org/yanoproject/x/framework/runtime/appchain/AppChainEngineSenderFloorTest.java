package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sender-seq selection: a message deferred only by a floor raised earlier in
 * the same candidate block must stay pooled, because the message that raised
 * the floor can still be refused by machine admission.
 */
@Timeout(30)
class AppChainEngineSenderFloorTest {
    private static final String CHAIN = "sender-floor-chain";
    private static final String SEED = "33".repeat(32);

    @Test
    void inBlockFloorDefersButDoesNotPruneALowerSeqWhoseRaiserIsRefused(@TempDir Path dir)
            throws Exception {
        AppMessageSigner signer = new AppMessageSigner(SEED);
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(SEED)
                .memberKeysHex(Set.of(signer.publicKeyHex()))
                .proposerKeyHex(signer.publicKeyHex())
                .threshold(1)
                .enforceSenderSeq(true)
                .pluginSettings(Map.of("consensus.operating-profile", "standalone-v1"))
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        Logger logger = LoggerFactory.getLogger(getClass());
        AppMessage seq2 = signedMessage(signer, "refused", 2);
        AppMessage seq1 = signedMessage(signer, "valid", 1);
        AppMsgPool pool = new AppMsgPool(16);
        // Arrival order is the pool's drain order: seq 2 first, then seq 1.
        assertThat(pool.add(seq2)).isEqualTo(AppMsgPool.AddResult.ADDED);
        assertThat(pool.add(seq1)).isEqualTo(AppMsgPool.AddResult.ADDED);

        AppLedgerStore ledger = new AppLedgerStore(dir.toString(), logger, TestStateCommitments.MPF);
        AppChainEngine engine = new AppChainEngine(config, ledger, pool, new RefuseSeqTwoMachine(),
                signer, new MemberGroup(Set.of(signer.publicKeyHex()), 1), new FixedSequencerMode(),
                60_000, 16, config.blockMaxBytes(), (topic, body) -> null, logger);
        try {
            assertThat(ledger.senderSeq(seq1)).isZero();

            engine.proposeTick();
            // seq 2 is pruned by machine admission, which runs after the
            // sender-floor pass, so seq 1's fate is settled once seq 2 is gone.
            awaitCondition(() -> !pool.contains(seq2.getMessageIdHex()));
            assertThat(pool.contains(seq1.getMessageIdHex()))
                    .as("seq 1 is only deferred by seq 2's in-block floor, never pruned")
                    .isTrue();
            assertThat(ledger.tipHeight()).isZero();

            engine.proposeTick();
            awaitCondition(() -> ledger.messageHeight(seq1.getMessageId()).isPresent());
            assertThat(ledger.messageHeight(seq1.getMessageId())).contains(1L);
            assertThat(ledger.messageHeight(seq2.getMessageId())).isEmpty();
            assertThat(ledger.senderSeq(seq1)).isEqualTo(1);
        } finally {
            // Quiesce the engine loop before closing the native ledger store.
            engine.close();
            engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            ledger.close();
        }
    }

    private static AppMessage signedMessage(AppMessageSigner signer, String payload, long senderSeq) {
        String topic = "test";
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        long expiresAt = System.currentTimeMillis() / 1000 + 600;
        byte[] signedBody = AppMessage.signedBodyBytes(
                CHAIN, topic, signer.publicKey(), senderSeq, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(
                        CHAIN, topic, signer.publicKey(), senderSeq, expiresAt, body))
                .chainId(CHAIN)
                .topic(topic)
                .sender(signer.publicKey())
                .senderSeq(senderSeq)
                .expiresAt(expiresAt)
                .body(body)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(signer.sign(signedBody))
                .build();
    }

    private static void awaitCondition(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static final class RefuseSeqTwoMachine implements AppStateMachine {
        @Override
        public String id() {
            return "refuse-seq-two";
        }

        @Override
        public AdmissionResult validateForBlock(AppMessage message, long candidateHeight,
                                                AppStateReader committedState) {
            return message.getSenderSeq() == 2
                    ? AdmissionResult.reject("refused") : AdmissionResult.accept();
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }
}
