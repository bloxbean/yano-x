package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppQueryContext;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;

/**
 * ADR-066 D8 items 3 and 4 on the ledger's side: {@code component-id} selects the key layout the scripts are applied
 * with, genesis refuses an id that makes a key parameter longer than 64 bytes, a standalone genesis is unchanged, and
 * the capability manifest declares every query path a composite may scope.
 */
class AssetPaymentsComponentLayoutTest {
    private static final String M = "machines.asset-payments.";

    @Test
    void aStandaloneGenesisKeepsItsLayoutAndDigest() {
        AssetPaymentsSettings standalone = AssetPaymentsSettings.parse(CHAIN, PaymentsHarness.settings());
        assertThat(standalone.componentId()).isEmpty();
        assertThat(standalone.layout()).isEqualTo(ProofKeyLayout.standalone());
        // The ledger's own local keys are the standalone parameters, byte for byte.
        assertThat(standalone.layout().forcedKeyPrefix()).isEqualTo(AssetPaymentsContract.forcedKeyPrefix());
        assertThat(standalone.layout().domainStatusKey()).isEqualTo(AssetPaymentsContract.domainStatusKey());
        // I63: the settings digest (and so the domain record) has no component field.
        Map<String, String> composite = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        AssetPaymentsSettings withHatch = AssetPaymentsSettings.parse(CHAIN, composite);
        composite.put(M + "component-id", "payments");
        AssetPaymentsSettings component = AssetPaymentsSettings.parse(CHAIN, composite);
        assertThat(component.componentId()).contains("payments");
        assertThat(component.layout()).isEqualTo(ProofKeyLayout.composite("payments"));
        assertThat(component.digest()).isNotEqualTo(withHatch.digest());
        composite.remove(M + "component-id");
        assertThat(AssetPaymentsSettings.parse(CHAIN, composite).digest()).isEqualTo(withHatch.digest());
    }

    /** ADR-066 §10 M3: a 22-character component id makes the physical status key 65 bytes, and is refused. */
    @Test
    void genesisRefusesAComponentIdThatMakesAKeyParameterTooLong() {
        Map<String, String> fits = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        fits.put(M + "component-id", "p" + "a".repeat(20));
        assertThat(AssetPaymentsSettings.parse(CHAIN, fits).layout().domainStatusKey()).hasSize(64);
        Map<String, String> tooLong = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        tooLong.put(M + "component-id", "p" + "a".repeat(21));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, tooLong))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(M + "component-id")
                .hasMessageContaining("65 bytes").hasMessageContaining("at most 64");
        Map<String, String> invalid = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        invalid.put(M + "component-id", "Payments");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, invalid))
                .hasMessageContaining(M + "component-id");
    }

    /** A node that settles derives the prefixes from its executor's component id, which must be the genesis'. */
    @Test
    void aSettlingNodesExecutorNamesTheGenesisComponent() {
        String e = "effects.executors.asset-settlement.";
        Map<String, String> settles = new LinkedHashMap<>(AssetPaymentsForcedWithdrawalTest.dedicated());
        settles.put(e + "owner", "false");
        settles.put(e + "forced-inbox.policy-id", "f1".repeat(28));
        assertThat(AssetPaymentsSettings.parse(CHAIN, settles).componentId()).isEmpty();
        Map<String, String> executorOnly = new LinkedHashMap<>(settles);
        executorOnly.put(e + "component-id", "payments");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, executorOnly)).hasMessageContaining("differs");
        Map<String, String> genesisOnly = new LinkedHashMap<>(settles);
        genesisOnly.put(M + "component-id", "payments");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, genesisOnly)).hasMessageContaining("differs");
        Map<String, String> both = new LinkedHashMap<>(genesisOnly);
        both.put(e + "component-id", "payments");
        assertThat(AssetPaymentsSettings.parse(CHAIN, both).componentId()).contains("payments");
        both.put(e + "component-id", "other");
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, both)).hasMessageContaining("differs");
    }

    /** ADR-066 D8 item 4: every query path is a declared query subject, and each is served. */
    @Test
    void theCapabilityManifestDeclaresEveryQueryPath() {
        AppStateMachine machine = PaymentsHarness.machine(PaymentsHarness.settings());
        AppCapabilityManifest manifest = machine.capabilityManifest();
        assertThat(manifest.applicationId()).isEqualTo(AssetPaymentsContract.STATE_MACHINE_ID);
        assertThat(manifest.applicationVersion()).isEqualTo("1.0.0");
        assertThat(manifest.components()).singleElement().satisfies(component -> {
            assertThat(component.id()).isEqualTo(AssetPaymentsContract.STATE_MACHINE_ID);
            assertThat(component.querySubjects()).containsExactlyInAnyOrderElementsOf(
                    AssetPaymentsStateMachine.QUERY_PATHS).hasSizeLessThanOrEqualTo(64);
            assertThat(component.topics()).contains(AssetPaymentsContract.INTENT_TOPIC);
        });
        AppQueryContext empty = new AppQueryContext() {
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
            @Override public long committedHeight() { return 1; }
            @Override public byte[] stateRoot() { return filled(32, 0); }
        };
        for (String path : AssetPaymentsStateMachine.QUERY_PATHS) {
            try {
                machine.query(path, new byte[0], empty);
            } catch (AppQueryException refused) {
                assertThat(refused.code()).as(path).isNotEqualTo(AppQueryException.Code.UNSUPPORTED);
            }
        }
        assertThatThrownBy(() -> machine.query("asset-payments/nothing", new byte[0], empty))
                .isInstanceOf(AppQueryException.class)
                .satisfies(refused -> assertThat(((AppQueryException) refused).code())
                        .isEqualTo(AppQueryException.Code.UNSUPPORTED));
    }
}
