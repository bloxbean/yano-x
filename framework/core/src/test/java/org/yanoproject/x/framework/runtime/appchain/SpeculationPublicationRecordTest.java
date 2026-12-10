package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.await;

/**
 * ADR-069 D6a on the M2 publication path. The leader writes a durable publication record before it signs or relays a
 * speculative block. The record is authoritative across a restart and a change of {@code block.speculation}: the
 * leader proposes only its bytes at that height and view 0, re-executes them serially and checks the root before it
 * signs (rule 4), proposes nothing and times the view out when it cannot publish them (rule 5), drops a record whose
 * parent lost (rule 6), deletes it once its height commits (rule 7), and reports an outstanding one (rule 8).
 */
@Timeout(120)
class SpeculationPublicationRecordTest {

    @TempDir
    Path directory;

    private SpeculationCluster cluster;

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertEveryBatchClosed();
            cluster.assertOneExecutionAtATime();
            cluster.assertVotesAttestCommittedParents();
        }
    }

    /**
     * Leader A publishes a speculative block at height 2, which reaches nobody. A crashes in D6a's window: the record
     * is durable, the vote lock and the relayed envelope are not. A restarts with speculation off and more work
     * pooled: it proposes exactly the recorded bytes, and they finalize.
     */
    private AppBlock publishSpeculativeHeightTwoThenCrashBeforeTheLock() throws Exception {
        cluster = new SpeculationCluster(directory);
        cluster.roundTimeoutMs = 600;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", "leader", A);
        cluster.start();
        cluster.dropRule = (from, to, envelope) -> from == A && cluster.heightOf(envelope) == 2;
        cluster.fill(1, 15);
        cluster.engines[A].proposeTick();
        await("A publishes height 2 speculatively", () -> cluster.metrics(A).publishedCount() == 1);
        assertThat(cluster.engines[A].speculationStatus().get("publicationRecords")).isEqualTo(List.of(2L));
        AppBlock recorded = AppBlockCodec.deserializeCanonical(
                PublicationRecord.read(cluster.ledgers.get(A), 2).orElseThrow().block(), cluster.blockMaxBytes);
        cluster.stop(A);
        AppLedgerStore ledger = cluster.ledgers.get(A);
        ledger.metaDeleteSync("vote_lock_2");
        ledger.metaDeleteSync("vote_lock_view_2");
        ledger.metaDeleteSync("vote_lock_env_2");
        PublicationRecord record = PublicationRecord.read(ledger, 2).orElseThrow();
        new PublicationRecord(2, record.prevHash(), record.block(), null).writeSync(ledger);
        cluster.fill(100, 10); // work a fresh build would add
        return recorded;
    }

    @Test
    void theRecordedBytesAreTheOnlyProposalAfterARestartWithSpeculationOff() throws Exception {
        AppBlock recorded = publishSpeculativeHeightTwoThenCrashBeforeTheLock();
        cluster.set("block.speculation", "off", A);
        cluster.dropRule = (from, to, envelope) -> false;
        cluster.ledgers.get(A).close();
        // Rule 8: the offline store tool refuses a leader downgrade while the record is outstanding.
        java.io.StringWriter out = new java.io.StringWriter();
        java.io.StringWriter err = new java.io.StringWriter();
        assertThat(AppChainCutover.run(new String[]{"downgrade-check", "--store",
                directory.resolve("ledger-" + A).toString()}, new java.io.PrintWriter(out, true),
                new java.io.PrintWriter(err, true))).isEqualTo(2);
        assertThat(err.toString()).contains("Downgrade REFUSED").contains("[2]");
        assertThat(AppChainCutover.run(new String[]{"downgrade-check", "--store",
                directory.resolve("ledger-" + B).toString() + "-absent"}, new java.io.PrintWriter(out, true),
                new java.io.PrintWriter(err, true))).isZero();
        cluster.openLedger(A);
        cluster.createEngine(A);
        cluster.fill(100, 10);
        int before = cluster.sent.size();
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 2 finalizes", 2);

        List<AppBlock> afterRestart = cluster.sent.subList(before, cluster.sent.size()).stream()
                .filter(record -> record.from() == A
                        && ConsensusCodec.TOPIC_PROPOSE.equals(record.envelope().getTopic())
                        && cluster.heightOf(record.envelope()) == 2)
                .map(record -> AppBlockCodec.deserializeCanonical(record.envelope().getBody(), cluster.blockMaxBytes))
                .toList();
        assertThat(afterRestart).isNotEmpty().allSatisfy(block ->
                assertThat(AppBlockCodec.blockHash(block)).isEqualTo(AppBlockCodec.blockHash(recorded)));
        assertThat(AppBlockCodec.blockHash(cluster.ledgers.get(B).block(2).orElseThrow()))
                .isEqualTo(AppBlockCodec.blockHash(recorded));
        await("rule 7: the record is deleted once its height commits",
                () -> PublicationRecord.read(cluster.ledgers.get(A), 2).isEmpty());
        cluster.sameChain();
    }

    /**
     * Rule 4 and rule 5: after the same crash, the recorded bytes re-execute here to another state root. A signs
     * nothing at height 2 in view 0, trips speculation off, keeps the record, and votes to time the view out at the
     * deadline although every follower is idle (#145); the followers join and view 1 installs.
     */
    @Test
    void aRootMismatchSignsNothingTripsAndTimesTheViewOut() throws Exception {
        publishSpeculativeHeightTwoThenCrashBeforeTheLock();
        cluster.dropRule = (from, to, envelope) -> false;
        cluster.machines[A].divergeOnEngine = true;
        for (int member : new int[]{B, C}) {
            cluster.pools[member].clear(); // idle followers: only A's own timeout can start the view change
        }
        cluster.ledgers.get(A).close();
        cluster.openLedger(A);
        cluster.createEngine(A);
        int before = cluster.sent.size();
        cluster.startTicking(40);
        await("view 1 installs on every member", 30_000,
                () -> cluster.currentView(A) >= 1 && cluster.currentView(B) >= 1 && cluster.currentView(C) >= 1);
        List<SpeculationCluster.Sent> since = List.copyOf(cluster.sent.subList(before, cluster.sent.size()));
        assertThat(since).as("A signs nothing at height 2 in view 0").noneMatch(record -> record.from() == A
                && (ConsensusCodec.TOPIC_PROPOSE.equals(record.envelope().getTopic())
                || ConsensusCodec.TOPIC_PREPARE.equals(record.envelope().getTopic())));
        assertThat(since).as("A's timeout started the view change").anyMatch(record -> record.from() == A
                && ConsensusCodec.TOPIC_TIMEOUT.equals(record.envelope().getTopic()));
        assertThat(cluster.engines[A].speculationStatus().get("tripped").toString()).contains("recorded block");
        assertThat(PublicationRecord.read(cluster.ledgers.get(A), 2)).as("rule 4 keeps the record").isPresent();

        cluster.fill(200, 5); // work for B, which leads view 1
        await("height 2 finalizes in view 1 on B and C", 30_000,
                () -> cluster.engines[B].tipHeight() >= 2 && cluster.engines[C].tipHeight() >= 2);
        assertThat(cluster.ledgers.get(B).block(2).orElseThrow().view()).isPositive();
    }

    /** Rule 6: a record whose parent is not the committed block is void; the leader proposes a fresh child. */
    @Test
    void aRecordNamingAnotherParentIsVoid() throws Exception {
        cluster = new SpeculationCluster(directory);
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.start();
        cluster.fill(1, 10);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("height 1", 1);
        byte[] otherParent = new byte[32];
        Arrays.fill(otherParent, (byte) 7);
        AppBlock bogus = cluster.ledgers.get(A).block(1).orElseThrow();
        new PublicationRecord(2, otherParent, AppBlockCodec.serialize(bogus), null).writeSync(cluster.ledgers.get(A));
        cluster.fill(20, 5);
        cluster.engines[A].proposeTick();
        cluster.awaitAll("A proposes a fresh height 2", 2);
        assertThat(PublicationRecord.read(cluster.ledgers.get(A), 2)).isEmpty();
        cluster.sameChain();
    }

    /** The record encoding round-trips and refuses truncation and trailing bytes. */
    @Test
    void recordEncoding() {
        byte[] parent = new byte[32];
        PublicationRecord record = new PublicationRecord(5, parent, new byte[]{1, 2, 3}, new byte[]{9});
        PublicationRecord decoded = PublicationRecord.decode(record.encode());
        assertThat(decoded.height()).isEqualTo(5);
        assertThat(decoded.block()).containsExactly(1, 2, 3);
        assertThat(decoded.storedEnvelope()).contains(new byte[]{9});
        byte[] encoded = record.encode();
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() ->
                PublicationRecord.decode(Arrays.copyOf(encoded, encoded.length - 1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(org.assertj.core.api.Assertions.catchThrowable(() ->
                PublicationRecord.decode(Arrays.copyOf(encoded, encoded.length + 1))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
