package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.rocksdb.WriteBatch;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * ADR-069 M2 test cluster: three engines over an in-memory network that delivers every broadcast to the other two,
 * unless a rule drops, holds or delays it. A (sorted first) is the fixed view-0 proposer, so B leads view 1 and C view
 * 2. Every member's {@code block.speculation} can differ.
 *
 * <p>Instrumented for the M2 invariants: every signed send is recorded with the signer's durable tip at that moment
 * (I1); the state machine counts concurrent executions per member (I6) and can sleep or diverge on the execution lane
 * only; every native write batch is tracked, so a test can require that all are closed (I12) and see the order in
 * which they closed (D3a).</p>
 */
final class SpeculationCluster implements AutoCloseable {
    static final String CHAIN = "speculation-m2";
    static final int A = 0;
    static final int B = 1;
    static final int C = 2;
    static final String LANE_PREFIX = "app-chain-exec-";

    /**
     * One signed send, with the signer's durable tip and tip hash when it sent it, and for a proposal whether a
     * publication record with exactly its bytes was durable at that moment (ADR-069 D6a rule 1).
     */
    record Sent(int from, AppMessage envelope, long tipAtSend, byte[] tipHashAtSend, long nanos,
                boolean recordedAtSend) {
    }

    /** A native write batch closed, in close order: its member, creation order and whether the lane created it. */
    record Closed(int member, String thread, long createdOrder, boolean createdOnLane) {
    }

    @FunctionalInterface
    interface Route {
        boolean test(int from, int to, AppMessage envelope);
    }

    final Path directory;
    final List<AppMessageSigner> signers = new ArrayList<>();
    final List<AppLedgerStore> ledgers = new ArrayList<>(Arrays.asList(null, null, null));
    final AppChainEngine[] engines = new AppChainEngine[3];
    final AppMsgPool[] pools = new AppMsgPool[3];
    final Machine[] machines = new Machine[3];
    final List<Sent> sent = new CopyOnWriteArrayList<>();
    final Set<String> members;
    final List<Map<String, String>> settings = new ArrayList<>(List.of(new HashMap<>(), new HashMap<>(),
            new HashMap<>()));
    final AtomicLong sequence = new AtomicLong(1_000);
    final AtomicLong[] clockOffset = {new AtomicLong(), new AtomicLong(), new AtomicLong()};
    /** Members whose system-work probe reports pending work. */
    final Set<Integer> systemWorkPending = ConcurrentHashMap.newKeySet();
    /** Members for which a mandatory L1 input is due at or below any block's L1 reference. */
    final Set<Integer> mandatoryInputDue = ConcurrentHashMap.newKeySet();
    /** Per member: fails its next commit (once) before the durable write. */
    final Set<Integer> failNextCommit = ConcurrentHashMap.newKeySet();
    /** Every native write batch the engines created, per member, in creation order. */
    final List<List<TrackedBatch>> batches = List.of(new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(),
            new CopyOnWriteArrayList<>());
    final List<Closed> closeOrder = new CopyOnWriteArrayList<>();
    /** Every batch creation and close per member, in order: {@code create:<order>[:lane]}, {@code close:<order>}. */
    final List<List<String>> batchEvents = List.of(new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(),
            new CopyOnWriteArrayList<>());
    /** Envelopes a member relayed as they were (a stored envelope re-sent, never newly signed), per member. */
    final List<List<AppMessage>> relayed = List.of(new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>(),
            new CopyOnWriteArrayList<>());
    /** Per member: the voting-health gate (true = healthy). */
    final AtomicBoolean[] healthy = {new AtomicBoolean(true), new AtomicBoolean(true), new AtomicBoolean(true)};
    /** Per member: height → nanoTime at which the block finalized there. */
    final List<Map<Long, Long>> finalizedAt = List.of(new ConcurrentHashMap<>(), new ConcurrentHashMap<>(),
            new ConcurrentHashMap<>());
    volatile Route dropRule = (from, to, envelope) -> false;
    /** Deliveries held back while this is true for them; {@link #releaseHeld()} delivers them in order. */
    volatile Route holdRule = (from, to, envelope) -> false;
    final List<Runnable> held = new CopyOnWriteArrayList<>();
    /** Every delivery is delayed by this much (in order, on one delivery thread), like a network hop; 0 = at once. */
    volatile long deliveryDelayMs;
    private final ScheduledExecutorService delivery = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "speculation-cluster-delivery");
        thread.setDaemon(true);
        return thread;
    });
    volatile Consumer<Sent> onSend = ignored -> { };
    /** A signed envelope this is true for is not relayed: the send fails after signing, like a crash before relay. */
    volatile Route failSend = (from, to, envelope) -> false;
    /** True to keep the D2 fast-commit barrier's own timing decision (r9); false lets speculation always start. */
    boolean timedSpeculation;
    long roundTimeoutMs = 10_000;
    private final List<CompletableFuture<Integer>> prunes = new CopyOnWriteArrayList<>();
    private java.util.concurrent.ExecutorService pruner =
            Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "speculation-cluster-pruner"));
    long blockIntervalMs = 2_000;
    int maxBlockMessages = 10;
    int threshold = 2;
    java.util.function.UnaryOperator<AppChainConfig.Builder> configCustomizer = builder -> builder;
    /** Per member, after {@link #configCustomizer} (ADR-070 tests give one member other block bounds). */
    java.util.function.BiFunction<Integer, AppChainConfig.Builder, AppChainConfig.Builder> memberConfig =
            (member, builder) -> builder;
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "speculation-cluster-ticker");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean ticking = new AtomicBoolean();
    long blockMaxBytes;

    SpeculationCluster(Path directory) {
        this.directory = directory;
        List<AppMessageSigner> created = List.of(signer(91), signer(92), signer(93));
        signers.addAll(created.stream().sorted((left, right) -> left.publicKeyHex().compareTo(right.publicKeyHex()))
                .toList());
        members = new HashSet<>(signers.stream().map(AppMessageSigner::publicKeyHex).toList());
        for (int member = 0; member < 3; member++) {
            machines[member] = new Machine(member);
        }
    }

    /** Sets {@code key=value} on {@code members} (all three when none are named). */
    SpeculationCluster set(String key, String value, int... on) {
        for (int member : on.length == 0 ? new int[]{A, B, C} : on) {
            settings.get(member).put(key, value);
        }
        return this;
    }

    void start() {
        for (int member = 0; member < 3; member++) {
            openLedger(member);
            createEngine(member);
        }
    }

    void openLedger(int member) {
        int self = member;
        ledgers.set(member, new AppLedgerStore(directory.resolve("ledger-" + member).toString(), mock(Logger.class),
                TestStateCommitments.MPF, point -> {
                    if (point == StateCommitFaultInjector.FaultPoint.BEFORE_DURABLE_WRITE
                            && failNextCommit.remove(self)) {
                        throw new IllegalStateException("injected commit failure");
                    }
                }));
    }

    void createEngine(int member) {
        AppMessageSigner self = signers.get(member);
        AppChainConfig config = memberConfig.apply(member, configCustomizer.apply(AppChainConfig.builder(CHAIN)
                        .signingKeyHex(HexUtil.encodeHexString(seed(seedOf(self))))
                        .memberKeysHex(members)
                        .proposerKeyHex(signers.get(A).publicKeyHex())
                        .threshold(threshold)
                        .blockIntervalMs(blockIntervalMs)
                        .pluginSettings(new HashMap<>(settings.get(member)))
                        .stateCommitmentIdentity(TestStateCommitments.MPF)))
                .build();
        blockMaxBytes = Math.max(blockMaxBytes, config.blockMaxBytes());
        pools[member] = new AppMsgPool(1_000);
        engines[member] = new AppChainEngine(config, ledgers.get(member), pools[member], machines[member], self,
                new MemberGroup(members, threshold), new FixedMode(), roundTimeoutMs, maxBlockMessages,
                config.blockMaxBytes(), (topic, body) -> {
                    AppMessage envelope = signed(self, topic, body, sequence.incrementAndGet());
                    if (failSend.test(member, -1, envelope)) {
                        throw new IllegalStateException("injected crash before the relay");
                    }
                    sent(member, envelope);
                    return envelope;
                }, mock(Logger.class), () -> {
                    TrackedBatch batch = new TrackedBatch(member, batches.get(member).size());
                    batches.get(member).add(batch);
                    return batch;
                });
        engines[member].setWallClock(() -> System.currentTimeMillis() + clockOffset[member].get());
        if (!timedSpeculation) {
            // These tests exercise speculation itself: the D2 fast-commit barrier always lets it start.
            engines[member].setFastCommitGate(new FastCommitGate() {
                @Override
                synchronized boolean speculate() {
                    return true;
                }
            });
        }
        engines[member].setSystemWorkProbe(() -> systemWorkPending.contains(member));
        engines[member].setMandatoryInputDue(slot -> mandatoryInputDue.contains(member));
        engines[member].setEnvelopeRelay(envelope -> {
            relayed.get(member).add(envelope);
            deliverToOthers(member, envelope);
        });
        engines[member].setVotingHealth(healthy[member]::get);
        engines[member].setOnBlockFinalized((block, hash) ->
                finalizedAt.get(member).putIfAbsent(block.height(), System.nanoTime()));
    }

    /** Stops {@code member}'s engine (its ledger stays open). */
    void stop(int member) throws Exception {
        engines[member].close();
        engines[member].closeCompletion().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /** Stops {@code member} and starts a new engine on the same ledger, as a restart does. */
    void restart(int member) throws Exception {
        stop(member);
        awaitPrunes();
        ledgers.get(member).close();
        openLedger(member);
        createEngine(member);
    }

    /** Ticks every engine every {@code periodMs}: the fixed proposer tick and every member's pacemaker. */
    void startTicking(long periodMs) {
        if (ticking.compareAndSet(false, true)) {
            ticker.scheduleAtFixedRate(() -> {
                for (AppChainEngine engine : engines) {
                    try {
                        engine.proposeTick();
                    } catch (RuntimeException ignored) {
                        // a stopped engine
                    }
                }
            }, periodMs, periodMs, TimeUnit.MILLISECONDS);
        }
    }

    private void sent(int from, AppMessage envelope) {
        AppLedgerStore ledger = ledgers.get(from);
        boolean recorded = false;
        if (ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())) {
            long height = heightOf(envelope);
            recorded = PublicationRecord.read(ledger, height).map(stored -> stored.sameBlock(envelope.getBody()))
                    .orElse(false);
        } else if (ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic())) {
            long height = heightOf(envelope);
            recorded = PublicationRecord.read(ledger, height).map(stored -> CompactProposalCodec.describes(
                    envelope.getBody(), stored.block(), blockMaxBytes)).orElse(false);
        }
        Sent record = new Sent(from, envelope, ledger.tipHeight(), ledger.tipHash(), System.nanoTime(), recorded);
        sent.add(record);
        onSend.accept(record);
        deliverToOthers(from, envelope);
    }

    private void deliverToOthers(int from, AppMessage envelope) {
        for (int to = 0; to < 3; to++) {
            if (to == from || dropRule.test(from, to, envelope)) {
                continue;
            }
            AppChainEngine target = engines[to];
            if (holdRule.test(from, to, envelope)) {
                int receiver = to;
                held.add(() -> engines[receiver].onConsensusMessage(envelope)); // the engine running at the release
                continue;
            }
            long delay = deliveryDelayMs;
            if (delay > 0) {
                int receiver = to;
                delivery.schedule(() -> {
                    if (!dropRule.test(from, receiver, envelope)) {
                        engines[receiver].onConsensusMessage(envelope);
                    }
                }, delay, TimeUnit.MILLISECONDS);
                continue;
            }
            target.onConsensusMessage(envelope);
        }
    }

    void releaseHeld() {
        List<Runnable> pending = new ArrayList<>(held);
        held.clear();
        pending.forEach(Runnable::run);
    }

    /**
     * The expiry of every message {@link #fill} makes, fixed per cluster. A message's id covers its expiry, so with a
     * wall-clock expiry two fills of the same index a second apart (a pool refilled after a restart) made two messages
     * with one sender seq: the followers kept the stale copy, which this harness never purges (the runtime's
     * finalized callback does), and their pools never drained.
     */
    private final long fillExpiresAt = System.currentTimeMillis() / 1_000 + 600;

    /**
     * Adds {@code count} messages from A to every member's pool, numbered from {@code first}. The same index is always
     * the same message.
     */
    void fill(int first, int count) {
        for (int index = first; index < first + count; index++) {
            AppMessage message = signed(signers.get(A), "orders", ("m" + index).getBytes(StandardCharsets.UTF_8),
                    index, fillExpiresAt);
            for (AppMsgPool pool : pools) {
                pool.add(message);
            }
        }
    }

    /**
     * The sends from index {@code from} on, as a snapshot. The engines keep appending to {@link #sent} on their own
     * threads, so a live sub-list view of it throws {@link java.util.ConcurrentModificationException} once one does.
     */
    List<Sent> sentSince(int from) {
        List<Sent> snapshot = List.copyOf(sent);
        return snapshot.subList(Math.min(from, snapshot.size()), snapshot.size());
    }

    long heightOf(AppMessage envelope) {
        return switch (envelope.getTopic()) {
            case ConsensusCodec.TOPIC_PROPOSE ->
                    AppBlockCodec.deserializeCanonical(envelope.getBody(), blockMaxBytes).height();
            case ConsensusCodec.TOPIC_PROPOSE_COMPACT ->
                    CompactProposalCodec.decode(envelope.getBody(), blockMaxBytes).header().height();
            case ConsensusCodec.TOPIC_NEED_FULL -> CompactProposalCodec.decodeNeedFull(envelope.getBody()).height();
            case ConsensusCodec.TOPIC_PREPARE, ConsensusCodec.TOPIC_COMMIT ->
                    CertifiedConsensusCodec.decodeVote(envelope.getBody()).height();
            case ConsensusCodec.TOPIC_CERT -> ConsensusCodec.decodeCertNotice(envelope.getBody()).height();
            case ConsensusCodec.TOPIC_TIMEOUT -> CertifiedConsensusCodec.decodeTimeout(envelope.getBody()).height();
            case ConsensusCodec.TOPIC_PREPARED -> CertifiedConsensusCodec.decodeQc(envelope.getBody()).height();
            default -> -1;
        };
    }

    long viewOf(AppMessage envelope) {
        return switch (envelope.getTopic()) {
            case ConsensusCodec.TOPIC_PREPARE, ConsensusCodec.TOPIC_COMMIT ->
                    CertifiedConsensusCodec.decodeVote(envelope.getBody()).view();
            default -> -1;
        };
    }

    /** When {@code member} first sent {@code topic} at {@code height}, in nanoTime; -1 when it never did. */
    long firstSent(int member, String topic, long height) {
        return sent.stream().filter(record -> record.from() == member && topic.equals(record.envelope().getTopic())
                        && heightOf(record.envelope()) == height)
                .mapToLong(Sent::nanos).min().orElse(-1);
    }

    /** As {@link #firstSent}, for a vote in {@code view}. */
    long firstSentView(int member, String topic, long height, long view) {
        return sent.stream().filter(record -> record.from() == member && topic.equals(record.envelope().getTopic())
                        && heightOf(record.envelope()) == height && viewOf(record.envelope()) == view)
                .mapToLong(Sent::nanos).min().orElse(-1);
    }

    /** The block (full) or its header (compact, ADR-070) a fresh proposal envelope carries. */
    AppBlock proposedHeader(AppMessage envelope) {
        return ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic())
                ? CompactProposalCodec.decode(envelope.getBody(), blockMaxBytes).header()
                : AppBlockCodec.deserializeCanonical(envelope.getBody(), blockMaxBytes);
    }

    /** The proposals {@code member} sent, decoded, in send order. */
    List<AppBlock> proposals(int member) {
        return sent.stream().filter(record -> record.from() == member
                        && ConsensusCodec.TOPIC_PROPOSE.equals(record.envelope().getTopic()))
                .map(record -> AppBlockCodec.deserializeCanonical(record.envelope().getBody(), blockMaxBytes))
                .toList();
    }

    long currentView(int member) {
        return (Long) engines[member].sequencerStatus().get("currentView");
    }

    SpeculationMetrics metrics(int member) {
        return engines[member].speculationMetrics();
    }

    void awaitAll(String what, long height) throws InterruptedException {
        await(what, () -> Arrays.stream(engines).allMatch(engine -> engine.tipHeight() >= height));
    }

    /**
     * Every member holds the same chain, block for block, and the same state root, once the work drained: every pool
     * is empty and every tip is equal.
     */
    void sameChain() throws InterruptedException {
        await("the cluster drains its pools and agrees on a tip", 30_000, () -> {
            long first = engines[A].tipHeight();
            return Arrays.stream(pools).allMatch(pool -> pool.size() == 0)
                    && Arrays.stream(engines).allMatch(engine -> engine.tipHeight() == first);
        });
        long tip = ledgers.get(A).tipHeight();
        for (int member = 1; member < 3; member++) {
            assertThat(ledgers.get(member).tipHeight()).as("tip of %d", member).isEqualTo(tip);
            assertThat(ledgers.get(member).tipHash()).as("tip hash of %d", member).isEqualTo(ledgers.get(A).tipHash());
            assertThat(ledgers.get(member).stateRoot()).isEqualTo(ledgers.get(A).stateRoot());
            for (long height = 1; height <= tip; height++) {
                assertThat(AppBlockCodec.blockHash(ledgers.get(member).block(height).orElseThrow()))
                        .isEqualTo(AppBlockCodec.blockHash(ledgers.get(A).block(height).orElseThrow()));
            }
        }
    }

    /**
     * I1 (T5): every prepare, commit and timeout for height {@code h} was signed while the signer's durable tip was
     * {@code h - 1}. A proposal at {@code h} was sent on the signer's tip as its parent, or (ADR-069 M3, D6a) is an
     * early announcement: sent while the tip was {@code h - 2}, a fresh view-0 block whose publication record with
     * exactly its bytes was durable before the send. A proposal is not a vote; only votes attest a committed parent.
     */
    void assertVotesAttestCommittedParents() {
        for (Sent record : sent) {
            String topic = record.envelope().getTopic();
            if (ConsensusCodec.TOPIC_PREPARE.equals(topic) || ConsensusCodec.TOPIC_COMMIT.equals(topic)
                    || ConsensusCodec.TOPIC_TIMEOUT.equals(topic)) {
                assertThat(record.tipAtSend()).as("%s from %d at height %d", topic, record.from(),
                        heightOf(record.envelope())).isEqualTo(heightOf(record.envelope()) - 1);
            } else if (ConsensusCodec.TOPIC_PROPOSE.equals(topic)
                    || ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(topic)) {
                AppBlock block = proposedHeader(record.envelope());
                if (record.tipAtSend() == block.height() - 2) {
                    assertThat(block.view()).as("an early proposal is a fresh view-0 block").isZero();
                    assertThat(block.justification()).isEmpty();
                    assertThat(record.recordedAtSend()).as("early proposal from %d at height %d was recorded "
                            + "before it was sent", record.from(), block.height()).isTrue();
                } else {
                    assertThat(record.tipAtSend()).as("proposal from %d at height %d", record.from(),
                            block.height()).isEqualTo(block.height() - 1);
                    assertThat(block.prevHash()).isEqualTo(record.tipHashAtSend());
                }
            }
        }
    }

    /**
     * I5: no member sent two different fresh blocks at {@code (h, 0)} with the same parent, over every proposal it
     * signed and every stored envelope it relayed.
     */
    void assertNoTwoFreshBlocksWithOneParent() {
        for (int member = 0; member < 3; member++) {
            Map<String, String> seen = new HashMap<>();
            List<AppMessage> envelopes = new ArrayList<>(relayed.get(member));
            int self = member;
            sent.stream().filter(record -> record.from() == self).map(Sent::envelope).forEach(envelopes::add);
            for (AppMessage envelope : envelopes) {
                if (!ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())
                        && !ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic())) {
                    continue;
                }
                AppBlock block = proposedHeader(envelope);
                if (block.view() != 0) {
                    continue;
                }
                String slot = block.height() + ":" + HexUtil.encodeHexString(block.prevHash());
                String hash = HexUtil.encodeHexString(AppBlockCodec.blockHash(block));
                String earlier = seen.putIfAbsent(slot, hash);
                assertThat(earlier == null || earlier.equals(hash)).as("member %d sent two fresh blocks at %s",
                        member, slot).isTrue();
            }
        }
    }

    /** Every prepare at {@code (height, view)} that {@code member} signed, as block hashes (hex). */
    Set<String> preparedHashes(int member, long height, long view) {
        Set<String> hashes = new HashSet<>();
        for (Sent record : sent) {
            if (record.from() == member && ConsensusCodec.TOPIC_PREPARE.equals(record.envelope().getTopic())) {
                CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(record.envelope().getBody());
                if (vote.height() == height && vote.view() == view) {
                    hashes.add(HexUtil.encodeHexString(vote.blockHash()));
                }
            }
        }
        return hashes;
    }

    /** I12: every native write batch any engine created is closed (after the engines stopped). */
    void assertEveryBatchClosed() {
        for (int member = 0; member < 3; member++) {
            assertThat(batches.get(member)).as("open write batches of %d", member)
                    .noneMatch(WriteBatch::isOwningHandle);
        }
    }

    /** I6: no two state-machine executions ever overlapped on one member. */
    void assertOneExecutionAtATime() {
        for (Machine machine : machines) {
            assertThat(machine.maxConcurrent.get()).as("concurrent executions").isLessThanOrEqualTo(1);
        }
    }

    @Override
    public void close() throws Exception {
        ticker.shutdownNow();
        delivery.shutdownNow();
        for (AppChainEngine engine : engines) {
            if (engine != null) {
                engine.close();
                engine.closeCompletion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
        }
        awaitPrunes(); // the closed engines released their stamps: a queued prune can finish
        for (AppLedgerStore ledger : ledgers) {
            if (ledger != null) {
                ledger.close();
            }
        }
    }

    /**
     * Prunes {@code member}'s MPF proofs below {@code height} on another thread. The cluster joins it before it closes
     * that store, also when the test failed first: a store closed under a running sweep crashes the JVM in RocksDB.
     */
    CompletableFuture<Integer> pruneAsync(int member, long height) {
        MpfAuthenticatedStateBackend backend = (MpfAuthenticatedStateBackend) ledgers.get(member).stateBackend();
        return pruneAsync(() -> backend.pruneBefore(height));
    }

    /** {@link #pruneAsync(int, long)} for a prune that records more than its result. */
    CompletableFuture<Integer> pruneAsync(java.util.function.Supplier<Integer> prune) {
        CompletableFuture<Integer> future = CompletableFuture.supplyAsync(prune, pruner);
        prunes.add(future);
        return future;
    }

    /** Waits for every prune this cluster started; refuses to let a store close under one still running. */
    private void awaitPrunes() throws InterruptedException {
        for (CompletableFuture<Integer> prune : prunes) {
            try {
                prune.get(30, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException failed) {
                // the test reports it; the sweep has ended either way
            } catch (java.util.concurrent.TimeoutException stuck) {
                throw new AssertionError("a prune is still running: its store must not close (I12)", stuck);
            }
        }
        pruner.shutdown();
        pruner = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "speculation-cluster-pruner"));
    }

    static void await(String what, BooleanSupplier condition) throws InterruptedException {
        await(what, 15_000, condition);
    }

    static void await(String what, long timeoutMs, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(5);
        }
    }

    static AppMessage message(AppMessageSigner sender, String body, long sequence) {
        return signed(sender, "orders", body.getBytes(StandardCharsets.UTF_8), sequence);
    }

    static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence) {
        long expiresAt = System.currentTimeMillis() / 1_000 + 600;
        return signed(sender, topic, body, sequence, expiresAt);
    }

    static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence, long expiresAt) {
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

    static AppMessageSigner signer(int fill) {
        return new AppMessageSigner(HexUtil.encodeHexString(seed(fill)));
    }

    static int seedOf(AppMessageSigner signer) {
        for (int fill = 91; fill <= 93; fill++) {
            if (signer(fill).publicKeyHex().equals(signer.publicKeyHex())) {
                return fill;
            }
        }
        throw new IllegalStateException("unknown signer");
    }

    static byte[] seed(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    /** A write batch whose close is recorded, with the thread that closed it. */
    final class TrackedBatch extends WriteBatch {
        private final int member;
        private final long order;
        final boolean createdOnLane = Thread.currentThread().getName().startsWith(LANE_PREFIX);

        TrackedBatch(int member, long order) {
            this.member = member;
            this.order = order;
            batchEvents.get(member).add("create:" + order + (createdOnLane ? ":lane" : ""));
        }

        @Override
        public void close() {
            if (isOwningHandle()) {
                closeOrder.add(new Closed(member, Thread.currentThread().getName(), order, createdOnLane));
                batchEvents.get(member).add("close:" + order);
            }
            super.close();
        }
    }

    /**
     * D3a rule 2 and I9 ("a speculation never outlives its parent's round"): every batch the lane created on
     * {@code member} was closed after the batch created just before it, its parent round's (leader mode only).
     */
    void assertChildrenClosedAfterTheirParents(int member) {
        List<TrackedBatch> created = batches.get(member);
        List<Closed> closed = closeOrder.stream().filter(entry -> entry.member() == member).toList();
        for (int index = 0; index < created.size(); index++) {
            if (!created.get(index).createdOnLane) {
                continue;
            }
            int parent = index - 1; // in leader mode the leader executes nothing between a parent and its child
            assertThat(parent).as("a lane batch has a parent").isGreaterThanOrEqualTo(0);
            int parentClosed = indexOfClose(closed, parent);
            int childClosed = indexOfClose(closed, index);
            assertThat(parentClosed).as("parent batch %d closed", parent).isGreaterThanOrEqualTo(0);
            assertThat(childClosed).as("child batch %d closed", index).isGreaterThan(parentClosed);
        }
    }

    private static int indexOfClose(List<Closed> closed, long order) {
        for (int position = 0; position < closed.size(); position++) {
            if (closed.get(position).createdOrder() == order) {
                return position;
            }
        }
        return -1;
    }

    /**
     * Writes every ordinary message under {@code k:<body>} (so two blocks can touch the same key) and counts its
     * executions. It opts in to speculation (D9). On the lane it can sleep and can diverge, so a test can delay or
     * falsify a speculative execution without touching the serial one.
     */
    static final class Machine implements AppStateMachine {
        final int member;
        final AtomicInteger concurrent = new AtomicInteger();
        final AtomicInteger maxConcurrent = new AtomicInteger();
        final AtomicInteger laneExecutions = new AtomicInteger();
        final AtomicInteger engineExecutions = new AtomicInteger();
        volatile long laneSleepMs;
        volatile long engineSleepMs;
        volatile boolean divergeOnLane;
        volatile boolean divergeOnEngine;
        /** Every execution on the engine thread fails (a local fault), while set. */
        volatile boolean failOnEngine;
        volatile boolean optedIn = true;
        /** Runs at the start of every lane execution. */
        volatile Runnable onLane = () -> { };
        /** Runs at the start of every engine-thread execution. */
        volatile Runnable onEngine = () -> { };

        Machine(int member) {
            this.member = member;
        }

        @Override
        public String id() {
            return "speculation-m2";
        }

        @Override
        public boolean speculativeExecution() {
            return optedIn;
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            int now = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            try {
                boolean lane = Thread.currentThread().getName().startsWith(LANE_PREFIX);
                if (lane) {
                    laneExecutions.incrementAndGet();
                    onLane.run();
                } else {
                    engineExecutions.incrementAndGet();
                    onEngine.run();
                    if (failOnEngine) {
                        throw new IllegalStateException("injected local execution fault");
                    }
                }
                long sleep = lane ? laneSleepMs : engineSleepMs;
                if (sleep > 0) {
                    try {
                        Thread.sleep(sleep);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                Map<String, byte[]> writes = new LinkedHashMap<>();
                for (AppMessage message : context.messages()) {
                    if (message.getTopic() != null && !message.getTopic().startsWith("~")) {
                        String body = new String(message.getBody(), StandardCharsets.UTF_8);
                        byte[] previous = writer.get(("k:" + body).getBytes(StandardCharsets.UTF_8))
                                .orElse(new byte[0]);
                        writes.put("k:" + body, (new String(previous, StandardCharsets.UTF_8) + "+"
                                + context.block().height()).getBytes(StandardCharsets.UTF_8));
                    }
                }
                writes.forEach((key, value) -> writer.put(key.getBytes(StandardCharsets.UTF_8), value));
                if (lane ? divergeOnLane : divergeOnEngine) {
                    writer.put("diverged".getBytes(StandardCharsets.UTF_8), new byte[]{1});
                }
            } finally {
                concurrent.decrementAndGet();
            }
        }
    }

    /** Deterministic leaders: view 0 is the configured proposer. */
    static final class FixedMode implements SequencerMode {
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
