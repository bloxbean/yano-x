package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.await;

/**
 * ADR-069 M2 on three engines (T3, T5, T9, T10, T11, T14): the leader speculates one block ahead on its lane and
 * publishes the result at the parent's commit, members on {@code off} verify it on a fresh execution, nothing is
 * signed before the signer's tip is the parent, and every safety rule (shadow comparison, rejected-block trip,
 * backward-skew age-out, fresh-value limit, D2b child header) holds.
 */
@Timeout(120)
class SpeculationLeaderTest {

    @TempDir
    Path directory;

    private SpeculationCluster cluster;

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertEveryBatchClosed();
            cluster.assertOneExecutionAtATime();
        }
    }

    private SpeculationCluster cluster(String leaderMode) {
        cluster = new SpeculationCluster(directory);
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", leaderMode, A);
        return cluster;
    }

    /**
     * T3: the speculative child is published at its parent's commit, every member (speculation {@code off})
     * prepares it on its own fresh execution, and every height after the first came from the lane.
     */
    @Test
    void leaderPublishesTheSpeculativeChildAtTheParentsCommit() throws Exception {
        cluster("leader").start();
        cluster.fill(1, 40);
        cluster.engines[A].proposeTick(); // the only tick: later heights come from the commit path
        cluster.awaitAll("four heights finalize everywhere", 4);

        SpeculationMetrics metrics = cluster.metrics(A);
        assertThat(metrics.publishedCount()).as("heights 2, 3 and 4 were speculative").isEqualTo(3);
        assertThat(metrics.hits()).isEqualTo(3);
        assertThat(cluster.machines[A].laneExecutions.get()).isEqualTo(3);
        assertThat(cluster.machines[B].laneExecutions.get()).as("members never speculate").isZero();
        assertThat(cluster.machines[B].engineExecutions.get()).as("members execute every block").isEqualTo(4);
        for (AppBlock block : cluster.proposals(A)) {
            assertThat(block.view()).isZero();
            assertThat(block.justification()).isEmpty();
        }
        cluster.sameChain();
        cluster.assertVotesAttestCommittedParents();
        assertThat(cluster.engines[A].speculationStatus())
                .containsEntry("publicationRecords", List.of())
                .containsEntry("tripped", "");
    }

    /**
     * T3 timing: a build stub that sleeps 800 ms does not delay the leader's commit vote for N, because it runs on
     * the lane; on the engine thread it would.
     */
    @Test
    void theLeadersCommitVoteIsNotDelayedByTheBuild() throws Exception {
        cluster("leader").start();
        // Every execution on A takes 800 ms, wherever it runs: on the lane, the build overlaps N's votes; on the
        // engine thread it would delay them. The members' executions do not sleep.
        cluster.machines[A].laneSleepMs = 800;
        cluster.machines[A].engineSleepMs = 800;
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("two heights finalize", 2);

        long proposed = cluster.firstSent(A, ConsensusCodec.TOPIC_PROPOSE, 1);
        long committed = cluster.firstSent(A, ConsensusCodec.TOPIC_COMMIT, 1);
        assertThat(committed).isPositive();
        assertThat(TimeUnit.NANOSECONDS.toMillis(committed - proposed))
                .as("A's commit vote for height 1 follows its proposal without waiting for the 800 ms build")
                .isLessThan(400);
        assertThat(cluster.metrics(A).publishedCount()).isEqualTo(1);
        cluster.sameChain();
    }

    /** T5: under {@code leader} every prepare, commit and proposal is signed on a committed parent (I1). */
    @Test
    void nothingIsSignedBeforeTheSignersTipIsTheParent() throws Exception {
        cluster("leader").start();
        cluster.set("block.speculation", "leader", B, C);
        cluster.fill(1, 50);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("five heights finalize", 5);
        cluster.assertVotesAttestCommittedParents();
        cluster.sameChain();
    }

    /**
     * T9 (shadow): a lane execution that diverges is caught by the serial execution at publication. The serial
     * result is published, the divergence is counted, and speculation trips off on that node.
     */
    @Test
    void shadowCountsADivergenceTripsOffAndPublishesTheSerialResult() throws Exception {
        cluster("shadow").start();
        cluster.machines[A].divergeOnLane = true;
        cluster.fill(1, 40);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("four heights finalize", 4);

        SpeculationMetrics metrics = cluster.metrics(A);
        assertThat(metrics.divergenceCount()).isEqualTo(1);
        assertThat(metrics.publishedCount()).as("only the first speculation ran: it tripped").isEqualTo(1);
        assertThat(cluster.engines[A].speculationStatus().get("tripped").toString()).contains("shadow");
        assertThat(cluster.machines[A].laneExecutions.get()).isEqualTo(1);
        cluster.sameChain();
        for (int member = 0; member < 3; member++) {
            assertThat(cluster.ledgers.get(member).stateGet("diverged".getBytes())).isEmpty();
        }
    }

    /** T9 (shadow, no divergence): every comparison matches and the published blocks are the serial results. */
    @Test
    void shadowWithoutDivergencePublishesAndMatches() throws Exception {
        cluster("shadow").start();
        cluster.fill(1, 40);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("four heights finalize", 4);
        SpeculationMetrics metrics = cluster.metrics(A);
        assertThat(metrics.divergenceCount()).isZero();
        assertThat(metrics.hits()).isEqualTo(3);
        assertThat(cluster.machines[A].engineExecutions.get())
                .as("height 1, then the serial execution of each speculative height").isEqualTo(4);
        cluster.sameChain();
    }

    /**
     * T9 (leader, D9): a speculative block whose root differs from the serial one is rejected by every member, the
     * view changes, and the leader re-applies its block serially, sees the other root and trips off.
     */
    @Test
    void aRejectedSpeculativeBlockTripsTheLeader() throws Exception {
        cluster = new SpeculationCluster(directory);
        cluster.roundTimeoutMs = 400;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", "leader", A);
        cluster.start();
        cluster.machines[A].divergeOnLane = true;
        cluster.fill(1, 20);
        cluster.startTicking(50);
        await("the view changes at height 2 and the chain moves on", 30_000,
                () -> cluster.engines[B].tipHeight() >= 2 && cluster.engines[C].tipHeight() >= 2);
        await("A trips", () -> !"".equals(cluster.engines[A].speculationStatus().get("tripped")));
        assertThat(cluster.metrics(A).divergenceCount()).isEqualTo(1);
        cluster.awaitAll("A follows", 2);
        AppBlock second = cluster.ledgers.get(B).block(2).orElseThrow();
        assertThat(second.view()).as("height 2 finalized after a view change").isPositive();
        cluster.sameChain();
        cluster.assertVotesAttestCommittedParents();
    }

    /**
     * T10: on a chain with a 1,000 ms backward-skew bound, a speculative block whose parent commits more than half
     * the bound after the block was stamped ages out; a serial block is proposed instead and voters accept it.
     */
    @Test
    void aSpeculativeBlockAgesOutAtHalfTheBackwardSkewBound() throws Exception {
        cluster("leader");
        cluster.set(AppChainConsensusProfile.BLOCK_MAX_BACKWARD_SKEW_SETTING, "1000");
        cluster.start();
        // A cannot finalize height 1 until the votes and certificate held from it are released.
        cluster.holdRule = (from, to, envelope) -> to == A && cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A builds the child of height 1", () -> cluster.metrics(A).builtCount() == 1);
        Thread.sleep(700); // past half the bound
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes from a serial block", 2);

        assertThat(cluster.metrics(A).discardedCount("age-out")).isEqualTo(1);
        assertThat(cluster.metrics(A).publishedCount()).isZero();
        AppBlock second = cluster.ledgers.get(A).block(2).orElseThrow();
        assertThat(second.view()).isZero();
        assertThat(cluster.currentView(B)).as("no voter rejected it: no view change").isZero();
        cluster.sameChain();
    }

    /** T11 (size): a speculative child respects the fresh-value limit P - R(n) at its height. */
    @Test
    void aSpeculativeChildRespectsTheFreshValueLimit() throws Exception {
        cluster = new SpeculationCluster(directory);
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", "leader", A);
        long blockMaxBytes = 512 * 1024;
        cluster.configCustomizer = builder -> builder.blockMaxBytes(blockMaxBytes);
        cluster.start();
        long limit = cluster.engines[A].freshProposalMaxBytes(2);
        // Ten 60 KB messages do not fit the fresh limit of a 512 KiB block; every block is trimmed.
        for (int index = 1; index <= 30; index++) {
            AppMessage message = SpeculationCluster.signed(cluster.signers.get(A), "orders",
                    ("big-" + index + "-" + "x".repeat(60_000)).getBytes(), index);
            for (AppMsgPool pool : cluster.pools) {
                pool.add(message);
            }
        }
        cluster.engines[A].proposeTick();
        cluster.awaitAll("three heights", 3);
        assertThat(cluster.metrics(A).publishedCount()).isPositive();
        for (AppBlock block : cluster.proposals(A)) {
            assertThat((long) AppBlockCodec.serialize(block).length).isLessThanOrEqualTo(limit);
        }
        cluster.sameChain();
    }

    /**
     * T14 (D2b, D7 row 2): N is prepared but cannot commit until A re-proposes it in view 3. During that round A
     * speculates N's child; the child carries view 0 and no justification although A's own view is 3, and members
     * with speculation off accept it as an ordinary fresh view-0 proposal.
     */
    @Test
    void theChildOfAReProposedParentCarriesViewZeroAndNoJustification() throws Exception {
        cluster = new SpeculationCluster(directory);
        cluster.roundTimeoutMs = 1_000; // under suite load a 250 ms round can time height 2 out into view 1
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", "leader", A);
        cluster.start();
        // Height 1 commits only in view 3, which A leads again (fixed proposer, three members).
        cluster.dropRule = (from, to, envelope) -> cluster.heightOf(envelope) == 1
                && ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic()) && cluster.viewOf(envelope) < 3;
        cluster.fill(1, 20);
        cluster.startTicking(40);
        cluster.awaitAll("height 1 commits in view 3, then height 2", 2);

        AppBlock first = cluster.ledgers.get(A).block(1).orElseThrow();
        assertThat(first.cert().scheme()).as("height 1 certified in a later view than its header").isEqualTo(1);
        AppBlock second = cluster.ledgers.get(A).block(2).orElseThrow();
        assertThat(second.view()).isZero();
        assertThat(second.justification()).isEmpty();
        assertThat(cluster.metrics(A).publishedCount()).as("height 2 was A's speculative child").isEqualTo(1);
        assertThat(cluster.engines[A].speculationMetrics().snapshot("leader").get("lastPublishedHeight"))
                .isEqualTo(2L);
        cluster.sameChain();
        cluster.assertVotesAttestCommittedParents();
    }
}
