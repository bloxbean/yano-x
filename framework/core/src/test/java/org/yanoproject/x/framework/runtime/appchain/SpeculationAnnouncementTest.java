package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.await;

/**
 * ADR-069 M3, the leader's early announcement (D6a; T8 and T13): the record is durable before the send, the leader
 * then proposes exactly those bytes or nothing at {@code (N+1, 0)}, across restarts, a setting change to {@code off},
 * catch-up of N and an ADR-068 re-proposal of N, and the record becomes void only once another N' is durable.
 * Height 1 is N and height 2 the announced N+1 throughout.
 */
@Timeout(120)
class SpeculationAnnouncementTest {

    @TempDir
    Path directory;

    private SpeculationCluster cluster;
    /** Cleared by the rollback simulation, which breaks I5 on purpose. */
    private boolean checkI5 = true;

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertOneExecutionAtATime();
            cluster.assertEveryBatchClosed();
            cluster.assertVotesAttestCommittedParents();
            if (checkI5) {
                cluster.assertNoTwoFreshBlocksWithOneParent();
            }
        }
    }

    private SpeculationCluster cluster(int threshold, long roundTimeoutMs) {
        cluster = new SpeculationCluster(directory);
        cluster.threshold = threshold;
        cluster.roundTimeoutMs = roundTimeoutMs;
        cluster.deliveryDelayMs = 20;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", "full", A, B);
        cluster.set("block.speculation", "leader", C);
        cluster.start();
        return cluster;
    }

    /** A cannot commit height 1 until the test releases the commit votes and certificate held from it. */
    private void holdHeightOneCommitFromA() {
        cluster.holdRule = (from, to, envelope) -> to == A && cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
    }

    /** A's announced height 2, from its durable record. */
    private AppBlock recordedHeightTwo() {
        return AppBlockCodec.deserializeCanonical(PublicationRecord.read(cluster.ledgers.get(A), 2).orElseThrow()
                .block(), cluster.blockMaxBytes);
    }

    private void restartA(String speculation) throws Exception {
        cluster.stop(A);
        cluster.ledgers.get(A).close();
        cluster.set("block.speculation", speculation, A);
        cluster.openLedger(A);
        cluster.createEngine(A);
    }

    /** Every proposal A signed or relayed at height 2 in view 0, as block-byte hex, in order. */
    private List<String> heightTwoViewZeroFromA(int sentFrom) {
        List<AppMessage> envelopes = new java.util.ArrayList<>();
        cluster.sent.subList(sentFrom, cluster.sent.size()).stream().filter(record -> record.from() == A)
                .map(SpeculationCluster.Sent::envelope).forEach(envelopes::add);
        envelopes.addAll(cluster.relayed.get(A));
        return envelopes.stream().filter(envelope -> ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())
                        && cluster.heightOf(envelope) == 2)
                .map(envelope -> AppBlockCodec.deserializeCanonical(envelope.getBody(), cluster.blockMaxBytes))
                .filter(block -> block.view() == 0)
                .map(block -> HexUtil.encodeHexString(AppBlockCodec.serialize(block))).toList();
    }

    private long proposalsSignedByA(int sentFrom, long height) {
        return cluster.sent.subList(sentFrom, cluster.sent.size()).stream().filter(record -> record.from() == A
                && ConsensusCodec.TOPIC_PROPOSE.equals(record.envelope().getTopic())
                && cluster.heightOf(record.envelope()) == height).count();
    }

    /**
     * T8 and T13.7: A announces height 2 and restarts before height 1 commits there. Its status reports the
     * outstanding record. Once height 1 commits on A, A re-sends the stored envelope as it is: identical bytes and no
     * new signature, and height 2 finalizes with those bytes.
     */
    @Test
    void aRestartBeforeTheParentCommitsResendsTheStoredEnvelope() throws Exception {
        cluster(3, 10_000);
        holdHeightOneCommitFromA();
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        assertThat(cluster.engines[A].speculationStatus().get("publicationRecords")).isEqualTo(List.of(2L));
        AppBlock announced = recordedHeightTwo();
        String announcedId = cluster.sent.stream().filter(record -> record.from() == A && record.tipAtSend() == 0
                        && ConsensusCodec.TOPIC_PROPOSE.equals(record.envelope().getTopic())
                        && cluster.heightOf(record.envelope()) == 2)
                .findFirst().orElseThrow().envelope().getMessageIdHex();
        await("B and C commit height 1", () -> cluster.engines[B].tipHeight() == 1
                && cluster.engines[C].tipHeight() == 1);

        restartA("full");
        int sentAfterRestart = cluster.sent.size();
        cluster.startTicking(40); // A re-gossips its locked height 1 and opens that round again
        Thread.sleep(300);
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes everywhere", 2);

        assertThat(proposalsSignedByA(sentAfterRestart, 2)).as("no new envelope signed at height 2").isZero();
        assertThat(cluster.relayed.get(A)).as("the stored envelope was relayed as it was")
                .anyMatch(envelope -> envelope.getMessageIdHex().equals(announcedId));
        assertThat(AppBlockCodec.blockHash(cluster.ledgers.get(B).block(2).orElseThrow()))
                .isEqualTo(AppBlockCodec.blockHash(announced));
        assertThat(heightTwoViewZeroFromA(0)).containsOnly(HexUtil.encodeHexString(
                AppBlockCodec.serialize(announced)));
        cluster.sameChain();
    }

    /**
     * T8 rollback simulation: the record is deleted while A is down (a build without ADR-069 would ignore it). A
     * then builds a second fresh block at height 2, but B and C locked the announced one in view 0, so neither
     * prepares two values in that view; the height finalizes after a view change.
     */
    @Test
    void withTheRecordDeletedMembersLocksPreventTwoPreparesInOneView() throws Exception {
        checkI5 = false; // the simulated old build does send a second fresh block
        cluster(3, 600);
        holdHeightOneCommitFromA();
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        AppBlock announced = recordedHeightTwo();
        await("B and C prepare the announced block", () -> cluster.preparedHashes(B, 2, 0).size() == 1
                && cluster.preparedHashes(C, 2, 0).size() == 1);
        cluster.stop(A);
        cluster.ledgers.get(A).metaDeleteSync(PublicationRecord.key(2));
        cluster.ledgers.get(A).close();
        cluster.openLedger(A);
        cluster.createEngine(A);
        for (int index = 1; index <= 20; index++) { // a restarted pool is empty; the old build has work again
            cluster.pools[A].add(SpeculationCluster.message(cluster.signers.get(A), "m" + index, index));
        }
        cluster.startTicking(40);
        Thread.sleep(300);
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes after a view change", 2);

        String announcedHash = HexUtil.encodeHexString(AppBlockCodec.blockHash(announced));
        assertThat(cluster.preparedHashes(B, 2, 0)).containsOnly(announcedHash);
        assertThat(cluster.preparedHashes(C, 2, 0)).containsOnly(announcedHash);
        assertThat(cluster.proposals(A).stream().filter(block -> block.height() == 2 && block.view() == 0)
                .map(block -> HexUtil.encodeHexString(AppBlockCodec.blockHash(block))).collect(Collectors.toSet()))
                .as("the simulated old build sent a second fresh block").hasSize(2);
        cluster.sameChain();
    }

    /**
     * T13.1: A crashes between the durable record and the relay of its early proposal (the send fails after the
     * record is written). It restarts with {@code block.speculation=off} and gets height 1 by certified catch-up.
     * It then signs one envelope over the recorded bytes and never builds another fresh value at {@code (2, 0)}.
     */
    @Test
    void aCrashBeforeTheRelayStillProposesOnlyTheRecordedBytesAfterOffAndCatchUp() throws Exception {
        cluster(2, 10_000);
        holdHeightOneCommitFromA();
        cluster.failSend = (from, to, envelope) -> from == A
                && ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic()) && cluster.heightOf(envelope) == 2;
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A recorded height 2", () -> PublicationRecord.read(cluster.ledgers.get(A), 2).isPresent());
        AppBlock recorded = recordedHeightTwo();
        assertThat(PublicationRecord.read(cluster.ledgers.get(A), 2).orElseThrow().storedEnvelope()).isEmpty();
        assertThat(proposalsSignedByA(0, 2)).isZero();
        await("B and C commit height 1", () -> cluster.engines[B].tipHeight() == 1
                && cluster.engines[C].tipHeight() == 1);
        cluster.failSend = (from, to, envelope) -> false;
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.held.clear(); // A does not get height 1 from its round: by catch-up only

        restartA("off");
        int sentAfterRestart = cluster.sent.size();
        cluster.engines[A].onCertifiedBlocks(List.of(AppBlockCodec.serialize(
                cluster.ledgers.get(B).block(1).orElseThrow())));
        cluster.startTicking(40);
        cluster.awaitAll("height 2 finalizes everywhere", 2);

        assertThat(proposalsSignedByA(sentAfterRestart, 2)).as("one envelope over the recorded bytes").isEqualTo(1);
        assertThat(heightTwoViewZeroFromA(0)).containsOnly(HexUtil.encodeHexString(
                AppBlockCodec.serialize(recorded)));
        assertThat(AppBlockCodec.blockHash(cluster.ledgers.get(A).block(2).orElseThrow()))
                .isEqualTo(AppBlockCodec.blockHash(recorded));
        cluster.sameChain();
    }

    /**
     * T13.2 and T13.5: the announced messages expire before anyone prepares them. A proposes nothing at
     * {@code (2, 0)}; it holds no round and no lock there, and every follower is idle (#145). A's record is pending
     * work: A sends its view-1 timeout at the round deadline, the others join, and height 2 finalizes in view 1.
     */
    @Test
    void anExpiredUnpublishableRecordStillLeadsToAViewChange() throws Exception {
        cluster(2, 600);
        // Height 1 takes long-lived messages; height 2, the announced block, takes messages that expire in 2 s.
        long expiresAt = System.currentTimeMillis() / 1000 + 2;
        for (int index = 1; index <= 10; index++) {
            AppMessage message = SpeculationCluster.message(cluster.signers.get(A), "m" + index, index);
            for (AppMsgPool pool : cluster.pools) {
                pool.add(message);
            }
        }
        for (int index = 11; index <= 20; index++) {
            AppMessage message = SpeculationCluster.signed(cluster.signers.get(A), "orders",
                    ("m" + index).getBytes(StandardCharsets.UTF_8), index, expiresAt);
            for (AppMsgPool pool : cluster.pools) {
                pool.add(message);
            }
        }
        // Nobody commits height 1 until the announced messages have expired.
        cluster.holdRule = (from, to, envelope) -> cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        await("the announced messages expire", 10_000, () -> System.currentTimeMillis() / 1000 > expiresAt + 1);
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 1 commits everywhere", 1);
        cluster.startTicking(40);
        await("A's view-1 timeout at height 2", () -> cluster.sent.stream().anyMatch(record -> record.from() == A
                && ConsensusCodec.TOPIC_TIMEOUT.equals(record.envelope().getTopic())
                && cluster.heightOf(record.envelope()) == 2));
        long aTimedOut = cluster.firstSent(A, ConsensusCodec.TOPIC_TIMEOUT, 2);
        for (int member : new int[]{B, C}) {
            long theirs = cluster.firstSent(member, ConsensusCodec.TOPIC_TIMEOUT, 2);
            assertThat(theirs == -1 || theirs > aTimedOut).as("member %d was idle until A's timeout", member)
                    .isTrue();
        }
        await("view 1 installs", () -> cluster.currentView(B) >= 1);
        cluster.fill(100, 1); // work for view 1
        cluster.awaitAll("height 2 finalizes in a later view", 2);
        assertThat(cluster.preparedHashes(A, 2, 0)).as("A signed no prepare at (2, 0)").isEmpty();
        assertThat(cluster.metrics(A).discardedCount("record-ttl")).isEqualTo(1);
        assertThat(cluster.ledgers.get(A).block(2).orElseThrow().view()).isPositive();
        cluster.sameChain();
    }

    /**
     * T13.3: height 1 gets no quorum in view 0 and a fresh 1' finalizes in view 1. While 1' is prepared but not yet
     * committed on A, the record for A's announced child of 1 still binds: A sends nothing at height 2. Once 1' is
     * durable the record is void, and A, which leads (2, 0) under 1' too, proposes a fresh child of 1'.
     */
    @Test
    void theRecordIsVoidOnlyOnceAnotherParentIsDurable() throws Exception {
        cluster(2, 600);
        // No prepare for height 1 in view 0 reaches anyone: no quorum there. A's commit of 1' in view 1 is held.
        cluster.dropRule = (from, to, envelope) -> cluster.heightOf(envelope) == 1
                && ConsensusCodec.TOPIC_PREPARE.equals(envelope.getTopic()) && cluster.viewOf(envelope) == 0;
        cluster.holdRule = (from, to, envelope) -> to == A && cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        byte[] firstParent = recordedHeightTwo().prevHash();
        cluster.startTicking(40);
        await("B and C commit a fresh 1' in view 1", 30_000, () -> cluster.engines[B].tipHeight() >= 1
                && cluster.engines[C].tipHeight() >= 1);
        AppBlock replacement = cluster.ledgers.get(B).block(1).orElseThrow();
        assertThat(AppBlockCodec.blockHash(replacement)).isNotEqualTo(firstParent);
        await("A signed its commit for 1'", () -> cluster.firstSentView(A, ConsensusCodec.TOPIC_COMMIT, 1,
                replacement.cert().certifyingView(replacement.view())) > 0);
        int sentBeforeRelease = cluster.sent.size();
        Thread.sleep(300);
        assertThat(cluster.engines[A].tipHeight()).isZero();
        assertThat(PublicationRecord.read(cluster.ledgers.get(A), 2)).as("1' is not durable on A: the record binds")
                .isPresent();
        assertThat(proposalsSignedByA(sentBeforeRelease, 2)).isZero();

        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes on a child of 1'", 2);
        assertThat(PublicationRecord.read(cluster.ledgers.get(A), 2)).isEmpty();
        AppBlock second = cluster.ledgers.get(A).block(2).orElseThrow();
        assertThat(second.prevHash()).isEqualTo(AppBlockCodec.blockHash(replacement));
        Set<String> parentsAtTwo = cluster.proposals(A).stream().filter(block -> block.height() == 2)
                .map(block -> HexUtil.encodeHexString(block.prevHash())).collect(Collectors.toSet());
        assertThat(parentsAtTwo).contains(HexUtil.encodeHexString(firstParent),
                HexUtil.encodeHexString(AppBlockCodec.blockHash(replacement)));
        cluster.sameChain();
    }

    /**
     * T13.4: A restarts after announcing, so the recorded bytes must be executed again; a fault makes that execution
     * give another root. A signs nothing, trips speculation off, keeps the restriction, and the view changes.
     */
    @Test
    void aRootMismatchOnReExecutionSignsNothingTripsAndTheViewChanges() throws Exception {
        cluster(3, 600);
        holdHeightOneCommitFromA();
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        await("B and C commit height 1", () -> cluster.engines[B].tipHeight() == 1
                && cluster.engines[C].tipHeight() == 1);
        restartA("full");
        cluster.startTicking(40);
        Thread.sleep(300);
        cluster.machines[A].onEngine = () -> {
            if (cluster.engines[A].tipHeight() == 1) {
                cluster.machines[A].divergeOnEngine = true; // the replay of height 2 only
            }
        };
        int sentBeforeRelease = cluster.sent.size();
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        await("A trips", () -> cluster.engines[A].speculationStatus().get("tripped").toString()
                .contains("recorded block"));
        cluster.machines[A].onEngine = () -> { };
        cluster.machines[A].divergeOnEngine = false;
        cluster.awaitAll("height 2 finalizes after a view change", 2);
        assertThat(cluster.preparedHashes(A, 2, 0)).isEmpty();
        assertThat(proposalsSignedByA(sentBeforeRelease, 2)).isZero();
        assertThat(cluster.ledgers.get(A).block(2).orElseThrow().view()).isPositive();
        cluster.sameChain();
    }

    /**
     * D6a on the record path (review, Fable 1): system work (an L1 observation or a result) becomes ready on A after it
     * announced height 2. The members accept the block, which carries no mandatory input due at its own L1
     * reference, so A publishes it at the parent's commit with no view lost; the ready work makes height 2 not plain,
     * so height 3 is built serially (D4.2) and takes it.
     */
    @Test
    void systemWorkReadyAfterTheAnnouncementDoesNotCostAView() throws Exception {
        cluster(2, 10_000);
        holdHeightOneCommitFromA();
        cluster.fill(1, 30);
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        AppBlock announced = recordedHeightTwo();
        cluster.systemWorkPending.add(A);
        long barredBefore = cluster.metrics(A).barrierCount("system-work");
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes everywhere", 2);
        assertThat(cluster.preparedHashes(A, 2, 0)).as("A published and prepared its recorded block")
                .containsOnly(HexUtil.encodeHexString(AppBlockCodec.blockHash(announced)));
        assertThat(AppBlockCodec.blockHash(cluster.ledgers.get(A).block(2).orElseThrow()))
                .isEqualTo(AppBlockCodec.blockHash(announced));
        assertThat(cluster.currentView(B)).as("no view lost").isZero();
        await("height 3 is not speculated: its parent is not plain", () ->
                cluster.metrics(A).barrierCount("system-work") > barredBefore);
        cluster.systemWorkPending.remove(A);
        cluster.engines[A].proposeTick();
        cluster.sameChain();
        assertThat(cluster.ledgers.get(A).block(3).orElseThrow().view()).isZero();
    }

    /**
     * The members' rule still binds a recorded block: a mandatory input due at or below its L1 reference is rule 5.
     * A signs nothing at (2, 0); B and C, whose views have no such input, finalize the bytes; A adopts the certificate.
     */
    @Test
    void aMandatoryInputDueAtTheRecordedReferenceIsRuleFive() throws Exception {
        cluster(2, 10_000);
        holdHeightOneCommitFromA();
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        AppBlock announced = recordedHeightTwo();
        cluster.mandatoryInputDue.add(A);
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes everywhere", 2);
        cluster.mandatoryInputDue.remove(A);
        assertThat(cluster.metrics(A).discardedCount("record-l1-prefix")).isEqualTo(1);
        assertThat(cluster.preparedHashes(A, 2, 0)).isEmpty();
        assertThat(AppBlockCodec.blockHash(cluster.ledgers.get(A).block(2).orElseThrow()))
                .isEqualTo(AppBlockCodec.blockHash(announced));
        cluster.sameChain();
    }

    /**
     * T13.6: A's own recheck fails at the parent's commit (its clock fell behind the block's stamp), while B and C
     * accept the bytes. A signs no prepare; B and C finalize the block, and A commits it from their certificate,
     * through the catch-up checks.
     */
    @Test
    void nothingFromTheLeaderStillFinalizesFromTheOtherMembers() throws Exception {
        cluster(2, 10_000);
        holdHeightOneCommitFromA();
        cluster.fill(1, 20);
        cluster.engines[A].proposeTick();
        await("A announces height 2", () -> cluster.metrics(A).announcedCount() == 1);
        AppBlock announced = recordedHeightTwo();
        // The cluster keeps the profile's default forward-skew bound.
        cluster.clockOffset[A].set(-(AppChainConsensusProfile.DEFAULT_BLOCK_MAX_FORWARD_SKEW_MS + 3_000));
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes everywhere", 2);
        assertThat(cluster.metrics(A).discardedCount("record-clock")).isEqualTo(1);
        assertThat(cluster.preparedHashes(A, 2, 0)).as("A signed no prepare").isEmpty();
        assertThat(AppBlockCodec.blockHash(cluster.ledgers.get(A).block(2).orElseThrow()))
                .isEqualTo(AppBlockCodec.blockHash(announced));
        cluster.clockOffset[A].set(0);
        cluster.sameChain();
    }
}
