package org.yanoproject.x.appchain.gateway;

import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.backend.api.BackendService;
import com.bloxbean.cardano.client.common.model.Network;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.quicktx.ScriptTx;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayPlutus;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * ADR-072 D5's L1 steps for one planned chain: the seed transaction ({@code gateway prepare}) and the deployment
 * ({@code gateway deploy}): the exit-mode thread mint, each vault's shard mint, the reference scripts at the
 * unspendable address and each vault's floor top-up. Each is a {@link StepRunner.Step}, so it reads L1 first,
 * persists its signed transaction before broadcast and is safe to repeat (D9, I75).
 */
public final class Deployment {
    private static final HexFormat HEX = HexFormat.of();
    /** Lovelace per seed output: the anchor and exit-mode seeds, and each shard seed (16 shard outputs of 2 ADA). */
    public static final BigInteger ANCHOR_SEED = BigInteger.valueOf(10_000_000);
    public static final BigInteger EXIT_SEED = BigInteger.valueOf(10_000_000);
    public static final BigInteger SHARD_SEED = BigInteger.valueOf(45_000_000);
    static final BigInteger SHARD_OUTPUT = BigInteger.valueOf(2_000_000);
    static final BigInteger THREAD_OUTPUT = BigInteger.valueOf(2_000_000);
    public static final int SHARDS = 16;

    private Deployment() {
    }

    /** What a seed transaction for {@code seedOutputs} outputs costs, before its fee. */
    public static BigInteger seedCost(int seedOutputs) {
        return ANCHOR_SEED.add(EXIT_SEED).add(SHARD_SEED.multiply(BigInteger.valueOf(seedOutputs - 2L)));
    }

    /** The lovelace a reference output for a script of {@code bytes} holds, as the harness pays it. */
    public static BigInteger referenceLovelace(int bytes) {
        return BigInteger.valueOf((bytes + 400L) * 4_310L + 1_000_000L);
    }

    /** What the deployment's reference scripts and floor top-ups cost, before fees. */
    public static BigInteger deployCost(GatewayDerivation.Derived d) {
        BigInteger total = BigInteger.ZERO;
        for (GatewayDerivation.VaultPrograms programs : d.programs().vaults()) {
            total = total.add(referenceLovelace(Wallets.plutusBytes(programs.vault())))
                    .add(referenceLovelace(Wallets.plutusBytes(programs.shard())));
        }
        return total.add(d.plan().continuationFloor().multiply(BigInteger.valueOf(d.vaults().size())));
    }

    // ---------------------------------------------------------------- the seed transaction (prepare)

    /**
     * The seed transaction: output 0 to the anchor wallet, output 1 and each shard seed to the deployer, change to the
     * deployer. Paid by the deployer.
     */
    public static StepRunner.Step seed(GatewayL1 l1, TxBuilder builder, Wallets.Wallet deployer, String anchorWallet,
                                       int seedOutputs) {
        return new StepRunner.Step("seed-transaction", Optional::empty, Optional::empty, () -> {
            Tx tx = new Tx().payToAddress(anchorWallet, Amount.lovelace(ANCHOR_SEED))
                    .payToAddress(deployer.address(), Amount.lovelace(EXIT_SEED));
            for (int i = 2; i < seedOutputs; i++) tx.payToAddress(deployer.address(), Amount.lovelace(SHARD_SEED));
            tx.from(deployer.address());
            return builder.sign(tx, deployer, l1.tip().slot(), signed -> {
                List<TransactionOutput> outputs = signed.getBody().getOutputs();
                for (int i = 0; i < seedOutputs; i++) {
                    String to = i == 0 ? anchorWallet : deployer.address();
                    BigInteger lovelace = i == 0 ? ANCHOR_SEED : i == 1 ? EXIT_SEED : SHARD_SEED;
                    if (i >= outputs.size() || !to.equals(outputs.get(i).getAddress())
                            || !lovelace.equals(outputs.get(i).getValue().getCoin())) {
                        throw new IllegalStateException("the seed transaction's output " + i + " is not the planned"
                                + " seed output; nothing was submitted");
                    }
                }
            });
        });
    }

    // ---------------------------------------------------------------- the deployment (deploy)

    /** The seed outpoints of a derived deployment (I74: each spent only by its role's transaction). */
    public static Set<String> seeds(GatewayDerivation.Derived d) {
        Set<String> seeds = new LinkedHashSet<>();
        seeds.add(d.anchorSeed());
        seeds.add(d.exitSeed());
        d.vaults().forEach(vault -> seeds.add(vault.shardSeed()));
        d.openVault().ifPresent(open -> seeds.add(open.shardSeed()));
        return seeds;
    }

    /** The exit-mode thread mint: the token named with the validator hash, at that validator's address, NORMAL. */
    public static StepRunner.Step exitThread(GatewayL1 l1, BackendService backend, TxBuilder builder,
                                             Wallets.Wallet deployer, GatewayDerivation.Derived d) {
        String unit = HEX.formatHex(d.exitPolicyId()) + HEX.formatHex(d.exitThreadTokenName());
        return new StepRunner.Step("exit-mode-thread", () -> holder(l1, d.exitAddress(), unit),
                () -> seedGone(l1, deployer, d.exitSeed(), "exit-mode thread"), () -> {
                    PlutusV3Script policy = Wallets.plutus(d.programs().exitPolicy());
                    requireHash(policy, d.exitPolicyId(), "exit-mode thread policy");
                    ScriptTx tx = new ScriptTx().collectFrom(utxo(backend, d.exitSeed()))
                            .mintAsset(policy, List.of(asset(d.exitThreadTokenName())), ConstrPlutusData.of(0))
                            .payToContract(d.exitAddress(), List.of(Amount.lovelace(THREAD_OUTPUT),
                                    Amount.asset(unit, BigInteger.ONE)), GatewayPlutus.normalMode());
                    tx.withChangeAddress(deployer.address(), (PlutusData) null);
                    return builder.sign(tx, deployer, l1.tip().slot(), signed -> { });
                });
    }

    /** Vault {@code v}'s shard mint: 16 tokens {@code [i] || vaultHash} at the shard address with the empty root. */
    public static StepRunner.Step shards(GatewayL1 l1, BackendService backend, TxBuilder builder,
                                         Wallets.Wallet deployer, GatewayDerivation.Derived d, int v) {
        GatewayDerivation.Vault vault = d.vaults().get(v);
        String policyId = HEX.formatHex(vault.shardScriptHash());
        return new StepRunner.Step("shards-" + v, () -> holder(l1, vault.shardAddress(),
                policyId + HEX.formatHex(vault.shardTokenNames().getFirst())),
                () -> seedGone(l1, deployer, vault.shardSeed(), "vault " + v + "'s shard set"), () -> {
                    PlutusV3Script policy = Wallets.plutus(d.programs().vaults().get(v).shard());
                    requireHash(policy, vault.shardScriptHash(), "vault " + v + "'s shard script");
                    List<Asset> tokens = vault.shardTokenNames().stream().map(Deployment::asset).toList();
                    ScriptTx tx = new ScriptTx().collectFrom(utxo(backend, vault.shardSeed()))
                            .mintAsset(policy, tokens, BigIntPlutusData.of(0));
                    for (int i = 0; i < SHARDS; i++) {
                        tx.payToContract(vault.shardAddress(), List.of(Amount.lovelace(SHARD_OUTPUT),
                                        Amount.asset(policyId + HEX.formatHex(vault.shardTokenNames().get(i)),
                                                BigInteger.ONE)), GatewayPlutus.shardDatum(i, new byte[32]));
                    }
                    tx.withChangeAddress(deployer.address(), (PlutusData) null);
                    return builder.sign(tx, deployer, l1.tip().slot(), signed -> { });
                });
    }

    /** A reference script at the unspendable address; done when an output there carries the script's hash. */
    public static StepRunner.Step reference(GatewayL1 l1, TxBuilder builder, Wallets.Wallet deployer,
                                            Network network, String name, byte[] flat, byte[] expectedHash) {
        String unspendable = Wallets.unspendableAddress(network);
        String hash = HEX.formatHex(expectedHash);
        return new StepRunner.Step(name, () -> referenceOutput(l1, unspendable, hash).map(GatewayL1.Output::txHash),
                Optional::empty, () -> {
                    PlutusV3Script script = Wallets.plutus(flat);
                    requireHash(script, expectedHash, name);
                    Tx tx = new Tx().payToAddress(unspendable,
                            Amount.lovelace(referenceLovelace(Wallets.plutusBytes(flat))), script)
                            .from(deployer.address());
                    return builder.sign(tx, deployer, l1.tip().slot(), signed -> { });
                });
    }

    /** Vault {@code v}'s floor top-up: the continuation floor in lovelace with the top-up datum. */
    public static StepRunner.Step floor(GatewayL1 l1, TxBuilder builder, Wallets.Wallet deployer,
                                        GatewayDerivation.Derived d, int v) {
        GatewayDerivation.Vault vault = d.vaults().get(v);
        String datum = canonical(ConstrPlutusData.of(2).serializeToHex());
        return new StepRunner.Step("floor-" + v, () -> l1.unspent(vault.address()).stream()
                .filter(output -> datum.equals(canonical(output.inlineDatum()))).map(GatewayL1.Output::txHash)
                .findFirst(), Optional::empty, () -> {
                    Tx tx = new Tx().payToContract(vault.address(), Amount.lovelace(d.plan().continuationFloor()),
                            ConstrPlutusData.of(2)).from(deployer.address());
                    return builder.sign(tx, deployer, l1.tip().slot(), signed -> { });
                });
    }

    /** Every deploy step in order: the thread, the shard sets, the reference scripts, the floor top-ups. */
    public static List<StepRunner.Step> steps(GatewayL1 l1, BackendService backend, TxBuilder builder,
                                              Wallets.Wallet deployer, Network network, GatewayDerivation.Derived d) {
        if (d.openVault().isPresent()) {
            throw new IllegalArgumentException("gateway deploy does not deploy an open vault yet; seal the plan"
                    + " without open-vault: for now");
        }
        List<StepRunner.Step> steps = new ArrayList<>();
        steps.add(exitThread(l1, backend, builder, deployer, d));
        for (int v = 0; v < d.vaults().size(); v++) steps.add(shards(l1, backend, builder, deployer, d, v));
        for (int v = 0; v < d.vaults().size(); v++) {
            GatewayDerivation.Vault vault = d.vaults().get(v);
            GatewayDerivation.VaultPrograms programs = d.programs().vaults().get(v);
            steps.add(reference(l1, builder, deployer, network, "reference-vault-" + v, programs.vault(),
                    vault.scriptHash()));
            steps.add(reference(l1, builder, deployer, network, "reference-shard-" + v, programs.shard(),
                    vault.shardScriptHash()));
        }
        for (int v = 0; v < d.vaults().size(); v++) steps.add(floor(l1, builder, deployer, d, v));
        return steps;
    }

    /** The reference-script outpoints of a deployment, as the executor settings name them. */
    public static Map<String, String> referenceOutpoints(GatewayL1 l1, Network network,
                                                         GatewayDerivation.Derived d) {
        String unspendable = Wallets.unspendableAddress(network);
        Map<String, String> refs = new LinkedHashMap<>();
        for (int v = 0; v < d.vaults().size(); v++) {
            GatewayDerivation.Vault vault = d.vaults().get(v);
            int index = v;
            refs.put("vaults." + v + ".script-ref", referenceOutput(l1, unspendable, HEX.formatHex(vault.scriptHash()))
                    .map(GatewayL1.Output::outpoint).orElseThrow(() -> new IllegalStateException("vault " + index
                            + "'s reference script is not on L1; run gateway deploy")));
            refs.put("vaults." + v + ".shard-script-ref", referenceOutput(l1, unspendable,
                    HEX.formatHex(vault.shardScriptHash())).map(GatewayL1.Output::outpoint).orElseThrow(
                    () -> new IllegalStateException("vault " + index + "'s shard reference script is not on L1; run"
                            + " gateway deploy")));
        }
        return refs;
    }

    static Optional<GatewayL1.Output> referenceOutput(GatewayL1 l1, String unspendable, String scriptHash) {
        return l1.unspent(unspendable).stream().filter(output -> scriptHash.equals(output.referenceScriptHash()))
                .findFirst();
    }

    private static Optional<String> holder(GatewayL1 l1, String address, String unit) {
        return l1.unspent(address).stream().filter(output -> output.amounts().containsKey(unit))
                .map(GatewayL1.Output::txHash).findFirst();
    }

    /** A seed that is no longer at the deployer's address while its role's tokens do not exist (D9, T8). */
    static Optional<String> seedGone(GatewayL1 l1, Wallets.Wallet deployer, String seed, String role) {
        boolean present = l1.unspent(deployer.address()).stream().anyMatch(output -> output.outpoint().equals(seed));
        if (present) return Optional.empty();
        return Optional.of("seed output " + seed + " for the " + role + " was spent by another transaction, so the"
                + " " + role + " can no longer be minted. The gateway needs a new ceremony: a new draft, or a reseal"
                + " with a fresh seed transaction from gateway prepare. Nothing was deleted");
    }

    private static Utxo utxo(BackendService backend, String outpoint) {
        String[] parts = outpoint.split("#");
        try {
            Result<Utxo> result = backend.getUtxoService().getTxOutput(parts[0], Integer.parseInt(parts[1]));
            if (!result.isSuccessful() || result.getValue() == null) {
                throw new IllegalStateException("seed output " + outpoint + " cannot be read: " + result.getResponse());
            }
            return result.getValue();
        } catch (com.bloxbean.cardano.client.api.exception.ApiException unreachable) {
            throw new IllegalStateException("L1 could not be reached: " + unreachable.getMessage(), unreachable);
        }
    }

    private static Asset asset(byte[] name) {
        return Asset.builder().name("0x" + HEX.formatHex(name)).value(BigInteger.ONE).build();
    }

    private static void requireHash(PlutusV3Script script, byte[] expected, String what) {
        if (!Wallets.scriptHash(script).equals(HEX.formatHex(expected))) {
            throw new IllegalStateException(what + " does not hash to the derived " + HEX.formatHex(expected));
        }
    }

    /** Plutus data CBOR re-encoded canonically, so equal data compares equal whatever encoder wrote it. */
    static String canonical(String cborHex) {
        if (cborHex == null || cborHex.isEmpty()) return "";
        try {
            return PlutusData.deserialize(HEX.parseHex(cborHex)).serializeToHex();
        } catch (Exception unreadable) {
            return "unreadable:" + cborHex;
        }
    }

    /** Whether a signed transaction collects {@code outpoint}. */
    static boolean spends(Transaction tx, String outpoint) {
        return tx.getBody().getInputs().stream()
                .anyMatch(input -> (input.getTransactionId() + "#" + input.getIndex()).equals(outpoint));
    }
}
