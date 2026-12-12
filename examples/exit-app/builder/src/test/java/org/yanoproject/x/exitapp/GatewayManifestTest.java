package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;
import org.yanoproject.x.assets.contracts.ExitManifestV1;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-072 D8: the manifest the gateway tooling and the node build from a derived gateway is one the exit app accepts
 * as it is: every field checks out, every pinned script re-derives from its parameters, and its digest is the exit
 * app's pin of the manifest the builder serves back.
 */
class GatewayManifestTest {
    private static final String PREFIX = "effects.executors.asset-settlement.";

    /** A two-vault gateway's executor settings as a node holds them once gateway verify has run. */
    static Map<String, String> settings(String componentId) {
        Map<String, String> plan = new TreeMap<>();
        plan.put("seed-tx", "a1".repeat(32));
        plan.put("vaults.0.asset", "lovelace");
        plan.put("vaults.0.ticker", "ADA");
        plan.put("vaults.0.decimals", "6");
        plan.put("vaults.1.asset", "f0".repeat(28) + ".5553444d");
        plan.put("vaults.1.ticker", "USDM");
        plan.put("vaults.1.decimals", "6");
        GatewayDerivation.Derived d = GatewayDerivation.derive(new GatewayDerivation.Chain("pay", 42,
                HexFormat.of().parseHex("0c".repeat(32)), componentId == null ? "asset-payments"
                : "declarative-composite", "mpf-blake2b256-v1", HexFormat.of().parseHex("0b".repeat(32)), 600_000,
                componentId == null ? ProofKeyLayout.standalone() : ProofKeyLayout.composite(componentId)),
                GatewayDerivation.Plan.parse(plan));
        Map<String, String> settings = new TreeMap<>();
        GatewayDerivation.executorPins(d).forEach((key, value) -> settings.put(key.substring(PREFIX.length()), value));
        if (componentId != null) settings.put("component-id", componentId);
        settings.put("slot.zero-time-ms", "1700000000000");
        settings.put("slot.zero-slot", "0");
        settings.put("slot.length-ms", "1000");
        settings.put("vaults.0.script-ref", "c3".repeat(32) + "#0");
        settings.put("vaults.0.shard-script-ref", "c3".repeat(32) + "#1");
        settings.put("vaults.1.script-ref", "c4".repeat(32) + "#0");
        settings.put("vaults.1.shard-script-ref", "c4".repeat(32) + "#1");
        return settings;
    }

    @Test
    void theExitAppAcceptsTheGatewayManifestAndItsDigestIsTheExitAppsPin() throws Exception {
        for (String component : new String[] {null, "payments"}) {
            String json = ExitManifestV1.json(settings(component),
                    new ExitManifestV1.DataAvailability("member-retention", 86_400));
            ExitManifest manifest = ExitManifest.parse(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Deployment deployment = Deployment.of(manifest, ManifestDerivations.escapeScripts(manifest));
            assertThat(ManifestDerivations.problems(deployment)).isEmpty();
            assertThat(deployment.dedicated()).hasSize(2);
            assertThat(deployment.open()).isEmpty();
            // The builder serves the manifest back as it parsed it; the exit app pins the canonical form of that.
            Map<String, Object> served = TestChain.JSON.readValue(manifest.toJson(),
                    new TypeReference<TreeMap<String, Object>>() { });
            assertThat(ExitManifestV1.canonicalJson(served)).isEqualTo(json);
            assertThat(ExitManifestV1.digest(json)).hasSize(64)
                    .isEqualTo(ExitManifestV1.digest(ExitManifestV1.canonicalJson(served)));
        }
    }

    @Test
    void aNodeWithoutVerifiedReferenceOutpointsHasNoManifest() {
        Map<String, String> settings = settings(null);
        settings.remove("vaults.1.shard-script-ref");
        assertThat(ExitManifestV1.missing(settings)).containsExactly("vaults.1.shard-script-ref");
        assertThatThrownBy(() -> ExitManifestV1.json(settings, new ExitManifestV1.DataAvailability("none", 1_000)))
                .hasMessageContaining("vaults.1.shard-script-ref").hasMessageContaining("gateway verify");
        assertThat(ExitManifestV1.missing(settings(null))).isEmpty();
    }
}
