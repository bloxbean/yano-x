package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayDatums;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * ADR-065 C7 (F22): the doctor check of the open vault's bootstraps. The credit gate (D6) opens only on finalized
 * observations of the open vault's shard bootstrap and of the anchor bootstrap, and an observer reports only blocks at
 * or after the chain's L1 start point; a bootstrap that lies before it is never observed, and the open vault never
 * credits. This runtime cannot read the chain's L1 start point, so it checks what it can see: while the ledger has not
 * recorded a bootstrap, its outputs must not already be live on L1 (all 16 open shards at the open shard address, or
 * the pinned live anchor). Live outputs with no recorded bootstrap past the stability window mean the bootstrap lies
 * before the start point (or the observer is misconfigured): the warning names the runbook step (module README,
 * "Open vault bootstrap order").
 */
final class OpenVaultDoctor {
    static final String STARTUP_NOTE = "open vault: the open vault's shard bootstrap and the anchor bootstrap"
            + " transactions must lie at or after the observers' L1 start point, or the credit gate never opens"
            + " (ADR-065 D6, C7); see the asset-gateway-cardano README, \"Open vault bootstrap order\"";

    static final String DELEGATE_NOTE = "open vault: register the exit delegate's reward credential"
            + " (Script(open-vault.exit-delegate-hash)) at bootstrap; every EXIT-only action (RefundAbsent,"
            + " RefundUncredited, BalanceExit, Consolidate) withdraws from it and fails on L1 until it is registered"
            + " (ADR-065 D14); see the asset-gateway-cardano README, \"Open vault bootstrap order\"";

    private OpenVaultDoctor() {
    }

    /** The warnings of one check; empty when nothing is wrong or nothing can be told. */
    static List<String> check(OpenVaultPins open, NodeL1View l1, CommittedClaims committed) {
        List<String> warnings = new ArrayList<>();
        Optional<CommittedClaims.Gate> gate = committed.openVaultGate();
        if (gate.isEmpty()) return warnings;
        if (!gate.get().shardBootstrap() && allShardsLive(open, l1)) {
            warnings.add("open vault: all 16 shards are live at the open shard address but the ledger has recorded"
                    + " no shard bootstrap; if this persists past the stability window, the bootstrap transaction lies"
                    + " before the shard-bootstrap observer's L1 start point (ADR-065 C7)");
        }
        if (!gate.get().anchorBootstrap() && anchorLive(open, l1)) {
            warnings.add("open vault: the pinned anchor is live on L1 but the ledger has recorded no anchor"
                    + " bootstrap; if this persists past the stability window, the anchor bootstrap lies before the"
                    + " anchor observer's L1 start point (ADR-065 C7)");
        }
        return warnings;
    }

    private static boolean allShardsLive(OpenVaultPins open, NodeL1View l1) {
        List<ResolvedOutput> outputs = l1.at(open.shardAddress());
        for (int shard = 0; shard < 16; shard++) {
            AssetId token = AssetId.of(open.shardPolicyId(), new byte[] {(byte) shard});
            int index = shard;
            boolean live = outputs.stream().anyMatch(out -> out.quantityOf(token).equals(BigInteger.ONE)
                    && out.inlineDatum().flatMap(GatewayDatums::shardDatum)
                    .filter(datum -> datum.shardIndex() == index).isPresent());
            if (!live) return false;
        }
        return true;
    }

    private static boolean anchorLive(OpenVaultPins open, NodeL1View l1) {
        byte[] address = new byte[29];
        address[0] = (byte) (0x70 | open.addressNetworkId());
        System.arraycopy(open.anchor().scriptHash(), 0, address, 1, 28);
        AssetId token = AssetId.of(open.anchor().threadPolicyId(), open.anchor().threadAssetName());
        return l1.at(address).stream().anyMatch(out -> out.quantityOf(token).equals(BigInteger.ONE));
    }
}
