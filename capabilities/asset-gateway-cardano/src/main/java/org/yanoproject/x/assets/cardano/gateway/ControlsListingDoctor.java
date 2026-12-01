package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.cardano.support.settlement.Cip113L1;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.contracts.Cip113Requirements;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * ADR-066 D1, D2 (061-D12 requirement 1): the doctor's listing check of issuer controls. For every CIP-113 vault
 * whose committed registry entry declares {@code AssetControlsV1}, it reads the asset's registry node from this node's
 * L1 view and runs {@link Cip113L1#controlsListingRefusal}: the substandard must have a working Yano X adapter and the
 * node must permission its token-specific third-party logic to a designated key. A refused listing is an error that
 * names the vault and the reason, for the members to decide on (for example a governed {@code ASSET_CONTROLS_RELAX}).
 *
 * <p>Node-local and read-only, never consensus: the ledger cannot read L1 logic, so the check informs members and
 * changes nothing. A vault whose node is not in this node's view, or whose entry cannot be read, is not reported.
 */
final class ControlsListingDoctor {
    private ControlsListingDoctor() {
    }

    /** The errors of one check, one per refused vault; empty when every controlled vault passes or none is visible. */
    static List<String> check(List<VaultPins> vaults, NodeL1View l1, CommittedClaims committed) {
        List<String> errors = new ArrayList<>();
        for (VaultPins pins : vaults) {
            if (pins.programmable().isEmpty()) continue;
            if (committed.declaredControlPowers(pins.vaultId()).isEmpty()) continue;
            VaultPins.Programmable programmable = pins.programmable().get();
            refusal(programmable.substandard(), pins.asset().policyId(),
                    programmable.deployment().registryNodePolicy(), l1.at(programmable.registryAddress()))
                    .ifPresent(reason -> errors.add(message(pins.vaultId(), reason)));
        }
        return errors;
    }

    /**
     * The listing refusal of a controlled vault of {@code substandard} whose asset policy is {@code assetPolicy}, from
     * the outputs at the registry address; empty when it passes or its node is not among them. A substandard without
     * an adapter is refused whatever the node.
     */
    static Optional<String> refusal(String substandard, byte[] assetPolicy, byte[] registryPolicy,
                                    List<ResolvedOutput> registryOutputs) {
        if (!Cip113L1.TEST_SUBSTANDARD.equals(substandard)) return Optional.of(Cip113L1.NO_ADAPTER);
        Optional<ResolvedOutput> node = registryOutputs.stream()
                .filter(out -> Cip113L1.registryNode(out, registryPolicy).map(Cip113Requirements.RegistryNode::key)
                        .filter(key -> Arrays.equals(key, assetPolicy)).isPresent())
                .findFirst();
        if (node.isEmpty()) return Optional.empty();
        return Cip113L1.controlsListingRefusal(substandard, assetPolicy, node.get(), registryPolicy, List.of());
    }

    static String message(Hash32 vaultId, String reason) {
        return "asset controls: the listing of issuer controls on CIP-113 vault " + vaultId.hex()
                + " is refused: " + reason + " (ADR-066 D1, 061-D12 requirement 1; node-local check, never"
                + " consensus: members may relax the asset's powers with ASSET_CONTROLS_RELAX)";
    }
}
