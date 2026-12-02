package org.yanoproject.x.framework.cardano;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.DisclosureRule;
import org.yanoproject.x.framework.cardano.AnchorPublicationGate.Check;
import org.yanoproject.x.framework.cardano.AnchorPublicationGate.Ready;
import org.yanoproject.x.framework.cardano.AnchorPublicationGate.Verdict;
import org.yanoproject.x.framework.cardano.PublicationTestStores.Backing;
import org.yanoproject.x.framework.cardano.StatePublicationWorker.Point;
import org.yanoproject.x.framework.publication.ChangeSets;
import org.yanoproject.x.framework.publication.DisclosureRules;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.runtime.appchain.PublishedStateChain;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.io.ByteArrayOutputStream;

/**
 * ADR-059 D8g §7 and design §5: every branch of the publish-before-anchoring gate, over real MPF tries. Jobs run on
 * the calling thread, so each call shows its outcome at once; the clock is the test's.
 */
class AnchorPublicationGateTest {
    private static final Logger LOG = LoggerFactory.getLogger(AnchorPublicationGateTest.class);
    private static final String CHAIN = "gate-chain";
    private static final byte[] GENESIS = new byte[32];
    private static final List<String> PREFIXES = List.of("ap/claim/", "ap/used/");
    private static final DisclosureRules RULES = DisclosureRules.of(List.of(DisclosureRule.prefix("ap/claim/")));
    private static final Point EMPTY = new Point(0, new byte[32]);

    @TempDir
    Path dir;

    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final List<AutoCloseable> closing = new ArrayList<>();
    private final Backing a = new Backing(false);
    private final Backing b = new Backing(false);
    private final Backing c = new Backing(false);
    private PublishedStateChain leaderChain;
    private PublishedStateChain memberChain;

    @BeforeEach
    void chains() {
        leaderChain = chain("leader");
        memberChain = chain("member");
        for (int i = 0; i < 6; i++) {
            Random same = new Random(40 + i);
            leaderChain.randomBlock(same, 30, PREFIXES);
            memberChain.randomBlock(new Random(40 + i), 30, PREFIXES);
        }
    }

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable resource : closing.reversed()) {
            resource.close();
        }
    }

    // ------------------------------------------------------------------ member (option B, D4)

    @Test
    void aMemberSignsOnlyBytesItReadBackFromMinRetrievableStoresAndCachesOnlyVerified() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        Ready ready = publish(leader, 4);
        PublicationPointerV1 pointer = leader.pointerForRound(ready);
        assertThat(a.objects).hasSize(1);
        assertThat(b.objects).hasSize(1);

        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        assertThat(member.check(EMPTY, point(memberChain, 4), pointer).verdict()).isEqualTo(Verdict.SIGN);
        // The verdict is cached: an outage afterwards changes nothing for the verified bytes.
        a.down.set(true);
        assertThat(member.check(EMPTY, point(memberChain, 4), pointer).verdict()).isEqualTo(Verdict.SIGN);
    }

    @Test
    void aReadFailureStaysPendingWithBackoffAndIsNeverCached() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        PublicationPointerV1 pointer = leader.pointerForRound(publish(leader, 3));
        b.down.set(true);
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        Check first = member.check(EMPTY, point(memberChain, 3), pointer);
        assertThat(first.verdict()).isEqualTo(Verdict.PENDING);
        assertThat(first.reason()).contains("1 of 2");
        // The store is back, but the backoff (30 s) has not elapsed: still pending, no new read.
        b.down.set(false);
        assertThat(member.check(EMPTY, point(memberChain, 3), pointer).verdict()).isEqualTo(Verdict.PENDING);
        clock.addAndGet(AnchorPublicationGate.BACKOFF_MIN_MS);
        assertThat(member.check(EMPTY, point(memberChain, 3), pointer).verdict()).isEqualTo(Verdict.SIGN);
        assertThat(AnchorPublicationGate.backoff(1)).isEqualTo(30_000);
        assertThat(AnchorPublicationGate.backoff(2)).isEqualTo(60_000);
        assertThat(AnchorPublicationGate.backoff(9)).isEqualTo(300_000);
    }

    @Test
    void aPointerNamingOtherBytesIsRefusedEveryTime() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        PublicationPointerV1 honest = leader.pointerForRound(publish(leader, 4));
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        PublicationPointerV1 wrongHash = PublicationPointerV1.of(new ObjectDigest(new byte[32], honest.size(),
                new byte[] {1}), EMPTY.root(), false);
        Check refused = member.check(EMPTY, point(memberChain, 4), wrongHash);
        assertThat(refused.verdict()).isEqualTo(Verdict.REFUSED);
        assertThat(refused.reason()).contains("PUBLICATION_MISMATCH");
        // Not cached: the honest pointer is still signed, and the wrong one is still refused afterwards.
        assertThat(member.check(EMPTY, point(memberChain, 4), honest).verdict()).isEqualTo(Verdict.SIGN);
        assertThat(member.check(EMPTY, point(memberChain, 4), wrongHash).verdict()).isEqualTo(Verdict.REFUSED);
        // A CID that is not the member's in-house CID of its own bytes is refused too.
        PublicationPointerV1 wrongCid = new PublicationPointerV1(honest.contentHash(), honest.size(),
                List.of(new byte[] {1, 2, 3}), List.of(), honest.baseRoot(), Optional.empty(), Optional.empty());
        assertThat(member.check(EMPTY, point(memberChain, 4), wrongCid).verdict()).isEqualTo(Verdict.REFUSED);
        assertThat(member.statusMap()).containsEntry("publicationMismatches", 3L);
    }

    @Test
    void aKuboCidMismatchMakesOnlyThatIpfsTargetUnavailable() throws Exception {
        Backing kubo = new Backing(true);
        kubo.reportedCid = "bafkreiwrongwrongwrongwrongwrongwrongwrongwrongwrongwrongwr";
        List<PublicationStores.Target> three = List.of(target("a", a), target("b", b), target("k", kubo));
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, three);
        Ready ready = publish(leader, 4);
        PublicationPointerV1 pointer = leader.pointerForRound(ready);
        assertThat(pointer.cids()).hasSize(1);
        assertThat(leader.statusMap().get("cidMismatch")).isEqualTo(List.of("k"));
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, List.of(target("a", a),
                target("b", b), target("k", kubo)));
        assertThat(member.check(EMPTY, point(memberChain, 4), pointer).verdict()).isEqualTo(Verdict.SIGN);
    }

    @Test
    void theOverrideLowersTheFloorToOneNeverZeroAndOnlyForMatchingBytes() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        PublicationPointerV1 pointer = leader.pointerForRound(publish(leader, 5));
        b.down.set(true);
        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        assertThat(member.check(EMPTY, point(memberChain, 5), pointer).verdict()).isEqualTo(Verdict.PENDING);
        assertThatThrownBy(() -> member.setOverride(clock.get() + AnchorPublicationGate.OVERRIDE_MAX_MS + 1, "x"))
                .hasMessageContaining("24 hours");
        assertThatThrownBy(() -> member.setOverride(clock.get() - 1, "x")).hasMessageContaining("24 hours");
        assertThatThrownBy(() -> member.setOverride(clock.get() + 60_000, " ")).hasMessageContaining("reason");
        member.setOverride(clock.get() + 3_600_000, "store b outage, incident 7");
        assertThat(member.effectiveMinRetrievable()).isEqualTo(1);
        clock.addAndGet(AnchorPublicationGate.BACKOFF_MIN_MS);
        assertThat(member.check(EMPTY, point(memberChain, 5), pointer).verdict()).isEqualTo(Verdict.SIGN);
        assertThat(member.statusMap()).containsEntry("overriddenSignatures", 1L).containsEntry("overrideActive", true);
        // Still only for this member's own bytes.
        PublicationPointerV1 other = PublicationPointerV1.of(new ObjectDigest(new byte[32], 1, new byte[] {1}),
                EMPTY.root(), false);
        assertThat(member.check(EMPTY, point(memberChain, 5), other).verdict()).isEqualTo(Verdict.REFUSED);
        // With zero stores up, the override never signs.
        a.down.set(true);
        AnchorPublicationGate fresh = gate(memberChain, "member-2", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        fresh.setOverride(clock.get() + 3_600_000, "both down");
        assertThat(fresh.check(EMPTY, point(memberChain, 5), pointer).verdict()).isEqualTo(Verdict.PENDING);
        // It expires by itself.
        clock.addAndGet(3_600_001);
        assertThat(member.effectiveMinRetrievable()).isEqualTo(2);
        assertThat(member.clearOverride()).isFalse();
    }

    // ------------------------------------------------------------------ leader (D1, G1)

    @Test
    void d1TheLeaderKeepsItsPinnedTargetWhileMembersVerifyAndAbandonsItOnlyAfterTwiceTheVerifyTimeout()
            throws Exception {
        AnchorPublicationSettings settings = settings(2);
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings, 0, List.of(target("a", a),
                target("b", b)));
        Ready first = publish(leader, 4);
        // The tip moves on (publish interval shorter than the members' verify time): the target stays pinned.
        for (long tip = 5; tip <= 6; tip++) {
            clock.addAndGet(settings.verifyTimeoutMs() / 2);
            assertThat(leader.leaderTarget(EMPTY, 0, tip, true, OptionalLong.empty()))
                    .hasValueSatisfying(ready -> assertThat(ready.target().height()).isEqualTo(4));
        }
        // Confirmed on L1: the next target is computed only now, from the new base.
        Point anchored = point(leaderChain, 4);
        assertThat(leader.leaderTarget(anchored, 4, 6, true, OptionalLong.empty()))
                .hasValueSatisfying(ready -> {
                    assertThat(ready.base().height()).isEqualTo(4);
                    assertThat(ready.target().height()).isEqualTo(6);
                });
        // Not confirmed within 2 x verify-timeout: abandoned, and re-pinned at the tip.
        AnchorPublicationGate other = gate(leaderChain, "leader-2", settings, 0, List.of(target("a", a),
                target("b", b)));
        assertThat(other.leaderTarget(EMPTY, 0, 3, true, OptionalLong.empty())).isPresent();
        clock.addAndGet(2 * settings.verifyTimeoutMs() + 1);
        assertThat(other.leaderTarget(EMPTY, 0, 6, true, OptionalLong.empty()))
                .hasValueSatisfying(ready -> assertThat(ready.target().height()).isEqualTo(6));
        assertThat(first.target().height()).isEqualTo(4);
    }

    @Test
    void g1TheLeaderCatchesUpInStepsUnderTheCapAndTheHintComesFirst() throws Exception {
        long whole = changeSetBytes(leaderChain, EMPTY, point(leaderChain, 6));
        long cap = whole / 3;
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b)), cap);
        Point base = EMPTY;
        long anchored = 0;
        int steps = 0;
        while (anchored < 6) {
            Ready ready = leader.leaderTarget(base, anchored, 6, true, OptionalLong.empty()).orElseThrow();
            assertThat(ready.export().digest().size()).isLessThanOrEqualTo(Math.max(cap,
                    changeSetBytes(leaderChain, base, point(leaderChain, base.height() + 1))));
            assertThat(ready.target().height()).isGreaterThan(base.height());
            base = ready.target();
            anchored = base.height();
            steps++;
        }
        assertThat(steps).isGreaterThan(1);
        // Trigger (c): the hint (a resume height) is anchored before the tip.
        AnchorPublicationGate hinted = gate(leaderChain, "hinted", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        assertThat(hinted.leaderTarget(point(leaderChain, 2), 2, 6, true, OptionalLong.of(3)))
                .hasValueSatisfying(ready -> assertThat(ready.target().height()).isEqualTo(3));
    }

    @Test
    void aPublicationOutageLeavesNoTargetReadyAndRetriesWithBackoff() throws Exception {
        a.down.set(true);
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty())).isEmpty();
        assertThat(leader.statusMap()).containsEntry("targetState", "FAILED").containsEntry("publicationFailures",
                1L);
        a.down.set(false);
        assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty())).isEmpty();
        clock.addAndGet(AnchorPublicationGate.BACKOFF_MIN_MS);
        assertThat(leader.leaderTarget(EMPTY, 0, 4, true, OptionalLong.empty())).isPresent();
    }

    // ------------------------------------------------------------------ checkpoints and attestation (G8)

    @Test
    void g8FieldSevenOnlyInTheFirstTwoRoundsOfAtMostThreeTargetsAndNeverOnACatchUpStep() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, List.of(target("a", a),
                target("b", b)));
        // The advance 0 -> 2 crosses the interval (K = 2): its root is a checkpoint root, leased when built.
        Ready toTwo = publish(leader, 2);
        leader.tick(2); // the advance is L1-stable: export, publish, read back
        assertThat(leader.worker().newestReadyCheckpoint()).isPresent();
        leader.anchored(2, toTwo.target().root());
        Point two = point(leaderChain, 2);
        Ready next = leader.leaderTarget(two, 2, 3, true, OptionalLong.empty()).orElseThrow();
        assertThat(leader.pointerForRound(next).attestation()).isPresent();
        assertThat(leader.pointerForRound(next).attestation()).isPresent();
        assertThat(leader.pointerForRound(next).attestation()).isEmpty(); // a third round: omitted
        // Two more targets may try; the fourth gives up (the next checkpoint supersedes it).
        for (long height = 4; height <= 6; height++) {
            Ready later = new Ready(two, point(leaderChain, height), next.export(), false);
            boolean attached = leader.pointerForRound(later).attestation().isPresent();
            assertThat(attached).as("target " + height).isEqualTo(height < 6);
        }
        // A catch-up step never carries it.
        AnchorPublicationGate fresh = gate(leaderChain, "fresh", settings(2), 2, List.of(target("a", a),
                target("b", b)));
        publish(fresh, 2);
        fresh.tick(2);
        Ready catchUp = new Ready(two, point(leaderChain, 3), next.export(), true);
        assertThat(fresh.pointerForRound(catchUp).attestation()).isEmpty();
    }

    @Test
    void aMemberSignsAnAttestationOfItsOwnExportRefusesAnotherAndHasNoExportForAnUnknownCheckpoint()
            throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, List.of(target("a", a),
                target("b", b)));
        Ready toTwo = publish(leader, 2);
        leader.tick(2);
        leader.anchored(2, toTwo.target().root());
        Point two = point(leaderChain, 2);
        Ready next = leader.leaderTarget(two, 2, 3, true, OptionalLong.empty()).orElseThrow();
        PublicationPointerV1 attested = leader.pointerForRound(next);
        assertThat(attested.attestation()).isPresent();

        AnchorPublicationGate member = gate(memberChain, "member", settings(2), 2, List.of(target("a", a),
                target("b", b)));
        // Without a lease (a restart lost it): NO_EXPORT, no signature.
        assertThat(member.check(two, point(memberChain, 3), attested).verdict()).isEqualTo(Verdict.NO_EXPORT);
        // With the lease taken when verifyAdvance passed: its own export is made on demand and matches.
        member.advanceVerified(0, point(memberChain, 2));
        assertThat(member.check(two, point(memberChain, 3), attested).verdict()).isEqualTo(Verdict.SIGN);
        // A different manifest is refused.
        PublicationPointerV1.Attestation forged = new PublicationPointerV1.Attestation(two.root(), new byte[32], 9,
                new byte[] {1});
        PublicationPointerV1 bad = PublicationPointerV1.of(next.export().digest(), two.root(), false)
                .withAttestation(forged);
        assertThat(member.check(two, point(memberChain, 3), bad).verdict()).isEqualTo(Verdict.REFUSED);
        // The confirmed advance attests the checkpoint on the member too.
        member.signedAttestation(3, attested.attestation().get());
        member.anchored(3, point(memberChain, 3).root());
        assertThat(member.worker().statusMap()).containsEntry("attestedCheckpointHeight", 2L);
    }

    @Test
    void g8AnUnattestableCheckpointDelaysAnchoringByAtMostTheBoundedRounds() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 2, List.of(target("a", a),
                target("b", b)));
        publish(leader, 2);
        leader.tick(2);
        Point two = point(leaderChain, 2);
        int roundsWithFieldSeven = 0;
        int rounds = 0;
        // Every member answers NO_EXPORT, so each round carrying field 7 fails; rounds without it succeed at once.
        for (long target = 3; target <= 6; target++) {
            Ready ready = new Ready(two, point(leaderChain, target), leader.worker().exportChangeSet(two,
                    point(leaderChain, target)), false);
            while (true) {
                rounds++;
                if (leader.pointerForRound(ready).attestation().isPresent()) {
                    roundsWithFieldSeven++;
                    continue; // a failed round
                }
                break; // anchored without field 7
            }
        }
        assertThat(roundsWithFieldSeven).isEqualTo(AnchorPublicationGate.ATTESTATION_ROUNDS_PER_TARGET
                * AnchorPublicationGate.ATTESTATION_MAX_TARGETS);
        assertThat(rounds - 4).isEqualTo(roundsWithFieldSeven);
    }

    // ------------------------------------------------------------------ backfill (G6) and the reduced label (R16)

    @Test
    void backfillRepublishesEveryRecordedChangeSetAndClearsTheReducedGuarantee() throws Exception {
        PublicationStores.Target independent = PublicationTestStores.target("c", c, true);
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b), independent));
        c.down.set(true);
        Ready ready = publish(leader, 4);
        assertThat(c.objects).isEmpty();
        leader.worker().backfill();
        assertThat(leader.status().independentStoreLagging()).isTrue();
        assertThat(leader.status().backfillPending()).isFalse();
        c.down.set(false);
        leader.worker().backfill();
        assertThat(c.objects).containsKey(ready.export().key());
        assertThat(leader.status().independentStoreLagging()).isFalse();
        // An attested checkpoint above it ends its backfill duty.
        leader.worker().checkpointAttested(5, point(leaderChain, 5).root());
        c.objects.clear();
        leader.worker().backfill();
        assertThat(c.objects).isEmpty();
        assertThat(leader.status().independentStoreLagging()).isFalse();
    }

    @Test
    void backfillAfterAnOverrideRestoresMinRetrievable() throws Exception {
        AnchorPublicationGate leader = gate(leaderChain, "leader", settings(2), 0, List.of(target("a", a),
                target("b", b)));
        leader.setOverride(clock.get() + 3_600_000, "b down");
        b.down.set(true);
        Ready ready = publish(leader, 3);
        leader.worker().backfill();
        assertThat(leader.status().backfillPending()).isTrue();
        assertThat(leader.status().overrideUntilMs()).isPresent();
        b.down.set(false);
        leader.clearOverride();
        leader.worker().backfill();
        assertThat(b.objects).containsKey(ready.export().key());
        assertThat(leader.status().backfillPending()).isFalse();
    }

    // ------------------------------------------------------------------ helpers

    private Ready publish(AnchorPublicationGate leader, long height) {
        return leader.leaderTarget(EMPTY, 0, height, true, OptionalLong.empty()).orElseThrow();
    }

    private PublishedStateChain chain(String name) {
        PublishedStateChain chain = new PublishedStateChain(CHAIN, dir.resolve(name), GENESIS);
        closing.add(chain);
        return chain;
    }

    private static Point point(PublishedStateChain chain, long height) {
        return new Point(height, chain.root(height));
    }

    private PublicationStores.Target target(String alias, Backing backing) {
        return PublicationTestStores.target(alias, backing, false);
    }

    private AnchorPublicationSettings settings(int minRetrievable) {
        return new AnchorPublicationSettings(true, false, true, minRetrievable, List.of(), true, 600_000, 600_000,
                false, false, OptionalLong.empty());
    }

    private AnchorPublicationGate gate(PublishedStateChain chain, String name, AnchorPublicationSettings settings,
                                       long checkpointInterval, List<PublicationStores.Target> targets)
            throws Exception {
        return gate(chain, name, settings, checkpointInterval, targets, AnchorPublicationGate.STEP_CAP_BYTES);
    }

    private AnchorPublicationGate gate(PublishedStateChain chain, String name, AnchorPublicationSettings settings,
                                       long checkpointInterval, List<PublicationStores.Target> targets, long cap)
            throws Exception {
        PublicationIdentity identity = new PublicationIdentity(CHAIN, GENESIS, "writer", "mpf-blake2b256-v1",
                chain.store().stateCommitmentIdentity().profile().formatFingerprint());
        Path spool = Files.createDirectories(dir.resolve("spool-" + name));
        StatePublicationWorker worker = new StatePublicationWorker(CHAIN, identity, RULES, checkpointInterval,
                chain.store().stateExporter(), new PublicationStores(targets), false, settings.minRetrievable(),
                spool, Runnable::run, clock::get, LOG);
        Map<String, Long> longs = new HashMap<>();
        Map<String, byte[]> bytes = new HashMap<>();
        AnchorPublicationGate gate = new AnchorPublicationGate(CHAIN, worker, settings, Runnable::run, clock::get,
                height -> chain.store().block(height).map(block -> block.stateRoot()).orElse(null),
                new AnchorPublicationGate.Meta() {
                    @Override
                    public long getLong(String key, long fallback) {
                        return longs.getOrDefault(key, fallback);
                    }

                    @Override
                    public byte[] getBytes(String key) {
                        return bytes.get(key);
                    }

                    @Override
                    public void put(Map<String, Long> l, Map<String, byte[]> b) {
                        longs.putAll(l);
                        bytes.putAll(b);
                    }
                }, LOG, cap);
        closing.add(gate);
        return gate;
    }

    private static long changeSetBytes(PublishedStateChain chain, Point base, Point target) {
        PublicationIdentity identity = new PublicationIdentity(CHAIN, GENESIS, "writer", "mpf-blake2b256-v1",
                chain.store().stateCommitmentIdentity().profile().formatFingerprint());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        chain.store().stateExporter().writeChangeSet(identity, RULES, base.height(), base.root(), target.height(),
                target.root(), out);
        assertThat(ChangeSets.decode(out.toByteArray()).entries()).isNotNull();
        return out.size();
    }
}
