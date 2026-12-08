package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Regression tests for four consensus gaps around view changes, one per fix:
 *
 * <ol>
 *     <li>a member never commits in view v after durably timing out any higher view at that height, even when it
 *     restarts in an earlier view than the one it timed out;</li>
 *     <li>a view install is persisted before the member changes view, so a failed write leaves it in its old view;
 *     </li>
 *     <li>a prepared certificate and its value are persisted together or not at all;</li>
 *     <li>a member that installed a view answers a stale timeout with its NewView;</li>
 *     <li>a leader that lacks the prepared value its new view requires does not propose a fresh one.</li>
 * </ol>
 *
 * <p>Three engines share an in-memory network whose deliveries each test chooses. A (sorted first) is the fixed
 * view-0 proposer, so B leads view 1 and C leads view 2.
 */
@Timeout(60)
class AppChainEngineConsensusHardeningTest {

    private static final String CHAIN = "consensus-hardening";
    private static final long ROUND_TIMEOUT_MS = 300;
    private static final int A = 0;
    private static final int B = 1;
    private static final int C = 2;
    private static final String CONSUMED_ERROR = "Error handling consensus message on {} (errorType={})";

    @TempDir
    Path directory;

    private final List<AppMessageSigner> signers = new ArrayList<>();
    private final List<AppLedgerStore> ledgers = new ArrayList<>();
    private final AppChainEngine[] engines = new AppChainEngine[3];
    private final AppMsgPool[] pools = new AppMsgPool[3];
    private final Logger[] loggers = new Logger[3];
    /** Every envelope each member broadcast, in order. */
    private final List<List<AppMessage>> outbox = List.of(
            new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
    private final AtomicLong sequence = new AtomicLong(1_000);
    private Set<String> members;
    private long blockMaxBytes;

    @AfterEach
    void tearDown() throws Exception {
        for (AppChainEngine engine : engines) {
            if (engine != null) {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        }
        for (AppLedgerStore ledger : ledgers) {
            ledger.close();
        }
    }

    /** Fix 1a: the commit gate covers every higher view this member timed out at the height. */
    @Test
    void memberRestartedInAnEarlierViewSignsNoCommitAfterTimingOutALaterView() throws Exception {
        startGroup();
        proposeAndPrepare();
        // C installs view 1 from A's and B's timeouts without timing out view 0 itself, then times out view 1.
        timeOutToward(A, 1);
        timeOutToward(B, 1);
        deliver(A, C, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(B, C, ConsensusCodec.TOPIC_TIMEOUT);
        await("C installs view 1", () -> currentView(C) == 1);
        timeOutToward(C, 2);
        assertThat(ledgers.get(C).metaBytes(ownTimeoutKey(C, 1))).as("C never timed out view 0").isNull();

        // C crashes and its view install is lost, as an unsynced install of an earlier build could be.
        crashLosingTheViewInstall(C);
        assertThat(currentView(C)).as("C restarts in view 0").isZero();
        int before = outbox.get(C).size();

        deliver(A, C, ConsensusCodec.TOPIC_PROPOSE); // re-gossiped view-0 proposal: C re-enters that round
        await("C prepares again after the restart",
                () -> topicsSince(C, before).contains(ConsensusCodec.TOPIC_PREPARE));
        deliver(A, C, ConsensusCodec.TOPIC_PREPARED);
        awaitCommitRefused(C);
        assertThat(topicsSince(C, before)).as("the durable view-2 timeout forbids a view-0 commit")
                .doesNotContain(ConsensusCodec.TOPIC_COMMIT);
    }

    /** Fix 1b: the view install is durable before the member leaves its old view. */
    @Test
    void failedViewInstallWriteLeavesTheMemberInItsOldViewUntilTheNextNewView() throws Exception {
        startGroup();
        timeOutToward(B, 1);
        timeOutToward(C, 1);
        ledgers.get(C).injectMetaKeysWriteFault(keys -> {
            if (keys.contains("consensus_current_view")) {
                throw new IllegalStateException("disk unavailable");
            }
        });
        deliver(B, C, ConsensusCodec.TOPIC_TIMEOUT); // C now holds a quorum for view 1
        verify(loggers[C], timeout(5_000)).error(eq(CONSUMED_ERROR), eq(ConsensusCodec.TOPIC_TIMEOUT), any());
        assertThat(currentView(C)).as("the failed install leaves C in view 0").isZero();
        assertThat(ledgers.get(C).metaBytes("consensus_current_view")).isNull();

        ledgers.get(C).injectMetaKeysWriteFault(null);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B installs view 1", () -> currentView(B) == 1);
        deliverLast(B, C, ConsensusCodec.TOPIC_NEW_VIEW);
        await("C installs view 1 on the next NewView", () -> currentView(C) == 1);
        assertThat(ledgers.get(C).metaLong("consensus_current_view", 0)).isEqualTo(1L);
    }

    /** Fix 2: the prepared certificate and its value are one atomic record. */
    @Test
    void failedPreparedValueWriteLeavesNeitherRecordAndARetryCommits() throws Exception {
        startGroup();
        AppBlock x = proposeAndPrepare();
        ledgers.get(B).injectMetaKeysWriteFault(keys -> {
            if (keys.contains("consensus_prepared_value_1")) {
                throw new IllegalStateException("disk unavailable");
            }
        });
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        verify(loggers[B], timeout(5_000)).error(eq(CONSUMED_ERROR), eq(ConsensusCodec.TOPIC_PREPARED), any());
        assertThat(ledgers.get(B).metaBytes("consensus_highest_prepared_1"))
                .as("no prepared certificate without its value").isNull();
        assertThat(ledgers.get(B).metaBytes("consensus_prepared_value_1")).isNull();
        assertThat(topics(B)).doesNotContain(ConsensusCodec.TOPIC_COMMIT);

        ledgers.get(B).injectMetaKeysWriteFault(null);
        deliver(A, B, ConsensusCodec.TOPIC_PREPARED);
        await("B commits once the record persists", () -> topics(B).contains(ConsensusCodec.TOPIC_COMMIT));
        assertThat(ledgers.get(B).metaBytes("consensus_highest_prepared_1")).isNotNull();
        assertThat(ledgers.get(B).metaBytes("consensus_prepared_value_1"))
                .isEqualTo(AppBlockCodec.serialize(x));
    }

    /** Fix 3: a stale timeout is answered with the installed NewView. */
    @Test
    void memberStuckInTheOldViewInstallsTheNewViewSentInReplyToItsStaleTimeout() throws Exception {
        startGroup();
        timeOutToward(B, 1);
        timeOutToward(C, 1);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B installs view 1", () -> currentView(B) == 1);
        // B's NewView and timeout never reach C; C stays in view 0 and keeps re-sending its timeout.
        int newViews = count(B, ConsensusCodec.TOPIC_NEW_VIEW);
        int timeoutsFromC = count(C, ConsensusCodec.TOPIC_TIMEOUT);
        await("C re-sends its timeout", () -> {
            engines[C].proposeTick();
            return count(C, ConsensusCodec.TOPIC_TIMEOUT) > timeoutsFromC;
        });
        assertThat(currentView(C)).isZero();

        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B answers the stale timeout with its NewView",
                () -> count(B, ConsensusCodec.TOPIC_NEW_VIEW) > newViews);
        deliverLast(B, C, ConsensusCodec.TOPIC_NEW_VIEW);
        await("C installs view 1", () -> currentView(C) == 1);
    }

    /** Fix 4: a leader without the required prepared value times out instead of proposing a fresh one. */
    @Test
    void leaderWithoutThePreparedValueDoesNotProposeAndTheViewAdvances() throws Exception {
        startGroup();
        proposeAndPrepare(); // only A holds the prepared certificate and its value
        timeOutToward(A, 1);
        timeOutToward(C, 1);
        deliver(A, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        deliver(A, C, ConsensusCodec.TOPIC_TIMEOUT);
        await("B and C install view 1", () -> currentView(B) == 1 && currentView(C) == 1);
        assertThat(ledgers.get(B).metaBytes("consensus_prepared_value_1"))
                .as("B, the view-1 leader, never received the prepared value").isNull();
        pools[B].add(message(signers.get(B), "a fresh value", 2));
        int sinceInstall = outbox.get(B).size();

        timeOutToward(B, 2);
        assertThat(topicsSince(B, sinceInstall)).as("B proposes nothing in view 1")
                .doesNotContain(ConsensusCodec.TOPIC_PROPOSE);
        timeOutToward(C, 2);
        deliverLast(C, B, ConsensusCodec.TOPIC_TIMEOUT);
        await("B moves on to view 2", () -> currentView(B) == 2);
    }

    // ------------------------------------------------------------------

    /** A proposes X; B and C prepare; A forms the prepared certificate from A and B and commits. */
    private AppBlock proposeAndPrepare() throws Exception {
        engines[A].proposeTick(); // nothing pooled yet: no block
        pools[A].add(message(signers.get(A), "x", 1));
        engines[A].proposeTick();
        await("A proposes", () -> topics(A).contains(ConsensusCodec.TOPIC_PROPOSE));
        deliver(A, B, ConsensusCodec.TOPIC_PROPOSE);
        deliver(A, C, ConsensusCodec.TOPIC_PROPOSE);
        await("B and C prepare", () -> topics(B).contains(ConsensusCodec.TOPIC_PREPARE)
                && topics(C).contains(ConsensusCodec.TOPIC_PREPARE));
        deliver(B, A, ConsensusCodec.TOPIC_PREPARE);
        await("A forms the prepared certificate and commits",
                () -> topics(A).contains(ConsensusCodec.TOPIC_PREPARED)
                        && topics(A).contains(ConsensusCodec.TOPIC_COMMIT));
        AppMessage proposal = outbox.get(A).stream()
                .filter(envelope -> ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())).findFirst().orElseThrow();
        return AppBlockCodec.deserializeCanonical(proposal.getBody(), blockMaxBytes);
    }

    /** Tick {@code member} until it has broadcast a timeout toward {@code targetView}. */
    private void timeOutToward(int member, long targetView) throws InterruptedException {
        await("timeout from " + member + " toward view " + targetView, () -> {
            if (sentTimeoutToward(member, targetView)) {
                return true;
            }
            engines[member].proposeTick();
            return false;
        });
    }

    private boolean sentTimeoutToward(int member, long targetView) {
        return outbox.get(member).stream()
                .filter(envelope -> ConsensusCodec.TOPIC_TIMEOUT.equals(envelope.getTopic()))
                .anyMatch(envelope -> CertifiedConsensusCodec.decodeTimeout(envelope.getBody()).targetView()
                        == targetView);
    }

    /** Stop the engine, drop its persisted view install, and start it again on the same ledger. */
    private void crashLosingTheViewInstall(int member) throws Exception {
        engines[member].close();
        engines[member].closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        AppLedgerStore ledger = ledgers.get(member);
        ledger.metaDeleteSync("consensus_current_height");
        ledger.metaDeleteSync("consensus_current_view");
        ledger.metaDeleteSync("consensus_current_justification");
        createEngine(member);
    }

    /** The member recorded the prepared certificate and its commit gate refused to sign in view 0. */
    private void awaitCommitRefused(int member) throws InterruptedException {
        await("prepared certificate recorded",
                () -> ledgers.get(member).metaBytes("consensus_highest_prepared_1") != null);
        verify(loggers[member], timeout(5_000)).info(
                "Not signing a commit at height {} view {}: this member has timed out that view", 1L, 0L);
    }

    private String ownTimeoutKey(int member, long targetView) {
        return "consensus_timeout_1_" + targetView + "_" + signers.get(member).publicKeyHex();
    }

    private long currentView(int member) {
        return (Long) engines[member].sequencerStatus().get("currentView");
    }

    private void deliver(int from, int to, String topic) {
        for (AppMessage envelope : outbox.get(from)) {
            if (topic.equals(envelope.getTopic())) {
                engines[to].onConsensusMessage(envelope);
            }
        }
    }

    private void deliverLast(int from, int to, String topic) {
        List<AppMessage> sent = outbox.get(from);
        for (int index = sent.size() - 1; index >= 0; index--) {
            if (topic.equals(sent.get(index).getTopic())) {
                engines[to].onConsensusMessage(sent.get(index));
                return;
            }
        }
        throw new AssertionError("no " + topic + " from " + from);
    }

    private int count(int member, String topic) {
        return (int) outbox.get(member).stream().filter(envelope -> topic.equals(envelope.getTopic())).count();
    }

    private List<String> topics(int member) {
        return outbox.get(member).stream().map(AppMessage::getTopic).toList();
    }

    private List<String> topicsSince(int member, int from) {
        List<AppMessage> sent = outbox.get(member);
        return sent.subList(from, sent.size()).stream().map(AppMessage::getTopic).toList();
    }

    private void startGroup() {
        List<AppMessageSigner> created = List.of(signer(91), signer(92), signer(93));
        signers.addAll(created.stream()
                .sorted((left, right) -> left.publicKeyHex().compareTo(right.publicKeyHex())).toList());
        members = new HashSet<>(signers.stream().map(AppMessageSigner::publicKeyHex).toList());
        for (int member = 0; member < 3; member++) {
            ledgers.add(new AppLedgerStore(directory.resolve("ledger-" + member).toString(), mock(Logger.class)));
            createEngine(member);
        }
    }

    private void createEngine(int member) {
        AppMessageSigner self = signers.get(member);
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(self))))
                .memberKeysHex(members)
                .proposerKeyHex(signers.get(A).publicKeyHex())
                .threshold(2)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        blockMaxBytes = config.blockMaxBytes();
        pools[member] = new AppMsgPool(100);
        loggers[member] = mock(Logger.class);
        engines[member] = new AppChainEngine(config, ledgers.get(member), pools[member], new Machine(), self,
                new MemberGroup(members, 2), new FixedMode(), ROUND_TIMEOUT_MS, 10, config.blockMaxBytes(),
                (topic, body) -> {
                    AppMessage envelope = signed(self, topic, body, sequence.incrementAndGet());
                    outbox.get(member).add(envelope);
                    return envelope;
                }, loggers[member]);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(20);
        }
    }

    private static AppMessage message(AppMessageSigner sender, String body, long sequence) {
        return signed(sender, "orders", body.getBytes(StandardCharsets.UTF_8), sequence);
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

    private static int seedOf(AppMessageSigner signer) {
        for (int fill = 91; fill <= 93; fill++) {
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
        @Override
        public String id() {
            return "consensus-hardening";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }

    /** Deterministic leaders: view 0 is the configured proposer. */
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
