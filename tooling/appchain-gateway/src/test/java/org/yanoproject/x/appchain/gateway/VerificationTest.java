package org.yanoproject.x.appchain.gateway;

import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.common.model.Networks;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayPlutus;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code gateway verify}'s checks of the bootstrap transactions (ADR-072 D5 step 9, T6's DevKit case): the derived
 * placement passes, and a self-consistent mint for another vault or a thread for another validator is named.
 */
class VerificationTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final String ANCHOR_BOOTSTRAP = "b0".repeat(32);

    static class Chain implements GatewayL1 {
        final Map<String, Transaction> txs = new HashMap<>();

        @Override
        public Tip tip() {
            return new Tip(100, 100);
        }

        @Override
        public long blockSlot(long height) {
            return height;
        }

        @Override
        public Optional<Transaction> transaction(String hash) {
            return Optional.ofNullable(txs.get(hash));
        }

        @Override
        public List<Output> unspent(String address) {
            return List.of();
        }

        @Override
        public String submit(byte[] signed) {
            throw new UnsupportedOperationException();
        }

        void add(String hash, List<String> inputs, List<Output> outputs) {
            txs.put(hash, new Transaction(hash, 1, 1, inputs, outputs));
        }
    }

    static Map<String, BigInteger> value(String unit) {
        Map<String, BigInteger> amounts = new LinkedHashMap<>();
        amounts.put("lovelace", BigInteger.valueOf(2_000_000));
        amounts.put(unit, BigInteger.ONE);
        return amounts;
    }

    /** An L1 holding exactly the derived bootstrap; {@code otherVault} names the shard tokens for another vault. */
    static Chain chain(GatewayDerivation.Derived d, String otherVault, String otherThread) {
        Chain l1 = new Chain();
        String seed = HEX.formatHex(d.plan().seedTxId());
        List<GatewayL1.Output> seedOutputs = new ArrayList<>();
        for (int i = 0; i < d.plan().seedOutputs(); i++) {
            seedOutputs.add(new GatewayL1.Output(seed, i, "addr", Map.of("lovelace", BigInteger.TEN), null, null));
        }
        l1.add(seed, List.of("f0".repeat(32) + "#0"), seedOutputs);
        String anchorUnit = HEX.formatHex(d.anchor().threadPolicyId()) + HEX.formatHex(d.anchor().threadAssetName());
        String anchorAddress = com.bloxbean.cardano.client.address.AddressProvider.getEntAddress(
                com.bloxbean.cardano.client.address.Credential.fromScript(d.anchor().scriptHash()), Networks.testnet())
                .getAddress();
        l1.add(ANCHOR_BOOTSTRAP, List.of(d.anchorSeed()), List.of(new GatewayL1.Output(ANCHOR_BOOTSTRAP, 0,
                anchorAddress, value(anchorUnit), "d87980", null)));
        String threadName = otherThread != null ? otherThread : HEX.formatHex(d.exitThreadTokenName());
        String thread = "c1".repeat(32);
        l1.add(thread, List.of(d.exitSeed()), List.of(new GatewayL1.Output(thread, 0, d.exitAddress(),
                value(HEX.formatHex(d.exitPolicyId()) + threadName), GatewayPlutus.normalMode().serializeToHex(),
                null)));
        GatewayDerivation.Vault vault = d.vaults().getFirst();
        String policy = HEX.formatHex(vault.shardScriptHash());
        String vaultHash = otherVault != null ? otherVault : HEX.formatHex(vault.scriptHash());
        List<GatewayL1.Output> shards = new ArrayList<>();
        String mint = "c2".repeat(32);
        for (int i = 0; i < Deployment.SHARDS; i++) {
            shards.add(new GatewayL1.Output(mint, i, vault.shardAddress(),
                    value(policy + String.format("%02x", i) + vaultHash),
                    GatewayPlutus.shardDatum(i, new byte[32]).serializeToHex(), null));
        }
        l1.add(mint, List.of(vault.shardSeed()), shards);
        String unspendable = Wallets.unspendableAddress(Networks.testnet());
        String refs = "c3".repeat(32);
        l1.add(refs, List.of(), List.of(
                new GatewayL1.Output(refs, 0, unspendable, Map.of("lovelace", BigInteger.TEN), null,
                        HEX.formatHex(vault.scriptHash())),
                new GatewayL1.Output(refs, 1, unspendable, Map.of("lovelace", BigInteger.TEN), null,
                        HEX.formatHex(vault.shardScriptHash()))));
        return l1;
    }

    static DeploymentRecord record(GatewayDerivation.Derived d) {
        return new DeploymentRecord("paydemo", "pay", "devkit", HEX.formatHex(d.plan().seedTxId()),
                Optional.of(ANCHOR_BOOTSTRAP), Map.of("exit-mode-thread", "c1".repeat(32),
                "shards-0", "c2".repeat(32)), Map.of("vaults.0.script-ref", "c3".repeat(32) + "#0",
                "vaults.0.shard-script-ref", "c3".repeat(32) + "#1"));
    }

    @Test
    void theDerivedBootstrapPasses() {
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        List<Verification.Finding> findings = new Verification(chain(d, null, null), d, Networks.testnet())
                .verify(record(d));
        assertThat(findings).filteredOn(finding -> !finding.ok()).isEmpty();
        assertThat(Verification.passed(findings)).isTrue();
    }

    @Test
    void aSelfConsistentShardMintForAnotherVaultIsNamed() {
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        List<Verification.Finding> findings = new Verification(chain(d, "ab".repeat(28), null), d,
                Networks.testnet()).verify(record(d));
        assertThat(Verification.passed(findings)).isFalse();
        assertThat(findings).anySatisfy(finding -> assertThat(finding.text())
                .contains("named for another vault").contains("readiness gate stays closed"));
    }

    @Test
    void aThreadForAnotherValidatorIsNamed() {
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        List<Verification.Finding> findings = new Verification(chain(d, null, "cd".repeat(28)), d,
                Networks.testnet()).verify(record(d));
        assertThat(Verification.passed(findings)).isFalse();
        assertThat(findings).anySatisfy(finding -> assertThat(finding.text()).contains("a thread for another"
                + " validator"));
    }

    @Test
    void aSeedSpentByAnotherTransactionFails() {
        GatewayDerivation.Derived d = DeploymentProgramsTest.derived(DeploymentProgramsTest.settings());
        Chain l1 = chain(d, null, null);
        GatewayL1.Transaction thread = l1.txs.get("c1".repeat(32));
        l1.txs.put(thread.hash(), new GatewayL1.Transaction(thread.hash(), 1, 1, List.of("ee".repeat(32) + "#0"),
                thread.outputs()));
        List<Verification.Finding> findings = new Verification(l1, d, Networks.testnet()).verify(record(d));
        assertThat(findings).anySatisfy(finding -> {
            assertThat(finding.ok()).isFalse();
            assertThat(finding.text()).contains("spends seed output 1");
        });
    }

    @Test
    void deployNamesTheNewCeremonyWhenASeedWasSpentByAnotherTransaction() {
        // T8, D9: a seed gone from the deployer's address while its role's tokens do not exist.
        Wallets.Wallet deployer = Wallets.wallet("11".repeat(32), Networks.testnet());
        String seed = "aa".repeat(32) + "#1";
        Chain l1 = new Chain() {
            boolean present = true;

            @Override
            public List<Output> unspent(String address) {
                return present && address.equals(deployer.address())
                        ? List.of(new Output("aa".repeat(32), 1, address, Map.of("lovelace", BigInteger.TEN), null,
                        null)) : List.of();
            }
        };
        assertThat(Deployment.seedGone(l1, deployer, seed, "exit-mode thread")).isEmpty();
        Chain spent = new Chain();
        assertThat(Deployment.seedGone(spent, deployer, seed, "exit-mode thread")).hasValueSatisfying(message ->
                assertThat(message).contains("spent by another transaction").contains("new ceremony")
                        .contains("Nothing was deleted"));
    }

    @Test
    void coinSelectionNeverSeesAReservedSeed() {
        // I74: only a role's own transaction collects its seed; every other selection is blind to the seeds.
        Utxo seed = Utxo.builder().txHash("aa".repeat(32)).outputIndex(1).build();
        Utxo free = Utxo.builder().txHash("aa".repeat(32)).outputIndex(4).build();
        TxBuilder.Reserving view = new TxBuilder.Reserving(new com.bloxbean.cardano.client.api.UtxoSupplier() {
            @Override
            public List<Utxo> getPage(String address, Integer count, Integer page, OrderEnum order) {
                return List.of(seed, free);
            }

            @Override
            public Optional<Utxo> getTxOutput(String txHash, int index) {
                return Optional.empty();
            }
        }, Set.of("aa".repeat(32) + "#1"));
        assertThat(view.getPage("addr", 100, 1, OrderEnum.asc)).containsExactly(free);
    }
}
