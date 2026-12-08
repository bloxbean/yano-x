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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Backlog-driven proposing: when a block commits while messages wait, the next height's view-0 leader proposes at
 * once instead of at the next fixed tick. The tests never run the fixed tick except where they call it, so a block
 * after the first can only come from the commit path.
 *
 * <p>Three engines share an in-memory network that delivers every broadcast to the other two in send order. A
 * (sorted first) is the fixed proposer; the block interval is far above every gap the tests accept.
 */
@Timeout(60)
class AppChainEngineProposeOnCommitTest {

    private static final String CHAIN = "propose-on-commit";
    private static final long BLOCK_INTERVAL_MS = 2_000;
    private static final long ROUND_TIMEOUT_MS = 10_000;
    private static final int MAX_BLOCK_MESSAGES = 10;
    private static final int A = 0;
    private static final int B = 1;
    private static final int C = 2;

    @TempDir
    Path directory;

    private final List<AppMessageSigner> signers = new ArrayList<>();
    private final List<AppLedgerStore> ledgers = new ArrayList<>();
    private final AppChainEngine[] engines = new AppChainEngine[3];
    private final AppMsgPool[] pools = new AppMsgPool[3];
    private final List<List<AppMessage>> outbox = List.of(
            new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
    /** Per member: height → nanoTime at which the block finalized there. */
    private final List<Map<Long, Long>> finalizedAt = List.of(
            new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    /** Per member: height → nanoTime of its first prepare vote at that height. */
    private final List<Map<Long, Long>> preparedAt = List.of(
            new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    /** A's proposals: height → nanoTime. */
    private final Map<Long, Long> proposedAt = new ConcurrentHashMap<>();
    private final AtomicInteger mandatoryProviderCalls = new AtomicInteger();
    private final AtomicLong sequence = new AtomicLong(1_000);
    /** Deliveries matching {@link #holdRule}, kept until one matching {@link #releaseRule} has been delivered. */
    private final List<Runnable> held = new CopyOnWriteArrayList<>();
    private volatile Route holdRule = (from, to, envelope) -> false;
    private volatile Route releaseRule = (from, to, envelope) -> false;
    private Set<String> members;
    private long blockMaxBytes;

    @FunctionalInterface
    private interface Route {
        boolean test(int from, int to, AppMessage envelope);
    }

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

    @Test
    void backlogIsProposedBackToBackWithoutWaitingForTheTick() throws Exception {
        startGroup(2, Map.of());
        fill(A, 3 * MAX_BLOCK_MESSAGES);

        engines[A].proposeTick(); // the only tick in this test
        awaitAll("all three heights finalize on every member", 3);

        for (long height = 1; height < 3; height++) {
            long gapMs = TimeUnit.NANOSECONDS.toMillis(proposedAt.get(height + 1) - finalizedAt.get(A).get(height));
            assertThat(gapMs).as("A proposes height %d right after committing height %d", height + 1, height)
                    .isLessThan(BLOCK_INTERVAL_MS / 4);
        }
        assertThat(blockSizes(A)).containsExactly(MAX_BLOCK_MESSAGES, MAX_BLOCK_MESSAGES, MAX_BLOCK_MESSAGES);
        assertThat(pools[A].size()).isZero();
        sameChain();
    }

    @Test
    void idleChainKeepsTheTickCadence() throws Exception {
        startGroup(2, Map.of());
        fill(A, MAX_BLOCK_MESSAGES / 2);
        engines[A].proposeTick();
        awaitAll("the first block finalizes", 1);

        Thread.sleep(400);
        assertThat(proposedAt).as("an empty pool proposes nothing after the commit").containsOnlyKeys(1L);
        assertThat(mandatoryProviderCalls).as("no proposer pass ran after the commit").hasValue(1);

        pools[A].add(message(signers.get(A), "late", 500));
        Thread.sleep(400);
        assertThat(proposedAt).as("work that arrives after the commit waits for the tick").containsOnlyKeys(1L);
        engines[A].proposeTick();
        awaitAll("the tick proposes it", 2);
        sameChain();
    }

    @Test
    void disabledSettingKeepsTickOnlyProposing() throws Exception {
        startGroup(2, Map.of(AppChainEngine.PROPOSE_ON_COMMIT_SETTING, "false"));
        fill(A, 3 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        awaitAll("the first block finalizes", 1);
        Thread.sleep(400);
        assertThat(proposedAt).containsOnlyKeys(1L);
        assertThat(pools[A].size()).isEqualTo(2 * MAX_BLOCK_MESSAGES);
    }

    @Test
    void minIntervalSpacesBacklogBlocksByTheirTimestamps() throws Exception {
        long minIntervalMs = 300;
        startGroup(2, Map.of(AppChainEngine.MIN_INTERVAL_SETTING, Long.toString(minIntervalMs)));
        fill(A, 3 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        awaitAll("all three heights finalize without another tick", 3);
        List<AppBlock> blocks = blocks(A);
        for (int index = 1; index < blocks.size(); index++) {
            // The scheduler runs on nanoTime and block time on the wall clock: allow a millisecond of rounding.
            assertThat(blocks.get(index).timestamp() - blocks.get(index - 1).timestamp())
                    .isGreaterThanOrEqualTo(minIntervalMs - 2);
        }
        sameChain();
    }

    /**
     * All-of-three, so C's prepare is needed at every height. The other members' commits and certificates for
     * height 1 reach C only after A's proposal for height 2, so C sees that proposal while height 1 is still open.
     * C holds it and prepares the moment height 1 commits, instead of at the deferral retry 500 ms after it first
     * arrived.
     */
    @Test
    void followerThatSeesTheNextProposalBeforeItCommitsPreparesAsSoonAsItCommits() throws Exception {
        startGroup(3, Map.of());
        holdRule = (from, to, envelope) -> from != C && to == C && heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
        releaseRule = (from, to, envelope) -> from == A && to == C && heightOf(envelope) == 2
                && ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic());
        fill(A, 2 * MAX_BLOCK_MESSAGES);
        engines[A].proposeTick();
        awaitAll("both heights finalize on every member", 2);

        long proposalToCommitMs = TimeUnit.NANOSECONDS.toMillis(
                finalizedAt.get(C).get(1L) - proposedAt.get(2L));
        assertThat(proposalToCommitMs).as("C saw the height-2 proposal before it committed height 1")
                .isPositive();
        long commitToPrepareMs = TimeUnit.NANOSECONDS.toMillis(preparedAt.get(C).get(2L) - finalizedAt.get(C).get(1L));
        assertThat(commitToPrepareMs).as("C prepares height 2 right after committing height 1")
                .isLessThan(200);
        sameChain();
    }

    private void awaitAll(String what, long height) throws InterruptedException {
        await(what, () -> Arrays.stream(engines).allMatch(engine -> engine.tipHeight() >= height));
    }

    private void sameChain() {
        long tip = ledgers.get(A).tipHeight();
        for (int member = 1; member < 3; member++) {
            assertThat(ledgers.get(member).tipHeight()).isEqualTo(tip);
            assertThat(ledgers.get(member).tipHash()).isEqualTo(ledgers.get(A).tipHash());
        }
    }

    private List<AppBlock> blocks(int member) {
        List<AppBlock> blocks = new ArrayList<>();
        for (long height = 1; height <= ledgers.get(member).tipHeight(); height++) {
            blocks.add(ledgers.get(member).block(height).orElseThrow());
        }
        return blocks;
    }

    private List<Integer> blockSizes(int member) {
        return blocks(member).stream().map(block -> block.messages().size()).toList();
    }

    private void fill(int member, int count) {
        for (int index = 0; index < count; index++) {
            assertThat(pools[member].add(message(signers.get(member), "m" + index, index + 1)))
                    .isEqualTo(AppMsgPool.AddResult.ADDED);
        }
    }

    private long heightOf(AppMessage envelope) {
        return switch (envelope.getTopic()) {
            case ConsensusCodec.TOPIC_PROPOSE ->
                    AppBlockCodec.deserializeCanonical(envelope.getBody(), blockMaxBytes).height();
            case ConsensusCodec.TOPIC_PREPARE, ConsensusCodec.TOPIC_COMMIT ->
                    CertifiedConsensusCodec.decodeVote(envelope.getBody()).height();
            case ConsensusCodec.TOPIC_CERT -> ConsensusCodec.decodeCertNotice(envelope.getBody()).height();
            default -> -1;
        };
    }

    private void startGroup(int threshold, Map<String, String> settings) {
        List<AppMessageSigner> created = List.of(signer(91), signer(92), signer(93));
        signers.addAll(created.stream()
                .sorted((left, right) -> left.publicKeyHex().compareTo(right.publicKeyHex())).toList());
        members = new HashSet<>(signers.stream().map(AppMessageSigner::publicKeyHex).toList());
        for (int member = 0; member < 3; member++) {
            ledgers.add(new AppLedgerStore(directory.resolve("ledger-" + member).toString(), mock(Logger.class)));
            createEngine(member, threshold, settings);
        }
    }

    private void createEngine(int member, int threshold, Map<String, String> settings) {
        AppMessageSigner self = signers.get(member);
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(self))))
                .memberKeysHex(members)
                .proposerKeyHex(signers.get(A).publicKeyHex())
                .threshold(threshold)
                .blockIntervalMs(BLOCK_INTERVAL_MS)
                .pluginSettings(settings)
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        blockMaxBytes = config.blockMaxBytes();
        pools[member] = new AppMsgPool(100);
        engines[member] = new AppChainEngine(config, ledgers.get(member), pools[member], new Machine(), self,
                new MemberGroup(members, threshold), new FixedMode(), ROUND_TIMEOUT_MS, MAX_BLOCK_MESSAGES,
                config.blockMaxBytes(), (topic, body) -> {
                    AppMessage envelope = signed(self, topic, body, sequence.incrementAndGet());
                    sent(member, envelope);
                    return envelope;
                }, mock(Logger.class));
        engines[member].setOnBlockFinalized(
                (block, hash) -> finalizedAt.get(member).putIfAbsent(block.height(), System.nanoTime()));
        if (member == A) {
            engines[member].setMandatoryInputProvider(reference -> {
                mandatoryProviderCalls.incrementAndGet();
                return List.of();
            });
        }
    }

    /** Records and delivers one broadcast to the other members, in send order unless the hold rule keeps it. */
    private void sent(int from, AppMessage envelope) {
        outbox.get(from).add(envelope);
        long now = System.nanoTime();
        long height = heightOf(envelope);
        if (from == A && ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())) {
            proposedAt.putIfAbsent(height, now);
        }
        if (ConsensusCodec.TOPIC_PREPARE.equals(envelope.getTopic())) {
            preparedAt.get(from).putIfAbsent(height, now);
        }
        for (int to = 0; to < 3; to++) {
            if (to == from) {
                continue;
            }
            AppChainEngine target = engines[to];
            if (holdRule.test(from, to, envelope)) {
                held.add(() -> target.onConsensusMessage(envelope));
                continue;
            }
            target.onConsensusMessage(envelope);
            if (releaseRule.test(from, to, envelope)) {
                held.forEach(Runnable::run); // queued behind the release message on the target's event loop
                held.clear();
            }
        }
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(5);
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
            return "propose-on-commit";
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
