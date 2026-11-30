package org.yanoproject.x.exitapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/**
 * Discovery's state rules: an exit is {@code READY} only when its build would not be refused for a reason knowable
 * here; {@code NOT_YET} carries the time it can be; {@code BLOCKED} carries the reason; L1 items are never dropped.
 */
class DiscoveryTest {
    static List<JsonNode> exits(ObjectNode result, String kind) {
        List<JsonNode> out = new ArrayList<>();
        result.path("exits").forEach(exit -> {
            if (exit.path("kind").asText().equals(kind)) out.add(exit);
        });
        return out;
    }

    static WalletIdentity wallet(byte[]... keys) {
        List<byte[]> addresses = new ArrayList<>();
        for (byte[] key : keys) addresses.add(Codec.enterpriseKey(key, 0));
        return WalletIdentity.of(addresses, 0, List.of());
    }

    @Test
    void inExitModeEveryWayOutOfTheWalletIsReadyWithItsAmountAndSigner() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 claim = d.claim(6, 4);
        byte[] holder = filled(28, 0x84);
        byte[] account = WalletIdentity.paymentAccount(holder, 0);
        byte[] exitKey = Codec.concat(EXIT_PREFIX, d.pins().vaultId().bytes(), account);
        d.put(exitKey, new ExitLeafV1(holder, d.pins().vaultId(), BigInteger.valueOf(700),
                BigInteger.valueOf(1_500_000)).encode());
        ResolvedOutput held = d.deposit(4);
        d.uncredited(held);
        ResolvedOutput unrecorded = d.deposit(5);
        d.anchor(List.of(claim), 1_001);
        d.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "EXIT", List.of(Codec.concat(CLAIM_PREFIX,
                claim.claimId().bytes()), exitKey), Map.of(claim.claimId().hex(), "vault:0")));

        ObjectNode result = new Discovery(planner).discover(wallet(holder, REFUND_KEY),
                new Proofs(Optional.of(snapshot), new TestChain.FakeNodes(d)));

        assertThat(result.path("mode").asText()).isEqualTo("EXIT");
        assertThat(exits(result, "EXIT_CLAIM")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("amount").path("unit").asText()).isEqualTo(Codec.unit(TOKEN));
            assertThat(exit.path("amount").path("quantity").asText()).isEqualTo("1004");
            assertThat(exit.path("signer").isNull()).isTrue();
            assertThat(exit.path("action").path("claimId").asText()).isEqualTo(claim.claimId().hex());
        });
        assertThat(exits(result, "BALANCE_EXIT")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("signer").asText()).isEqualTo(Codec.hex(holder));
            assertThat(exit.path("action").path("holderAccountId").asText()).isEqualTo(Codec.hex(account));
            assertThat(exit.path("action").path("recipient").asText())
                    .isEqualTo(Codec.hex(Codec.enterpriseKey(holder, 0)));
            assertThat(exit.path("amount").path("quantity").asText()).isEqualTo("700");
        });
        assertThat(exits(result, "REFUND_UNCREDITED")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("READY");
            assertThat(exit.path("signer").asText()).isEqualTo(Codec.hex(REFUND_KEY));
            assertThat(exit.path("action").path("outpoint").asText()).isEqualTo(Codec.outpoint(held.outpoint()));
        });
        assertThat(exits(result, "REFUND_ABSENT")).singleElement().satisfies(exit -> assertThat(
                exit.path("action").path("outpoint").asText()).isEqualTo(Codec.outpoint(unrecorded.outpoint())));
        assertThat(exits(result, "CONSOLIDATE")).singleElement().satisfies(exit ->
                assertThat(exit.path("state").asText()).isEqualTo("READY"));
        assertThat(exits(result, "ENTER_EXIT_MODE")).isEmpty();
    }

    @Test
    void aForcedBurnIsWorthTheRequestsLovelaceAndTokensButNotItsBurntInboxToken() {
        byte[] inbox = new byte[28];
        Arrays.fill(inbox, (byte) 0x88);
        byte[] other = new byte[28];
        Arrays.fill(other, (byte) 0x6a);
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        assets.put(AssetId.of(inbox, new byte[32]), BigInteger.ONE);
        ResolvedOutput request = new ResolvedOutput(new ResolvedOutput.Outpoint(Hash32.ofHex("11".repeat(32)), 0),
                new byte[29], BigInteger.valueOf(1_814_510), assets, Optional.empty(), Optional.empty());

        ObjectNode onlyTheToken = Discovery.burnRefund(request, inbox);
        assertThat(onlyTheToken.path("unit").asText()).isEqualTo("lovelace");
        assertThat(onlyTheToken.path("quantity").asText()).isEqualTo("1814510");
        assertThat(onlyTheToken.path("assets")).isEmpty();

        assets.put(AssetId.of(other, "OVNEW".getBytes()), BigInteger.TEN);
        ObjectNode withAnother = Discovery.burnRefund(new ResolvedOutput(request.outpoint(), request.address(),
                request.lovelace(), assets, Optional.empty(), Optional.empty()), inbox);
        assertThat(withAnother.path("unit").asText()).endsWith(HexFormat.of().formatHex("OVNEW".getBytes()));
        assertThat(withAnother.path("quantity").asText()).isEqualTo("10");
        assertThat(withAnother.path("lovelace").asText()).isEqualTo("1814510");
        assertThat(withAnother.path("assets")).hasSize(1);
    }

    @Test
    void depositsFoundOnL1AreListedBlockedWhenNoProofSourceCoversThem() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        d.deposit(4);
        d.anchor(List.of(), 1_001);
        d.enterExitMode();
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));

        ObjectNode result = new Discovery(planner).discover(wallet(REFUND_KEY), new Proofs(Optional.empty(),
                Nodes.NONE));

        assertThat(exits(result, "REFUND_UNCREDITED")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("BLOCKED");
            assertThat(exit.path("reason").asText()).contains("no proof source");
            assertThat(exit.path("amount").path("lovelace").asText()).matches("[1-9][0-9]*");
        });
    }

    @Test
    void beforeExitModeAFreshClaimIsNotYetWithItsTimeAndAMaturedOneIsReady() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 matured = d.claim(5, 1);
        ClaimLeafV1 template = d.claim(7, 2);
        ClaimLeafV1 fresh = new ClaimLeafV1(template.claimId(), template.vaultId(), template.kind(), template.value(),
                template.vaultLovelace(), template.recipient(), template.reservedHeight(), NOW_MS - HOUR);
        d.anchor(List.of(matured, fresh), 1_001);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));
        Snapshot snapshot = Snapshot.parse(TestChain.snapshot(d, 1_001, "ANCHORED", List.of(Codec.concat(CLAIM_PREFIX,
                matured.claimId().bytes()), Codec.concat(CLAIM_PREFIX, fresh.claimId().bytes()), STATUS_KEY),
                Map.of(matured.claimId().hex(), "vault:0", fresh.claimId().hex(), "vault:0")));
        WalletIdentity wallet = WalletIdentity.of(List.of(matured.recipient(), fresh.recipient()), 0, List.of());

        ObjectNode result = new Discovery(planner).discover(wallet, new Proofs(Optional.of(snapshot), Nodes.NONE));

        assertThat(result.path("mode").asText()).isEqualTo("NORMAL");
        assertThat(result.path("proofSource").path("snapshot").path("matches").asBoolean()).isTrue();
        List<JsonNode> claims = exits(result, "EXIT_CLAIM");
        assertThat(claims).hasSize(2);
        assertThat(claims).anySatisfy(exit -> {
            assertThat(exit.path("action").path("claimId").asText()).isEqualTo(matured.claimId().hex());
            assertThat(exit.path("state").asText()).isEqualTo("READY");
        });
        assertThat(claims).anySatisfy(exit -> {
            assertThat(exit.path("action").path("claimId").asText()).isEqualTo(fresh.claimId().hex());
            assertThat(exit.path("state").asText()).isEqualTo("NOT_YET");
            assertThat(exit.path("readyAtMs").asLong()).isEqualTo(NOW_MS - HOUR + DAY + 30_000);
        });
        // The exit-mode triggers: the anchor is fresh (NOT_YET with its time), the status ACTIVE (BLOCKED).
        assertThat(exits(result, "ENTER_EXIT_MODE")).anySatisfy(exit -> {
            assertThat(exit.path("action").path("trigger").asText()).isEqualTo("stale");
            assertThat(exit.path("state").asText()).isEqualTo("NOT_YET");
        }).anySatisfy(exit -> {
            assertThat(exit.path("action").path("trigger").asText()).isEqualTo("paused");
            assertThat(exit.path("state").asText()).isEqualTo("BLOCKED");
            assertThat(exit.path("reason").asText()).contains("ACTIVE");
        });
    }

    @Test
    void aSnapshotOfAnotherRootBlocksItsClaimsWithBothHeights() {
        ExitAppFixtures.Dedicated d = new ExitAppFixtures.Dedicated(TOKEN);
        ClaimLeafV1 claim = d.claim(5, 1);
        d.anchor(List.of(claim), 1_001);
        Snapshot old = Snapshot.parse(TestChain.snapshot(d, 900, "ANCHORED", List.of(Codec.concat(CLAIM_PREFIX,
                claim.claimId().bytes())), Map.of(claim.claimId().hex(), "vault:0")));
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.dedicatedManifest(d),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(d));

        ObjectNode result = new Discovery(planner).discover(WalletIdentity.of(List.of(claim.recipient()), 0,
                List.of()), new Proofs(Optional.of(old), Nodes.NONE));

        assertThat(exits(result, "EXIT_CLAIM")).singleElement().satisfies(exit -> {
            assertThat(exit.path("state").asText()).isEqualTo("BLOCKED");
            assertThat(exit.path("reason").asText()).contains("the snapshot is of height 900");
        });
    }

    @Test
    void statusReportsTheModeTheAnchorAndEachTrigger() {
        ExitAppFixtures.Open o = TestChain.open();
        o.reanchor(1_001, NOW_MS - 80 * HOUR);
        ExitPlanner planner = TestChain.planner(TestChain.deployment(TestChain.openManifest(o, STAND_IN_INBOX),
                Deployment.EscapeScripts.NONE), new TestChain.FakeL1(o));

        ObjectNode status = new Discovery(planner).status(new Proofs(Optional.empty(), new TestChain.FakeNodes(o)));

        assertThat(status.path("mode").asText()).isEqualTo("NORMAL");
        assertThat(status.path("anchor").path("height").asLong()).isEqualTo(1_001);
        assertThat(status.path("anchor").path("postedAtMs").asLong()).isEqualTo(NOW_MS - 80 * HOUR);
        List<String> names = new ArrayList<>();
        status.path("exitModeTriggers").forEach(t -> names.add(t.path("name").asText()));
        assertThat(names).containsExactly("stale", "censored", "paused");
        assertThat(status.path("exitModeTriggers").get(0).path("satisfied").asBoolean()).isTrue();
        assertThat(status.path("exitModeTriggers").get(1).path("reason").asText()).contains("no pending");
        assertThat(status.path("exitModeTriggers").get(2).path("satisfied").asBoolean()).isFalse();
    }
}
