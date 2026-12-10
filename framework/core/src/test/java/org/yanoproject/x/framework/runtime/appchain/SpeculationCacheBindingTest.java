package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.await;

/**
 * ADR-069 T15 (D6c): a pre-executed result is bound to the exact certificate-free block bytes, not only to the block
 * hash, and every validation step still runs. A faulty leader sends B an early block X with the header (and so the
 * block hash) of its real block Y but other message bytes; B pre-executes X. Threshold 3: nothing finalizes without B.
 */
@Timeout(120)
class SpeculationCacheBindingTest {

    @TempDir
    Path directory;

    private SpeculationCluster cluster;
    /** A's real early proposal of height 2, which never reaches B on its own. */
    private volatile AppMessage realEnvelope;

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertOneExecutionAtATime();
            cluster.assertEveryBatchClosed();
            cluster.assertVotesAttestCommittedParents();
        }
    }

    private void start() {
        cluster = new SpeculationCluster(directory);
        cluster.threshold = 3;
        cluster.deliveryDelayMs = 20;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", "full", A, B);
        cluster.set("block.speculation", "leader", C);
        cluster.start();
    }

    /**
     * B keeps height 1 open, A's real height 2 (Y) never reaches it (the test delivers it when it chooses), and the
     * moment A announces Y, B gets {@code forge.apply(Y)} in an envelope A signed.
     */
    private AppBlock sendForgedEarlyBlockToB(UnaryOperator<AppBlock> forge) throws Exception {
        cluster.holdRule = (from, to, envelope) -> to == B && cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
        cluster.dropRule = (from, to, envelope) -> to == B && from == A && cluster.heightOf(envelope) == 2
                && ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic());
        AtomicBoolean forged = new AtomicBoolean();
        cluster.onSend = sent -> {
            if (sent.from() == A && sent.tipAtSend() == 0 && cluster.heightOf(sent.envelope()) == 2
                    && ConsensusCodec.TOPIC_PROPOSE.equals(sent.envelope().getTopic())
                    && forged.compareAndSet(false, true)) {
                realEnvelope = sent.envelope();
                AppBlock real = AppBlockCodec.deserializeCanonical(sent.envelope().getBody(), cluster.blockMaxBytes);
                cluster.engines[B].onConsensusMessage(SpeculationCluster.signed(cluster.signers.get(A),
                        ConsensusCodec.TOPIC_PROPOSE, AppBlockCodec.serialize(forge.apply(real)), 50_000));
            }
        };
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("B pre-executes the forged early block", () -> cluster.metrics(B).preExecutionBuiltCount() == 1);
        return recorded();
    }

    private AppBlock recorded() {
        return AppBlockCodec.deserializeCanonical(PublicationRecord.read(cluster.ledgers.get(A), 2).orElseThrow()
                .block(), cluster.blockMaxBytes);
    }

    /** {@code block} with every message replaced as {@code message} maps it, under the same header. */
    private static AppBlock withMessages(AppBlock block, UnaryOperator<AppMessage> message) {
        List<AppMessage> messages = new ArrayList<>();
        block.messages().forEach(original -> messages.add(message.apply(original)));
        return new AppBlock(block.version(), block.chainId(), block.height(), block.consensusContextDigest(),
                block.view(), block.prevHash(), block.l1Slot(), block.l1BlockHash(), block.timestamp(),
                block.messagesRoot(), block.stateRoot(), messages, block.proposer(), block.justification(),
                block.cert());
    }

    /**
     * T15 (bytes): X carries other message bodies under Y's header, so its hash is Y's. X is pushed out of B's hold by
     * copies of Y before B commits height 1, so B validates Y while X's entry is cached: the bytes differ, the entry
     * is a miss, Y executes serially and B votes for it. Nothing diverges.
     */
    @Test
    void anEntryForOtherBytesWithTheSameHashIsAMiss() throws Exception {
        start();
        AppBlock real = sendForgedEarlyBlockToB(block -> withMessages(block, original ->
                SpeculationCluster.signed(cluster.signers.get(A), original.getTopic(),
                        ("forged-" + new String(original.getBody(), StandardCharsets.UTF_8))
                                .getBytes(StandardCharsets.UTF_8), original.getSenderSeq())));
        byte[] bytes = AppBlockCodec.serialize(real);
        for (int copy = 0; copy < 8; copy++) { // eight copies of Y fill the hold and push X out
            cluster.engines[B].onConsensusMessage(SpeculationCluster.signed(cluster.signers.get(A),
                    ConsensusCodec.TOPIC_PROPOSE, bytes, 60_000 + copy));
        }
        await("X left the hold", () -> cluster.metrics(B).heldMisses() == 1);
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes", 2);
        assertThat(cluster.metrics(B).cacheMisses()).as("the entry's bytes are not Y's").isEqualTo(1);
        assertThat(cluster.metrics(B).cacheHits()).isZero();
        assertThat(cluster.metrics(B).cacheMismatches()).isZero();
        assertThat(cluster.metrics(B).divergenceCount()).isZero();
        assertThat(cluster.preparedHashes(B, 2, 0)).containsOnly(HexUtil.encodeHexString(
                AppBlockCodec.blockHash(real)));
        cluster.sameChain();
    }

    /**
     * T15 (validation stays): X is Y with one message signature broken, so its hash and its execution are Y's. B
     * pre-executes it successfully, but when height 1 commits the normal validation rejects X for the signature and B
     * prepares nothing for it. Y, released later, executes serially and finalizes.
     */
    @Test
    void aBlockThatFailsASignatureCheckIsRejectedDespiteItsPreExecution() throws Exception {
        start();
        AppBlock real = sendForgedEarlyBlockToB(block -> withMessages(block, original -> {
            if (original != block.messages().getFirst()) {
                return original;
            }
            byte[] broken = original.getAuthProof().clone();
            broken[0] ^= 1;
            return AppMessage.builder().version(original.getVersion()).messageId(original.getMessageId())
                    .chainId(original.getChainId()).topic(original.getTopic()).sender(original.getSender())
                    .senderSeq(original.getSenderSeq()).expiresAt(original.getExpiresAt()).body(original.getBody())
                    .authScheme(original.getAuthScheme()).authProof(broken).build();
        }));
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld(); // B commits height 1; X is released and judged
        await("B commits height 1", () -> cluster.engines[B].tipHeight() == 1);
        Thread.sleep(300);
        assertThat(cluster.preparedHashes(B, 2, 0)).as("B votes for nothing at height 2 yet").isEmpty();
        assertThat(cluster.metrics(B).cacheHits()).isZero();
        cluster.engines[B].onConsensusMessage(realEnvelope);
        cluster.awaitAll("Y finalizes", 2);
        assertThat(AppBlockCodec.blockHash(cluster.ledgers.get(B).block(2).orElseThrow()))
                .isEqualTo(AppBlockCodec.blockHash(real));
        assertThat(cluster.metrics(B).cacheHits()).as("X's entry went with its rejection").isZero();
        cluster.sameChain();
    }
}
