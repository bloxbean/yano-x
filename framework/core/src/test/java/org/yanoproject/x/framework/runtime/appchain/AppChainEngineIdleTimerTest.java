package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The non-leader pacemaker: the round timer runs only while the member knows of work the leader has not finalized.
 * Member roles come from the sorted member keys: {@code s0} is the fixed proposer (view 0 leader), {@code s1} leads
 * view 1, and the engine under test is {@code s2}, which leads neither view 0 nor view 1.
 */
@Timeout(60)
class AppChainEngineIdleTimerTest {

    private static final String CHAIN = "idle-timer-chain";
    private static final long ROUND_TIMEOUT_MS = 400;
    private static final long HEIGHT = 1;

    @TempDir
    Path directory;

    private final List<String> broadcastTopics = new CopyOnWriteArrayList<>();
    private final List<Long> timeoutTargetViews = new CopyOnWriteArrayList<>();
    private final AtomicInteger mandatoryProviderCalls = new AtomicInteger();
    private final AtomicInteger resultProviderCalls = new AtomicInteger();
    private final AtomicBoolean rejectAll = new AtomicBoolean();

    private AppMessageSigner proposer;
    private AppMessageSigner viewOneLeader;
    private AppMessageSigner self;
    private Set<String> members;
    private AppLedgerStore ledger;
    private AppMsgPool pool;
    private MemberGroup group;
    private AppChainEngine engine;

    @BeforeEach
    void setUp() {
        List<AppMessageSigner> sorted = List.of(signer(41), signer(42), signer(43)).stream()
                .sorted((left, right) -> left.publicKeyHex().compareTo(right.publicKeyHex()))
                .toList();
        proposer = sorted.get(0);
        viewOneLeader = sorted.get(1);
        self = sorted.get(2);
        members = new HashSet<>(sorted.stream().map(AppMessageSigner::publicKeyHex).toList());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (engine != null) {
            engine.close();
            engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        if (ledger != null) {
            ledger.close();
        }
    }

    @Test
    void idleChainNeverTimesOutItsView() throws Exception {
        start();
        tickFor(4 * ROUND_TIMEOUT_MS);
        assertThat(broadcastTopics).doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(0L);
    }

    @Test
    void pooledWorkTimesOutOnlyOneFullTimeoutAfterItArrives() throws Exception {
        start();
        tickFor(3 * ROUND_TIMEOUT_MS);
        pool.add(message(proposer, "work", 1));
        tickFor(ROUND_TIMEOUT_MS / 2);
        assertThat(broadcastTopics)
                .as("a leader that has not acted for half a round is not replaced, however long the chain idled")
                .doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        tickFor(ROUND_TIMEOUT_MS + 300);
        assertThat(timeoutTargetViews).containsExactly(1L);
        assertThat(pool.size()).as("the selection keeps a proposable message").isEqualTo(1);
    }

    @Test
    void nonLeaderNeverCallsTheSigningInputProviders() throws Exception {
        start();
        tickFor(2 * ROUND_TIMEOUT_MS);
        pool.add(message(proposer, "work", 1));
        engine.setSystemWorkProbe(() -> true);
        tickFor(2 * ROUND_TIMEOUT_MS);
        assertThat(timeoutTargetViews).containsExactly(1L);
        assertThat(mandatoryProviderCalls).hasValue(0);
        assertThat(resultProviderCalls).hasValue(0);
    }

    @Test
    void systemWorkAloneStartsTheTimer() throws Exception {
        start();
        tickFor(2 * ROUND_TIMEOUT_MS);
        assertThat(broadcastTopics).doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        engine.setSystemWorkProbe(() -> true);
        tickFor(ROUND_TIMEOUT_MS + 300);
        assertThat(timeoutTargetViews).containsExactly(1L);
    }

    @Test
    void oneStrayPeerTimeoutOnAnIdleChainGivesExactlyOneViewChange() throws Exception {
        start();
        tickFor(2 * ROUND_TIMEOUT_MS);
        engine.onConsensusMessage(timeoutFrom(proposer, 1, 1));
        tickFor(ROUND_TIMEOUT_MS / 2);
        assertThat(timeoutTargetViews).as("joining waits for a full timeout").isEmpty();
        tickFor(ROUND_TIMEOUT_MS + 300);
        assertThat(timeoutTargetViews).containsExactly(1L);
        assertThat(broadcastTopics).contains(ConsensusCodec.TOPIC_NEW_VIEW);
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(1L);

        tickFor(3 * 2 * ROUND_TIMEOUT_MS);
        assertThat(timeoutTargetViews).as("idle at view 1: no escalation").containsExactly(1L);
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(1L);
    }

    @Test
    void idleViewOneDoesNotEscalateButWorkWithADeadViewOneLeaderReachesViewTwo() throws Exception {
        start();
        installViewOneFromPeers();
        tickFor(3 * 2 * ROUND_TIMEOUT_MS);
        assertThat(timeoutTargetViews).isEmpty();
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(1L);

        pool.add(message(proposer, "work", 1));
        tickFor(2 * ROUND_TIMEOUT_MS + 400);
        assertThat(timeoutTargetViews).containsExactly(2L);
        engine.onConsensusMessage(timeoutFrom(proposer, 1, 2));
        awaitView(2);
    }

    @Test
    void memberWithAnOlderViewLockAndAnEmptyPoolStillTimesOut() throws Exception {
        start();
        ledger.putVoteLock(HEIGHT, 0, new byte[32]);
        installViewOneFromPeers();
        assertThat(pool.size()).isZero();
        tickFor(2 * ROUND_TIMEOUT_MS + 400);
        assertThat(timeoutTargetViews).containsExactly(2L);
    }

    @Test
    void poolOfRejectedMessagesIsPrunedWithoutATimeout() throws Exception {
        start();
        rejectAll.set(true);
        pool.add(message(proposer, "rejected-at-block-time", 1));
        tickFor(2 * ROUND_TIMEOUT_MS + 300);
        assertThat(broadcastTopics).doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        assertThat(pool.size()).as("dropped exactly as the leader drops it").isZero();
        assertThat(engine.sequencerStatus().get("currentView")).isEqualTo(0L);
    }

    @Test
    void poolHoldingOnlyMessagesAwaitingMembershipSendsNoTimeout() throws Exception {
        start();
        AppMessageSigner joining = signer(44);
        Set<String> later = new HashSet<>(members);
        later.add(joining.publicKeyHex());
        group.appendEpoch(5, later, 2);
        pool.add(message(joining, "early", 1));
        tickFor(2 * ROUND_TIMEOUT_MS + 300);
        assertThat(broadcastTopics).doesNotContain(ConsensusCodec.TOPIC_TIMEOUT);
        assertThat(pool.size()).as("a message awaiting its sender's epoch stays pooled").isEqualTo(1);
    }

    // ------------------------------------------------------------------

    private void start() {
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(self))))
                .memberKeysHex(members)
                .proposerKeyHex(proposer.publicKeyHex())
                .threshold(2)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        Logger logger = mock(Logger.class);
        ledger = new AppLedgerStore(directory.resolve("ledger").toString(), logger);
        pool = new AppMsgPool(100);
        group = new MemberGroup(members, 2);
        engine = new AppChainEngine(config, ledger, pool, new Machine(rejectAll), self, group,
                new FixedMode(), ROUND_TIMEOUT_MS, 10, config.blockMaxBytes(),
                (topic, body) -> {
                    broadcastTopics.add(topic);
                    if (ConsensusCodec.TOPIC_TIMEOUT.equals(topic)) {
                        timeoutTargetViews.add(CertifiedConsensusCodec.decodeTimeout(body).targetView());
                    }
                    return null;
                }, logger);
        engine.setMandatoryInputProvider(reference -> {
            mandatoryProviderCalls.incrementAndGet();
            return List.of();
        });
        engine.setObservationResultInputProvider((height, limit) -> {
            resultProviderCalls.incrementAndGet();
            return List.of();
        });
    }

    private void installViewOneFromPeers() throws Exception {
        engine.onConsensusMessage(timeoutFrom(proposer, 1, 1));
        engine.onConsensusMessage(timeoutFrom(viewOneLeader, 2, 1));
        awaitView(1);
        assertThat(timeoutTargetViews).isEmpty();
    }

    private void awaitView(long view) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (!Long.valueOf(view).equals(engine.sequencerStatus().get("currentView"))) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("view " + view + " not installed");
            }
            Thread.sleep(20);
        }
    }

    private void tickFor(long millis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < deadline) {
            engine.proposeTick();
            Thread.sleep(25);
        }
        Thread.sleep(50); // let the engine loop drain the queued ticks
    }

    private AppMessage timeoutFrom(AppMessageSigner peer, long sequence, long targetView) {
        byte[] context = new byte[32];
        byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(HEIGHT, targetView, context,
                new byte[0], new byte[0]);
        CertifiedConsensusCodec.Timeout timeout = new CertifiedConsensusCodec.Timeout(HEIGHT, targetView, context,
                new byte[0], new byte[0], peer.sign(digest));
        return signed(peer, ConsensusCodec.TOPIC_TIMEOUT, CertifiedConsensusCodec.encodeTimeout(timeout), sequence);
    }

    private static AppMessage message(AppMessageSigner sender, String body, long sequence) {
        return signed(sender, "idle-timer", body.getBytes(StandardCharsets.UTF_8), sequence);
    }

    private static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence) {
        long expiresAt = System.currentTimeMillis() / 1_000 + 600;
        byte[] signedBody = AppMessage.signedBodyBytes(CHAIN, topic, sender.publicKey(), sequence, expiresAt, body);
        return AppMessage.builder()
                .version(AppMessage.ENVELOPE_VERSION)
                .messageId(AppMessage.computeMessageId(CHAIN, topic, sender.publicKey(), sequence, expiresAt, body))
                .chainId(CHAIN)
                .topic(topic)
                .sender(sender.publicKey())
                .senderSeq(sequence)
                .expiresAt(expiresAt)
                .body(body)
                .authScheme(AuthScheme.ED25519.getValue())
                .authProof(sender.sign(signedBody))
                .build();
    }

    private static AppMessageSigner signer(int fill) {
        return new AppMessageSigner(HexUtil.encodeHexString(seed(fill)));
    }

    private int seedOf(AppMessageSigner signer) {
        for (int fill = 41; fill <= 43; fill++) {
            if (signer(fill).publicKeyHex().equals(signer.publicKeyHex())) {
                return fill;
            }
        }
        throw new IllegalStateException("unknown signer");
    }

    private static byte[] seed(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    private static final class Machine implements AppStateMachine {
        private final AtomicBoolean rejectAll;

        Machine(AtomicBoolean rejectAll) {
            this.rejectAll = rejectAll;
        }

        @Override
        public String id() {
            return "idle-timer";
        }

        @Override
        public AdmissionResult validateForBlock(AppMessage message, AdmissionContext context) {
            return rejectAll.get() ? AdmissionResult.reject("rejected at block time") : AdmissionResult.accept();
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }

    /** Deterministic leaders: view 0 is the configured proposer, view v the next v-th member. */
    private static final class FixedMode implements SequencerMode {
        @Override
        public String id() {
            return "fixed";
        }

        @Override
        public void init(SequencerContext context) {
        }

        @Override
        public boolean shouldProposeNow(long height) {
            return false;
        }

        @Override
        public ProposalEligibility checkProposal(byte[] proposerKey, long height) {
            return ProposalEligibility.ACCEPT;
        }
    }
}
