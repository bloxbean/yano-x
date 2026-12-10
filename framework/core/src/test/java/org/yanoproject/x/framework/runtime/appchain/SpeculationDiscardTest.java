package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.await;

/**
 * ADR-069 T4 and T6: every D7 discard path, at the engine level. In each case the speculation is discarded in D3a's
 * order (the parent round first, then the lane, then the child), every native batch is closed, nothing is signed for
 * a child of a block that did not commit, a proposal or certified block that arrives while the lane executes waits
 * for it and is decided correctly, two executions never overlap, and all members end on the same chain.
 */
@Timeout(120)
class SpeculationDiscardTest {
    private static final long LANE_MS = 1_200;

    @TempDir
    Path directory;

    private SpeculationCluster cluster;

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertOneExecutionAtATime();
            cluster.assertEveryBatchClosed();
            cluster.assertChildrenClosedAfterTheirParents(A);
            cluster.assertVotesAttestCommittedParents();
        }
    }

    private SpeculationCluster leaderCluster(long roundTimeoutMs) {
        cluster = new SpeculationCluster(directory);
        cluster.roundTimeoutMs = roundTimeoutMs;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", "leader", A);
        cluster.start();
        return cluster;
    }

    /** A proposes height 1 and its lane starts the child; returns once the lane is executing it. */
    private void proposeAndStartTheChild() throws InterruptedException {
        cluster.machines[A].laneSleepMs = LANE_MS;
        cluster.fill(1, 30);
        cluster.engines[A].proposeTick();
        await("the lane executes the child", () -> cluster.machines[A].laneExecutions.get() == 1);
    }

    /**
     * T4 (view change with a prepared certificate, an ADR-068 re-proposal): height 1 is prepared but its view-0
     * commits are lost; B re-proposes it in view 1. A's speculation is discarded with its round.
     */
    @Test
    void viewChangeWithAPreparedCertificate() throws Exception {
        leaderCluster(300);
        cluster.dropRule = (from, to, envelope) -> cluster.heightOf(envelope) == 1
                && ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic()) && cluster.viewOf(envelope) == 0;
        proposeAndStartTheChild();
        cluster.startTicking(40);
        cluster.awaitAll("height 1 commits in view 1, and height 2 follows", 2);
        assertThat(cluster.metrics(A).discardedCount("view-change")).isEqualTo(1);
        assertThat(cluster.ledgers.get(A).block(1).orElseThrow().cert().scheme()).isEqualTo(1);
        cluster.sameChain();
    }

    /**
     * T4 (view change without a prepared certificate) and T6: A's proposal never reaches B and C, who move to view 1,
     * where B proposes a fresh value. It reaches A while A's lane executes; A waits for the lane (at most one block's
     * execution), discards the child and votes for B's block on a fresh execution.
     */
    @Test
    void freshValueAfterAViewChangeWaitsForTheLane() throws Exception {
        leaderCluster(300);
        cluster.dropRule = (from, to, envelope) -> from == A && cluster.heightOf(envelope) == 1
                && ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic());
        proposeAndStartTheChild();
        long laneStarted = System.nanoTime();
        cluster.startTicking(40);
        await("A prepares B's view-1 block", () -> cluster.sent.stream().anyMatch(record -> record.from() == A
                && ConsensusCodec.TOPIC_PREPARE.equals(record.envelope().getTopic())
                && cluster.viewOf(record.envelope()) == 1));
        long prepared = cluster.firstSentView(A, ConsensusCodec.TOPIC_PREPARE, 1, 1);
        assertThat(TimeUnit.NANOSECONDS.toMillis(prepared - laneStarted))
                .as("A's vote waited for the lane's execution, and not much longer")
                .isBetween(0L, LANE_MS + 2_000);
        cluster.awaitAll("height 1 commits everywhere", 1);
        assertThat(cluster.metrics(A).discardedCount("view-change")
                + cluster.metrics(A).discardedCount("proposal")).isEqualTo(1);
        AppBlock first = cluster.ledgers.get(A).block(1).orElseThrow();
        assertThat(first.proposer()).isEqualTo(cluster.signers.get(B).publicKey());
        cluster.sameChain();
    }

    /**
     * T4 (catch-up of a certified N, and catch-up while the lane executes): B and C finalize height 1 without A.
     * The certified block reaches A by catch-up while A's lane executes the child; A discards it first and applies
     * the certified block serially (I7), then proposes height 2.
     */
    @Test
    void catchUpOfTheParentWhileTheLaneExecutes() throws Exception {
        leaderCluster(10_000);
        cluster.dropRule = (from, to, envelope) -> to == A && cluster.heightOf(envelope) == 1;
        proposeAndStartTheChild();
        await("B and C finalize height 1", () -> cluster.engines[B].tipHeight() == 1
                && cluster.engines[C].tipHeight() == 1);
        assertThat(cluster.machines[A].concurrent.get()).as("the lane is still executing").isEqualTo(1);
        cluster.engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(
                cluster.ledgers.get(B).block(1).orElseThrow())));
        cluster.awaitAll("A catches up and height 2 finalizes", 2);
        assertThat(cluster.metrics(A).discardedCount("catch-up")).isEqualTo(1);
        assertThat(cluster.engines[A].speculationStatus().get("laneWaitMs")).isInstanceOf(Long.class);
        cluster.sameChain();
    }

    /** T4 (a failed commit of N): the child is discarded; A finishes height 1 by catch-up and the chain goes on. */
    @Test
    void failedCommitOfTheParent() throws Exception {
        leaderCluster(10_000);
        cluster.failNextCommit.add(A);
        cluster.fill(1, 30);
        cluster.engines[A].proposeTick();
        await("B and C finalize height 1", () -> cluster.engines[B].tipHeight() == 1
                && cluster.engines[C].tipHeight() == 1);
        await("A's commit failed and discarded the child",
                () -> cluster.metrics(A).discardedCount("commit-failed") == 1);
        assertThat(cluster.engines[A].tipHeight()).isZero();
        cluster.engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(
                cluster.ledgers.get(B).block(1).orElseThrow())));
        cluster.awaitAll("height 2 finalizes", 2);
        cluster.sameChain();
    }

    /**
     * T4 (shutdown while the lane executes, then a leader restart): stopping the engine stops the lane first and
     * closes the child after the round; the engine's close completes only after the lane's execution ended. The
     * restarted leader finishes its locked round and the chain goes on.
     */
    @Test
    void shutdownWhileTheLaneExecutesThenRestart() throws Exception {
        leaderCluster(400);
        proposeAndStartTheChild();
        AppChainEngine stopped = cluster.engines[A];
        SpeculationMetrics before = cluster.metrics(A);
        cluster.stop(A);
        assertThat(cluster.machines[A].concurrent.get()).as("close completed after the lane's execution").isZero();
        assertThat(cluster.batches.get(A)).as("every batch of the stopped engine is closed")
                .noneMatch(org.rocksdb.WriteBatch::isOwningHandle);
        assertThat(before.discardedCount("shutdown")).isEqualTo(1);
        assertThat(stopped.speculationStatus()).isNotNull();
        cluster.machines[A].laneSleepMs = 0;
        cluster.ledgers.get(A).close();
        cluster.openLedger(A);
        cluster.createEngine(A);
        cluster.startTicking(40);
        cluster.awaitAll("the chain goes on after the restart", 3);
        cluster.sameChain();
    }

    /**
     * T4 (a queued writer, D3a): a proof prune requests the write lock while the parent round and the child hold
     * read stamps. It does not run while they are held, and completes after the discard; the child never waited.
     */
    @Test
    void aQueuedPruneCompletesAfterTheDiscard() throws Exception {
        leaderCluster(10_000);
        // Heights 1 and 2 finalize everywhere; height 3 never reaches A, so its child stays on A's lane.
        cluster.dropRule = (from, to, envelope) -> to == A && cluster.heightOf(envelope) == 3;
        cluster.machines[A].laneSleepMs = LANE_MS;
        cluster.fill(1, 50);
        cluster.engines[A].proposeTick();
        await("the lane executes the child of height 3", () -> cluster.engines[A].tipHeight() == 2
                && cluster.machines[A].laneExecutions.get() == 3 && cluster.machines[A].concurrent.get() == 1);
        MpfAuthenticatedStateBackend backend =
                (MpfAuthenticatedStateBackend) cluster.ledgers.get(A).stateBackend();
        AtomicLong prunedAt = new AtomicLong();
        CompletableFuture<Integer> prune = CompletableFuture.supplyAsync(() -> {
            int pruned = backend.pruneBefore(1);
            prunedAt.set(System.nanoTime());
            return pruned;
        });
        await("the prune is queued", backend::prunePending);
        Thread.sleep(200);
        assertThat(prune).as("no prune while the parent and the child hold their stamps").isNotDone();
        await("B and C finalize height 3", () -> cluster.engines[B].tipHeight() == 3
                && cluster.engines[C].tipHeight() == 3);
        long discardRequested = System.nanoTime();
        cluster.engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(
                cluster.ledgers.get(B).block(3).orElseThrow())));
        prune.get(10, TimeUnit.SECONDS);
        assertThat(prunedAt.get()).isGreaterThan(discardRequested);
        assertThat(cluster.metrics(A).discardedCount("catch-up")).isEqualTo(1);
        cluster.machines[A].laneSleepMs = 0;
        cluster.sameChain();
    }

    /**
     * T4 and I12 (D3a rules 2 and 3): a speculation discarded before the lane ever started it still releases its
     * chained candidate's read stamp, which the engine opened: a prune queued after the discard completes. The lane
     * is held busy, so the child's task waits in its queue when catch-up discards it.
     */
    @Test
    void aChildDiscardedBeforeTheLaneStartedReleasesItsStamp() throws Exception {
        leaderCluster(10_000);
        cluster.dropRule = (from, to, envelope) -> to == A && cluster.heightOf(envelope) == 1;
        java.lang.reflect.Field laneField = AppChainEngine.class.getDeclaredField("lane");
        laneField.setAccessible(true);
        java.util.concurrent.ExecutorService lane =
                (java.util.concurrent.ExecutorService) laneField.get(cluster.engines[A]);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        lane.execute(() -> {
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        cluster.fill(1, 30);
        cluster.engines[A].proposeTick();
        await("A holds a queued child", () -> (Long) cluster.engines[A].speculationStatus().get("attempts") == 1
                && ((Map<?, ?>) cluster.engines[A].speculationStatus().get("barrier")).isEmpty());
        await("B and C finalize height 1", () -> cluster.engines[B].tipHeight() == 1
                && cluster.engines[C].tipHeight() == 1);
        cluster.engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(
                cluster.ledgers.get(B).block(1).orElseThrow())));
        await("A catches up", () -> cluster.engines[A].tipHeight() == 1);
        assertThat(cluster.metrics(A).discardedCount("catch-up")).isEqualTo(1);
        assertThat(cluster.machines[A].laneExecutions.get()).as("the child never executed").isZero();
        MpfAuthenticatedStateBackend backend =
                (MpfAuthenticatedStateBackend) cluster.ledgers.get(A).stateBackend();
        CompletableFuture<Integer> prune = CompletableFuture.supplyAsync(() -> backend.pruneBefore(1));
        try {
            prune.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
        cluster.sameChain();
    }

    /** T6: a quiet run with a slow lane never overlaps two executions, and the engine never waits for no reason. */
    @Test
    void twoExecutionsNeverOverlap() throws Exception {
        leaderCluster(10_000);
        cluster.machines[A].laneSleepMs = 150;
        cluster.machines[A].engineSleepMs = 50;
        cluster.fill(1, 60);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("six heights", 6);
        assertThat(cluster.metrics(A).publishedCount()).isEqualTo(5);
        Map<String, Object> status = cluster.engines[A].speculationStatus();
        assertThat((Long) status.get("laneExecMs")).isGreaterThanOrEqualTo(5 * 150L);
        cluster.sameChain();
    }
}
