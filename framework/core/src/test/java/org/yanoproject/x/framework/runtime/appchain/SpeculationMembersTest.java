package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.await;

/**
 * ADR-069 M3 on three engines, the members' side (T7, T15): the leader ({@code full}) announces the next block before
 * its parent commits; a {@code full} member holds it under #155, pre-executes it on its own prepared parent, and uses
 * that execution once the parent commits, bound to the exact bytes and with every validation step kept. Early prepares
 * for a held block are buffered and replayed when its round opens. C stays on {@code leader}, the serial verifier of
 * M3's first release.
 */
@Timeout(120)
class SpeculationMembersTest {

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

    private SpeculationCluster cluster() {
        cluster = new SpeculationCluster(directory);
        // A network hop of 20 ms: a round takes several hops, so the leader's build of the next block (a few ms on
        // its lane) is done while its parent is still voted, and it is announced early.
        cluster.deliveryDelayMs = 20;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", "full", A, B);
        cluster.set("block.speculation", "leader", C);
        return cluster;
    }

    /**
     * T7: the leader announces each child before its parent commits; B pre-executes it and votes with the cached
     * result, a vote equal to a fresh execution's (C executes serially and the chain agrees). Every early proposal was
     * recorded before it was sent.
     */
    @Test
    void anEarlyProposalIsHeldPreExecutedAndUsedOnceItsParentCommits() throws Exception {
        cluster().start();
        cluster.fill(1, 60);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("six heights finalize", 6);
        cluster.sameChain();

        assertThat(cluster.metrics(A).announcedCount()).as("A announced early").isPositive();
        assertThat(cluster.metrics(B).cacheHits()).as("B used its pre-executions").isPositive();
        assertThat(cluster.metrics(B).cacheMismatches()).isZero();
        assertThat(cluster.metrics(B).heldHits()).isPositive();
        assertThat(cluster.metrics(C).cacheHits()).as("the leader-mode member executes serially").isZero();
        assertThat(cluster.machines[C].laneExecutions.get()).isZero();
        assertThat(cluster.metrics(C).serialVerifierAlertCount()).isZero();
        assertThat(cluster.engines[A].speculationStatus()).containsEntry("publicationRecords", List.of())
                .containsEntry("tripped", "");
    }

    /**
     * T7, I4: a cached result whose root is wrong (a fault injected on B's lane) is discarded, the block executes
     * serially, B still votes for it and nothing is rejected. B's lane differs from its serial execution, so B trips
     * speculation off (D9).
     */
    @Test
    void aCacheRootMismatchReExecutesSeriallyAndStillVotes() throws Exception {
        cluster().start();
        cluster.machines[B].divergeOnLane = true;
        cluster.fill(1, 40);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("four heights finalize", 4);
        cluster.sameChain();
        assertThat(cluster.metrics(B).cacheMismatches()).isEqualTo(1);
        assertThat(cluster.metrics(B).divergenceCount()).isEqualTo(1);
        assertThat(cluster.engines[B].speculationStatus().get("tripped").toString()).contains("pre-executed");
        assertThat(cluster.currentView(B)).as("no view change: B voted").isZero();
        for (long height = 2; height <= 4; height++) {
            assertThat(cluster.preparedHashes(B, height, 0)).as("B prepared height %d", height).hasSize(1);
        }
        for (int member = 0; member < 3; member++) {
            assertThat(cluster.ledgers.get(member).stateGet("diverged".getBytes())).isEmpty();
        }
    }

    /**
     * T9 and D10 (Q6): A's lane produces a wrong state root and A announces it. The {@code leader} member C, the
     * serial verifier of M3's first release, rejects it and raises the alert; B ({@code full}) rejects it too (its
     * correct pre-execution misses the header's root, and its serial execution agrees) without an alert. The view
     * changes, A re-executes its rejected block serially and trips off, and the chain agrees.
     */
    @Test
    void theSerialVerifierAlertsOnAWrongSpeculativeRoot() throws Exception {
        cluster();
        cluster.roundTimeoutMs = 600;
        cluster.start();
        cluster.machines[A].divergeOnLane = true;
        cluster.fill(1, 20);
        cluster.startTicking(40);
        await("the chain moves past height 2", 30_000, () -> cluster.engines[B].tipHeight() >= 2
                && cluster.engines[C].tipHeight() >= 2);
        await("C alerts", () -> cluster.metrics(C).serialVerifierAlertCount() >= 1);
        assertThat(cluster.metrics(B).rootMismatchCount()).isPositive();
        assertThat(cluster.metrics(B).serialVerifierAlertCount()).as("only a leader member alerts").isZero();
        assertThat(cluster.metrics(B).divergenceCount()).as("B's own executions agree").isZero();
        await("A trips", () -> !"".equals(cluster.engines[A].speculationStatus().get("tripped")));
        cluster.machines[A].divergeOnLane = false;
        cluster.awaitAll("A follows", 2);
        cluster.sameChain();
    }

    /**
     * T7: an early proposal from a member that does not lead the next height is neither held nor pre-executed
     * (ADR-069 §15 fix), and cannot push the leader's held proposal out of the bounded hold.
     */
    @Test
    void anEarlyProposalFromANonLeaderIsNotHeldOrPreExecuted() throws Exception {
        cluster().start();
        // Height 1 stays open on B: the commit votes and certificate for it are held back from B.
        cluster.holdRule = (from, to, envelope) -> to == B && cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_PREPARED.equals(envelope.getTopic()));
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        await("B pre-executes it", () -> cluster.metrics(B).preExecutionBuiltCount() == 1);
        // C forges early height-2 proposals naming B's open round as parent; C does not lead height 2.
        AppBlock announced = cluster.proposals(A).getLast();
        for (int index = 0; index < 10; index++) {
            AppBlock forged = new AppBlock(announced.version(), announced.chainId(), 2,
                    announced.consensusContextDigest(), 0, announced.prevHash(), announced.l1Slot(),
                    announced.l1BlockHash(), announced.timestamp() + index + 1, announced.messagesRoot(),
                    announced.stateRoot(), announced.messages(), cluster.signers.get(C).publicKey(), new byte[0],
                    announced.cert());
            AppMessage envelope = SpeculationCluster.signed(cluster.signers.get(C), ConsensusCodec.TOPIC_PROPOSE,
                    AppBlockCodec.serialize(forged), 5_000 + index);
            cluster.engines[B].onConsensusMessage(envelope);
        }
        Thread.sleep(300);
        assertThat(cluster.metrics(B).preExecutionBuiltCount()).as("the forged blocks were not pre-executed")
                .isEqualTo(1);
        assertThat(cluster.metrics(B).heldMisses()).as("nothing was evicted").isZero();
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes", 2);
        assertThat(cluster.metrics(B).cacheHits()).as("the leader's block was still held and used").isEqualTo(1);
        cluster.sameChain();
    }

    /**
     * D6 and D4 on the member: B pre-executes only across a plain parent of its own. With system work ready on B (the
     * #145 probe: ready L1 observations or results), B's own parent is not plain for it, so it pre-executes nothing
     * and executes every block serially, while A still announces early.
     */
    @Test
    void aMemberPreExecutesOnlyAcrossAPlainParent() throws Exception {
        cluster().start();
        cluster.systemWorkPending.add(B);
        cluster.fill(1, 40);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("four heights finalize", 4);
        assertThat(cluster.metrics(A).announcedCount()).isPositive();
        assertThat(cluster.metrics(B).preExecutionBarrierCount("system-work")).isPositive();
        assertThat(cluster.metrics(B).preExecutionBuiltCount()).isZero();
        assertThat(cluster.metrics(B).cacheHits()).isZero();
        cluster.systemWorkPending.remove(B);
        cluster.sameChain();
    }

    /**
     * D7 and I6/I7 (T4 for members): a certified block arrives by catch-up while B's lane is still pre-executing it.
     * The catch-up executes serially only after the lane's execution has ended and been discarded, so two executions
     * never overlap, and every batch is closed.
     */
    @Test
    void catchUpWhileTheLanePreExecutesWaitsForTheLane() throws Exception {
        cluster().start();
        java.util.concurrent.atomic.AtomicBoolean laneStarted = new java.util.concurrent.atomic.AtomicBoolean();
        cluster.machines[B].onLane = () -> laneStarted.set(true);
        cluster.machines[B].laneSleepMs = 1_500;
        cluster.holdRule = (from, to, envelope) -> to == B && cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("B's lane pre-executes height 2", laneStarted::get);
        cluster.healthy[B].set(false); // B defers its released height 2, so its entry stays
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        await("A finalizes height 2", () -> cluster.engines[A].tipHeight() >= 2 && cluster.engines[B].tipHeight() >= 1);
        assertThat(cluster.metrics(B).preExecutionBuiltCount()).as("the lane is still executing").isZero();
        cluster.engines[B].onCertifiedBlocks(List.of(AppBlockCodec.serialize(
                cluster.ledgers.get(A).block(2).orElseThrow())));
        await("B applies height 2 by catch-up", () -> cluster.engines[B].tipHeight() >= 2);
        cluster.machines[B].laneSleepMs = 0;
        cluster.healthy[B].set(true);
        assertThat(cluster.machines[B].maxConcurrent.get()).as("the catch-up waited for the lane").isEqualTo(1);
        assertThat(cluster.metrics(B).cacheHits()).isZero();
        cluster.sameChain();
    }

    /**
     * D6c (review, Codex 2): a pre-executed block whose deferral runs out is a terminal outcome. B pre-executes A's
     * height 2, commits height 1 and then cannot judge height 2 (its voting health is down) for longer than the
     * bounded proposal retry; when the retry gives up, the entry and its read stamp and batch go at once, although the
     * chain sits idle at that height on B. A live deferral keeps it.
     */
    @Test
    void anExhaustedDeferralReleasesThePreExecution() throws Exception {
        cluster().start();
        cluster.holdRule = (from, to, envelope) -> to == B && cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
        cluster.dropRule = (from, to, envelope) -> to == B && cluster.heightOf(envelope) >= 2
                && !ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic());
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("B pre-executes height 2", () -> cluster.metrics(B).preExecutionBuiltCount() == 1);
        cluster.healthy[B].set(false);
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        await("B commits height 1", () -> cluster.engines[B].tipHeight() == 1);
        java.util.function.BooleanSupplier laneBatchOpen = () -> cluster.batches.get(B).stream()
                .anyMatch(batch -> batch.createdOnLane && batch.isOwningHandle());
        Thread.sleep(2_000);
        assertThat(laneBatchOpen.getAsBoolean()).as("a live deferral keeps the entry").isTrue();
        await("the bounded retry gives up and the entry goes", 30_000, () -> !laneBatchOpen.getAsBoolean());
        assertThat(cluster.engines[B].tipHeight()).isEqualTo(1);
        assertThat(cluster.metrics(B).cacheHits()).isZero();
        cluster.healthy[B].set(true);
        cluster.close();
        cluster.assertOneExecutionAtATime();
        cluster.assertEveryBatchClosed();
        cluster.assertVotesAttestCommittedParents();
        cluster = null; // B never finalized height 2 here (no catch-up in this cluster)
    }

    /**
     * D6b (review, Codex 3): A and C finalize height 2 without B. B commits height 1 late and gets the votes and the
     * certificate notice for height 2 before its own round for it opens (its released proposal is still queued).
     * The prepares are buffered, the notice is kept and handled again once the round opens, so B commits height 2 at
     * once instead of waiting for a view timeout or catch-up.
     */
    @Test
    void aCertificateNoticeBeforeTheHeldBlocksRoundOpensIsKept() throws Exception {
        cluster().start();
        cluster.holdRule = (from, to, envelope) -> to == B && (cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()))
                || cluster.heightOf(envelope) == 2 && !ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic()));
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A and C finalize height 2 without B", () -> cluster.engines[A].tipHeight() >= 2
                && cluster.engines[C].tipHeight() >= 2);
        await("B holds A's height 2", () -> cluster.metrics(B).preExecutionBuiltCount() == 1);
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        await("B commits height 2 from the kept notice", 5_000, () -> cluster.engines[B].tipHeight() >= 2);
        assertThat(cluster.currentView(B)).isZero();
        cluster.sameChain();
    }

    /** T7: an early block whose parent is not B's open round is neither held nor pre-executed. */
    @Test
    void anEarlyProposalOnAnotherParentIsNotPreExecuted() throws Exception {
        cluster();
        cluster.threshold = 3; // nothing finalizes without B
        cluster.start();
        // B keeps its round for height 1 open, and A's own early height 2 does not reach it yet.
        cluster.holdRule = (from, to, envelope) -> to == B && (cluster.heightOf(envelope) == 1
                && !ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())
                && !ConsensusCodec.TOPIC_PREPARE.equals(envelope.getTopic())
                || from == A && cluster.heightOf(envelope) == 2);
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        await("B holds a round for height 1", () -> cluster.preparedHashes(B, 1, 0).size() == 1);
        AppBlock announced = cluster.proposals(A).getLast();
        byte[] otherParent = new byte[32];
        AppBlock elsewhere = new AppBlock(announced.version(), announced.chainId(), 2,
                announced.consensusContextDigest(), 0, otherParent, announced.l1Slot(), announced.l1BlockHash(),
                announced.timestamp(), announced.messagesRoot(), announced.stateRoot(), announced.messages(),
                announced.proposer(), new byte[0], announced.cert());
        cluster.engines[B].onConsensusMessage(SpeculationCluster.signed(cluster.signers.get(A),
                ConsensusCodec.TOPIC_PROPOSE, AppBlockCodec.serialize(elsewhere), 9_000));
        Thread.sleep(300);
        assertThat(cluster.metrics(B).preExecutionBuiltCount()).isZero();
        assertThat(cluster.metrics(B).preExecutionBarrierCount("not-leader")).isZero();
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.startTicking(50);
        cluster.awaitAll("height 2 finalizes", 2);
        cluster.sameChain();
    }

    /**
     * T7, D6b: B and C commit height 1 before A does, and their prepares for A's announced height 2 reach A while A's
     * own round for it is not open: A buffers them (one per member) and replays them when it publishes, so the QC
     * forms without any re-send. Votes for another hash are not buffered, and a second vote from the same member
     * replaces nothing.
     */
    @Test
    void earlyPreparesAreBufferedOnePerMemberAndReplayedWhenTheRoundOpens() throws Exception {
        cluster().start();
        cluster.fill(1, 20);
        // A finalizes height 1 only when the test releases what B and C send it for that height.
        cluster.holdRule = (from, to, envelope) -> to == A && cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
        List<AppMessage> prepares = new CopyOnWriteArrayList<>();
        cluster.onSend = sent -> {
            if (sent.from() != A && ConsensusCodec.TOPIC_PREPARE.equals(sent.envelope().getTopic())
                    && cluster.heightOf(sent.envelope()) == 2) {
                prepares.add(sent.envelope());
            }
        };
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        await("B and C commit height 1 and prepare height 2", () -> prepares.size() == 2);
        await("A buffers both", () -> cluster.metrics(A).votesBufferedCount() == 2);
        // B sends its vote again (replaces nothing), and a vote for another hash is not buffered.
        cluster.engines[A].onConsensusMessage(prepares.getFirst());
        CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(prepares.getFirst().getBody());
        byte[] otherHash = vote.blockHash().clone();
        otherHash[0] ^= 1;
        int sender = List.of(B, C).stream().filter(member -> Arrays.equals(
                cluster.signers.get(member).publicKey(), prepares.getFirst().getSender())).findFirst().orElseThrow();
        cluster.engines[A].onConsensusMessage(SpeculationCluster.signed(cluster.signers.get(sender),
                ConsensusCodec.TOPIC_PREPARE, CertifiedConsensusCodec.encodeVote(new CertifiedConsensusCodec.Vote(
                        vote.phase(), vote.height(), vote.view(), vote.contextDigest(), otherHash, vote.valueHash(),
                        vote.signature())), 7_000));
        Thread.sleep(200);
        assertThat(cluster.metrics(A).votesBufferedCount()).isEqualTo(2);
        int prepareSendsBefore = prepares.size();
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes", 2);
        assertThat(cluster.metrics(A).votesReplayedCount()).isEqualTo(2);
        assertThat(prepares).as("no member re-sent its prepare for height 2").hasSize(prepareSendsBefore);
        assertThat(HexUtil.encodeHexString(AppBlockCodec.blockHash(cluster.ledgers.get(A).block(2).orElseThrow())))
                .isEqualTo(HexUtil.encodeHexString(vote.blockHash()));
        cluster.sameChain();
    }
}
