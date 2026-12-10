package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerContext;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * ADR-069 D2a, T16 and the engine side of T2: the speculative selection is a separate, read-only path. It selects what
 * the serial selection selects once the parent commits, collects the removals the serial path makes instead of making
 * them, never calls the input providers, never selects governance, and never mutates the pool, also while ingress and
 * finalization run concurrently (I11).
 */
@Timeout(60)
class SpeculativeSelectionTest {
    private static final String CHAIN = "speculative-selection";
    private static final int MAX_BLOCK_MESSAGES = 10;
    private static final String LANE = "app-chain-exec-test";

    @TempDir
    Path directory;

    private final AppMessageSigner member = signer(41);
    private final AppMessageSigner outsider = signer(42);
    private final List<AutoCloseable> closeables = new ArrayList<>();
    private final AtomicInteger mandatoryCalls = new AtomicInteger();
    private final AtomicInteger resultCalls = new AtomicInteger();
    private final AtomicInteger probeCalls = new AtomicInteger();
    private volatile boolean systemWorkReady;

    @AfterEach
    void tearDown() throws Exception {
        for (int index = closeables.size() - 1; index >= 0; index--) {
            closeables.get(index).close();
        }
    }

    /**
     * D2a: the speculative selection on (pool, N prepared) equals the block the serial path builds after N commits,
     * and its deferred removals equal what the serial selection removed; the speculating pool is untouched.
     */
    @Test
    void theSpeculativeSelectionIsTheSerialChildWithoutTouchingThePool() throws Exception {
        List<AppMessage> pooled = new ArrayList<>();
        long now = System.currentTimeMillis() / 1_000;
        for (int seq = 1; seq <= MAX_BLOCK_MESSAGES; seq++) {
            pooled.add(signed(member, "orders", "n-" + seq, seq, now + 600)); // N
        }
        AppMessage stale = signed(member, "orders", "stale", 5, now + 600);
        AppMessage l1 = signed(member, L1Observation.TOPIC_PREFIX + "deposit", "l1", 100, now + 600);
        AppMessage result = signed(member, ObservationTopics.RESULT, "result", 101, now + 600);
        AppMessage nonMember = signed(outsider, "orders", "outsider", 1, now + 600);
        AppMessage forged = forged(signed(member, "orders", "forged", 102, now + 600));
        AppMessage expired = signed(member, "orders", "expired", 103, now - 10);
        pooled.addAll(List.of(stale, l1, result, nonMember, forged, expired));
        for (int seq = 11; seq <= 20; seq++) {
            pooled.add(signed(member, "orders", "child-" + seq, seq, now + 600));
        }

        Engine serial = engine("serial", new Accepting(true), new Fixed("fixed"));
        pooled.forEach(message -> assertThat(serial.pool.add(message)).isEqualTo(AppMsgPool.AddResult.ADDED));
        serial.engine.proposeTick();
        serial.awaitFinished(1);
        serial.engine.proposeTick();
        serial.awaitFinished(2);
        AppBlock parent = serial.ledger.block(1).orElseThrow();
        AppBlock child = serial.ledger.block(2).orElseThrow();
        assertThat(ids(parent.messages())).isEqualTo(ids(pooled.subList(0, MAX_BLOCK_MESSAGES)));

        mandatoryCalls.set(0); // the serial engine's proposals called the providers
        resultCalls.set(0);
        Engine speculating = engine("speculating", new Accepting(true), new Fixed("fixed"));
        pooled.forEach(speculating.pool::add);
        List<String> before = contents(speculating.pool);
        List<String> mutations = new ArrayList<>();
        speculating.pool.setMutationListener(mutations::add);

        AppEngineSelection selection = select(speculating, parent, readerAt(serial.ledger, 1));

        assertThat(selection.selected()).as("the serial child").isEqualTo(ids(child.messages()));
        assertThat(selection.barrier()).isEmpty();
        Set<String> serialRemovals = new LinkedHashSet<>(before);
        serialRemovals.removeAll(ids(parent.messages()));
        serialRemovals.removeAll(ids(child.messages()));
        serialRemovals.removeAll(contents(serial.pool));
        serialRemovals.remove(expired.getMessageIdHex()); // swept by drainCandidates, skipped by the scan
        serialRemovals.remove(stale.getMessageIdHex()); // the commit's floor purge; left out of the window
        assertThat(new LinkedHashSet<>(selection.removals())).as("the serial selection's removals, deferred")
                .isEqualTo(serialRemovals)
                .contains(l1.getMessageIdHex(), result.getMessageIdHex(), nonMember.getMessageIdHex(),
                        forged.getMessageIdHex())
                .doesNotContain(stale.getMessageIdHex());
        assertThat(mutations).as("no pool mutation, no sweep").isEmpty();
        assertThat(contents(speculating.pool)).isEqualTo(before);
        assertThat(mandatoryCalls).as("the draining mandatory provider is never called").hasValue(0);
        assertThat(resultCalls).as("the signing result provider is never called").hasValue(0);
    }

    /** D2a (r5): a governance message the serial selection would take bars the child; one it refuses does not. */
    @Test
    void aSelectableGovernanceMessageBarsTheChild() throws Exception {
        Engine speculating = engine("governance", new Accepting(true), new Fixed("fixed"));
        long now = System.currentTimeMillis() / 1_000;
        AppMessage governance = signed(member, GovernedMembership.TOPIC, "command", 7, now + 600);
        AppMessage order = signed(member, "orders", "order", 8, now + 600);
        AppBlock parent = parentBlock(List.of());

        speculating.pool.add(forged(governance));
        speculating.pool.add(order);
        AppEngineSelection refused = select(speculating, parent, committedReader(speculating.ledger));
        assertThat(refused.barrier()).as("a governance message every leader refuses").isEmpty();
        assertThat(refused.selected()).containsExactly(order.getMessageIdHex());

        speculating.pool.clear();
        speculating.pool.add(governance);
        speculating.pool.add(order);
        List<String> before = contents(speculating.pool);
        AppEngineSelection barred = select(speculating, parent, committedReader(speculating.ledger));
        assertThat(barred.barrier()).contains(PipelineBarrier.Reason.GOVERNANCE);
        assertThat(barred.selected()).as("nothing rides in a speculative block").isEmpty();
        assertThat(contents(speculating.pool)).isEqualTo(before);
    }

    /**
     * Review item 1: the parent commit's floor purge applies to the speculative window before its limits. With a
     * limit of 2, a stale copy below the parent's new floor must not use up budget: the serial selection reaches the
     * governance approval behind it, so the speculative scan must report the governance barrier.
     */
    @Test
    void theParentsFloorPurgeAppliesBeforeTheWindowLimits() throws Exception {
        long now = System.currentTimeMillis() / 1_000;
        AppMessage first = signed(member, "orders", "n-1", 10, now + 600);
        AppMessage second = signed(member, "orders", "n-2", 11, now + 600);
        AppMessage stale = signed(member, "orders", "stale", 5, now + 600);
        AppMessage payment = signed(member, "orders", "payment", 12, now + 600);
        AppMessage approval = signed(member, GovernedMembership.TOPIC, "approval", 13, now + 600);
        List<AppMessage> pooled = List.of(first, second, stale, payment, approval);

        Engine serial = engine("purge-serial", new Accepting(true), new Fixed("fixed"), 2);
        pooled.forEach(serial.pool::add);
        serial.engine.proposeTick();
        serial.awaitFinished(1);
        assertThat(contents(serial.pool)).as("the commit's floor purge removed the stale copy")
                .doesNotContain(stale.getMessageIdHex());
        serial.engine.proposeTick();
        serial.awaitFinished(2);
        AppBlock parent = serial.ledger.block(1).orElseThrow();
        assertThat(ids(serial.ledger.block(2).orElseThrow().messages())).as("the serial selection reaches it")
                .containsExactly(payment.getMessageIdHex(), approval.getMessageIdHex());

        Engine speculating = engine("purge-speculating", new Accepting(true), new Fixed("fixed"), 2);
        pooled.forEach(speculating.pool::add);
        AppEngineSelection selection = select(speculating, parent, readerAt(serial.ledger, 1));
        assertThat(selection.barrier()).contains(PipelineBarrier.Reason.GOVERNANCE);
        assertThat(contents(speculating.pool)).as("nothing purged").contains(stale.getMessageIdHex());
    }

    /**
     * A parent carrying a seq below its sender's durable floor (sender-seq enforcement off) makes the commit's floor
     * purge reach that floor, which the parent's own seqs do not show; the scan must not speculate. Otherwise, with a
     * limit of 2, the stale seq 75 takes a window slot and the scan misses the approval serial selection reaches.
     */
    @Test
    void aParentBelowItsSendersDurableFloorIsNotSpeculatedAcross() throws Exception {
        long now = System.currentTimeMillis() / 1_000;
        Engine speculating = engine("sender-floor", new Accepting(true), new Fixed("fixed"), 2);
        speculating.pool.add(signed(member, "orders", "floor", 100, now + 600));
        speculating.engine.proposeTick();
        speculating.awaitFinished(1);
        assertThat(speculating.ledger.senderSeq(signed(member, "orders", "probe", 1, now + 600))).isEqualTo(100);

        AppMessage low = signed(member, "orders", "low", 50, now + 600);
        List<AppMessage> parentMessages = List.of(low);
        AppBlock parent = new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 2, speculating.ledger.tipHash(), 0, new byte[0],
                System.currentTimeMillis(), AppBlockCodec.messagesRoot(parentMessages), new byte[32], parentMessages,
                member.publicKey(), FinalityCert.empty());
        speculating.pool.add(low);
        speculating.pool.add(signed(member, "orders", "stale", 75, now + 600));
        speculating.pool.add(signed(member, "orders", "payment", 101, now + 600));
        speculating.pool.add(signed(member, GovernedMembership.TOPIC, "approval", 102, now + 600));

        AppEngineSelection selection = select(speculating, parent, committedReader(speculating.ledger));
        assertThat(selection.barrier()).contains(PipelineBarrier.Reason.SENDER_FLOOR);
        assertThat(selection.selected()).isEmpty();
    }

    /** Review item 7: an empty speculative selection means no speculation. */
    @Test
    void anEmptySelectionMeansNoSpeculation() {
        Engine speculating = engine("empty", new Accepting(true), new Fixed("fixed"));
        long now = System.currentTimeMillis() / 1_000;
        AppMessage parentMessage = signed(member, "orders", "parent", 1, now + 600);
        speculating.pool.add(parentMessage);
        AppBlock parent = parentBlock(List.of(parentMessage));
        AppChainEngine.SpeculativeSelection empty = speculating.engine.selectSpeculative(parent,
                committedReader(speculating.ledger), parent.timestamp(), speculating.engine.freshProposalMaxBytes(2));
        assertThat(empty.selected()).isEmpty();
        assertThat(empty.barrier()).isEmpty();
        assertThat(empty.speculates()).isFalse();

        speculating.pool.add(signed(member, "orders", "child", 2, now + 600));
        assertThat(speculating.engine.selectSpeculative(parent, committedReader(speculating.ledger),
                parent.timestamp(), speculating.engine.freshProposalMaxBytes(2)).speculates()).isTrue();
    }

    /**
     * T16: concurrent ingress, block finalization and repeated, discarded speculative selections. No mutation comes
     * from the speculative path (no sweep either), and the pool ends exactly as a run without speculation does.
     */
    @Test
    void repeatedSpeculationNeverMutatesThePoolUnderConcurrentIngressAndFinalization() throws Exception {
        Engine speculating = engine("t16", new Accepting(true), new Fixed("fixed"));
        AppMsgPool reference = new AppMsgPool(10_000);
        Map<String, Set<String>> mutationsByThread = new ConcurrentHashMap<>();
        speculating.pool.setMutationListener(operation -> mutationsByThread
                .computeIfAbsent(Thread.currentThread().getName(), ignored -> ConcurrentHashMap.newKeySet())
                .add(operation));
        List<AppMessage> ingress = new ArrayList<>();
        long now = System.currentTimeMillis() / 1_000;
        for (int seq = 1; seq <= 600; seq++) {
            // every seventh message is already expired: a sweep from the scan would remove it
            ingress.add(signed(member, "orders", "m-" + seq, seq, seq % 7 == 0 ? now - 5 : now + 600));
        }
        AppBlock parent = parentBlock(ingress.subList(0, 5));
        AtomicBoolean done = new AtomicBoolean();
        AtomicInteger speculations = new AtomicInteger();
        List<Throwable> failures = new ArrayList<>();
        CountDownLatch started = new CountDownLatch(1);
        Thread lane = new Thread(() -> {
            started.countDown();
            try {
                while (!done.get()) {
                    select(speculating, parent, committedReader(speculating.ledger)); // built, then discarded
                    speculating.engine.speculationBarrier(parent, null);
                    speculations.incrementAndGet();
                }
            } catch (Throwable failure) {
                synchronized (failures) {
                    failures.add(failure);
                }
            }
        }, LANE);
        lane.start();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        Thread driver = new Thread(() -> drive(speculating.pool, ingress), "ingress-and-finalization");
        driver.start();
        driver.join(30_000);
        while (speculations.get() < 50) {
            Thread.sleep(5);
        }
        done.set(true);
        lane.join(10_000);
        drive(reference, ingress);

        assertThat(failures).isEmpty();
        assertThat(mutationsByThread).as("mutations by thread").doesNotContainKey(LANE)
                .containsKey("ingress-and-finalization");
        assertThat(contents(speculating.pool)).as("the same pool as without speculation")
                .isEqualTo(contents(reference));
        assertThat(contents(speculating.pool)).as("expired messages were never swept")
                .contains(ingress.get(13).getMessageIdHex()); // seq 14 expired and was never finalized
        assertThat(mandatoryCalls).hasValue(0);
        assertThat(resultCalls).hasValue(0);
        assertThat(probeCalls.get()).as("readiness is peeked through the probe").isPositive();
    }

    /** T2, engine side: D4 with the facts the engine samples (probe, machine, sequencer mode, pending handoff). */
    @Test
    void theEngineSamplesTheBarrierFacts() throws Exception {
        AppBlock plain = parentBlock(List.of());
        Engine optedIn = engine("opted-in", new Accepting(true), new Fixed("fixed"));
        assertThat(optedIn.engine.speculationBarrier(plain, null)).isEmpty();

        systemWorkReady = true;
        assertThat(optedIn.engine.speculationBarrier(plain, null)).contains(PipelineBarrier.Reason.SYSTEM_WORK);
        systemWorkReady = false;

        GovernedMembership governance = new GovernedMembership(new MemberGroup(Set.of(member.publicKeyHex(),
                outsider.publicKeyHex(), signer(43).publicKeyHex()), 2), "", 100, 0, true,
                LoggerFactory.getLogger(SpeculativeSelectionTest.class));
        byte[] remove = GovernedMembership.encodeCommand(GovernedMembership.OP_REMOVE,
                signer(43).publicKey(), 0, 2);
        governance.processBlock(parentBlock(List.of(
                signed(member, GovernedMembership.TOPIC, remove, 1, Long.MAX_VALUE / 2),
                signed(outsider, GovernedMembership.TOPIC, remove, 1, Long.MAX_VALUE / 2))));
        assertThat(governance.pendingHandoff()).isPresent();
        optedIn.engine.setGovernance(governance);
        assertThat(optedIn.engine.speculationBarrier(plain, null)).contains(PipelineBarrier.Reason.HANDOFF);

        Engine notOptedIn = engine("not-opted-in", new Accepting(false), new Fixed("fixed"));
        assertThat(notOptedIn.engine.speculationBarrier(plain, null)).contains(PipelineBarrier.Reason.MACHINE);

        Engine custom = engine("custom", new Accepting(true), new Fixed("windowed"));
        assertThat(custom.engine.speculationBarrier(plain, null)).contains(PipelineBarrier.Reason.SEQUENCER_MODE);
    }

    // ------------------------------------------------------------------

    /** Ingress, then a finalization every 25 messages: its first ten leave, and the floor purge runs. */
    private static void drive(AppMsgPool pool, List<AppMessage> ingress) {
        for (int index = 0; index < ingress.size(); index++) {
            pool.add(ingress.get(index));
            if (index % 25 == 24) {
                List<AppMessage> finalized = ingress.subList(index - 24, index - 14);
                pool.removeFinalized(finalized);
                pool.commitFloors(Map.of());
            }
        }
    }

    private record AppEngineSelection(List<String> selected, List<String> removals,
                                      Optional<PipelineBarrier.Reason> barrier) {
    }

    private static AppEngineSelection select(Engine engine, AppBlock parent, AppStateReader state) {
        AppChainEngine.SpeculativeSelection selection = engine.engine.selectSpeculative(parent, state,
                parent.timestamp() + 1, engine.engine.freshProposalMaxBytes(parent.height() + 1));
        return new AppEngineSelection(ids(selection.selected()), ids(selection.deferredRemovals()),
                selection.barrier());
    }

    private AppBlock parentBlock(List<AppMessage> messages) {
        return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, 1, AppBlock.GENESIS_PREV_HASH, 0, new byte[0],
                System.currentTimeMillis(), AppBlockCodec.messagesRoot(messages), new byte[32], messages,
                member.publicKey(), FinalityCert.empty());
    }

    private static List<String> ids(List<AppMessage> messages) {
        return messages.stream().map(AppMessage::getMessageIdHex).toList();
    }

    /** The pool's messages in pool order, read without mutating it. */
    private static List<String> contents(AppMsgPool pool) {
        return ids(pool.snapshotCandidates(Integer.MAX_VALUE, Long.MAX_VALUE, 0, message -> true));
    }

    /** The state at {@code height}, read from a ledger whose tip may be past it. */
    private static AppStateReader readerAt(AppLedgerStore ledger, long height) {
        byte[] root = ledger.block(height).orElseThrow().stateRoot();
        return new AppStateReader() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                return ledger.stateBackend().get(height, key);
            }

            @Override
            public byte[] stateRoot() {
                return root.clone();
            }

            @Override
            public long committedHeight() {
                return height;
            }
        };
    }

    private static AppStateReader committedReader(AppLedgerStore ledger) {
        return new AppStateReader() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                return ledger.stateGet(key);
            }

            @Override
            public byte[] stateRoot() {
                byte[] root = ledger.stateRoot();
                return root != null ? root : new byte[32];
            }

            @Override
            public long committedHeight() {
                return ledger.tipHeight();
            }
        };
    }

    /** {@code finalized}: heights whose finished-height callback (and so its pool purges) has run. */
    private record Engine(AppChainEngine engine, AppLedgerStore ledger, AppMsgPool pool, Set<Long> finalized) {
        /** Waits until {@code height} is finished, not only durable: its pool purges have run. */
        void awaitFinished(long height) throws InterruptedException {
            MpfChainedCandidateTest.awaitTrue(() -> finalized.contains(height));
        }
    }

    private Engine engine(String name, AppStateMachine machine, SequencerMode mode) {
        return engine(name, machine, mode, MAX_BLOCK_MESSAGES);
    }

    private Engine engine(String name, AppStateMachine machine, SequencerMode mode, int maxBlockMessages) {
        AppChainConfig config = AppChainConfig.builder(CHAIN)
                .signingKeyHex(HexUtil.encodeHexString(seed(41)))
                .memberKeysHex(Set.of(member.publicKeyHex()))
                .proposerKeyHex(member.publicKeyHex())
                .threshold(1)
                .maxBlockMessages(maxBlockMessages)
                .pluginSettings(Map.of(AppChainEngine.PROPOSE_ON_COMMIT_SETTING, "false"))
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .build();
        AppLedgerStore ledger = new AppLedgerStore(directory.resolve(name).toString(), mock(Logger.class));
        closeables.add(ledger);
        AppMsgPool pool = new AppMsgPool(10_000);
        AppChainEngine engine = new AppChainEngine(config, ledger, pool, machine, member,
                new MemberGroup(Set.of(member.publicKeyHex()), 1), mode, 60_000, maxBlockMessages,
                config.blockMaxBytes(), (topic, body) -> null, mock(Logger.class));
        closeables.add(() -> {
            engine.close();
            engine.closeCompletion().toCompletableFuture().get(5, TimeUnit.SECONDS);
        });
        engine.setMandatoryInputProvider(reference -> {
            mandatoryCalls.incrementAndGet();
            return List.of();
        });
        engine.setObservationResultInputProvider((height, limit) -> {
            resultCalls.incrementAndGet();
            return List.of();
        });
        engine.setSystemWorkProbe(() -> {
            probeCalls.incrementAndGet();
            return systemWorkReady;
        });
        // The runtime's finalized callback: its floor purge (AppLedgerRuntime.reconcilePoolAfterCommit).
        Set<Long> finalized = ConcurrentHashMap.newKeySet();
        engine.setOnBlockFinalized((block, hash) -> {
            pool.commitFloors(AppMsgPool.commitFloorsOf(block.messages()));
            finalized.add(block.height());
        });
        return new Engine(engine, ledger, pool, finalized);
    }

    /** Admits everything; {@code optIn} is its D9 declaration. */
    private record Accepting(boolean optIn) implements AppStateMachine {
        @Override
        public String id() {
            return "accepting";
        }

        @Override
        public boolean speculativeExecution() {
            return optIn;
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
        }
    }

    private record Fixed(String id) implements SequencerMode {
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

    private static AppMessage signed(AppMessageSigner sender, String topic, String body, long sequence,
                                     long expiresAt) {
        return signed(sender, topic, body.getBytes(StandardCharsets.UTF_8), sequence, expiresAt);
    }

    private static AppMessage signed(AppMessageSigner sender, String topic, byte[] body, long sequence,
                                     long expiresAt) {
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

    /** The same envelope with a signature over other bytes. */
    private AppMessage forged(AppMessage message) {
        return AppMessage.builder()
                .version(message.getVersion())
                .messageId(message.getMessageId())
                .chainId(message.getChainId())
                .topic(message.getTopic())
                .sender(message.getSender())
                .senderSeq(message.getSenderSeq())
                .expiresAt(message.getExpiresAt())
                .body(message.getBody())
                .authScheme(message.getAuthScheme())
                .authProof(member.sign("other bytes".getBytes(StandardCharsets.UTF_8)))
                .build();
    }

    private static AppMessageSigner signer(int fill) {
        return new AppMessageSigner(HexUtil.encodeHexString(seed(fill)));
    }

    private static byte[] seed(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }
}
