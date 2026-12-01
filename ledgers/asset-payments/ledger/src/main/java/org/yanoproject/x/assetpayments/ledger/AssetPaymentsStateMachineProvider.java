package org.yanoproject.x.assetpayments.ledger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Service-loaded provider of the {@code asset-payments} state machine (ADR-059 D14). Selected by a
 * chain's {@code state-machine: asset-payments} and configured under
 * {@code machines.asset-payments.*} (see {@link AssetPaymentsSettings}). Startup fails closed without
 * the chain's consensus profile, or when its {@code l1.stability-depth} is below the profile minimum
 * (D5). Reserved claims are batched into {@code asset.settlement.batch} effects only when the
 * profile enables effects; without them claims stay payable by the proof {@code Exit} (D8). With effects, a batch
 * holds at most what {@code effects.max-payload-bytes} carries, and startup fails when the batch expiry lies outside
 * the chain's effect expiry window.
 */
public final class AssetPaymentsStateMachineProvider implements AppStateMachineProvider {
    @Override
    public String id() {
        return AssetPaymentsContract.STATE_MACHINE_ID;
    }

    private static final Logger LOG = LoggerFactory.getLogger(AssetPaymentsStateMachineProvider.class);

    /**
     * The doctor check of proof retention (ADR-059 D8b, D8g §7; node-local, never consensus): a chain with the
     * escape hatch (an exit-mode observer) whose node prunes MPF proofs without the L1-stable anchor floor can stop
     * serving the proofs that relayed exits and the user's exits prove under an anchored or frozen root.
     */
    static Optional<String> pruningWarning(AssetPaymentsSettings settings, Map<String, String> chainSettings) {
        boolean pruning = "true".equalsIgnoreCase(chainSettings.getOrDefault("state.proof-pruning.enabled", "false")
                .trim());
        boolean floor = "true".equalsIgnoreCase(chainSettings.getOrDefault(
                "state.proof-pruning.l1-stable-anchor-floor", "false").trim());
        if (settings.exitModeTopic().isEmpty() || !pruning || floor) return Optional.empty();
        return Optional.of("asset-payments: state.proof-pruning.enabled=true without"
                + " state.proof-pruning.l1-stable-anchor-floor=true: this node can prune the proofs under the live"
                + " anchor's root that Exit relaying and user exits need; set the floor (ADR-059 D8b), or leave proof"
                + " pruning off. Once exit mode is recorded, the frozen height is kept either way (D8g §7).");
    }

    /** ADR-066 D8: the longest component id whose physical key parameters fit the scripts' 64-byte bound. */
    static final int MAX_COMPONENT_ID = 21;
    static final String COMPONENT_ID = AssetPaymentsSettings.PREFIX + "component-id";

    /**
     * ADR-066 D8: the settings the ledger is parsed from. As a composite component, the committed configuration is
     * expanded ({@link AssetPaymentsSettings#expandComponentConfiguration}) and {@code component-id} is the id the
     * composite gives it: a configured value that differs is refused, and so is an id longer than
     * {@value #MAX_COMPONENT_ID} characters, whose key parameters could not fit the scripts. Standalone, the settings
     * are used as they are.
     */
    static Map<String, String> settings(AppStateMachineContext context) {
        Map<String, String> expanded = AssetPaymentsSettings.expandComponentConfiguration(context.settings());
        if (context.componentId().isEmpty()) {
            // Codex N4: only a composite gives the ledger a component id; a standalone chain configuring one would
            // derive another chain's script parameters.
            if (expanded.containsKey(COMPONENT_ID)) {
                throw new IllegalArgumentException(COMPONENT_ID + " is set only by a composite for its payments"
                        + " component; a standalone chain configures none (ADR-066 D8)");
            }
            return expanded;
        }
        String id = context.componentId().get();
        if (id.length() > MAX_COMPONENT_ID) {
            throw new IllegalArgumentException("asset-payments component id '" + id + "' is longer than "
                    + MAX_COMPONENT_ID + " characters: its physical proof-key prefixes would exceed the scripts'"
                    + " 64-byte parameter bound (ADR-066 D8)");
        }
        String configured = expanded.get(COMPONENT_ID);
        if (configured != null && !configured.equals(id)) {
            throw new IllegalArgumentException(COMPONENT_ID + " (" + configured + ") differs from the component id ("
                    + id + ") the composite gives this ledger (ADR-066 D8)");
        }
        Map<String, String> withId = new java.util.LinkedHashMap<>(expanded);
        withId.put(COMPONENT_ID, id);
        return withId;
    }

    /**
     * ADR-066 D8 (Codex N5): a payments component owns every topic its own {@code apply} handles, so no observation,
     * governance, issuer or KYC message can reach the binding workflow instead; and it never owns the standalone intent
     * topic, whose intents a composite takes only through its ingress and the kernel.
     */
    static void checkOwnedTopics(AssetPaymentsSettings settings, AppStateMachineContext context) {
        if (context.componentId().isEmpty()) return;
        List<String> owned = context.componentOwnedTopics();
        if (owned.contains(AssetPaymentsContract.INTENT_TOPIC)) {
            throw new IllegalArgumentException("a payments component cannot own " + AssetPaymentsContract.INTENT_TOPIC
                    + ": intents enter a composite through its ingress topic (ADR-066 D8)");
        }
        List<String> missing = settings.componentOwnedTopics().stream().filter(topic -> !owned.contains(topic))
                .toList();
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("payments component " + context.componentId().get()
                    + " must own the topics its ledger handles; missing " + missing + " (ADR-066 D8)");
        }
    }

    @Override
    public AppStateMachine create() {
        throw new IllegalArgumentException("asset-payments requires its machines.asset-payments.* configuration");
    }

    @Override
    public AppStateMachine create(AppStateMachineContext context) {
        AppChainConsensusProfile profile = context.consensusProfile().orElseThrow(() ->
                new IllegalArgumentException("asset-payments requires the chain's consensus profile"));
        // ADR-059 D8g R5: the depth term on every node, the cadence term only where this node anchors (R8); the plugin
        // settings carry neither.
        // ADR-066 D8: a composite child's committed configuration is expanded for the parser, with the component id
        // the composite gives it; standalone settings pass unchanged.
        AssetPaymentsSettings settings = AssetPaymentsSettings.parse(context.chainId(), settings(context),
                new AssetPaymentsSettings.FrameworkTiming(profile.l1StabilityDepth(), context.anchorMaxIntervalMs()));
        pruningWarning(settings, context.settings()).ifPresent(warning -> LOG.warn("{}", warning));
        checkOwnedTopics(settings, context);
        if (profile.l1StabilityDepth() < settings.minStabilityDepth()) {
            throw new IllegalArgumentException("asset-payments requires l1.stability-depth >= "
                    + settings.minStabilityDepth());
        }
        // D7 step 4: settlement batches are effects, so they are emitted only on a chain with effects enabled.
        // The profile is consensus configuration, so every member makes the same choice.
        // Governed commands are decided against the membership epoch at each block's height (D14).
        AppChainMembershipView membership = context.membershipView().orElse(null);
        if (!profile.effectsEnabled()) {
            return new AssetPaymentsStateMachine(settings, profile.blockMaxForwardSkewMs(), false,
                    settings.settlement().batchSize(), membership);
        }
        AssetPaymentsSettings.Settlement settlement = settings.settlement();
        int payloadCap = SettlementBatchV1.maxClaimsWithin(profile.effectsMaxPayloadBytes());
        if (payloadCap < 1) {
            throw new IllegalArgumentException("effects.max-payload-bytes (" + profile.effectsMaxPayloadBytes()
                    + ") cannot carry one asset.settlement.batch");
        }
        long expiryWindow = Math.min(profile.effectsMaxExpiryBlocks(), profile.effectsResultWindowBlocks());
        if (settlement.expiryBlocks() > expiryWindow) {
            // The runtime would refuse every batch effect at emission, so no claim would ever be batched.
            throw new IllegalArgumentException("machines.asset-payments.settlement.expiry-blocks ("
                    + settlement.expiryBlocks() + ") exceeds the chain's effect expiry window (" + expiryWindow + ")");
        }
        return new AssetPaymentsStateMachine(settings, profile.blockMaxForwardSkewMs(), true,
                Math.min(settlement.batchSize(), payloadCap), membership);
    }
}
