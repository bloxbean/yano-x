package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.framework.runtime.appchain.MpfChainedCandidateTest.awaitTrue;
import static org.yanoproject.x.framework.runtime.appchain.MpfChainedCandidateTest.commit;
import static org.yanoproject.x.framework.runtime.appchain.MpfChainedCandidateTest.commitPrepared;
import static org.yanoproject.x.framework.runtime.appchain.MpfChainedCandidateTest.mpf;
import static org.yanoproject.x.framework.runtime.appchain.MpfChainedCandidateTest.open;
import static org.yanoproject.x.framework.runtime.appchain.MpfChainedCandidateTest.prepare;

/**
 * ADR-069 D3a rules 2–4 and the D3a cases of T4: a speculative child runs on a lane while its parent's round is open,
 * a prune queues for the write lock, and the speculation is discarded by a view change, a catch-up, a failed commit
 * or a shutdown. In every case the parent round closes first, the lane is joined, the child's prepared commit and
 * native batch are closed, and the queued prune then completes (I12).
 */
@Timeout(60)
class SpeculativeDiscardOrderTest {
    private static final long SETTLE_MS = 300;

    @TempDir
    Path directory;

    private final List<WriteBatch> batches = new CopyOnWriteArrayList<>();
    private final ExecutorService lane = Executors.newSingleThreadExecutor(runnable ->
            new Thread(runnable, "app-chain-exec-test"));
    private final ExecutorService pruner = Executors.newSingleThreadExecutor();
    private AppLedgerStore store;

    @AfterEach
    void tearDown() {
        try {
            // A failed case can leave a stamp open: release what is still held, then let the prune finish, so the
            // store never closes under it.
            openRounds.forEach(Round::close);
            batches.forEach(batch -> {
                if (batch.isOwningHandle()) {
                    batch.close();
                }
            });
            MpfChainedCandidateTest.drain(lane, pruner);
        } finally {
            if (store != null) {
                store.close();
            }
        }
    }

    private final List<Round> openRounds = new CopyOnWriteArrayList<>();

    /** The parent round: N's prepared commit and its batch, as {@code pendingRound.applied} owns them. */
    private final class Round {
        final StagedStateCommit commit;
        final WriteBatch batch = batch();
        final AtomicBoolean closed = new AtomicBoolean();

        Round(StagedStateCommit commit) {
            this.commit = commit;
            openRounds.add(this);
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                commit.close();
                batch.close();
            }
        }
    }

    /** The speculative child: its prepared commit and native batch, as an {@code AppliedBlock} owns them. */
    private record Child(StagedStateCommit commit, WriteBatch batch) implements AutoCloseable {
        @Override
        public void close() {
            commit.close();
            batch.close();
        }
    }

    private WriteBatch batch() {
        WriteBatch batch = new WriteBatch();
        batches.add(batch);
        return batch;
    }

    private Round openRound() {
        store = new AppLedgerStore(directory.resolve("ledger").toString(),
                LoggerFactory.getLogger(SpeculativeDiscardOrderTest.class), TestStateCommitments.MPF);
        for (int height = 1; height <= 3; height++) {
            commit(store, open(store), Map.of("k" + height, "v" + height));
        }
        return new Round(prepare(open(store), Map.of("parent", "n")));
    }

    /**
     * The lane's work: open the child on the parent (D3), execute until {@code release} opens, prepare. On failure it
     * closes what it opened, as the engine's apply path does.
     */
    private SpeculativeTask<Child> speculate(Round round, CountDownLatch running, CountDownLatch release,
                                             boolean fail) {
        return SpeculativeTask.start(lane, () -> {
            WriteBatch batch = batch();
            CandidateState candidate = null;
            try {
                candidate = mpf(store).tryBeginCandidateOn(round.commit, 5).orElseThrow();
                candidate.put(MpfChainedCandidateTest.bytes("child"), MpfChainedCandidateTest.bytes("n+1"));
                running.countDown();
                MpfChainedCandidateTest.await(release);
                assertThat(candidate.get(MpfChainedCandidateTest.bytes("parent"))).isPresent();
                if (fail) {
                    throw new IllegalStateException("execution failed");
                }
                return new Child((StagedStateCommit) candidate.prepare(), batch);
            } catch (RuntimeException | Error failure) {
                if (candidate != null) {
                    candidate.discard();
                }
                batch.close();
                throw failure;
            }
        });
    }

    private Future<Integer> queuePrune() throws InterruptedException {
        Future<Integer> prune = pruner.submit(() -> store.pruneStateProofsBefore(2));
        awaitTrue(() -> mpf(store).prunePending());
        Thread.sleep(SETTLE_MS);
        assertThat(prune).as("the open stamps hold the prune off").isNotDone();
        return prune;
    }

    private void assertReleased(Future<Integer> prune) throws Exception {
        assertThat(prune.get(10, TimeUnit.SECONDS)).as("the prune completes after the discard").isNotNegative();
        assertThat(store.stateBackend().oldestProvableHeight()).isEqualTo(2);
        assertThat(batches).as("every native batch is closed").noneMatch(WriteBatch::isOwningHandle);
    }

    /** T4 queued writer: a prune requests the write lock while the parent and the running child are open. */
    @Test
    void aQueuedPruneCompletesAfterTheDiscardOfARunningChild() throws Exception {
        Round round = openRound();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SpeculativeTask<Child> task = speculate(round, running, release, false);
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        Future<Integer> prune = queuePrune();

        // D3a rule 2: the parent round closes before the lane is joined, so its stamp goes first.
        AtomicBoolean parentClosedWhileLaneRan = new AtomicBoolean();
        Thread discarder = new Thread(() -> task.discard(() -> {
            round.close();
            parentClosedWhileLaneRan.set(!task.done());
        }));
        discarder.start();
        awaitTrue(round.closed::get);
        Thread.sleep(SETTLE_MS);
        assertThat(discarder.isAlive()).as("the discard waits for the running child").isTrue();
        assertThat(prune).as("the child's stamp still holds the prune").isNotDone();
        release.countDown();
        discarder.join(10_000);

        assertThat(parentClosedWhileLaneRan).as("parent round closed first, while the lane still ran").isTrue();
        assertThat(task.take()).isNull();
        assertReleased(prune);
    }

    /** T4 catch-up while the lane executes: discard first, then the certified block applies serially (I7). */
    @Test
    void catchUpDiscardsTheSpeculationBeforeApplyingTheCertifiedBlock() throws Exception {
        Round round = openRound();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SpeculativeTask<Child> task = speculate(round, running, release, false);
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        Future<Integer> prune = queuePrune();

        release.countDown(); // the lane finishes while the certified block arrives
        task.discard(round::close);
        assertReleased(prune);

        // The certified N: a fresh, serial candidate on the committed tip, after the prune.
        commit(store, open(store), Map.of("certified", "n"));
        assertThat(store.tipHeight()).isEqualTo(4);
        assertThat(store.stateBackend().get(4, MpfChainedCandidateTest.bytes("child"))).isEmpty();
    }

    /** T4 shutdown while the lane executes: the lane stops before the engine, and everything held is closed. */
    @Test
    void shutdownStopsTheLaneAndClosesEverythingHeld() throws Exception {
        Round round = openRound();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SpeculativeTask<Child> task = speculate(round, running, release, false);
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        // A second task queued behind the running one never starts.
        AtomicBoolean queuedRan = new AtomicBoolean();
        SpeculativeTask<Child> queued = SpeculativeTask.start(lane, () -> {
            queuedRan.set(true);
            return null;
        });
        Future<Integer> prune = queuePrune();

        Thread shutdown = new Thread(() -> {
            queued.discard(null);
            task.discard(round::close);
            lane.shutdown();
        });
        shutdown.start();
        Thread.sleep(SETTLE_MS);
        release.countDown();
        shutdown.join(10_000);
        assertThat(lane.awaitTermination(5, TimeUnit.SECONDS)).isTrue();

        assertThat(queuedRan).as("a queued speculation is cancelled, not run").isFalse();
        assertReleased(prune);
        assertThat(SpeculativeTask.start(lane, () -> null).done()).as("a stopped lane refuses work").isTrue();
    }

    /** T4: a child that finished before the discard is closed by the discard. */
    @Test
    void aFinishedChildIsClosedByTheDiscard() throws Exception {
        Round round = openRound();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(0);
        SpeculativeTask<Child> task = speculate(round, running, release, false);
        awaitTrue(task::done);
        Future<Integer> prune = queuePrune();

        task.discard(round::close);
        assertReleased(prune);
    }

    /** T4: a failed child closes what it opened, and the discard still closes the parent. */
    @Test
    void aFailedChildReleasesItsStampAndBatch() throws Exception {
        Round round = openRound();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SpeculativeTask<Child> task = speculate(round, running, release, true);
        assertThat(running.await(5, TimeUnit.SECONDS)).isTrue();
        Future<Integer> prune = queuePrune();
        release.countDown();
        awaitTrue(task::done);
        assertThat(task.failure()).hasMessage("execution failed");

        task.discard(round::close);
        assertReleased(prune);
    }

    /** T4 failed commit of N: the parent's close fails, and the child is still joined and closed. */
    @Test
    void aFailingParentCloseStillClosesTheChild() throws Exception {
        Round round = openRound();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(0);
        SpeculativeTask<Child> task = speculate(round, running, release, false);
        awaitTrue(task::done);
        Future<Integer> prune = queuePrune();

        assertThatThrownBy(() -> task.discard(() -> {
            round.close();
            throw new IllegalStateException("commit of N failed");
        })).hasMessage("commit of N failed");
        assertReleased(prune);
    }

    /**
     * Review item 4: a child that finishes after the discard began, but before the parent round closes, is still
     * closed after the parent, and its close failure reaches the discarder.
     */
    @Test
    void aChildFinishingDuringTheDiscardClosesAfterTheParentAndReportsItsFailure() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        CountDownLatch finish = new CountDownLatch(1);
        SpeculativeTask<AutoCloseable> task = SpeculativeTask.start(lane, () -> {
            MpfChainedCandidateTest.await(finish);
            return () -> {
                events.add("child");
                throw new IllegalStateException("native close failed");
            };
        });
        Thread.sleep(SETTLE_MS); // the work is running
        assertThatThrownBy(() -> task.discard(() -> {
            finish.countDown(); // the work completes now, with the discard already begun
            try {
                awaitTrue(task::done);
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            events.add("parent");
        })).hasMessage("native close failed");
        assertThat(events).containsExactly("parent", "child");
    }

    /** A published child is handed over by {@code take()} and committed after its parent; nothing leaks. */
    @Test
    void aTakenChildCommitsAfterItsParent() throws Exception {
        Round round = openRound();
        CountDownLatch running = new CountDownLatch(1);
        SpeculativeTask<Child> task = speculate(round, running, new CountDownLatch(0), false);
        awaitTrue(task::done);
        Child child = task.take();
        assertThat(child).isNotNull();
        assertThat(task.take()).as("taken once").isNull();

        commitPrepared(store, round.commit);
        round.close();
        commitPrepared(store, child.commit());
        child.close();
        task.discard(null); // nothing left to close
        assertThat(store.tipHeight()).isEqualTo(5);
        assertThat(store.stateBackend().get(5, MpfChainedCandidateTest.bytes("parent"))).isPresent();
        assertThat(batches).noneMatch(WriteBatch::isOwningHandle);
    }
}
