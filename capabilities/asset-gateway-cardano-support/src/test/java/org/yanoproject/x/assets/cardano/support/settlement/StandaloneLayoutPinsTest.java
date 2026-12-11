package org.yanoproject.x.assets.cardano.support.settlement;

import org.julclang.clientlib.JulcScriptAdapter;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;

import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-066 D8 item 3, standalone unchanged: the test worlds' scripts applied with the standalone layout are the script
 * hashes these worlds had before the layout existed (recorded at 4090f8470, where the prefixes were literals), and a
 * composite component's are different scripts. The hashes were re-recorded when the julc backends moved to julc
 * 0.1.0-pre22 and again when the thread and shard token names were bound to their scripts (carrier-token
 * provenance), with the layout code unchanged.
 */
class StandaloneLayoutPinsTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void theStandaloneLayoutAppliesTheScriptsItAlwaysApplied() {
        assertThat(HEX.formatHex(new PayoutWorld(PayoutWorld.TOKEN, ShardBackend.JULC).vaultHash))
                .isEqualTo("0336d7b5bda119e0af1331cee8e4b4302bcec14de57f7440c1b5b3c1");
        assertThat(HEX.formatHex(new PayoutWorld(AssetId.ADA, ShardBackend.AIKEN).vaultHash))
                .isEqualTo("4b77aefa9a1ef5750ed0f6949feeabb5e3da30746c1c2ac30b6f1f5c");
        OpenVaultWorld julc = new OpenVaultWorld(OpenVaultBackend.JULC);
        assertThat(HEX.formatHex(julc.vaultHash)).isEqualTo("f878fb83d2a88a33693d163f257991ab1641ebc5d207c5018af32a34");
        assertThat(HEX.formatHex(julc.delegateHash))
                .isEqualTo("e6684c9b05b889303df21d035fa98c5a019f1ce9eb6c6795dd3e076d");
        OpenVaultWorld aiken = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        assertThat(HEX.formatHex(aiken.vaultHash))
                .isEqualTo("537fd9e500d86000e071055552ed3767ffe0c0a4be1c6193b12319f6");
        assertThat(HEX.formatHex(aiken.delegateHash))
                .isEqualTo("19071b1c3aa5920e97d117fdb7f41c0bb6e74c61ebbfefcd336216d6");
        assertThat(HEX.formatHex(ForcedRequestsTest.INBOX_HASH))
                .isEqualTo("e961a7c6c0ec907fc6970227e0dab4818f877d5f423097d6d3e2ad3c");
        // The worlds' key constants are the standalone layout.
        assertThat(PayoutWorld.CLAIM_PREFIX).isEqualTo("ap/claim/".getBytes());
        assertThat(OpenVaultWorld.EXIT_PREFIX).isEqualTo("ap/x/".getBytes());
        assertThat(OpenVaultWorld.FORCED_PREFIX).isEqualTo("ap/forced/".getBytes());
        assertThat(PayoutWorld.STATUS_KEY).isEqualTo("ap/domain-status".getBytes());
    }

    @Test
    void aCompositeComponentAppliesOtherScripts() {
        ProofKeyLayout layout = ProofKeyLayout.composite("payments");
        assertThat(HEX.formatHex(new PayoutWorld(PayoutWorld.TOKEN, ShardBackend.JULC, layout).vaultHash))
                .isNotEqualTo("0336d7b5bda119e0af1331cee8e4b4302bcec14de57f7440c1b5b3c1");
        assertThat(JulcScriptAdapter.scriptHash(ForcedRequestsTest.inbox(layout)))
                .isNotEqualTo(HEX.formatHex(ForcedRequestsTest.INBOX_HASH));
    }
}
