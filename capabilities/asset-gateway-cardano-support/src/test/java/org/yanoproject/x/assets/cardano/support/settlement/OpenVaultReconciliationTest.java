package org.yanoproject.x.assets.cardano.support.settlement;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositAdmission;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_A;
import static org.yanoproject.x.assets.cardano.support.settlement.OpenVaultWorld.LANE_B;

/**
 * ADR-065 D12, D16: the reconciliation of a two-lane open vault, per lane, with held, released, malformed,
 * credited-but-unaccepted, in-flight and unattributed outputs at the one open address.
 */
class OpenVaultReconciliationTest {
    static BigInteger n(long value) {
        return BigInteger.valueOf(value);
    }

    static AssetAccounts.VaultCounters counters(long available, long lovelaceAvailable) {
        return new AssetAccounts.VaultCounters(n(available), BigInteger.ZERO, n(available), BigInteger.ZERO,
                n(lovelaceAvailable), BigInteger.ZERO, n(lovelaceAvailable), BigInteger.ZERO);
    }

    @Test
    void eachLaneIsReconciledAgainstItsOwnCustodyAndTheRestIsTheOpenVaultBucket() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        Map<Hash32, DepositRecordV1> records = new HashMap<>();
        ResolvedOutput credited = world.deposit(LANE_A, 500, 3_000_000);
        ResolvedOutput held = world.deposit(OpenVaultWorld.UNLISTED, 40, 3_000_000);
        ResolvedOutput released = world.deposit(LANE_A, 70, 2_500_000);
        ResolvedOutput malformed = world.deposit(LANE_B, 5, 2_000_000);
        ResolvedOutput inFlight = world.deposit(LANE_A, 9, 2_200_000);
        ResolvedOutput mixed = world.deposit(1_700_000, Map.of(LANE_A, n(1), OpenVaultWorld.STRAY, n(1)));
        for (DepositRecordV1 record : List.of(
                world.record(credited, 900, DepositRecordV1.Status.CREDITED, DepositAdmission.Reason.NONE),
                world.record(held, 900, DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.PENDING_LISTING),
                world.record(released, 900, DepositRecordV1.Status.UNCREDITED, DepositAdmission.Reason.RELEASED),
                world.record(malformed, 900, DepositRecordV1.Status.UNCREDITED,
                        DepositAdmission.Reason.DATUM_MALFORMED),
                world.record(mixed, 900, DepositRecordV1.Status.UNATTRIBUTED, DepositAdmission.Reason.MIXED_ASSETS))) {
            records.put(record.depositId(), record);
        }
        ResolvedOutput stray = world.add(new ResolvedOutput(PayoutWorld.outpoint(0x71, 0), world.pins.address(),
                n(1_500_000), new TreeMap<>(Map.of(OpenVaultWorld.STRAY, n(3))), Optional.empty(), Optional.empty()));
        records.put(world.record(stray, 900, DepositRecordV1.Status.UNATTRIBUTED, DepositAdmission.Reason.NOT_A_DEPOSIT)
                .depositId(), world.record(stray, 900, DepositRecordV1.Status.UNATTRIBUTED,
                DepositAdmission.Reason.NOT_A_DEPOSIT));
        List<ResolvedOutput> scan = new ArrayList<>(world.utxos.values());

        // Lane A owes its custody's 1,000,000 plus the credited 500, and that lovelace less the floor.
        VaultReconciliation.Consensus a = new VaultReconciliation.Consensus(1_000,
                counters(1_000_500, 60_000_000 + 3_000_000), id -> Optional.ofNullable(records.get(id)), List.of(),
                Set.of());
        VaultReconciliation.Consensus b = new VaultReconciliation.Consensus(1_000, counters(1_000_000, 60_000_000),
                id -> Optional.ofNullable(records.get(id)), List.of(), Set.of());
        VaultReconciliation.OpenReport report = VaultReconciliation.reconcileOpen(world.pins, List.of(
                new VaultReconciliation.OpenLane(world.laneA, a), new VaultReconciliation.OpenLane(world.laneB, b)),
                id -> Optional.ofNullable(records.get(id)), new VaultReconciliation.L1Scan(Optional.of(
                new VaultReconciliation.L1Point(10, "ab".repeat(32))), scan, true), 1_000);

        assertThat(report.lanes()).extracting(VaultReconciliation.Report::verdict)
                .containsExactly(VaultReconciliation.Verdict.BALANCED, VaultReconciliation.Verdict.BALANCED);
        VaultReconciliation.Unit laneAsset = report.lanes().getFirst().units().getFirst();
        assertThat(laneAsset.accepted()).isEqualTo(n(1_000_000));
        assertThat(laneAsset.creditedUnaccepted()).isEqualTo(n(500));
        assertThat(report.lanes().get(1).units().getFirst().accepted()).isEqualTo(n(1_000_000));

        Map<String, BigInteger> bucket = new TreeMap<>();
        report.bucket().units().forEach(unit -> bucket.put(unit.unit(), unit.l1Total()));
        assertThat(report.bucket().vaultId()).isEqualTo(OpenVaultWorld.OPEN_ID);
        assertThat(bucket).containsEntry("lovelace:held", n(3_000_000))
                .containsEntry("lovelace:released", n(2_500_000))
                .containsEntry("lovelace:malformed", n(2_000_000))
                .containsEntry("lovelace:in-flight", n(2_200_000))
                .containsEntry("lovelace:unattributed", n(1_700_000 + 1_500_000));
        assertThat(report.bucket().verdict()).isEqualTo(VaultReconciliation.Verdict.BALANCED);

        // A shortfall in one lane is that lane's alone: the other lane and the bucket are unaffected.
        VaultReconciliation.Consensus short_ = new VaultReconciliation.Consensus(1_000,
                counters(1_000_600, 60_000_000 + 3_000_000), id -> Optional.ofNullable(records.get(id)), List.of(),
                Set.of());
        VaultReconciliation.OpenReport discrepancy = VaultReconciliation.reconcileOpen(world.pins, List.of(
                new VaultReconciliation.OpenLane(world.laneA, short_), new VaultReconciliation.OpenLane(world.laneB, b)),
                id -> Optional.ofNullable(records.get(id)), new VaultReconciliation.L1Scan(Optional.of(
                new VaultReconciliation.L1Point(10, "ab".repeat(32))), scan, true), 1_000);
        assertThat(discrepancy.lanes()).extracting(VaultReconciliation.Report::verdict)
                .containsExactly(VaultReconciliation.Verdict.DISCREPANCY, VaultReconciliation.Verdict.BALANCED);
    }

    static VaultReconciliation.L1Scan scan(List<ResolvedOutput> outputs) {
        return new VaultReconciliation.L1Scan(Optional.of(new VaultReconciliation.L1Point(10, "ab".repeat(32))),
                outputs, true);
    }

    /**
     * Q8: a lane's sole holder of 100 tokens exits by BalanceExit in EXIT. Custody on L1 drops to the floor while the
     * frozen counters still owe 100; the recorded redemption nets it out, so the lane balances. Without it, a deficit.
     */
    @Test
    void aCompletedBalanceExitIsNettedOutOfTheFrozenLiabilities() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        ResolvedOutput after = new ResolvedOutput(PayoutWorld.outpoint(0x72, 0), world.pins.address(),
                n(OpenVaultWorld.FLOOR), new TreeMap<>(), Optional.of(new org.yanoproject.x.assets.contracts
                .LaneContinuationV1(OpenVaultWorld.LANE_A_ID, List.of(Hash32.of(PayoutWorld.filled(32, 9)))).encode()),
                Optional.empty());
        AssetAccounts.VaultCounters frozen = counters(100, 1_500_000);
        VaultReconciliation.Consensus netted = new VaultReconciliation.Consensus(1_000, frozen, id -> Optional.empty(),
                List.of(), Set.of(), n(100), n(1_500_000), Optional.of(Set.of()));
        VaultReconciliation.Report balanced = VaultReconciliation.reconcile(VaultReconciliation.Vault.of(world.laneA),
                netted, scan(List.of(after)));
        assertThat(balanced.verdict()).isEqualTo(VaultReconciliation.Verdict.BALANCED);
        VaultReconciliation.Report deficit = VaultReconciliation.reconcile(VaultReconciliation.Vault.of(world.laneA),
                new VaultReconciliation.Consensus(1_000, frozen, id -> Optional.empty(), List.of(), Set.of()),
                scan(List.of(after)));
        assertThat(deficit.verdict()).isEqualTo(VaultReconciliation.Verdict.DISCREPANCY);
    }

    /** Q8 for a dedicated vault (059-D8g §6): the same netting. */
    @Test
    void aDedicatedVaultsCompletedBalanceExitIsNettedToo() {
        PayoutWorld world = new PayoutWorld(PayoutWorld.TOKEN);
        ResolvedOutput floor = new ResolvedOutput(PayoutWorld.outpoint(0x73, 0), world.pins.vaultAddress(),
                n(PayoutWorld.FLOOR), new TreeMap<>(), Optional.of(new byte[] {(byte) 0xd8, 0x7a, (byte) 0x81,
                (byte) 0x80}), Optional.empty());
        AssetAccounts.VaultCounters frozen = counters(100, 1_500_000);
        assertThat(VaultReconciliation.reconcile(VaultReconciliation.Vault.of(world.pins),
                new VaultReconciliation.Consensus(1_000, frozen, id -> Optional.empty(), List.of(), Set.of(), n(100),
                        n(1_500_000), Optional.empty()), scan(List.of(floor))).verdict())
                .isEqualTo(VaultReconciliation.Verdict.BALANCED);
    }

    /**
     * Q11 (O3): lane B's payout on a shard does not explain lane A's shortfall. Only claims whose nullifiers explain
     * the live root count as in flight, and they count for their own lane.
     */
    @Test
    void anotherLanesPayoutNeverMasksALanesShortfall() {
        OpenVaultWorld world = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        int shard = 4;
        ClaimLeafV1 paidB = world.claim(LANE_B, shard, 1);
        ClaimLeafV1 reservedA = world.claim(LANE_A, shard, 2);
        ShardMirror live = ShardMirror.of(shard, List.of(paidB.claimId()));
        Hash32 root = Hash32.of(live.root());
        // The live lane continuations name lane B's paid claim; lane A's reserved claim is named by none.
        assertThat(VaultReconciliation.attribute(shard, root, List.of(),
                List.of(List.of(reservedA.claimId()), List.of(paidB.claimId()))))
                .contains(Set.of(paidB.claimId()));
        assertThat(VaultReconciliation.attribute(shard, root, List.of(), List.of(List.of(reservedA.claimId()))))
                .isEmpty();
        Set<Hash32> pending = Set.of(paidB.claimId());
        List<ResolvedOutput> custody = new ArrayList<>(world.custody);
        // Lane A is short by its reserved claim's quantity: custody holds 1,000,000, the counters owe 1,000,000 plus
        // the reserved claim. Lane B's paid claim already left its custody.
        long a = reservedA.value().quantityOf(LANE_A).longValueExact();
        long b = paidB.value().quantityOf(LANE_B).longValueExact();
        VaultReconciliation.Consensus laneA = new VaultReconciliation.Consensus(1_000, new AssetAccounts.VaultCounters(
                n(1_000_000 + a), BigInteger.ZERO, n(1_000_000), n(a), n(60_000_000), BigInteger.ZERO,
                n(60_000_000 - 1_500_000), n(1_500_000)), id -> Optional.empty(), List.of(reservedA), Set.of(),
                BigInteger.ZERO, BigInteger.ZERO, Optional.of(pending));
        VaultReconciliation.Consensus laneB = new VaultReconciliation.Consensus(1_000, new AssetAccounts.VaultCounters(
                n(1_000_000), BigInteger.ZERO, n(1_000_000 - b), n(b), n(60_000_000), BigInteger.ZERO,
                n(60_000_000 - 1_500_000), n(1_500_000)), id -> Optional.empty(), List.of(paidB), Set.of(),
                BigInteger.ZERO, BigInteger.ZERO, Optional.of(pending));
        List<ResolvedOutput> l1 = new ArrayList<>();
        for (ResolvedOutput out : custody) {
            // Lane B's continuation paid b tokens and 1.5 ADA out.
            boolean laneBCont = out.assets().containsKey(LANE_B);
            l1.add(laneBCont ? new ResolvedOutput(out.outpoint(), out.address(), out.lovelace().subtract(n(1_500_000)),
                    new TreeMap<>(Map.of(LANE_B, n(1_000_000 - b))), out.inlineDatum(), Optional.empty()) : out);
        }
        VaultReconciliation.OpenReport report = VaultReconciliation.reconcileOpen(world.pins, List.of(
                new VaultReconciliation.OpenLane(world.laneA, laneA), new VaultReconciliation.OpenLane(world.laneB,
                        laneB)), id -> Optional.empty(), scan(l1), 1_000);
        assertThat(report.lanes().getFirst().verdict()).isEqualTo(VaultReconciliation.Verdict.DISCREPANCY);
        assertThat(report.lanes().get(1).verdict()).isEqualTo(VaultReconciliation.Verdict.IN_FLIGHT);
    }
}
