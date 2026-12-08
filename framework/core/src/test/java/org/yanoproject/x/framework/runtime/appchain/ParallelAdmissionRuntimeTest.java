package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-067 D9.1 end to end: a proposer with the node's pool admits a large block through the parallel pre-pass. */
class ParallelAdmissionRuntimeTest {
    @TempDir
    Path directory;

    @Test
    void aProposerWithAPoolAdmitsALargeBlockThroughThePrePass() throws Exception {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) 81);
        String self = HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
        AppChainConfig config = AppChainConfig.builder("parallel-admission")
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(Set.of(self)).proposerKeyHex(self).threshold(1)
                .blockIntervalMs(1_500).poolMaxMessages(10_000).stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id()))
                .build();
        try (SimpleEventBus events = new SimpleEventBus();
             ParallelExecution parallel = new ParallelExecution(4)) {
            AppLedgerRuntime runtime = new AppLedgerRuntime(config, 424242, events, new OrderedLogStateMachine(),
                    directory.resolve("ledger").toString(), PluginProviderRegistry.empty(),
                    LoggerFactory.getLogger(ParallelAdmissionRuntimeTest.class));
            try {
                runtime.useParallelExecution(parallel);
                runtime.start();
                // Hold proposals until every message is pooled, so one proposal has them all (no vacuous pass).
                AtomicBoolean proposalsOpen = new AtomicBoolean();
                runtime.engine.setVotingHealth(proposalsOpen::get);
                List<String> ids = new ArrayList<>();
                for (int i = 0; i < 3 * ProposalAdmission.MIN_CANDIDATES; i++) {
                    ids.add(runtime.submit("orders", new byte[] {'m', (byte) i}));
                }
                assertThat(runtime.poolForTesting().size()).isEqualTo(ids.size());
                assertThat(runtime.tipHeight()).isZero();
                proposalsOpen.set(true);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (!ids.stream().allMatch(id -> runtime.messageHeight(HexFormat.of().parseHex(id)).isPresent())) {
                    assertThat(System.nanoTime()).as("all messages final").isLessThan(deadline);
                    Thread.sleep(10);
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> status = (Map<String, Object>) runtime.status().get("parallelExecution");
                assertThat(status).containsEntry("threads", 4).containsEntry("admissionPrePassFailures", 0L);
                assertThat(status.get("admissionPrePasses")).isEqualTo(1L);
                assertThat(status.get("admissionReused")).isEqualTo((long) ids.size());
                assertThat(ids.stream().map(id -> runtime.messageHeight(HexFormat.of().parseHex(id)).orElseThrow())
                        .distinct()).as("one block").hasSize(1);
            } finally {
                runtime.close();
            }
        }
    }
}
