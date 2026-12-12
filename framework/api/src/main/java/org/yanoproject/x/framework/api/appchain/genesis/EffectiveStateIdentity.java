package org.yanoproject.x.framework.api.appchain.genesis;

import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedBlockMessageRootIndex;
import org.yanoproject.x.framework.api.appchain.transition.FinalizedMessageIndexedStateMachine;

import java.util.Map;
import java.util.Objects;

/**
 * The settings-only fold of a chain's state identity (ADR-072 D1, D3): the configured {@code state.genesis-id} with the
 * framework's application profiles mixed in, the per-block entry's format (ADR-071 D1) on every chain and, for a chain
 * that is not {@code ordered-log}, the finalized-message index when it is configured. The runtime, seal and join compute
 * a chain's effective identity with this one function. An authenticated-snapshot capability adds a further profile that
 * depends on the constructed machine; the runtime mixes that in after this fold.
 */
public final class EffectiveStateIdentity {
    private EffectiveStateIdentity() {
    }

    /**
     * @param settings        the chain's settings, keys relative to the chain prefix
     * @param stateMachineId  the chain's state machine id
     * @param maxBlockMessages the consensus profile's message limit per block
     */
    public static StateCommitmentIdentity of(Map<String, String> settings, String stateMachineId,
                                             int maxBlockMessages) {
        Objects.requireNonNull(settings, "settings");
        StateCommitmentIdentity blockIndexed = StateCommitmentIdentity.fromSettings(settings)
                .withApplicationProfile(FinalizedBlockMessageRootIndex.formatDigest());
        if (AppChainConfig.DEFAULT_STATE_MACHINE.equals(stateMachineId)) return blockIndexed;
        return FinalizedMessageIndexedStateMachine.configuration(settings, maxBlockMessages)
                .map(index -> blockIndexed.withApplicationProfile(index.digest()))
                .orElse(blockIndexed);
    }
}
