package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.await;

/**
 * ADR-069 M3 exit gate (§9.1, r2 C8): T5 re-run under {@code full}. A stub transport records every signed message
 * with the signer's durable tip; no prepare, commit or timeout for {@code h} is signed before that tip is
 * {@code h - 1} (I1), in each of the four extra cases: an actual cache hit, a closed cutover gate, a recovered block
 * whose origin and round views differ, and a late QC after a restart against the durable timeout high-water mark.
 * Every case also checks I5, I6 and I12.
 */
@Timeout(120)
class SpeculationExitGateTest {

    @TempDir
    Path directory;

    private SpeculationCluster cluster;

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertOneExecutionAtATime();
            cluster.assertEveryBatchClosed();
            cluster.assertVotesAttestCommittedParents();
            cluster.assertNoTwoFreshBlocksWithOneParent();
        }
    }

    private SpeculationCluster cluster(String a, String b, String c) {
        cluster = new SpeculationCluster(directory);
        cluster.deliveryDelayMs = 20;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", a, A);
        cluster.set("block.speculation", b, B);
        cluster.set("block.speculation", c, C);
        return cluster;
    }

    /** Case 1: an actual cache hit. B votes with pre-executed results; every vote is on a committed parent. */
    @Test
    void anActualCacheHit() throws Exception {
        cluster("full", "full", "leader").start();
        cluster.fill(1, 80);
        cluster.startTicking(100);
        cluster.awaitAll("eight heights", 8);
        cluster.sameChain();
        assertThat(cluster.metrics(A).announcedCount()).isPositive();
        assertThat(cluster.metrics(B).cacheHits()).as("B voted on cached executions").isPositive();
    }

    /**
     * Case 2: a closed cutover gate. C ({@code full}) is below an ADR-068 cutover target it can only reach by
     * catch-up, so {@code votingAllowed()} is false there: C signs nothing at all, holds and pre-executes nothing,
     * while A and B finalize with early announcements.
     */
    @Test
    void aClosedCutoverGateSignsNothing() throws Exception {
        cluster("full", "leader", "full").start();
        cluster.engines[C].setCutover(50, new byte[32], 0, 0);
        cluster.fill(1, 40);
        cluster.engines[A].proposeTick();
        cluster.startTicking(100);
        await("A and B finalize four heights", () -> cluster.engines[A].tipHeight() >= 4
                && cluster.engines[B].tipHeight() >= 4);
        assertThat(cluster.metrics(A).announcedCount()).isPositive();
        assertThat(cluster.sent).as("C signed nothing").noneMatch(record -> record.from() == C);
        assertThat(cluster.metrics(C).preExecutionBuiltCount()).isZero();
        assertThat(cluster.engines[C].tipHeight()).isZero();
    }

    /**
     * Case 3: a recovered block whose origin view and round view differ. Height 1 commits only after A re-proposes
     * it in view 3 (scheme-1 certificate). A announced height 2 during view 0; its record binds across the
     * re-proposal and is published when height 1 commits. B pre-executes height 2 again on the re-proposed round
     * (same block hash) and votes with it.
     */
    @Test
    void aRecoveredBlockWhoseOriginAndRoundViewsDiffer() throws Exception {
        cluster("full", "full", "leader");
        cluster.roundTimeoutMs = 250;
        cluster.start();
        cluster.dropRule = (from, to, envelope) -> cluster.heightOf(envelope) == 1
                && ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic()) && cluster.viewOf(envelope) < 3;
        cluster.fill(1, 20);
        cluster.startTicking(40);
        cluster.awaitAll("height 1 commits in view 3, then height 2", 2);
        AppBlock first = cluster.ledgers.get(A).block(1).orElseThrow();
        assertThat(first.view()).isZero();
        assertThat(first.cert().certifyingView(first.view())).as("certified in view 3").isEqualTo(3);
        AppBlock second = cluster.ledgers.get(A).block(2).orElseThrow();
        assertThat(second.view()).isZero();
        assertThat(cluster.metrics(A).announcedCount()).as("height 2 was announced during view 0").isPositive();
        assertThat(cluster.proposals(A).stream().filter(block -> block.height() == 2 && block.view() == 0)
                .map(org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec::blockHash)
                .map(java.nio.ByteBuffer::wrap).distinct().count()).as("one block at (2, 0)").isEqualTo(1);
        cluster.sameChain();
    }

    /**
     * Case 4: after a restart, a late QC. B prepares A's announced height 2, but no prepare reaches B, so it has no
     * QC and times out view 0 (durably, with the high-water mark). B restarts with a pre-executed block in memory
     * that is gone afterwards, rebuilds its round from its lock, and only then receives the prepared QC the others
     * formed. {@code enterCommit} honours the durable high-water mark for the round view: B signs no commit there.
     */
    @Test
    void aLateQcAfterARestartSignsNoCommitInATimedOutView() throws Exception {
        cluster("full", "full", "leader");
        cluster.threshold = 3;
        cluster.roundTimeoutMs = 600;
        cluster.start();
        List<AppMessage> preparedQcs = new CopyOnWriteArrayList<>();
        cluster.onSend = sent -> {
            if (ConsensusCodec.TOPIC_PREPARED.equals(sent.envelope().getTopic())
                    && cluster.heightOf(sent.envelope()) == 2) {
                preparedQcs.add(sent.envelope());
            }
        };
        // At height 2 no prepare, prepared QC or commit reaches B, and no commit or timeout leaves it.
        cluster.dropRule = (from, to, envelope) -> cluster.heightOf(envelope) == 2
                && (to == B && (ConsensusCodec.TOPIC_PREPARE.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_PREPARED.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic()))
                || from == B && ConsensusCodec.TOPIC_TIMEOUT.equals(envelope.getTopic()));
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("B prepares height 2", () -> cluster.preparedHashes(B, 2, 0).size() == 1);
        await("A formed the prepared QC", () -> !preparedQcs.isEmpty());
        cluster.startTicking(40);
        await("B times out view 0 at height 2", () -> cluster.firstSent(B, ConsensusCodec.TOPIC_TIMEOUT, 2) > 0);
        cluster.restart(B);
        cluster.startTicking(40);
        await("B rebuilt its round from its lock", () -> cluster.sent.stream().filter(record -> record.from() == B
                && ConsensusCodec.TOPIC_PREPARE.equals(record.envelope().getTopic())
                && cluster.heightOf(record.envelope()) == 2).count() >= 2);
        cluster.engines[B].onConsensusMessage(preparedQcs.getFirst());
        Thread.sleep(500);
        assertThat(cluster.firstSentView(B, ConsensusCodec.TOPIC_COMMIT, 2, 0))
                .as("B signed no commit in the view it timed out").isEqualTo(-1);
        cluster.dropRule = (from, to, envelope) -> false;
        cluster.awaitAll("height 2 finalizes in a later view", 2);
        cluster.sameChain();
    }
}
