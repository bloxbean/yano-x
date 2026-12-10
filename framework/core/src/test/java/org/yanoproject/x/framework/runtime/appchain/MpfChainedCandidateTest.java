package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-069 D3 and D3a in the MPF backend: a candidate chained on a prepared, uncommitted parent, the depth policy, the
 * shared parent map, and the lock rules that keep a chained child from ever waiting behind a pruner (I12). T1(a) and
 * the D3a cases of T4 run here at the backend; {@link ChainedExecutionParityTest} runs T1's full-store parity.
 */
@Timeout(60)
class MpfChainedCandidateTest {
    private static final StateCommitmentIdentity IDENTITY = TestStateCommitments.MPF;
    private static final long SETTLE_MS = 300;

    @TempDir
    Path directory;

    @Test
    void aChildReadsThroughItsParentAndCommitsTheSerialRootAfterIt() {
        try (AppLedgerStore chained = ledger("chained"); AppLedgerStore serial = ledger("serial")) {
            for (AppLedgerStore store : List.of(chained, serial)) {
                commit(store, open(store), Map.of("a", "1", "shared", "base"));
            }
            MpfAuthenticatedStateBackend backend = mpf(chained);

            StagedStateCommit parent = prepare(open(chained), Map.of("b", "2", "shared", "parent"));
            CandidateState child = backend.tryBeginCandidateOn(parent, 3).orElseThrow();
            assertThat(child.baseHeight()).isEqualTo(2);
            assertThat(child.baseRoot()).isEqualTo(parent.stateRoot());
            // read-your-parent's-writes, and the same key read and written in N and N+1
            assertThat(child.get(bytes("shared"))).contains(bytes("parent"));
            assertThat(child.get(bytes("b"))).contains(bytes("2"));
            assertThat(child.get(bytes("a"))).contains(bytes("1"));
            child.put(bytes("shared"), bytes("child"));
            child.delete(bytes("a"));
            StagedStateCommit prepared = (StagedStateCommit) child.prepare();

            // The child is stale until its parent is the committed tip.
            try (WriteBatch batch = new WriteBatch()) {
                assertThatThrownBy(() -> chained.commitBlock(block(chained, 3, prepared), new byte[32], prepared,
                        batch, List.of())).hasMessageContaining("stale");
            }
            commitPrepared(chained, parent);
            commitPrepared(chained, prepared);

            commit(serial, open(serial), Map.of("b", "2", "shared", "parent"));
            commit(serial, open(serial), Map.of("shared", "child"), List.of("a"));
            assertThat(chained.stateRoot()).isEqualTo(serial.stateRoot());
            assertThat(chained.block(3).orElseThrow().stateRoot()).isEqualTo(serial.block(3).orElseThrow().stateRoot());
            assertThat(chained.stateBackend().get(3, bytes("a"))).isEmpty();
            assertThat(chained.stateBackend().verifyIntegrity().valid()).isTrue();
        }
    }

    @Test
    void aClosedParentLeavesItsMapToTheChild() {
        try (AppLedgerStore store = ledger("closed-parent")) {
            commit(store, open(store), Map.of("a", "1"));
            StagedStateCommit parent = prepare(open(store), Map.of("b", "2", "c", "3"));
            CandidateState child = mpf(store).tryBeginCandidateOn(parent, 3).orElseThrow();
            assertThat(child.get(bytes("b"))).contains(bytes("2"));
            byte[] rootBeforeClose = child.stateRoot();

            parent.close(); // discarded in the middle of the child's reads, never committed

            assertThat(child.get(bytes("c"))).as("the parent's nodes stay readable").contains(bytes("3"));
            assertThat(child.get(bytes("a"))).contains(bytes("1"));
            child.put(bytes("d"), bytes("4"));
            assertThat(child.stateRoot()).isNotEqualTo(rootBeforeClose);
            child.discard();
            assertThat(mpf(store).tryBeginCandidateOn(parent, 3)).as("no child of a closed parent").isEmpty();
        }
    }

    @Test
    void depthIsOneByPolicyWhileTheApiChainsDeeper() {
        try (AppLedgerStore store = ledger("depth"); AppLedgerStore serial = ledger("depth-serial")) {
            commit(store, open(store), Map.of("a", "1"));
            commit(serial, open(serial), Map.of("a", "1"));
            StagedStateCommit parent = prepare(open(store), Map.of("b", "2"));
            StagedStateCommit child = prepare(mpf(store).tryBeginCandidateOn(parent, 3).orElseThrow(),
                    Map.of("c", "3"));
            assertThatThrownBy(() -> mpf(store).tryBeginCandidateOn(child, 4))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("depth of 1");

            // The same operation with a deeper policy: a grandchild reads both uncommitted ancestors, nearest first.
            MpfAuthenticatedStateBackend deeper = new MpfAuthenticatedStateBackend(store, store.mpfNodeStore(),
                    IDENTITY, StateCommitFaultInjector.NONE, 2);
            parent.close();
            child.close();
            StagedStateCommit deepParent = prepare(deeper.beginCandidate(1, store.stateRoot(), 2), Map.of("b", "2"));
            StagedStateCommit deepChild = prepare(deeper.tryBeginCandidateOn(deepParent, 3).orElseThrow(),
                    Map.of("c", "3", "b", "overwritten"));
            CandidateState grandchild = deeper.tryBeginCandidateOn(deepChild, 4).orElseThrow();
            assertThat(grandchild.get(bytes("b"))).contains(bytes("overwritten"));
            assertThat(grandchild.get(bytes("a"))).contains(bytes("1"));
            grandchild.put(bytes("d"), bytes("4"));
            StagedStateCommit deepGrandchild = (StagedStateCommit) grandchild.prepare();
            commitPrepared(store, deepParent);
            commitPrepared(store, deepChild);
            commitPrepared(store, deepGrandchild);

            commit(serial, open(serial), Map.of("b", "2"));
            commit(serial, open(serial), Map.of("c", "3", "b", "overwritten"));
            commit(serial, open(serial), Map.of("d", "4"));
            assertThat(store.stateRoot()).isEqualTo(serial.stateRoot());
        }
    }

    /**
     * Review item 2: a child promoted to the open round parents the next speculation. Once its own parent has
     * committed, that parent's layer is durable and is dropped, so three consecutive heights chain at depth 1.
     */
    @Test
    void consecutiveHeightsChainAtTheProductionDepth() {
        try (AppLedgerStore store = ledger("consecutive"); AppLedgerStore serial = ledger("consecutive-serial")) {
            commit(store, open(store), Map.of("a", "1"));
            commit(serial, open(serial), Map.of("a", "1"));
            StagedStateCommit second = prepare(open(store), Map.of("h", "2", "a", "2"));
            StagedStateCommit third = prepare(mpf(store).tryBeginCandidateOn(second, 3).orElseThrow(),
                    Map.of("h", "3", "b", "3"));
            commitPrepared(store, second); // the third block's round opens on its prepared result
            StagedStateCommit fourth = prepare(mpf(store).tryBeginCandidateOn(third, 4)
                    .orElseThrow(), Map.of("h", "4", "a", "4"));
            commitPrepared(store, third);
            StagedStateCommit fifth = prepare(mpf(store).tryBeginCandidateOn(fourth, 5)
                    .orElseThrow(), Map.of("h", "5"));
            commitPrepared(store, fourth);
            commitPrepared(store, fifth);

            commit(serial, open(serial), Map.of("h", "2", "a", "2"));
            commit(serial, open(serial), Map.of("h", "3", "b", "3"));
            commit(serial, open(serial), Map.of("h", "4", "a", "4"));
            commit(serial, open(serial), Map.of("h", "5"));
            for (long height = 2; height <= 5; height++) {
                assertThat(store.block(height).orElseThrow().stateRoot()).as("root at %d", height)
                        .isEqualTo(serial.block(height).orElseThrow().stateRoot());
            }
            // Before its parent commits, a grandchild still exceeds depth 1.
            StagedStateCommit sixth = prepare(open(store), Map.of("h", "6"));
            StagedStateCommit seventh = prepare(mpf(store).tryBeginCandidateOn(sixth, 7).orElseThrow(),
                    Map.of("h", "7"));
            assertThatThrownBy(() -> mpf(store).tryBeginCandidateOn(seventh, 8))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("depth of 1");
            seventh.close();
            sixth.close();
        }
    }

    /**
     * Review item 3: a child holding its read stamp never waits for its parent's monitor, which staging holds across
     * native batch writes.
     */
    @Test
    void aChildOpensWhileItsParentIsStaging() throws Exception {
        CountDownLatch staging = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        StateCommitFaultInjector blockStaging = point -> {
            if (point == StateCommitFaultInjector.FaultPoint.BEFORE_BACKEND_STAGE && armed.get()) {
                staging.countDown();
                await(release);
            }
        };
        ExecutorService committer = Executors.newSingleThreadExecutor();
        ExecutorService lane = Executors.newSingleThreadExecutor();
        try (AppLedgerStore store = new AppLedgerStore(directory.resolve("staging").toString(),
                LoggerFactory.getLogger(MpfChainedCandidateTest.class), IDENTITY, blockStaging)) {
            commit(store, open(store), Map.of("a", "1"));
            StagedStateCommit parent = prepare(open(store), Map.of("b", "2"));
            armed.set(true);
            Future<?> commit = committer.submit(() -> commitPrepared(store, parent));
            try {
                assertThat(staging.await(5, TimeUnit.SECONDS)).isTrue();
                Optional<CandidateState> child = lane.submit(() -> mpf(store).tryBeginCandidateOn(parent, 3))
                        .get(2, TimeUnit.SECONDS);
                assertThat(child).as("opened while the parent stages").isPresent();
                child.orElseThrow().discard();
            } finally {
                release.countDown();
                commit.get(10, TimeUnit.SECONDS);
                drain(committer, lane);
            }
            assertThat(store.tipHeight()).isEqualTo(2);
        }
    }

    /**
     * I12: an Error from the after-prepare hook closes the prepared commit it built, so its read stamp is released
     * and a prune still runs.
     */
    @Test
    void anErrorAfterPrepareReleasesTheStamp() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        StateCommitFaultInjector failAfterPrepare = point -> {
            if (point == StateCommitFaultInjector.FaultPoint.AFTER_PREPARE && armed.get()) {
                throw new AssertionError("after-prepare hook failed");
            }
        };
        ExecutorService pruner = Executors.newSingleThreadExecutor();
        AppLedgerStore store = new AppLedgerStore(directory.resolve("after-prepare").toString(),
                LoggerFactory.getLogger(MpfChainedCandidateTest.class), IDENTITY, failAfterPrepare);
        try {
            for (int height = 1; height <= 3; height++) {
                commit(store, open(store), Map.of("k" + height, "v"));
            }
            CandidateState candidate = open(store);
            candidate.put(bytes("x"), bytes("y"));
            armed.set(true);
            assertThatThrownBy(candidate::prepare).isInstanceOf(AssertionError.class);
            candidate.discard(); // what every caller does after a failed prepare
            armed.set(false);
            Future<Integer> prune = pruner.submit(() -> store.pruneStateProofsBefore(2));
            assertThat(prune.get(5, TimeUnit.SECONDS)).as("no stamp is left unowned").isNotNegative();
        } finally {
            pruner.shutdown();
            // A leaked stamp would block the prune forever: never close the store under it.
            if (pruner.awaitTermination(5, TimeUnit.SECONDS)) {
                store.close();
            }
        }
    }

    @Test
    void theChildRefusesAParentOfAnotherBackendOrHeight() {
        try (AppLedgerStore store = ledger("refusals"); AppLedgerStore other = ledger("other")) {
            commit(store, open(store), Map.of("a", "1"));
            commit(other, open(other), Map.of("a", "1"));
            StagedStateCommit parent = prepare(open(store), Map.of("b", "2"));
            StagedStateCommit foreign = prepare(open(other), Map.of("b", "2"));
            try {
                assertThatThrownBy(() -> mpf(store).tryBeginCandidateOn(foreign, 3))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("this backend");
                assertThatThrownBy(() -> mpf(store).tryBeginCandidateOn(parent, 4))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("follow");
            } finally {
                parent.close();
                foreign.close();
            }
        }
    }

    /**
     * D3a rule 1: the child takes its stamp with {@code tryReadLock}. Once its parent has closed, a prune can hold the
     * write lock; a child opened in that race is skipped at once instead of waiting for the prune.
     */
    @Test
    void theChildNeverWaitsForAPruneThatHoldsTheWriteLock() throws Exception {
        try (AppLedgerStore store = ledger("held-writer")) {
            for (int height = 1; height <= 3; height++) {
                commit(store, open(store), Map.of("k" + height, "v"));
            }
            StagedStateCommit parent = prepare(open(store), Map.of("b", "2"));
            parent.close(); // the engine discarded the parent round just as the lane reached the child
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            ExecutorService pruner = Executors.newSingleThreadExecutor();
            ExecutorService lane = Executors.newSingleThreadExecutor();
            try {
                Future<Integer> prune = pruner.submit(() -> mpf(store).pruneBefore(2, (tip, committed) -> {
                    locked.countDown(); // the retention recheck runs under the write lock
                    await(release);
                    return 2;
                }));
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

                Future<Optional<CandidateState>> attempt = lane.submit(() -> mpf(store).tryBeginCandidateOn(
                        parent, 5));
                assertThat(attempt.get(2, TimeUnit.SECONDS)).as("skipped, not blocked, under the write lock")
                        .isEmpty();

                release.countDown();
                assertThat(prune.get(10, TimeUnit.SECONDS)).isNotNegative();
                assertThat(mpf(store).prunePending()).isFalse();
            } finally {
                release.countDown();
                drain(pruner, lane); // never close the store under a running prune
            }
        }
    }

    /**
     * D3a rule 1 and T1(a): a pruner queued behind the parent's stamp keeps a new child out (it would otherwise join
     * the readers the pruner waits for), and the prune runs only once every stamp is released.
     */
    @Test
    void aQueuedPruneKeepsNewChildrenOutAndRunsAfterTheParentCloses() throws Exception {
        try (AppLedgerStore store = ledger("queued-writer")) {
            for (int height = 1; height <= 3; height++) {
                commit(store, open(store), Map.of("k" + height, "v"));
            }
            StagedStateCommit parent = prepare(open(store), Map.of("b", "2"));
            ExecutorService pruner = Executors.newSingleThreadExecutor();
            try {
                Future<Integer> prune = pruner.submit(() -> store.pruneStateProofsBefore(2));
                awaitTrue(() -> mpf(store).prunePending());
                Thread.sleep(SETTLE_MS);
                assertThat(prune).as("the parent's stamp holds the prune off").isNotDone();

                assertThat(mpf(store).tryBeginCandidateOn(parent, 5)).as("no child joins a queued prune's readers")
                        .isEmpty();

                parent.close();
                assertThat(prune.get(10, TimeUnit.SECONDS)).isNotNegative();
                assertThat(store.stateBackend().oldestProvableHeight()).isEqualTo(2);
            } finally {
                parent.close();
                drain(pruner);
            }
        }
    }

    // ------------------------------------------------------------------

    /** Waits for every task to end, so the store never closes under a prune that is still queued. */
    static void drain(ExecutorService... executors) {
        for (ExecutorService executor : executors) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                    throw new AssertionError("a pruner or lane task did not finish");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        }
    }

    static MpfAuthenticatedStateBackend mpf(AppLedgerStore store) {
        return (MpfAuthenticatedStateBackend) store.stateBackend();
    }

    static CandidateState open(AppLedgerStore store) {
        byte[] root = store.stateRoot();
        return store.stateBackend().beginCandidate(store.tipHeight(), root != null ? root : new byte[32],
                store.tipHeight() + 1);
    }

    static StagedStateCommit prepare(CandidateState candidate, Map<String, String> writes) {
        return prepare(candidate, writes, List.of());
    }

    static StagedStateCommit prepare(CandidateState candidate, Map<String, String> writes, List<String> deletes) {
        if (candidate.baseHeight() == 0) {
            new StateCommitmentGuard(IDENTITY).apply(candidate.targetHeight(), candidate);
        }
        new java.util.TreeMap<>(writes).forEach((key, value) -> candidate.put(bytes(key), bytes(value)));
        deletes.forEach(key -> candidate.delete(bytes(key)));
        return (StagedStateCommit) candidate.prepare();
    }

    static void commit(AppLedgerStore store, CandidateState candidate, Map<String, String> writes) {
        commit(store, candidate, writes, List.of());
    }

    static void commit(AppLedgerStore store, CandidateState candidate, Map<String, String> writes,
                       List<String> deletes) {
        commitPrepared(store, prepare(candidate, writes, deletes));
    }

    static void commitPrepared(AppLedgerStore store, StagedStateCommit prepared) {
        try (WriteBatch batch = new WriteBatch()) {
            AppBlock block = block(store, prepared.targetHeight(), prepared);
            store.commitBlock(block, AppBlockCodec.blockHash(block), prepared, batch, List.of());
        } finally {
            prepared.close();
        }
    }

    static AppBlock block(AppLedgerStore store, long height, StagedStateCommit prepared) {
        List<AppMessage> messages = List.of();
        byte[] previous = height == 1 ? AppBlock.GENESIS_PREV_HASH : store.tipHash();
        return new AppBlock(AppBlock.BLOCK_VERSION, "chained", height, previous, height,
                filled((int) height), 1_700_000_000_000L + height, AppBlockCodec.messagesRoot(messages),
                prepared.stateRoot(), messages, new byte[32], FinalityCert.empty());
    }

    private AppLedgerStore ledger(String name) {
        return new AppLedgerStore(directory.resolve(name).toString(),
                LoggerFactory.getLogger(MpfChainedCandidateTest.class), IDENTITY);
    }

    static void awaitTrue(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("condition not reached");
            }
            Thread.sleep(5);
        }
    }

    static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new AssertionError("latch not released");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] filled(int value) {
        byte[] result = new byte[32];
        Arrays.fill(result, (byte) value);
        return result;
    }
}
