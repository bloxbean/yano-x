package org.yanoproject.x.assets.cardano.support.settlement;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetAccounts;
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
}
