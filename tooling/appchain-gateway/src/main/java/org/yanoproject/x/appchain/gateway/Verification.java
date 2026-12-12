package org.yanoproject.x.appchain.gateway;

import com.bloxbean.cardano.client.common.model.Network;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayPlutus;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * {@code gateway verify} (ADR-072 D5 step 9): checks a deployment record's bootstrap transactions on L1 against the
 * operator's own derivation, as the observers do. The bootstrap transactions are immutable, so current datums, which
 * change after first use, are not read. Each finding names what was checked; any failed one refuses.
 */
public final class Verification {
    private static final HexFormat HEX = HexFormat.of();

    public record Finding(boolean ok, String text) {
    }

    private final GatewayL1 l1;
    private final GatewayDerivation.Derived d;
    private final Network network;
    private final List<Finding> findings = new ArrayList<>();

    public Verification(GatewayL1 l1, GatewayDerivation.Derived d, Network network) {
        this.l1 = l1;
        this.d = d;
        this.network = network;
    }

    /** Checks every bootstrap transaction a record names; {@code record} maps the record's step names to tx hashes. */
    public List<Finding> verify(DeploymentRecord record) {
        String seedTx = HEX.formatHex(d.plan().seedTxId());
        Optional<GatewayL1.Transaction> seed = l1.transaction(seedTx);
        check(seed.isPresent() && seed.get().outputs().size() >= d.plan().seedOutputs(), "seed transaction "
                + seedTx + (seed.isPresent() ? " has " + seed.get().outputs().size() + " outputs, the plan needs "
                + d.plan().seedOutputs() : " is not on L1"));
        record.anchorBootstrap().ifPresentOrElse(this::anchor,
                () -> findings.add(new Finding(false, "the record names no anchor bootstrap transaction")));
        thread(record.transactions().get("exit-mode-thread"));
        for (int v = 0; v < d.vaults().size(); v++) shards(v, record.transactions().get("shards-" + v));
        references(record.references());
        for (int v = 0; v < d.vaults().size(); v++) {
            String floor = record.transactions().get("floor-" + v);
            // Anyone can add a floor top-up and the readiness gate does not wait for it, so it is reported only.
            findings.add(new Finding(true, "vault " + v + " floor top-up " + (floor == null ? "not made yet; run"
                    + " gateway deploy" : floor + (l1.transaction(floor).isPresent() ? " is on L1" : " is not on L1"))));
        }
        return List.copyOf(findings);
    }

    public static boolean passed(List<Finding> findings) {
        return findings.stream().allMatch(Finding::ok);
    }

    private void anchor(String hash) {
        Optional<GatewayL1.Transaction> tx = l1.transaction(hash);
        if (tx.isEmpty()) {
            findings.add(new Finding(false, "anchor bootstrap " + hash + " is not on L1"));
            return;
        }
        check(tx.get().inputs().contains(d.anchorSeed()), "anchor bootstrap " + hash + " spends seed output 0 ("
                + d.anchorSeed() + ")");
        String unit = HEX.formatHex(d.anchor().threadPolicyId()) + HEX.formatHex(d.anchor().threadAssetName());
        String anchorAddress = enterprise(d.anchor().scriptHash());
        check(tx.get().outputs().stream().anyMatch(output -> output.address().equals(anchorAddress)
                        && BigInteger.ONE.equals(output.amounts().get(unit))),
                "anchor bootstrap " + hash + " places the pinned anchor thread token at the anchor validator");
    }

    private void thread(String hash) {
        if (hash == null) {
            findings.add(new Finding(false, "the record names no exit-mode thread mint"));
            return;
        }
        Optional<GatewayL1.Transaction> tx = l1.transaction(hash);
        if (tx.isEmpty()) {
            findings.add(new Finding(false, "exit-mode thread mint " + hash + " is not on L1"));
            return;
        }
        check(tx.get().inputs().contains(d.exitSeed()), "exit-mode thread mint " + hash + " spends seed output 1 ("
                + d.exitSeed() + ")");
        String policy = HEX.formatHex(d.exitPolicyId());
        String unit = policy + HEX.formatHex(d.exitThreadTokenName());
        String normal = Deployment.canonical(GatewayPlutus.normalMode().serializeToHex());
        boolean placed = false;
        for (GatewayL1.Output output : tx.get().outputs()) {
            for (String token : output.amounts().keySet()) {
                if (!token.startsWith(policy)) continue;
                if (!token.equals(unit)) {
                    findings.add(new Finding(false, "exit-mode thread mint " + hash + " carries token " + token
                            + ", not the token named with the sealed exit-mode validator "
                            + HEX.formatHex(d.exitScriptHash()) + ": a thread for another validator"));
                } else if (output.address().equals(d.exitAddress()) && output.amounts().size() == 2
                        && normal.equals(Deployment.canonical(output.inlineDatum()))) {
                    placed = true;
                }
            }
        }
        check(placed, "exit-mode thread mint " + hash + " places the thread token at the exit-mode validator "
                + d.exitAddress() + " with NORMAL and nothing else");
    }

    private void shards(int v, String hash) {
        GatewayDerivation.Vault vault = d.vaults().get(v);
        if (hash == null) {
            findings.add(new Finding(false, "the record names no shard mint for vault " + v));
            return;
        }
        Optional<GatewayL1.Transaction> tx = l1.transaction(hash);
        if (tx.isEmpty()) {
            findings.add(new Finding(false, "vault " + v + " shard mint " + hash + " is not on L1"));
            return;
        }
        check(tx.get().inputs().contains(vault.shardSeed()), "vault " + v + " shard mint " + hash
                + " spends its seed output " + vault.shardSeed());
        String policy = HEX.formatHex(vault.shardScriptHash());
        String vaultHash = HEX.formatHex(vault.scriptHash());
        Set<Integer> placed = new TreeSet<>();
        List<String> foreign = new ArrayList<>();
        for (GatewayL1.Output output : tx.get().outputs()) {
            for (String token : output.amounts().keySet()) {
                if (!token.startsWith(policy)) continue;
                String name = token.substring(policy.length());
                if (name.length() != 2 + vaultHash.length() || !name.substring(2).equals(vaultHash)) {
                    foreign.add(name);
                    continue;
                }
                int index = Integer.parseInt(name.substring(0, 2), 16);
                String datum = Deployment.canonical(GatewayPlutus.shardDatum(index, new byte[32]).serializeToHex());
                if (output.address().equals(vault.shardAddress()) && output.amounts().size() == 2
                        && datum.equals(Deployment.canonical(output.inlineDatum()))
                        && BigInteger.ONE.equals(output.amounts().get(token))) {
                    placed.add(index);
                }
            }
        }
        if (!foreign.isEmpty()) {
            findings.add(new Finding(false, "vault " + v + " shard mint " + hash + " mints shard tokens "
                    + String.join(", ", foreign.subList(0, Math.min(2, foreign.size())))
                    + (foreign.size() > 2 ? " …" : "") + " named for another vault, not the sealed vault " + vaultHash
                    + " (a self-consistent mint for another vault; the readiness gate stays closed for this vault)"));
        }
        check(placed.size() == Deployment.SHARDS, "vault " + v + " shard mint " + hash + " places " + placed.size()
                + " of " + Deployment.SHARDS + " shard tokens [i] || " + vaultHash + " at " + vault.shardAddress()
                + " with the empty root");
    }

    private void references(Map<String, String> references) {
        String unspendable = Wallets.unspendableAddress(network);
        for (int v = 0; v < d.vaults().size(); v++) {
            GatewayDerivation.Vault vault = d.vaults().get(v);
            reference(references.get("vaults." + v + ".script-ref"), unspendable, vault.scriptHash(),
                    "vault " + v + " reference script");
            reference(references.get("vaults." + v + ".shard-script-ref"), unspendable, vault.shardScriptHash(),
                    "vault " + v + " shard reference script");
        }
    }

    private void reference(String outpoint, String unspendable, byte[] hash, String what) {
        if (outpoint == null) {
            findings.add(new Finding(false, "the record names no " + what));
            return;
        }
        String[] parts = outpoint.split("#");
        Optional<GatewayL1.Output> output = l1.transaction(parts[0]).flatMap(tx -> tx.outputs().stream()
                .filter(candidate -> candidate.index() == Integer.parseInt(parts[1])).findFirst());
        check(output.isPresent() && output.get().address().equals(unspendable)
                        && HEX.formatHex(hash).equals(output.get().referenceScriptHash()),
                what + " " + outpoint + " holds the derived script " + HEX.formatHex(hash)
                        + " at the unspendable address");
    }

    private String enterprise(byte[] scriptHash) {
        return com.bloxbean.cardano.client.address.AddressProvider.getEntAddress(
                com.bloxbean.cardano.client.address.Credential.fromScript(scriptHash), network).getAddress();
    }

    private void check(boolean ok, String text) {
        findings.add(new Finding(ok, text));
    }
}
