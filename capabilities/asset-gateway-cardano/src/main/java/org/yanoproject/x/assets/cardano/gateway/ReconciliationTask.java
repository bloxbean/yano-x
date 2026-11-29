package org.yanoproject.x.assets.cardano.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ProgrammableSettlement;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.VaultReconciliation;
import org.yanoproject.x.assets.cardano.support.settlement.VaultReconciliation.Report;
import org.yanoproject.x.assets.cardano.support.settlement.VaultReconciliation.Verdict;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.LaneContinuationV1;
import org.yanoproject.x.assets.contracts.LaneTopUpV1;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongSupplier;

/**
 * This node's periodic L1 reconciliation (ADR-059 D15), read-only and node-local: per vault it scans every output at
 * the vault address in its own L1 view, reads the vault's counters, deposit records and {@code RESERVED} claims from
 * committed state, and the shards' live nullifier roots, and reports {@link VaultReconciliation} per unit.
 *
 * <p>The two sides are read at one point: the committed height and the L1 view's applied point, slot <b>and</b> block
 * hash, are read before and after the scan, and a pass whose state moved under it is read again (at most
 * {@link #ATTEMPTS} times) and otherwise reported {@code UNAVAILABLE}, never compared across two points. A view that
 * cannot name its applied point (no slot, or no block hash) is {@code UNAVAILABLE}, never a {@code DISCREPANCY}, and
 * so is any other unavailable read, so a partial or unnamed view never alerts.
 *
 * <p><b>Outputs.</b> The latest reports ({@link #lastReports()}); the {@link TaskProduct#RECONCILIATION} executor
 * snapshot (a {@code DISCREPANCY} pass is a terminal {@code CONFLICT} failure, an {@code UNAVAILABLE} one retryable)
 * in the app-chain status and metrics; a WARN line per discrepant vault with its explanation, and an INFO line when a
 * vault's verdict changes; and, when {@code reconciliation.report-file} is set, the whole report as JSON, replaced
 * atomically each pass. It never writes consensus state: on a discrepancy the runbook's governed {@code PAUSE} is the
 * members' decision (D15).
 */
final class ReconciliationTask {
    private static final Logger LOG = LoggerFactory.getLogger(ReconciliationTask.class);
    static final int ATTEMPTS = 3;

    private final NodeL1View l1;
    private final CommittedClaims committed;
    private final List<VaultPins> vaults;
    private final Optional<Path> reportFile;
    private final LongSupplier clock;
    private final TaskProduct product = new TaskProduct(TaskProduct.RECONCILIATION);
    private final Map<Hash32, Verdict> verdicts = new HashMap<>();
    private volatile List<Report> last = List.of();

    /** ADR-065: the open vault, reconciled per listed lane with one open-vault bucket; empty without one. */
    private final Optional<AssetSettlementSettings> openVault;
    private List<String> lastDoctor = List.of();

    ReconciliationTask(NodeL1View l1, CommittedClaims committed, List<VaultPins> vaults, Optional<Path> reportFile,
                       LongSupplier clock) {
        this(l1, committed, vaults, reportFile, clock, Optional.empty());
    }

    ReconciliationTask(NodeL1View l1, CommittedClaims committed, List<VaultPins> vaults, Optional<Path> reportFile,
                       LongSupplier clock, Optional<AssetSettlementSettings> openVault) {
        this.openVault = openVault.filter(settings -> settings.openVault().isPresent());
        this.l1 = Objects.requireNonNull(l1, "l1");
        this.committed = Objects.requireNonNull(committed, "committed");
        this.vaults = List.copyOf(vaults);
        this.reportFile = Objects.requireNonNull(reportFile, "report file");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    TaskProduct product() {
        return product;
    }

    List<Report> lastReports() {
        return last;
    }

    /** One pass over every vault; returns one line per vault. */
    synchronized String runOnce() {
        List<Report> reports = new ArrayList<>();
        for (VaultPins pins : vaults) {
            Report report;
            try {
                report = reconcile(pins);
            } catch (RuntimeException failure) {
                report = Report.unavailable(pins.vaultId(), pins.asset(), "the pass failed: " + failure);
            }
            reports.add(report);
            log(report);
        }
        if (openVault.isPresent()) {
            try {
                // ADR-065 C7: the doctor check of the bootstraps, logged when it changes.
                List<String> warnings = OpenVaultDoctor.check(openVault.get().openVault().orElseThrow().pins(), l1,
                        committed);
                if (!warnings.equals(lastDoctor)) warnings.forEach(warning -> LOG.warn("{}", warning));
                lastDoctor = warnings;
            } catch (RuntimeException unavailable) {
                // The doctor reads only; an unavailable view is told by the reports below.
            }
            List<Report> open;
            try {
                open = reconcileOpen(openVault.get());
            } catch (RuntimeException failure) {
                OpenVaultPins pins = openVault.get().openVault().orElseThrow().pins();
                open = List.of(Report.unavailable(pins.openVaultId(), AssetId.ADA, "the pass failed: " + failure));
            }
            for (Report report : open) {
                reports.add(report);
                log(report);
            }
        }
        last = List.copyOf(reports);
        boolean conflict = reports.stream().anyMatch(report -> report.verdict() == Verdict.DISCREPANCY);
        boolean unavailable = reports.stream().anyMatch(report -> report.verdict() == Verdict.UNAVAILABLE);
        product.record(conflict ? TaskProduct.Pass.CONFLICT
                : unavailable ? TaskProduct.Pass.WAITING : TaskProduct.Pass.ACTED);
        reportFile.ifPresent(this::write);
        return String.join("; ", reports.stream().map(report -> "vault " + report.vaultId() + " "
                + report.verdict()).toList());
    }

    private Report reconcile(VaultPins pins) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            Optional<SettlementQueries.CountersView> before = committed.counters(pins.vaultId());
            Optional<VaultReconciliation.L1Point> pointBefore = l1.appliedPoint();
            if (before.isEmpty()) return unavailable(pins, "the committed counters are unavailable");
            if (pointBefore.isEmpty()) {
                return unavailable(pins, "the L1 view names no applied point (slot and block hash)");
            }
            Optional<List<ResolvedOutput>> outputs = l1.scan(pins.vaultAddress());
            if (outputs.isEmpty()) return unavailable(pins, "the L1 view could not read the whole vault address");
            Optional<CommittedClaims.Index> index = committed.index();
            if (index.isEmpty()) return unavailable(pins, "the committed claim index is unavailable");
            Optional<List<SettlementRecords.EscapeRedemptionV1>> redemptions = committed.redemptions();
            if (redemptions.isEmpty()) return unavailable(pins, "the recorded balance exits are unavailable");
            List<SettlementRecords.EscapeRedemptionV1> redeemed = redemptions.get().stream()
                    .filter(r -> r.vaultId().equals(pins.vaultId())).toList();
            Map<Hash32, Optional<DepositRecordV1>> records = new HashMap<>();
            for (ResolvedOutput out : outputs.get()) {
                if (PayoutTxBuilder.accepted(out, pins)) continue;
                // ADR-061 D6: a CIP-113 deposit's record is keyed by its origin, and only deposit-shaped outputs
                // carry one.
                Optional<Hash32> id = pins.cip113() ? ProgrammableSettlement.depositIdOf(pins, out)
                        : Optional.of(GatewayIds.depositId(pins.vaultId(), out.outpoint().txId(),
                        out.outpoint().index()));
                if (id.isEmpty()) continue;
                Hash32 depositId = id.get();
                Optional<Optional<DepositRecordV1>> record = committed.depositLookup(depositId);
                if (record.isEmpty()) return unavailable(pins, "a committed deposit record is unavailable");
                records.put(depositId, record.get());
            }
            Set<Integer> ahead = new TreeSet<>();
            for (int shard = 0; shard < SettlementBatchV1.SHARDS; shard++) {
                Optional<Hash32> root = l1.shard(pins, shard).flatMap(ResolvedOutput::inlineDatum)
                        .flatMap(GatewayDatums::shardDatum).map(GatewayDatums.ShardDatum::nullifierRoot);
                // A shard not on L1 (not bootstrapped) has paid nothing, so it is never ahead. A recorded balance
                // exit's escape nullifier is an insert too (Q8).
                List<Hash32> inserted = new ArrayList<>(index.get().paid(pins.vaultId(), shard));
                int s = shard;
                redeemed.stream().map(SettlementRecords.EscapeRedemptionV1::escapeNullifier)
                        .filter(id -> SettlementBatchV1.shardOf(id) == s).forEach(inserted::add);
                if (root.isPresent() && !ShardMirror.of(shard, inserted).matches(root.get())) {
                    ahead.add(shard);
                }
            }
            Optional<SettlementQueries.CountersView> after = committed.counters(pins.vaultId());
            Optional<VaultReconciliation.L1Point> pointAfter = l1.appliedPoint();
            if (pointAfter.isEmpty()) {
                return unavailable(pins, "the L1 view names no applied point (slot and block hash)");
            }
            if (after.isEmpty() || after.get().height() != before.get().height() || !pointAfter.equals(pointBefore)) {
                continue; // committed state or the L1 view moved during the scan: read both again
            }
            List<ClaimLeafV1> reserved = index.get().reserved(pins.vaultId()).stream()
                    .map(ExitRelayer.Candidate::leaf).toList();
            VaultReconciliation.Consensus consensus = new VaultReconciliation.Consensus(before.get().height(),
                    before.get().counters(), id -> records.getOrDefault(id, Optional.empty()), reserved, ahead,
                    sum(redeemed, SettlementRecords.EscapeRedemptionV1::quantity),
                    sum(redeemed, SettlementRecords.EscapeRedemptionV1::lovelace), Optional.empty());
            VaultReconciliation.L1Scan scan = new VaultReconciliation.L1Scan(pointBefore, outputs.get(), true);
            if (pins.cip113()) {
                var deployment = pins.programmable().orElseThrow().deployment();
                return VaultReconciliation.reconcileProgrammable(VaultReconciliation.Vault.of(pins), consensus, scan,
                        deployment.plbHash(), deployment.networkId());
            }
            return VaultReconciliation.reconcile(VaultReconciliation.Vault.of(pins), consensus, scan);
        }
        return unavailable(pins, "committed state or the L1 view kept moving during the scan");
    }

    /**
     * ADR-065 D12, D16: the open vault's pass. One complete scan of the open address at one named L1 point and one
     * committed height; every listed lane's counters, reserved claims and shards ahead (against the union mirror);
     * every output's record under the id the deposit observer reports. Then {@link VaultReconciliation#reconcileOpen}:
     * one report per lane and one for the open-vault bucket.
     */
    private List<Report> reconcileOpen(AssetSettlementSettings settings) {
        OpenVaultPins open = settings.openVault().orElseThrow().pins();
        Hash32 openId = open.openVaultId();
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            Optional<VaultReconciliation.L1Point> pointBefore = l1.appliedPoint();
            Optional<List<Hash32>> listed = committed.lanes();
            if (pointBefore.isEmpty() || listed.isEmpty()) {
                return openUnavailable(open, listed.orElse(List.of()), "the L1 point or the committed lanes are"
                        + " unavailable");
            }
            List<VaultPins> lanes = OpenVaultLanes.lanes(settings, committed);
            if (lanes.size() != listed.get().size()) {
                // Q10 (O2): a listed lane whose registry entry this node cannot resolve is never left out.
                return openUnavailable(open, listed.get(), "a listed lane's registry entry cannot be resolved");
            }
            Map<Hash32, SettlementQueries.CountersView> counters = new HashMap<>();
            Optional<Long> height = heightOf(lanes, counters);
            if (height.isEmpty()) return openUnavailable(open, listed.get(), "lane counters unavailable");
            if (height.get() < 0) continue; // committed state moved between the lanes' reads
            Optional<List<ResolvedOutput>> outputs = l1.scan(open.address());
            Optional<CommittedClaims.Index> index = committed.index();
            Optional<List<SettlementRecords.EscapeRedemptionV1>> redemptions = committed.redemptions();
            if (outputs.isEmpty() || index.isEmpty() || redemptions.isEmpty()) {
                return openUnavailable(open, listed.get(), "the open address, the claim index or the recorded"
                        + " balance exits could not be read whole");
            }
            Map<Hash32, Optional<DepositRecordV1>> records = new HashMap<>();
            boolean missing = false;
            for (ResolvedOutput out : outputs.get()) {
                if (lanes.stream().anyMatch(lane -> PayoutTxBuilder.accepted(out, lane))) continue;
                Hash32 id = out.assets().isEmpty() ? out.inlineDatum().flatMap(LaneTopUpV1::decode)
                        .map(LaneTopUpV1::laneId).orElse(open.laneOf(out.assets())) : open.laneOf(out.assets());
                Hash32 depositId = GatewayIds.depositId(id, out.outpoint().txId(), out.outpoint().index());
                Optional<Optional<DepositRecordV1>> record = committed.depositLookup(depositId);
                if (record.isEmpty()) {
                    missing = true;
                    break;
                }
                records.put(depositId, record.get());
            }
            if (missing) return openUnavailable(open, listed.get(), "a committed deposit record is unavailable");

            // Q11 (O3): the in-flight payouts of each lane are the reserved claims whose nullifiers explain the live
            // shard roots, read from the live lane continuations' paid ids, never "every reserved claim of a shard
            // that is ahead" for every lane.
            Set<Hash32> laneIds = new LinkedHashSet<>(listed.get());
            Set<Hash32> reservedIds = new java.util.HashSet<>();
            for (Hash32 lane : laneIds) {
                index.get().reserved(lane).forEach(candidate -> reservedIds.add(candidate.leaf().claimId()));
            }
            List<List<Hash32>> groups = new ArrayList<>();
            for (ResolvedOutput out : outputs.get()) {
                out.inlineDatum().flatMap(LaneContinuationV1::decode).filter(c -> !c.claimIds().isEmpty())
                        .ifPresent(c -> groups.add(c.claimIds()));
            }
            List<SettlementRecords.EscapeRedemptionV1> openRedeemed = redemptions.get().stream()
                    .filter(r -> laneIds.contains(r.vaultId())).toList();
            Set<Hash32> pendingIds = new java.util.HashSet<>();
            VaultPins any = lanes.isEmpty() ? null : lanes.getFirst();
            String unattributed = null;
            for (int shard = 0; any != null && shard < SettlementBatchV1.SHARDS; shard++) {
                Optional<Hash32> root = l1.shard(any, shard).flatMap(ResolvedOutput::inlineDatum)
                        .flatMap(GatewayDatums::shardDatum).map(GatewayDatums.ShardDatum::nullifierRoot);
                if (root.isEmpty()) continue;
                int s = shard;
                List<Hash32> inserted = new ArrayList<>(index.get().paid(laneIds, shard));
                openRedeemed.stream().map(SettlementRecords.EscapeRedemptionV1::escapeNullifier)
                        .filter(id -> SettlementBatchV1.shardOf(id) == s).forEach(inserted::add);
                List<List<Hash32>> onShard = groups.stream()
                        .map(group -> group.stream().filter(id -> SettlementBatchV1.shardOf(id) == s).toList())
                        .filter(group -> !group.isEmpty()).toList();
                Optional<java.util.Set<Hash32>> explained = VaultReconciliation.attribute(shard, root.get(),
                        inserted, onShard);
                if (explained.isEmpty()) {
                    unattributed = "shard " + shard + " holds inserts this scan cannot attribute to a lane";
                    break;
                }
                explained.get().stream().filter(reservedIds::contains).forEach(pendingIds::add);
            }
            if (unattributed != null) return openUnavailable(open, listed.get(), unattributed);

            // Q9: every committed read of this pass is at one height, and the L1 view did not move under it.
            Map<Hash32, SettlementQueries.CountersView> countersAfter = new HashMap<>();
            Optional<Long> heightAfter = heightOf(lanes, countersAfter);
            Optional<VaultReconciliation.L1Point> pointAfter = l1.appliedPoint();
            if (heightAfter.isEmpty() || !heightAfter.equals(height) || !pointBefore.equals(pointAfter)) continue;

            List<VaultReconciliation.OpenLane> openLanes = new ArrayList<>();
            for (VaultPins lane : lanes) {
                List<ClaimLeafV1> reserved = index.get().reserved(lane.vaultId()).stream()
                        .map(ExitRelayer.Candidate::leaf).toList();
                List<SettlementRecords.EscapeRedemptionV1> redeemed = openRedeemed.stream()
                        .filter(r -> r.vaultId().equals(lane.vaultId())).toList();
                SettlementQueries.CountersView view = counters.get(lane.vaultId());
                openLanes.add(new VaultReconciliation.OpenLane(lane, new VaultReconciliation.Consensus(view.height(),
                        view.counters(), id -> records.getOrDefault(id, Optional.empty()), reserved, Set.of(),
                        sum(redeemed, SettlementRecords.EscapeRedemptionV1::quantity),
                        sum(redeemed, SettlementRecords.EscapeRedemptionV1::lovelace), Optional.of(pendingIds))));
            }
            return VaultReconciliation.reconcileOpen(open, openLanes, id -> records.getOrDefault(id,
                    Optional.empty()), new VaultReconciliation.L1Scan(pointBefore, outputs.get(), true),
                    Math.max(height.get(), 0)).all();
        }
        return openUnavailable(open, committed.lanes().orElse(List.of()), "committed state or the L1 view kept"
                + " moving");
    }

    /**
     * The one committed height of every lane's counters, filling {@code counters}; -1 when they differ (state moved
     * between the reads), empty when one is unavailable. Without lanes it is 0.
     */
    private Optional<Long> heightOf(List<VaultPins> lanes, Map<Hash32, SettlementQueries.CountersView> counters) {
        long height = lanes.isEmpty() ? 0 : -2;
        for (VaultPins lane : lanes) {
            Optional<SettlementQueries.CountersView> view = committed.counters(lane.vaultId());
            if (view.isEmpty()) return Optional.empty();
            if (height == -2) {
                height = view.get().height();
            } else if (height != view.get().height()) {
                return Optional.of(-1L);
            }
            counters.put(lane.vaultId(), view.get());
        }
        return Optional.of(height);
    }

    /** The open vault's pass is UNAVAILABLE: every listed lane and the bucket (Q10). */
    private static List<Report> openUnavailable(OpenVaultPins open, List<Hash32> lanes, String why) {
        List<Report> reports = new ArrayList<>();
        for (Hash32 lane : lanes) reports.add(Report.unavailable(lane, AssetId.ADA, why));
        reports.add(Report.unavailable(open.openVaultId(), AssetId.ADA, why));
        return reports;
    }

    private static BigInteger sum(List<SettlementRecords.EscapeRedemptionV1> records,
                                  java.util.function.Function<SettlementRecords.EscapeRedemptionV1, BigInteger> field) {
        return records.stream().map(field).reduce(BigInteger.ZERO, BigInteger::add);
    }

    private static Report unavailable(VaultPins pins, String why) {
        return Report.unavailable(pins.vaultId(), pins.asset(), why);
    }

    private void log(Report report) {
        Verdict previous = verdicts.put(report.vaultId(), report.verdict());
        if (report.verdict() == Verdict.DISCREPANCY) {
            for (VaultReconciliation.Unit unit : report.units()) {
                if (unit.verdict() != Verdict.DISCREPANCY) continue;
                LOG.warn("asset reconciliation DISCREPANCY: vault {} unit {} at committed height {}, L1 {}: {}",
                        report.vaultId(), unit.unit(), report.height(), report.l1Point().map(point -> "slot "
                                + point.slot() + " block " + point.blockHash()).orElse("unknown"),
                        unit.explanation());
            }
        } else if (previous != report.verdict()) {
            LOG.info("asset reconciliation: vault {} is {} (was {}){}", report.vaultId(), report.verdict(),
                    previous == null ? "unknown" : previous, report.notes().isEmpty() ? "" : ": " + report.notes());
        }
    }

    private void write(Path file) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schema", "yano-x-asset-reconciliation-v1");
        document.put("generatedAtMs", clock.getAsLong());
        document.put("vaults", last.stream().map(Report::toMap).toList());
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, Json.write(document) + "\n", StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException failure) {
            LOG.warn("asset reconciliation report {} could not be written: {}", file, failure.toString());
        }
    }

    /** The few JSON shapes a report holds: maps, lists, strings, numbers, booleans. */
    static final class Json {
        private Json() {
        }

        static String write(Object value) {
            StringBuilder out = new StringBuilder();
            append(out, value);
            return out.toString();
        }

        private static void append(StringBuilder out, Object value) {
            switch (value) {
                case null -> out.append("null");
                case Map<?, ?> map -> {
                    out.append('{');
                    boolean first = true;
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        if (!first) out.append(',');
                        first = false;
                        string(out, String.valueOf(entry.getKey()));
                        out.append(':');
                        append(out, entry.getValue());
                    }
                    out.append('}');
                }
                case List<?> list -> {
                    out.append('[');
                    for (int i = 0; i < list.size(); i++) {
                        if (i > 0) out.append(',');
                        append(out, list.get(i));
                    }
                    out.append(']');
                }
                case Number number -> out.append(number);
                case Boolean bool -> out.append(bool);
                default -> string(out, value.toString());
            }
        }

        private static void string(StringBuilder out, String text) {
            out.append('"');
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> {
                        if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                            out.append(String.format("\\u%04x", (int) c));
                        } else {
                            out.append(c);
                        }
                    }
                }
            }
            out.append('"');
        }
    }
}
