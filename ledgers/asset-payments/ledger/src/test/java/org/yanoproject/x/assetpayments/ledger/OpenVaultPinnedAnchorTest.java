package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-065 C2 (node startup): the {@code asset-anchor-v1} observer whose facts open the open vault's credit gate must
 * watch exactly the chain's pinned anchor identity, whatever the membership-handoff configuration.
 */
class OpenVaultPinnedAnchorTest {
    static final Map<String, String> IDENTITY = Map.of(
            "thread-policy-id", "51".repeat(28),
            "thread-asset-name", "7061796d656e7473",
            "script-hash", "52".repeat(28),
            "genesis-id", "33".repeat(32),
            "application-id", "asset-payments",
            "commitment-profile", "mpf-blake2b256-v1",
            "format-fingerprint", "44".repeat(32));

    static Map<String, String> withAnchor(boolean pinned) {
        Map<String, String> settings = new LinkedHashMap<>(OpenVaultFixture.openSettings());
        IDENTITY.forEach((key, value) -> {
            settings.put("observers." + OpenVaultFixture.ANCHOR + ".anchor." + key, value);
            if (pinned) settings.put("anchor-profile.pinned." + key, value);
        });
        return settings;
    }

    @Test
    void theAnchorObserverMustWatchThePinnedIdentity() {
        assertThatCode(() -> AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, withAnchor(true)))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, withAnchor(false)))
                .hasMessageContaining("anchor-profile.pinned");
        Map<String, String> other = withAnchor(true);
        other.put("anchor-profile.pinned.script-hash", "53".repeat(28));
        assertThatThrownBy(() -> AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, other))
                .hasMessageContaining("script-hash");
        // Hex pins compare case-insensitively, as the handoff gate's do.
        Map<String, String> upper = withAnchor(true);
        upper.put("anchor-profile.pinned.genesis-id", "33".repeat(32).toUpperCase());
        assertThatCode(() -> AssetPaymentsSettings.parse(PaymentsHarness.CHAIN, upper)).doesNotThrowAnyException();
    }
}
