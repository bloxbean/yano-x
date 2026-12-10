package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.await;

/**
 * ADR-069 M2 review fixes (r7): record recovery after a restart and under failures, the shadow path against a queued
 * pruner, a gate that closes while the lane executes, and D6d freshness after a long serial execution.
 */
@Timeout(120)
class SpeculationRecoveryTest {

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
        }
    }

    private SpeculationCluster cluster(String mode, long roundTimeoutMs, boolean backwardSkew) {
        cluster = new SpeculationCluster(directory);
        cluster.roundTimeoutMs = roundTimeoutMs;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", mode, A);
        if (backwardSkew) {
            cluster.set(AppChainConsensusProfile.BLOCK_MAX_BACKWARD_SKEW_SETTING, "1000");
        }
        cluster.start();
        return cluster;
    }

    /** A publishes its speculative height 2, which reaches nobody; returns the recorded block. */
    private AppBlock publishHeightTwoToNobody() throws Exception {
        cluster.dropRule = (from, to, envelope) -> from == A && cluster.heightOf(envelope) == 2;
        cluster.fill(1, 15);
        cluster.engines[A].proposeTick();
        await("A publishes height 2 speculatively", () -> cluster.metrics(A).publishedCount() == 1);
        return AppBlockCodec.deserializeCanonical(PublicationRecord.read(cluster.ledgers.get(A), 2).orElseThrow()
                .block(), cluster.blockMaxBytes);
    }

    private void restartLeader() throws Exception {
        cluster.stop(A);
        cluster.ledgers.get(A).close();
        cluster.openLedger(A);
        cluster.createEngine(A);
    }

    private boolean aSignedOrRelayedAtHeightTwoViewZero(int sentBefore) {
        boolean signed = cluster.sent.subList(sentBefore, cluster.sent.size()).stream().anyMatch(record ->
                record.from() == A && cluster.heightOf(record.envelope()) == 2
                        && (ConsensusCodec.TOPIC_PROPOSE.equals(record.envelope().getTopic())
                        || ConsensusCodec.TOPIC_PREPARE.equals(record.envelope().getTopic())
                        && cluster.viewOf(record.envelope()) == 0));
        boolean relayed = cluster.relayed.get(A).stream().anyMatch(envelope -> cluster.heightOf(envelope) == 2);
        return signed || relayed;
    }

    /**
     * Item 2 (Codex 1): A restarts holding its view-0 lock on the recorded block, which has aged past half the
     * backward-skew bound. The lock routes through record recovery: A neither relays the stored envelope nor votes,
     * and the view times out; another block finalizes at height 2.
     */
    @Test
    void aRestartWithTheLockOnAnAgedRecordedBlockSendsNothingAndTimesOut() throws Exception {
        cluster("leader", 600, true);
        AppBlock recorded = publishHeightTwoToNobody();
        cluster.stop(A);
        Thread.sleep(700); // past half the 1,000 ms bound
        cluster.dropRule = (from, to, envelope) -> false;
        int sentBefore = cluster.sent.size();
        cluster.ledgers.get(A).close();
        cluster.openLedger(A);
        cluster.createEngine(A);
        cluster.startTicking(40);
        await("height 2 finalizes on B and C", 30_000,
                () -> cluster.engines[B].tipHeight() >= 2 && cluster.engines[C].tipHeight() >= 2);
        assertThat(aSignedOrRelayedAtHeightTwoViewZero(sentBefore)).as("A sent nothing for the aged block")
                .isFalse();
        assertThat(AppBlockCodec.blockHash(cluster.ledgers.get(B).block(2).orElseThrow()))
                .isNotEqualTo(AppBlockCodec.blockHash(recorded));
        assertThat(cluster.metrics(A).discardedCount("record-age-out")).isEqualTo(1);
    }

    /**
     * Item 5 (Codex 4) in record recovery: the recorded block is still fresh at the restart, but its serial
     * re-execution takes long enough to age it past half the bound. The freshness checks run again after the
     * execution: A sends nothing and the view times out.
     */
    @Test
    void aRecordedBlockThatAgesDuringItsReplayIsNotSent() throws Exception {
        cluster("leader", 600, true);
        publishHeightTwoToNobody();
        cluster.dropRule = (from, to, envelope) -> false;
        int executionsBefore = cluster.machines[A].engineExecutions.get();
        cluster.machines[A].engineSleepMs = 900;
        int sentBefore = cluster.sent.size();
        restartLeader();
        cluster.startTicking(40);
        await("A replayed the recorded block", () -> cluster.machines[A].engineExecutions.get() > executionsBefore);
        await("height 2 finalizes on B and C", 30_000,
                () -> cluster.engines[B].tipHeight() >= 2 && cluster.engines[C].tipHeight() >= 2);
        await("the replay ends and its freshness recheck fails",
                () -> cluster.metrics(A).discardedCount("record-age-out") == 1);
        assertThat(aSignedOrRelayedAtHeightTwoViewZero(sentBefore)).isFalse();
        cluster.machines[A].engineSleepMs = 0;
    }

    /**
     * Item 1 (Codex 5): the serial replay of a recorded block fails locally after a restart. The record stays, A
     * proposes nothing, and the rule-5 deadline still runs on every failed attempt, so the view times out although
     * every follower is idle.
     */
    @Test
    void aFailingReplayKeepsTheRecordAndTimesTheViewOut() throws Exception {
        cluster("leader", 600, false);
        publishHeightTwoToNobody();
        cluster.stop(A);
        AppLedgerStore ledger = cluster.ledgers.get(A);
        ledger.metaDeleteSync("vote_lock_2");
        ledger.metaDeleteSync("vote_lock_view_2");
        ledger.metaDeleteSync("vote_lock_env_2");
        cluster.dropRule = (from, to, envelope) -> false;
        for (int member : new int[]{B, C}) {
            cluster.pools[member].clear(); // idle followers: only A's own timeout can start the view change
        }
        cluster.machines[A].failOnEngine = true;
        ledger.close();
        cluster.openLedger(A);
        cluster.createEngine(A);
        cluster.startTicking(40);
        await("view 1 installs on every member", 30_000,
                () -> cluster.currentView(A) >= 1 && cluster.currentView(B) >= 1 && cluster.currentView(C) >= 1);
        assertThat(PublicationRecord.read(cluster.ledgers.get(A), 2)).isPresent();
        assertThat(cluster.metrics(A).discardedCount("record-execution")).isEqualTo(1);
        cluster.machines[A].failOnEngine = false;
    }

    /** A record without its vote lock (D6a's crash window), with idle followers; A restarts on it. */
    private void recordWithoutLockAndIdleFollowers() throws Exception {
        publishHeightTwoToNobody();
        cluster.stop(A);
        AppLedgerStore ledger = cluster.ledgers.get(A);
        ledger.metaDeleteSync("vote_lock_2");
        ledger.metaDeleteSync("vote_lock_view_2");
        ledger.metaDeleteSync("vote_lock_env_2");
        cluster.dropRule = (from, to, envelope) -> false;
        for (int member : new int[]{B, C}) {
            cluster.pools[member].clear();
        }
    }

    /**
     * Codex follow-up 1: the gate closes while the recorded block replays, past the round deadline. The record
     * stays and A signs nothing, not even a timeout, while voting is unhealthy; once healthy, the height goes on.
     */
    @Test
    void aGateThatClosesDuringTheReplaySignsNoTimeoutUntilHealthy() throws Exception {
        cluster("leader", 600, false);
        recordWithoutLockAndIdleFollowers();
        cluster.machines[A].engineSleepMs = 800; // the replay outlasts the 600 ms round deadline
        cluster.machines[A].onEngine = () -> cluster.healthy[A].set(false);
        cluster.ledgers.get(A).close();
        cluster.openLedger(A);
        cluster.createEngine(A);
        int sentBefore = cluster.sent.size();
        cluster.startTicking(40);
        await("the replay ran into the closed gate", () -> cluster.metrics(A).discardedCount("record-gates") == 1);
        cluster.machines[A].onEngine = () -> { };
        cluster.machines[A].engineSleepMs = 0;
        Thread.sleep(1_000);
        assertThat(cluster.sent.subList(sentBefore, cluster.sent.size())).as("nothing signed while unhealthy")
                .noneMatch(record -> record.from() == A);
        assertThat(PublicationRecord.read(cluster.ledgers.get(A), 2)).isPresent();
        cluster.healthy[A].set(true);
        cluster.awaitAll("height 2 finalizes once A is healthy (the recorded bytes, or a later view)", 2);
    }

    /**
     * Codex follow-up 2: a store failure in the freshness recheck after a successful replay is rule 5, and the
     * replayed block (its prepared commit, stamp and batch) is closed, not leaked.
     */
    @Test
    void aRecheckFailureAfterTheReplayClosesTheReplayedBlock() throws Exception {
        cluster("leader", 600, false);
        recordWithoutLockAndIdleFollowers();
        java.util.concurrent.atomic.AtomicBoolean replayed = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean();
        cluster.machines[A].onEngine = () -> replayed.set(true);
        cluster.ledgers.get(A).close();
        cluster.openLedger(A);
        cluster.createEngine(A);
        cluster.engines[A].setWallClock(() -> {
            if (replayed.get() && fired.compareAndSet(false, true)) {
                throw new IllegalStateException("clock source unavailable");
            }
            return System.currentTimeMillis();
        });
        cluster.startTicking(40);
        await("the recheck failed and was handled as rule 5",
                () -> cluster.metrics(A).discardedCount("record-recheck-failed") == 1);
        cluster.machines[A].onEngine = () -> { };
        cluster.awaitAll("height 2 finalizes on a later attempt", 2);
        // tearDown checks that every batch, the replayed block's included, is closed.
    }

    /**
     * Item 3 (Codex 2): in shadow the child's result, and its read stamp, are released before the serial candidate
     * opens, so the serial execution never waits behind a pruner queued for that stamp. A prune is queued while the
     * child executes; the child's batch closes before the serial batch is created, and the prune completes.
     */
    @Test
    void shadowReleasesTheChildBeforeTheSerialExecutionOpens() throws Exception {
        cluster("shadow", 10_000, false);
        cluster.machines[A].laneSleepMs = 600;
        cluster.fill(1, 30);
        cluster.engines[A].proposeTick();
        await("the lane executes the child of height 2", () -> cluster.engines[A].tipHeight() >= 1
                && cluster.machines[A].laneExecutions.get() == 2 && cluster.machines[A].concurrent.get() == 1);
        MpfAuthenticatedStateBackend backend =
                (MpfAuthenticatedStateBackend) cluster.ledgers.get(A).stateBackend();
        CompletableFuture<Integer> prune = CompletableFuture.supplyAsync(() -> backend.pruneBefore(1));
        await("the prune is queued", () -> backend.prunePending() || prune.isDone());
        cluster.awaitAll("three heights", 3);
        prune.get(10, TimeUnit.SECONDS);
        assertThat(cluster.metrics(A).publishedCount()).isEqualTo(2);
        assertThat(cluster.metrics(A).divergenceCount()).isZero();
        List<String> events = cluster.batchEvents.get(A);
        for (int index = 0; index < events.size(); index++) {
            if (!events.get(index).endsWith(":lane")) {
                continue;
            }
            String order = events.get(index).split(":")[1];
            int closed = events.indexOf("close:" + order);
            int nextEngineBatch = -1;
            for (int later = index + 1; later < events.size(); later++) {
                if (events.get(later).startsWith("create:") && !events.get(later).endsWith(":lane")) {
                    nextEngineBatch = later;
                    break;
                }
            }
            if (nextEngineBatch >= 0) {
                assertThat(closed).as("the child's batch %s closes before the serial batch is created (%s)", order,
                        events).isBetween(0, nextEngineBatch);
            }
        }
        cluster.sameChain();
    }

    /**
     * Item 4 (Codex 3): the voting gate closes while the publication waits for the lane. The recheck reports the
     * gate and the tick stops: no serial block is built or signed behind it. Once healthy again, the height goes on.
     */
    @Test
    void aGateThatClosesDuringTheLaneWaitStopsTheTick() throws Exception {
        cluster("leader", 10_000, false);
        cluster.machines[A].laneSleepMs = 800;
        cluster.machines[A].onLane = () -> {
            cluster.machines[A].onLane = () -> { };
            Thread flip = new Thread(() -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException interrupted) {
                    return;
                }
                cluster.healthy[A].set(false);
            });
            flip.setDaemon(true);
            flip.start();
        };
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("the gate closed and the child was discarded",
                () -> cluster.metrics(A).discardedCount("gates") == 1);
        Thread.sleep(500);
        assertThat(cluster.proposals(A)).as("nothing built or signed behind the closed gate").hasSize(1);
        cluster.healthy[A].set(true);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 2 once healthy", 2);
        cluster.sameChain();
    }

    /**
     * Item 5 (Codex 4) in shadow: a child that is fresh at publication ages past half the backward-skew bound
     * during its 700 ms serial execution. The freshness checks run again after it; the child is not published and
     * the height is built serially, which voters accept.
     */
    @Test
    void shadowRechecksFreshnessAfterTheSerialExecution() throws Exception {
        cluster("shadow", 10_000, true);
        cluster.machines[A].engineSleepMs = 700;
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("two heights", 2);
        assertThat(cluster.metrics(A).discardedCount("age-out")).isEqualTo(1);
        assertThat(cluster.metrics(A).publishedCount()).isZero();
        assertThat(cluster.currentView(B)).isZero();
        cluster.machines[A].engineSleepMs = 0;
        cluster.sameChain();
    }
}
