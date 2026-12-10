package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * ADR-069 D10 and D9: the setting parses and validates, {@code off}, {@code shadow} and {@code leader} run (M2),
 * {@code full} is refused until M3, and no digest moves.
 */
class BlockSpeculationSettingTest {
    private static final String CHAIN = "speculation-setting";

    @Test
    void unsetAndOffAreOff() {
        assertThat(BlockSpeculation.fromSettings(Map.of(), true, 0)).isEqualTo(BlockSpeculation.OFF);
        assertThat(BlockSpeculation.fromSettings(Map.of("block.speculation", " OFF "), false, 1_000))
                .isEqualTo(BlockSpeculation.OFF);
        assertThat(BlockSpeculation.fromSettings(Map.of("block.speculation", ""), true, 0))
                .isEqualTo(BlockSpeculation.OFF);
    }

    @Test
    void shadowAndLeaderRunAndFullIsRecognisedAndRefusedInThisBuild() {
        assertThat(BlockSpeculation.fromSettings(Map.of("block.speculation", "shadow"), true, 0))
                .isEqualTo(BlockSpeculation.SHADOW);
        assertThat(BlockSpeculation.fromSettings(Map.of("block.speculation", " Leader "), true, 0))
                .isEqualTo(BlockSpeculation.LEADER);
        // Q2: leader runs on a chain with a backward-skew bound (it ages out at half the bound); full does not.
        assertThat(BlockSpeculation.fromSettings(Map.of("block.speculation", "leader"), true, 1_000))
                .isEqualTo(BlockSpeculation.LEADER);
        assertThatThrownBy(() -> BlockSpeculation.fromSettings(Map.of("block.speculation", "full"), true, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("block.speculation=full is not available in this build; only off, shadow and leader are");
        assertThatThrownBy(() -> BlockSpeculation.fromSettings(Map.of("block.speculation", "on"), true, 0))
                .hasMessage("block.speculation must be one of off, shadow, leader or full");
    }

    /** D10's start-time refusals hold before the availability gate, so M2 only widens {@code AVAILABLE}. */
    @Test
    void startTimeRefusalsOfD10() {
        assertThatThrownBy(() -> BlockSpeculation.fromSettings(Map.of("block.speculation", "leader"), false, 0))
                .hasMessage("block.speculation=leader requires block.propose-on-commit");
        assertThatThrownBy(() -> BlockSpeculation.fromSettings(Map.of("block.speculation", "full"), true, 1_000))
                .hasMessageContaining("full refuses a chain whose consensus profile sets "
                        + "block-time.max-backward-skew-ms above 0");
    }

    @Test
    void theEngineStartsWithOffShadowAndLeaderButNotFull(@TempDir Path directory) throws Exception {
        for (String value : new String[]{"off", "shadow", "leader"}) {
            AppChainEngine engine = engine(directory.resolve(value), Map.of("block.speculation", value));
            try {
                assertThat(engine.speculation().value()).isEqualTo(value);
                assertThat(engine.speculationStatus()).containsEntry("mode", value)
                        .containsEntry("publicationRecords", java.util.List.of());
            } finally {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        }
        assertThatThrownBy(() -> engine(directory.resolve("full"), Map.of("block.speculation", "full")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not available in this build");
        assertThatThrownBy(() -> engine(directory.resolve("no-poc"), Map.of("block.speculation", "leader",
                AppChainEngine.PROPOSE_ON_COMMIT_SETTING, "false")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requires block.propose-on-commit");
    }

    /** D10: node-local, so the consensus context of every height is the same with the setting as without it. */
    @Test
    void theSettingMovesNoConsensusDigest() {
        AppChainConfig without = config(Map.of());
        AppChainConfig with = config(Map.of("block.speculation", "off"));
        MemberGroup group = new MemberGroup(without.memberKeysHex(), 1);
        byte[] genesis = new byte[32];
        for (long height = 1; height <= 3; height++) {
            assertThat(AppChainEngine.consensusContextDigest(with, group, genesis,
                    EffectsSettings.from(with).consensusProfile(with), new byte[32], new byte[32], height))
                    .isEqualTo(AppChainEngine.consensusContextDigest(without, group, genesis,
                            EffectsSettings.from(without).consensusProfile(without), new byte[32], new byte[32],
                            height));
        }
    }

    /** D9: the opt-in is a separate boolean, false by default, and the capability manifest has no field for it. */
    @Test
    void theOptInIsNotPartOfTheCapabilityManifest() {
        assertThat(new OrderedLogStateMachine().speculativeExecution()).isTrue();
        assertThat(new NoOp().speculativeExecution()).as("false by default").isFalse();
        assertThat(Arrays.stream(org.yanoproject.x.framework.api.appchain.AppCapabilityManifest.class
                .getRecordComponents()).map(java.lang.reflect.RecordComponent::getName))
                .noneMatch(name -> name.toLowerCase(java.util.Locale.ROOT).contains("specul"));
    }

    private static AppChainEngine engine(Path directory, Map<String, String> settings) {
        AppChainConfig config = config(settings);
        AppMessageSigner signer = new AppMessageSigner(HexUtil.encodeHexString(seed()));
        AppLedgerStore ledger = new AppLedgerStore(directory.toString(), mock(Logger.class));
        try {
            return new AppChainEngine(config, ledger, new AppMsgPool(10), new NoOp(), signer,
                    new MemberGroup(config.memberKeysHex(), 1), new Fixed(), 60_000, 10, config.blockMaxBytes(),
                    (topic, body) -> null, mock(Logger.class));
        } catch (RuntimeException refused) {
            ledger.close();
            throw refused;
        }
    }

    private static AppChainConfig config(Map<String, String> settings) {
        AppMessageSigner signer = new AppMessageSigner(HexUtil.encodeHexString(seed()));
        return AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed()))
                .memberKeysHex(Set.of(signer.publicKeyHex()))
                .proposerKeyHex(signer.publicKeyHex())
                .threshold(1)
                .pluginSettings(new HashMap<>(settings))
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
    }

    private static byte[] seed() {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 61);
        return seed;
    }

    private static final class NoOp implements AppStateMachine {
        @Override
        public String id() {
            return "no-op";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }

    private static final class Fixed implements SequencerMode {
        @Override
        public String id() {
            return "fixed";
        }

        @Override
        public boolean shouldProposeNow(long height) {
            return true;
        }

        @Override
        public void init(SequencerContext context) {
        }

        @Override
        public ProposalEligibility checkProposal(byte[] proposerKey, long height) {
            return ProposalEligibility.ACCEPT;
        }
    }
}
