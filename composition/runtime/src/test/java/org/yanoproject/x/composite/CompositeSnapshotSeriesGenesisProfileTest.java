package org.yanoproject.x.composite;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipView;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineContext;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSeriesDescriptorV1;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotSourceCommitmentV1;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotDescriptorDraftV1;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotEntry;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.testkit.AppChainTestProfiles;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Authenticated snapshot declarations feed the genesis-pinned state-commitment identity, so they come
 * from the genesis profile only and never from dormant catalog entries installed for a later upgrade.
 */
class CompositeSnapshotSeriesGenesisProfileTest {
    private static final ComponentDescriptor RECORDS = descriptor("records", "records.v1");
    private static final ComponentDescriptor AUDIT = descriptor("audit", "audit.v1");
    private static final CompositeProfile GENESIS = CompositeProfile.of(
            "records", "1", List.of(RECORDS));
    private static final CompositeProfile DORMANT = CompositeProfile.of(
            "records-audited", "2", List.of(RECORDS, AUDIT));

    @Test
    void dormantEntryAddingASnapshotSeriesDoesNotChangeTheDeclarations() {
        CompositeStateMachine genesisOnly = machine(false);
        CompositeStateMachine withDormant = machine(true);

        assertThat(seriesIds(genesisOnly)).containsExactly("records.daily");
        assertThat(sourceIds(genesisOnly)).containsExactly("records.daily");
        assertThat(withDormant.authenticatedSnapshotSeries())
                .isEqualTo(genesisOnly.authenticatedSnapshotSeries());
        assertThat(sourceIds(withDormant)).isEqualTo(sourceIds(genesisOnly));
    }

    private static CompositeStateMachine machine(boolean withDormant) {
        AppChainConsensusProfile limits = AppChainTestProfiles.fromSettings(Map.of(
                "effects.enabled", "true", "effects.max-per-block", "4",
                "effects.result-window-blocks", "3"));
        SnapshotComponent records = new SnapshotComponent("daily");
        List<CompositeProfileCatalog.Entry> entries = new ArrayList<>();
        // Supplied first; the catalog canonicalizes entries by digest either way.
        if (withDormant) {
            entries.add(new CompositeProfileCatalog.Entry(DORMANT,
                    List.of(records, new SnapshotComponent("weekly")), List.of()));
        }
        entries.add(new CompositeProfileCatalog.Entry(GENESIS, List.of(records), List.of()));
        CompositeProfileCatalog catalog = new CompositeProfileCatalog(entries, 4, 3);
        return CompositeStateMachine.create(context(limits), catalog, GENESIS.digest());
    }

    private static List<String> seriesIds(CompositeStateMachine machine) {
        return machine.authenticatedSnapshotSeries().stream()
                .map(AuthenticatedSnapshotSeriesDescriptorV1::seriesId).toList();
    }

    private static List<String> sourceIds(CompositeStateMachine machine) {
        return machine.authenticatedSnapshotSourceCommitments().stream()
                .map(AuthenticatedSnapshotSourceCommitmentV1::seriesId).toList();
    }

    private static AppStateMachineContext context(AppChainConsensusProfile limits) {
        String member = HexFormat.of().formatHex(new byte[32]);
        return new AppStateMachineContext() {
            @Override public String chainId() { return "chain"; }
            @Override public Map<String, String> settings() {
                return Map.of(
                        "membership.mode", "governed",
                        "machines.composite.profile-mode", "governed",
                        "machines.composite.profile-governance.min-activation-lag", "2",
                        "machines.composite.profile-governance.proposal-ttl-blocks", "20",
                        "machines.composite.profile-governance.max-epochs", "10");
            }
            @Override public Optional<AppChainConsensusProfile> consensusProfile() {
                return Optional.of(limits);
            }
            @Override public Optional<AppChainMembershipView> membershipView() {
                return Optional.of(ignored -> new AppChainMembershipEpoch(0, List.of(member), 1));
            }
        };
    }

    private static ComponentDescriptor descriptor(String id, String topic) {
        return new ComponentDescriptor(id, "1.0.0", "config", id + "-state-v1",
                1, 0, List.of(topic), List.of("get"), 1);
    }

    /** A component declaring one off-chain snapshot series with its matching source verifier. */
    static final class SnapshotComponent implements AppStateMachine {
        private final String seriesId;

        SnapshotComponent(String seriesId) {
            this.seriesId = seriesId;
        }

        @Override public String id() { return "snapshot-" + seriesId; }

        @Override
        public List<AuthenticatedSnapshotSeriesDescriptorV1> authenticatedSnapshotSeries() {
            return List.of(new AuthenticatedSnapshotSeriesDescriptorV1(seriesId, seriesId + "-v1",
                    AuthenticatedSnapshotSeriesDescriptorV1.Trigger.APPLICATION_MESSAGE,
                    StateCommitmentProfiles.MPF.id(), StateCommitmentProfiles.MPF.formatFingerprint(),
                    StateCommitmentProfiles.MPF.proofEncodingId(),
                    AuthenticatedSnapshotSeriesDescriptorV1.VerificationTarget.OFF_CHAIN,
                    AuthenticatedSnapshotSeriesDescriptorV1.Visibility.PUBLIC,
                    "blake2b256", seriesId + "-source-v1", 10, 4096, 256, 8192, 100,
                    AuthenticatedSnapshotSeriesDescriptorV1.RecoveryCoverage.DATASET));
        }

        @Override
        public List<AuthenticatedSnapshotSourceCommitmentV1> authenticatedSnapshotSourceCommitments() {
            return List.of(new AuthenticatedSnapshotSourceCommitmentV1() {
                @Override public String seriesId() { return seriesId; }
                @Override public String algorithm() { return "blake2b256"; }
                @Override public String wireVersion() { return seriesId + "-source-v1"; }
                @Override public byte[] initial(SnapshotDescriptorDraftV1 draft) { return new byte[32]; }
                @Override public byte[] append(byte[] accumulator, long chunkIndex,
                                               List<SnapshotEntry> entries) {
                    return accumulator;
                }
                @Override public byte[] finish(byte[] accumulator, long chunks, long entries) {
                    return accumulator;
                }
            });
        }

        @Override
        public void apply(AppBlockExecutionContext execution, AppStateWriter state, AppEffectEmitter effects) {
        }
    }
}
