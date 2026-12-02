package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.events.impl.SimpleEventBus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppCapabilityManifest;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.proof.ProofSubjectProvider;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A node pools and relays its own messages in sender-seq order (ADR 008.1.1 I1.2a). Local admission runs for an
 * uneven time per message, so with the seq taken before admission a later seq reached the pool first, was
 * finalized first, and the replay floor (I1.2) then dropped the earlier message whose submitter already had
 * its id: the DevKit throughput pilot's "dropped: stale sender-seq" for payments answered 202.
 */
@Timeout(120)
class LocalSubmissionOrderTest {
    private static final int THREADS = 16;
    private static final int PER_THREAD = 40;

    @TempDir
    Path directory;

    @Test
    void everyAcceptedSubmissionIsFinalizedDespiteUnevenAdmission() throws Exception {
        byte[] seed = seed(73);
        String self = publicKeyHex(seed);
        AppChainConfig config = baseConfig("seq-order-finalized", seed)
                .memberKeysHex(Set.of(self))
                .proposerKeyHex(self)
                .threshold(1)
                .build();
        SlowAdmissionLog machine = new SlowAdmissionLog();
        SimpleEventBus events = new SimpleEventBus();
        AppLedgerRuntime runtime = new AppLedgerRuntime(config, 424242, events, machine,
                directory.resolve("finalized").toString(), PluginProviderRegistry.empty(),
                LoggerFactory.getLogger(getClass()));
        try {
            runtime.start();
            List<String> accepted = submitConcurrently(runtime);
            assertThat(accepted).hasSize(THREADS * PER_THREAD);

            List<String> missing = awaitFinalized(runtime, accepted);
            assertThat(missing).as("accepted submissions never finalized (dropped as stale sender-seq)").isEmpty();

            // The finalized history carries this sender's seqs strictly increasing, in block order.
            List<Long> finalizedSeqs = new ArrayList<>();
            for (long height = 1; height <= runtime.tipHeight(); height++) {
                AppBlock block = runtime.block(height).orElseThrow();
                for (AppMessage message : block.messages()) {
                    finalizedSeqs.add(message.getSenderSeq());
                }
            }
            assertThat(finalizedSeqs).hasSize(accepted.size()).isSorted().doesNotHaveDuplicates();
        } finally {
            runtime.close();
            events.close();
        }
    }

    @Test
    void poolAndPeerQueueReceiveOwnMessagesInSeqOrderUnderContention() throws Exception {
        byte[] seed = seed(74);
        String self = publicKeyHex(seed);
        String other = publicKeyHex(seed(75));
        // Another member proposes, so nothing leaves the pool: its order is what this node would propose.
        AppChainConfig config = baseConfig("seq-order-pool", seed)
                .memberKeysHex(Set.of(self, other))
                .proposerKeyHex(other)
                .threshold(2)
                .peers(List.of(new AppChainConfig.AppPeer("apphost", 13337)))
                .build();
        SlowAdmissionLog machine = new SlowAdmissionLog();
        SimpleEventBus events = new SimpleEventBus();
        RecordingTransport transport = new RecordingTransport();
        AppLedgerRuntime runtime = new AppLedgerRuntime(config, 424242, events, machine,
                directory.resolve("pool").toString(), PluginProviderRegistry.empty(),
                LoggerFactory.getLogger(getClass()));
        try {
            runtime.wireSharedTransport(transport, Set.of("apphost:13337"));
            runtime.start();
            List<String> accepted = submitConcurrently(runtime);

            List<AppMessage> pooled = runtime.pendingMessagesForTesting();
            assertThat(ids(pooled)).containsExactlyInAnyOrderElementsOf(accepted);
            assertThat(seqs(pooled)).as("pool order is sender-seq order").isSorted().doesNotHaveDuplicates();

            List<AppMessage> relayed;
            synchronized (transport.enqueued) {
                relayed = List.copyOf(transport.enqueued);
            }
            assertThat(ids(relayed)).as("peer queue order is pool order").isEqualTo(ids(pooled));
        } finally {
            runtime.close();
            events.close();
        }
    }

    private static List<String> submitConcurrently(AppLedgerRuntime runtime) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<List<String>>> futures = new ArrayList<>();
            for (int thread = 0; thread < THREADS; thread++) {
                int index = thread;
                futures.add(workers.submit(() -> {
                    Random random = new Random(index);
                    List<String> ids = new ArrayList<>();
                    start.await();
                    SlowAdmissionLog.SUBMITTER.set(true);
                    for (int sequence = 0; sequence < PER_THREAD; sequence++) {
                        // Uneven admission: most messages are quick, some wait up to 12 ms.
                        SlowAdmissionLog.DELAY_MS.set(random.nextInt(4) == 0 ? 2 + random.nextInt(11) : 0);
                        byte[] body = ByteBuffer.allocate(8).putInt(index).putInt(sequence).array();
                        ids.add(runtime.submit("orders", body));
                    }
                    return ids;
                }));
            }
            start.countDown();
            List<String> accepted = Collections.synchronizedList(new ArrayList<>());
            for (Future<List<String>> future : futures) {
                accepted.addAll(future.get(60, TimeUnit.SECONDS));
            }
            return accepted;
        } finally {
            workers.shutdownNow();
        }
    }

    private static List<String> awaitFinalized(AppLedgerRuntime runtime, List<String> ids)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        List<String> missing = new ArrayList<>(ids);
        long lastTip = -1;
        long idleSince = System.nanoTime();
        while (!missing.isEmpty() && System.nanoTime() < deadline) {
            missing.removeIf(id -> runtime.messageHeight(HexFormat.of().parseHex(id)).isPresent());
            long tip = runtime.tipHeight();
            if (tip != lastTip) {
                lastTip = tip;
                idleSince = System.nanoTime();
            } else if (System.nanoTime() - idleSince > TimeUnit.SECONDS.toNanos(3)) {
                break; // nothing left to propose: the rest was dropped
            }
            Thread.sleep(20);
        }
        return missing;
    }

    private static List<String> ids(List<AppMessage> messages) {
        return messages.stream().map(AppMessage::getMessageIdHex).toList();
    }

    private static List<Long> seqs(List<AppMessage> messages) {
        return messages.stream().map(AppMessage::getSenderSeq).toList();
    }

    private static AppChainConfig.Builder baseConfig(String chainId, byte[] seed) {
        return AppChainConfig.builder(chainId)
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .blockIntervalMs(20)
                .poolMaxMessages(10_000)
                .stateMachineId(OrderedLogStateMachine.ID)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING,
                        AppLedgerOperatingProfile.STANDALONE.id()));
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }

    private static String publicKeyHex(byte[] seed) {
        return HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
    }

    /** Thread-safe peer session that records the order messages are put on it. */
    private static final class RecordingTransport extends SharedAppTransport {
        final List<AppMessage> enqueued = new ArrayList<>();

        RecordingTransport() {
            super(com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig.builder()
                    .chainIds(Set.of("seq-order-pool")).build(),
                    Set.of("apphost:13337"), LoggerFactory.getLogger("recording-transport"));
        }

        @Override
        boolean isUp(String endpointKey) {
            return true;
        }

        @Override
        AgentOffer.Result enqueue(String endpointKey, AppMessage message) {
            synchronized (enqueued) {
                enqueued.add(message);
            }
            return AgentOffer.Result.ACCEPTED;
        }

        @Override
        boolean requestCatchUp(String endpointKey, String chainId, long fromHeight, long toHeight,
                               AppPeerClient.CatchUpHandler handler) {
            return false;
        }
    }

    /** The ordered log with local admission that takes as long as the submitting thread asks. */
    private static final class SlowAdmissionLog implements AppStateMachine {
        static final ThreadLocal<Boolean> SUBMITTER = ThreadLocal.withInitial(() -> false);
        static final ThreadLocal<Integer> DELAY_MS = ThreadLocal.withInitial(() -> 0);
        private final OrderedLogStateMachine delegate = new OrderedLogStateMachine();

        @Override
        public String id() { return delegate.id(); }

        @Override
        public AppCapabilityManifest capabilityManifest() { return delegate.capabilityManifest(); }

        @Override
        public Optional<TransitionKernel<?, ?>> transitionKernel() { return delegate.transitionKernel(); }

        @Override
        public List<ProofSubjectProvider> proofSubjectProviders() { return delegate.proofSubjectProviders(); }

        @Override
        public AdmissionResult validateForBlock(AppMessage message, AdmissionContext context) {
            if (SUBMITTER.get() && DELAY_MS.get() > 0) {
                try {
                    Thread.sleep(DELAY_MS.get());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
            return delegate.validateForBlock(message, context);
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            delegate.apply(context, writer, effects);
        }
    }
}
