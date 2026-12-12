package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.appchain.formats.SealedApp;
import org.yanoproject.x.assets.contracts.ExitManifestV1;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-072 D5 steps 10-12: gateway role, the manifest's inputs and the gateway line of status. */
class GatewayRoleTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path temporary;

    @Test
    void theOwnerAndARelayerEachPayFromTheirFeeWalletAndTheOwnerRelaysWithItsOwn() {
        Map<String, String> verified = Map.of("vaults.0.script-ref", "c3".repeat(32) + "#0");
        Map<String, String> owner = GatewayNode.withRole(verified, GatewayNode.Role.OWNER, "/n/secrets/fee.key",
                "/n/data/ttl");
        assertThat(owner).containsEntry("owner", "true").containsEntry("fee-wallet.key-file", "/n/secrets/fee.key")
                .containsEntry("pending-ttl-file", "/n/data/ttl").containsEntry("vaults.0.script-ref",
                        "c3".repeat(32) + "#0").doesNotContainKey("exit-relayer.enabled");

        Map<String, String> relayer = GatewayNode.withRole(verified, GatewayNode.Role.RELAYER, "/n/secrets/fee.key",
                "/n/data/ttl");
        assertThat(relayer).containsEntry("exit-relayer.enabled", "true")
                .containsEntry("exit-relayer.fee-wallet.key-file", "/n/secrets/fee.key").doesNotContainKey("owner");

        // The settings refuse an owner with a relayer wallet: the owner relays with its own fee wallet.
        assertThat(GatewayNode.withRole(owner, GatewayNode.Role.RELAYER, "/n/secrets/fee.key", "/n/data/ttl"))
                .containsEntry("owner", "true").containsEntry("exit-relayer.enabled", "true")
                .doesNotContainKey("exit-relayer.fee-wallet.key-file");
        assertThat(GatewayNode.withRole(relayer, GatewayNode.Role.OWNER, "/n/secrets/fee.key", "/n/data/ttl"))
                .containsEntry("owner", "true").containsEntry("exit-relayer.enabled", "true")
                .doesNotContainKey("exit-relayer.fee-wallet.key-file");
        assertThatThrownBy(() -> GatewayNode.Role.of("cosigner")).hasMessageContaining("owner or relayer");
    }

    @Test
    void theManifestReadsTheSealedPinsTheSlotClockAndWhatVerifyStored() {
        NodeDir node = new NodeDir(temporary);
        SealedApp.ChainGenesis chain = new SealedApp.ChainGenesis("pay", "custom-plugin",
                Map.of(GatewayNode.SEED_TX, "a1".repeat(32), "effects.enabled", "true",
                        "machines.asset-payments.data-availability.mode", "published"),
                Map.of(GatewayNode.EXECUTOR + "vaults.0.script-hash", "aa".repeat(28), "pool.max-messages", "10"),
                List.of());
        assertThat(ExitManifestV1.missing(GatewayNode.executorSettings(node, "preview", "paydemo", chain)))
                .containsExactly("vaults.0.script-ref", "vaults.0.shard-script-ref");
        GatewayNode.store(node, "paydemo", "pay", Map.of("vaults.0.script-ref", "c3".repeat(32) + "#0",
                "vaults.0.shard-script-ref", "c3".repeat(32) + "#1"));
        Map<String, String> settings = GatewayNode.executorSettings(node, "preview", "paydemo", chain);
        assertThat(ExitManifestV1.missing(settings)).isEmpty();
        assertThat(settings).containsEntry("vaults.0.script-hash", "aa".repeat(28))
                .containsEntry("slot.zero-time-ms", "1666656000000").doesNotContainKey("pool.max-messages")
                .doesNotContainKey("enabled");
        assertThat(GatewayNode.dataAvailability(chain))
                .isEqualTo(new ExitManifestV1.DataAvailability("published", 86_400));
    }

    @Test
    void statusShowsEachMembersManifestAndRolesAndFlagsDifferentManifestsAndTwoOwners() throws Exception {
        List<String> problems = new ArrayList<>();
        Map<String, Object> agreed = StatusCommand.gateway(List.of(
                member("alice", "{\"ready\":true,\"manifest\":{\"digest\":\"d1\"},\"roles\":{\"owner\":false,"
                        + "\"exitRelayer\":false}}"),
                member("bob", "{\"ready\":true,\"manifest\":{\"digest\":\"d1\"},\"roles\":{\"owner\":false,"
                        + "\"exitRelayer\":true}}"),
                member("carol", "{\"ready\":true,\"manifest\":{\"digest\":\"d1\"},\"roles\":{\"owner\":true,"
                        + "\"exitRelayer\":false}}")), "pay", problems);
        assertThat(agreed).containsEntry("ready", "ready")
                .containsEntry("manifests", Map.of("alice", "d1", "bob", "d1", "carol", "d1"))
                .containsEntry("roles", Map.of("alice", "co-signs", "bob", "relayer", "carol", "owner"));
        assertThat(problems).isEmpty();

        Map<String, Object> split = StatusCommand.gateway(List.of(
                member("alice", "{\"ready\":false,\"manifest\":null,\"roles\":null}"),
                member("bob", "{\"ready\":true,\"manifest\":{\"digest\":\"d1\"},\"roles\":{\"owner\":true}}"),
                member("carol", "{\"ready\":true,\"manifest\":{\"digest\":\"d2\"},\"roles\":{\"owner\":true}}")),
                "pay", problems);
        assertThat(split).containsEntry("ready", "not ready on alice")
                .containsEntry("roles", Map.of("alice", "no executor", "bob", "owner", "carol", "owner"));
        assertThat(problems).hasSize(2);
        assertThat(problems.get(0)).contains("different gateway manifests");
        assertThat(problems.get(1)).contains("bob, carol all run as the gateway's owner");
    }

    private static StatusCommand.MemberView member(String name, String gateway) throws Exception {
        JsonNode node = JSON.readTree(gateway);
        return new StatusCommand.MemberView(name, "k", "http://x", true, Map.of(), Map.of("pay", node));
    }
}
