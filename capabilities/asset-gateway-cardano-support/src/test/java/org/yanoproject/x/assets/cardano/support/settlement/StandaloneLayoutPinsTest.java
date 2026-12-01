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
 * composite component's are different scripts.
 */
class StandaloneLayoutPinsTest {
    private static final HexFormat HEX = HexFormat.of();

    @Test
    void theStandaloneLayoutAppliesTheScriptsItAlwaysApplied() {
        assertThat(HEX.formatHex(new PayoutWorld(PayoutWorld.TOKEN, ShardBackend.JULC).vaultHash))
                .isEqualTo("c038ec74d211aa8d4c1f32e4057619b045c70aa3acd16eaf88b33dcb");
        assertThat(HEX.formatHex(new PayoutWorld(AssetId.ADA, ShardBackend.AIKEN).vaultHash))
                .isEqualTo("d44588d1f98d39a66aafc3ea11c42ac00998db2529c7636e08ebd034");
        OpenVaultWorld julc = new OpenVaultWorld(OpenVaultBackend.JULC);
        assertThat(HEX.formatHex(julc.vaultHash)).isEqualTo("5096e2ffffd9ac0ef1243b7fe06ee35d0295e2c7d8d7ead5a70d9d00");
        assertThat(HEX.formatHex(julc.delegateHash))
                .isEqualTo("6dd5e8c807cd8b5972135a352e35f37dff0d3ac5f8a0d0cdc2e51cd3");
        OpenVaultWorld aiken = new OpenVaultWorld(OpenVaultBackend.AIKEN);
        assertThat(HEX.formatHex(aiken.vaultHash))
                .isEqualTo("21b4b16acd3f348d3725c746a0028f820c6d00b8dea8815313be531d");
        assertThat(HEX.formatHex(aiken.delegateHash))
                .isEqualTo("b3d99f86a430ca9c1dc19b5626a72dee4cf17d982617fd27dcb51e46");
        assertThat(HEX.formatHex(ForcedRequestsTest.INBOX_HASH))
                .isEqualTo("95904422e15104b397c0dd0f86f1f062f69d8d9fa57a387600e7de96");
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
                .isNotEqualTo("c038ec74d211aa8d4c1f32e4057619b045c70aa3acd16eaf88b33dcb");
        assertThat(JulcScriptAdapter.scriptHash(ForcedRequestsTest.inbox(layout)))
                .isNotEqualTo(HEX.formatHex(ForcedRequestsTest.INBOX_HASH));
    }
}
