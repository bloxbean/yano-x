package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfileCommitment;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.observation.AppObservationEmitter;
import org.yanoproject.x.framework.api.appchain.observation.ObservationAnchorType;
import org.yanoproject.x.framework.api.appchain.observation.ObservationDefinition;
import org.yanoproject.x.framework.api.appchain.observation.ObservationHashes;
import org.yanoproject.x.framework.api.appchain.observation.ObservationIntent;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.observation.ObservationReporterMode;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-069 T1 (strengthened in r2 and r3): chained-candidate parity, judged against the serial reference harness.
 * Both paths commit; the comparison covers every persisted byte (roots, MPF node sets, blocks, metadata, indexes,
 * effect and outcome rows), not only the prepared roots.
 */
@Timeout(120)
class ChainedExecutionParityTest {
    private static final long T0 = 1_700_000_000_000L;
    private static final Map<String, String> EFFECTS = Map.of(
            "effects.enabled", "true", "effects.max-per-block", "64", "effects.max-payload-bytes", "256");

    @TempDir
    Path directory;

    @Test
    void randomPairsCommitTheSerialBytes() {
        Random random = new Random(0x069_01L);
        try (ChainedExecutionHarness harness = new ChainedExecutionHarness(directory, machines(OptionalLong.empty()),
                EFFECTS)) {
            harness.block(T0, "w:seed=0", "o:seed");
            long time = T0;
            for (int pair = 0; pair < 25; pair++) {
                Optional<PipelineBarrier.Reason> barrier = harness.pair(time += 10, bodies(random, false),
                        time += 10, bodies(random, random.nextInt(4) == 0));
                assertThat(barrier).as("a plain parent chains").isEmpty();
                harness.assertSameHeights();
            }
            harness.closeAndCompareStores();
        }
    }

    @Test
    void aKeyReadAndWrittenInBothBlocksMatches() {
        try (ChainedExecutionHarness harness = new ChainedExecutionHarness(directory, machines(OptionalLong.empty()),
                EFFECTS)) {
            harness.block(T0, "w:counter=0");
            for (int pair = 0; pair < 5; pair++) {
                assertThat(harness.pair(T0 + 10 * pair, new String[]{"i:counter", "w:x=" + pair, "d:x"},
                        T0 + 10 * pair + 5, new String[]{"i:counter", "i:counter", "o:counter"})).isEmpty();
            }
            harness.assertSameHeights();
            assertThat(harness.chained.store.stateGet(bytes("app/counter"))).contains(longBytes(15));
            harness.closeAndCompareStores();
        }
    }

    /** D3: N commits and closes its prepared commit in the middle of the child's reads. */
    @Test
    void theParentCommittingInTheMiddleOfTheChildsReadsChangesNothing() {
        Random random = new Random(0x069_02L);
        try (ChainedExecutionHarness harness = new ChainedExecutionHarness(directory, machines(OptionalLong.empty()),
                EFFECTS)) {
            harness.block(T0, "w:a=1");
            for (int pair = 0; pair < 10; pair++) {
                List<String> child = new ArrayList<>(List.of(bodies(random, false)));
                child.add(random.nextInt(child.size() + 1), "h:");
                child.add("i:a");
                assertThat(harness.pair(T0 + 10 * pair, new String[]{"i:a", "w:b=" + pair}, T0 + 10 * pair + 5,
                        child.toArray(String[]::new), ChainedExecutionHarness.MidRead.COMMIT_PARENT)).isEmpty();
            }
            harness.assertSameHeights();
            harness.closeAndCompareStores();
        }
    }

    @Test
    void orderedLogPairsCommitTheSerialBytes() {
        Random random = new Random(0x069_03L);
        try (ChainedExecutionHarness harness = new ChainedExecutionHarness(directory, OrderedLogStateMachine::new,
                Map.of())) {
            harness.block(T0, "first");
            for (int pair = 0; pair < 15; pair++) {
                String[] parent = new String[1 + random.nextInt(20)];
                String[] child = new String[1 + random.nextInt(20)];
                for (int index = 0; index < parent.length; index++) {
                    parent[index] = "p" + pair + "-" + index;
                }
                for (int index = 0; index < child.length; index++) {
                    child[index] = "c" + pair + "-" + index;
                }
                assertThat(harness.pair(T0 + 10 * pair, parent, T0 + 10 * pair + 5, child)).isEmpty();
            }
            harness.assertSameHeights();
            harness.closeAndCompareStores();
        }
    }

    /** D4.1: a parent that stages effect records is not chained; a chained child that emits effects matches. */
    @Test
    void effectsInTheParentFallBackAndEffectsInTheChildMatch() {
        try (ChainedExecutionHarness harness = new ChainedExecutionHarness(directory, machines(OptionalLong.empty()),
                EFFECTS)) {
            harness.block(T0, "w:a=1");
            assertThat(harness.pair(T0 + 10, new String[]{"e:parent"}, T0 + 20, new String[]{"e:child"}))
                    .contains(PipelineBarrier.Reason.EFFECTS);
            assertThat(harness.pair(T0 + 30, new String[]{"w:b=2"}, T0 + 40, new String[]{"e:child-2", "i:a"}))
                    .isEmpty();
            harness.assertSameHeights();
            harness.closeAndCompareStores();
        }
    }

    /**
     * Review item 5: a plain parent whose chained child watches an L1-independent observation. The child stages its
     * observation rows at its own commit, exactly as the serial chain does.
     */
    @Test
    void aChainedChildThatWatchesAnObservationStagesTheSerialRows() {
        try (ChainedExecutionHarness harness = new ChainedExecutionHarness(directory, WatchingMachine::new,
                Map.of(), ChainedExecutionParityTest::observationKernel)) {
            harness.block(T0, "w:a");
            assertThat(harness.pair(T0 + 10, new String[]{"w:b"}, T0 + 20, new String[]{"v:order-1", "w:c"}))
                    .as("the parent is plain").isEmpty();
            harness.assertSameHeights();
            harness.closeAndCompareStores();
            assertThat(ChainedExecutionHarness.dump(directory.resolve("chained")).get("app_observations_v1"))
                    .as("the child's observation rows exist").isNotEmpty();
        }
    }

    /**
     * T1(b): the same outcome lookup key repeated across N, N+1 and later blocks, crossing that key's timestamp
     * expiry. The persisted index lookups and deletions agree after every pair.
     */
    @Test
    void outcomeIndexLookupsAndDeletionsMatchAcrossExpiry() {
        long retention = 1_000;
        try (ChainedExecutionHarness harness = new ChainedExecutionHarness(directory,
                machines(OptionalLong.of(retention)), EFFECTS)) {
            harness.block(T0, "o:key", "o:other");
            List<String> lookups = new ArrayList<>();
            long time = T0;
            for (int pair = 0; pair < 12; pair++) {
                // the key repeats in both blocks; every third pair jumps past the retention window
                time += pair % 3 == 2 ? retention + 1 : 100;
                long parentTime = time;
                time += pair % 3 == 0 ? retention : 10;
                assertThat(harness.pair(parentTime, new String[]{"o:key", "o:p" + pair},
                        time, new String[]{"o:key", "o:c" + pair})).isEmpty();
                harness.assertSameHeights();
                for (String key : List.of("key", "other", "p" + pair, "c" + pair, "p0")) {
                    Optional<long[]> expected = harness.serial.store.outcomeIndex("parity", bytes(key));
                    Optional<long[]> actual = harness.chained.store.outcomeIndex("parity", bytes(key));
                    assertThat(actual.map(ChainedExecutionParityTest::position))
                            .as("index of %s after pair %d", key, pair)
                            .isEqualTo(expected.map(ChainedExecutionParityTest::position));
                    lookups.add(key + "@" + pair + "=" + expected.map(ChainedExecutionParityTest::position));
                }
                assertThat(harness.chained.store.outcomePruneWatermark())
                        .isEqualTo(harness.serial.store.outcomePruneWatermark());
            }
            assertThat(harness.serial.store.outcomePruneWatermark()).as("the sequence crossed expiry").isPositive();
            assertThat(lookups).as("some index rows were deleted").anyMatch(entry -> entry.endsWith("=Optional.empty"));
            assertThat(lookups).as("some index rows exist").anyMatch(entry -> !entry.endsWith("=Optional.empty"));
            harness.closeAndCompareStores();
        }
    }

    /**
     * T1(a): the child's prepared commit holds an MPF read stamp. A prune queued while it is held does not run until
     * the child commits, and the chained and serial stores then agree on every retained root and node.
     */
    @Test
    void proofPruningWaitsForTheChildAndRetainsTheSerialRoots() throws Exception {
        ExecutorService pruner = Executors.newSingleThreadExecutor();
        try (ChainedExecutionHarness harness = new ChainedExecutionHarness(directory, machines(OptionalLong.empty()),
                EFFECTS)) {
            for (int height = 1; height <= 4; height++) {
                harness.block(T0 + height, "w:k" + height + "=" + height, "i:counter");
            }
            ChainedExecutionHarness.Chain chained = harness.chained;
            AppBlock parentBlock = chained.next(T0 + 10, "i:counter", "w:p=1");
            ChainedExecutionHarness.Executed parent = chained.execute(parentBlock,
                    MpfChainedCandidateTest.open(chained.store));
            CandidateState childCandidate = MpfChainedCandidateTest.mpf(chained.store)
                    .tryBeginCandidateOn(parent.commit(), 6).orElseThrow();
            AppBlock childBlock = chained.childOf(parent, T0 + 20, "i:counter", "w:c=1");
            ChainedExecutionHarness.Executed child = chained.execute(childBlock, childCandidate);

            Future<Integer> prune = pruner.submit(() -> chained.store.pruneStateProofsBefore(3));
            try {
                MpfChainedCandidateTest.awaitTrue(() -> MpfChainedCandidateTest.mpf(chained.store).prunePending());
                chained.commit(parent); // N commits and releases its stamp; the child's stamp still holds the prune
                Thread.sleep(300);
                assertThat(prune).as("the prune waits for the child's stamp").isNotDone();
                chained.commit(child);
                assertThat(prune.get(10, TimeUnit.SECONDS)).isNotNegative();
            } finally {
                parent.commit().close(); // idempotent; on a failure, release the stamps the prune waits for
                child.commit().close();
                MpfChainedCandidateTest.drain(pruner); // never close the store under a running prune
            }

            harness.serial.commitSerially(harness.serial.next(T0 + 10, "i:counter", "w:p=1"));
            harness.serial.commitSerially(harness.serial.next(T0 + 20, "i:counter", "w:c=1"));
            harness.serial.store.pruneStateProofsBefore(3);
            harness.assertSameHeights();
            for (long height = 3; height <= 6; height++) {
                assertThat(chained.store.stateBackend().snapshot(height).orElseThrow().stateRoot())
                        .isEqualTo(harness.serial.store.stateBackend().snapshot(height).orElseThrow().stateRoot());
            }
            assertThat(chained.store.stateBackend().snapshot(2)).isEmpty();
            harness.closeAndCompareStores();
        } finally {
            pruner.shutdownNow();
        }
    }

    // ------------------------------------------------------------------

    /** The system-input kernel with one observation definition the chain's only member reports on. */
    private static SystemInputKernel observationKernel(AppChainConfig config) {
        EffectsSettings effects = EffectsSettings.from(config);
        var consensusProfile = effects.consensusProfile(config);
        String member = config.memberKeysHex().iterator().next();
        byte[] reporter = HexFormat.of().parseHex(member);
        ObservationDefinition definition = new ObservationDefinition(1, "delivery", 1, filled(1), filled(2),
                filled(3), filled(4), ObservationReporterMode.ACTIVE_MEMBERS,
                ObservationHashes.reporterSetDigest(List.of(reporter)), 0, 1, 1, false, "test", filled(5),
                "identity-v1", ObservationSettings.RAW_EXACT_EVIDENCE, ObservationSettings.EXACT_POLICY,
                filled(6), filled(7), "one-source-v1", "source-version-v1", "digest-v1", 1, 1024, 1024, 1024, 1, 1);
        ObservationProfileV1 profile = new ObservationProfileV1(1, true, 1, 1, 1, 1, 1, 1, 1,
                List.of(definition), 100, 10, 100, 10, 100, 1, 1, 4096, 1024, 8192, 10, 16_384, 1, 20, 3);
        ObservationKernel observations = new ObservationKernel(profile, TestStateCommitments.MPF.genesisId(),
                ChainedExecutionHarness.CHAIN, AppChainConsensusProfileCommitment.digest(consensusProfile), 0,
                height -> new AppChainMembershipEpoch(0, List.of(member), 1),
                ObservationKernel.exactValueRegistry((ignored, round, report) -> report.evidence().length == 0));
        return new SystemInputKernel(effects, new ConsensusProfileGuard(consensusProfile),
                new ObservationProfileGuard(profile), observations);
    }

    private static byte[] filled(int value) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    /** {@code w:k} writes; {@code v:subject} watches a one-shot observation due one block later. Opts in (D9). */
    static final class WatchingMachine implements AppStateMachine {
        @Override
        public String id() {
            return "watching";
        }

        @Override
        public boolean speculativeExecution() {
            return true;
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects,
                          AppObservationEmitter observations) {
            long height = context.block().height();
            for (AppMessage message : context.messages()) {
                String body = new String(message.getBody(), StandardCharsets.UTF_8);
                if (body.startsWith("v:")) {
                    observations.watch(ObservationIntent.oneShot("delivery", body.substring(2), new byte[]{4, 2},
                            ObservationAnchorType.APP_HEIGHT, height + 1, height + 3, height + 3));
                } else {
                    writer.put(bytes("app/" + body.substring(2)), bytes(body));
                }
            }
        }
    }

    private static Supplier<AppStateMachine> machines(OptionalLong retention) {
        return () -> new ParityMachine(retention);
    }

    private static String[] bodies(Random random, boolean effect) {
        int count = 1 + random.nextInt(12);
        List<String> bodies = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            String key = "k" + random.nextInt(8); // few keys: N and N+1 often touch the same ones
            switch (random.nextInt(5)) {
                case 0 -> bodies.add("w:" + key + "=" + random.nextInt(1_000));
                case 1, 2 -> bodies.add("i:" + key);
                case 3 -> bodies.add("d:" + key);
                default -> bodies.add("o:" + key);
            }
        }
        if (effect) {
            bodies.add("e:" + random.nextInt(1_000));
        }
        return bodies.toArray(String[]::new);
    }

    private static String position(long[] position) {
        return position[0] + ":" + position[1];
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] longBytes(long value) {
        return ByteBuffer.allocate(8).putLong(value).array();
    }

    /**
     * Bodies: {@code w:k=v} writes, {@code i:k} reads and increments, {@code d:k} deletes, {@code o:k} emits an outcome
     * keyed {@code k}, {@code e:x} emits an effect, {@code h:} runs the chain's hook (the harness's mid-read step).
     * Declares {@link #speculativeExecution()}: it reads only through its writer and keeps no instance state.
     */
    static final class ParityMachine implements AppStateMachine, ChainedExecutionHarness.Hooked {
        private final OptionalLong retention;
        private Supplier<Runnable> hook = () -> () -> { };

        ParityMachine(OptionalLong retention) {
            this.retention = retention;
        }

        @Override
        public void bind(Supplier<Runnable> hook) {
            this.hook = hook;
        }

        @Override
        public String id() {
            return "parity";
        }

        @Override
        public boolean speculativeExecution() {
            return true;
        }

        @Override
        public OptionalLong outcomeRetentionMs(AppStateReader committed) {
            return retention;
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            for (AppMessage message : context.messages()) {
                String body = new String(message.getBody(), StandardCharsets.UTF_8);
                String argument = body.substring(2);
                switch (body.charAt(0)) {
                    case 'w' -> {
                        String[] pair = argument.split("=", 2);
                        writer.put(bytes("app/" + pair[0]), bytes(pair[1]));
                    }
                    case 'i' -> {
                        byte[] key = bytes("app/" + argument);
                        long current = writer.get(key).filter(value -> value.length == 8)
                                .map(value -> ByteBuffer.wrap(value).getLong()).orElse(0L);
                        writer.put(key, longBytes(current + 1));
                    }
                    case 'd' -> writer.delete(bytes("app/" + argument));
                    case 'o' -> context.outcomes().emit(bytes(argument), bytes("receipt:" + argument));
                    case 'e' -> effects.emit(EffectIntent.of("webhook.post", bytes(argument)).build());
                    case 'h' -> hook.get().run();
                    default -> throw new IllegalArgumentException(body);
                }
            }
        }
    }
}
