package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.A;

/**
 * ADR-069 D2 start barrier {@code fast-commit} (r9): the leader speculates only while its own rounds take longer from
 * proposal to commit than the lane-path build would; below that the serial path is faster (WAN run 7).
 */
@Timeout(120)
class FastCommitGateTest {
    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);

    @TempDir
    Path directory;

    private SpeculationCluster cluster;

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertEveryBatchClosed();
        }
    }

    /** Run 7's VM: commits in 134 ms against a 114 ms serial build (no lane sample yet: 2 x 114 ms). */
    @Test
    void aFastCommitHistoryMeansNoSpeculation() {
        FastCommitGate gate = new FastCommitGate();
        assertThat(gate.speculate()).as("no history: serial").isFalse();
        for (int round = 0; round < 8; round++) {
            gate.recordCommit(134 * MS);
            gate.recordSerialBuild(114 * MS);
        }
        assertThat(gate.speculate()).isFalse();
    }

    /** Slow consensus rounds against a quick build: speculate. */
    @Test
    void aSlowCommitHistoryMeansSpeculation() {
        FastCommitGate gate = new FastCommitGate();
        for (int round = 0; round < 8; round++) {
            gate.recordCommit(900 * MS);
            gate.recordSerialBuild(200 * MS);
        }
        assertThat(gate.speculate()).isTrue();
    }

    /**
     * Both ways: speculating at 1,400/s, the parent commits in 619 ms while the lane path takes 936 ms, so it stops;
     * once the rounds slow down past the measured lane path again, it resumes. The window is the last 8 rounds.
     */
    @Test
    void theDecisionFollowsTheMovingWindowBothWays() {
        FastCommitGate gate = new FastCommitGate();
        for (int round = 0; round < 8; round++) {
            gate.recordCommit(1_200 * MS);
            gate.recordSerialBuild(300 * MS);
        }
        assertThat(gate.speculate()).as("slow rounds, 2 x serial estimate").isTrue();
        for (int round = 0; round < 8; round++) {
            gate.recordLaneBuild(936 * MS);
            gate.recordCommit(619 * MS);
        }
        assertThat(gate.speculate()).as("the measured lane path is the longer").isFalse();
        for (int round = 0; round < 7; round++) {
            gate.recordCommit(1_500 * MS);
        }
        assertThat(gate.speculate()).as("the window now averages above the lane path").isTrue();
    }

    /**
     * On the engine: rounds on an in-memory network commit in milliseconds while every block takes 150 ms to build
     * (on either thread), so the leader never speculates and counts the barrier; with slow members (300 ms per member
     * execution, so rounds take longer than the leader's quick builds) it speculates. The gate starts from a fast
     * history, as a running leader's would be, so one cold first round cannot tip an 8-sample window.
     */
    @Test
    void theLeaderSpeculatesOnlyWhileItsRoundsAreSlowerThanTheBuild() throws Exception {
        cluster = new SpeculationCluster(directory);
        cluster.timedSpeculation = true;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", "leader", A);
        cluster.start();
        FastCommitGate gate = new FastCommitGate();
        for (int round = 0; round < FastCommitGate.WINDOW; round++) {
            gate.recordCommit(5 * MS);
            gate.recordSerialBuild(150 * MS);
        }
        cluster.engines[A].setFastCommitGate(gate);
        cluster.machines[A].engineSleepMs = 150;
        cluster.machines[A].laneSleepMs = 150;
        cluster.fill(1, 50);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("five heights", 5);
        assertThat(cluster.metrics(A).barrierCount("fast-commit")).isPositive();
        assertThat(cluster.metrics(A).publishedCount()).isZero();
        cluster.sameChain();

        cluster.machines[A].engineSleepMs = 0;
        cluster.machines[A].laneSleepMs = 0;
        cluster.machines[SpeculationCluster.B].engineSleepMs = 300;
        cluster.machines[SpeculationCluster.C].engineSleepMs = 300;
        cluster.fill(51, 200); // the window turns after about 5 slow rounds; 20 heights leave room to speculate
        cluster.engines[A].proposeTick();
        // 20 rounds of at least 300 ms each: more than the cluster's default wait on a loaded machine.
        SpeculationCluster.await("twenty more heights", 60_000, () -> java.util.Arrays.stream(cluster.engines)
                .allMatch(engine -> engine.tipHeight() >= 25));
        assertThat(cluster.metrics(A).publishedCount()).as("slow rounds: the leader speculates").isPositive();
        cluster.sameChain();
    }
}
