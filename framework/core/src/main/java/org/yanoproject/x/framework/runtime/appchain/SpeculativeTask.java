package org.yanoproject.x.framework.runtime.appchain;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * One speculative execution on the execution lane (ADR-069 D8), and the order in which it is discarded (D3a).
 *
 * <p>The work opens a chained candidate on the parent round's prepared commit, so the result it returns owns a backend
 * read stamp and a native batch. Whoever discards it follows D3a rule 2: close the parent round first, which releases
 * the parent's stamp, then cancel the work or wait for it to finish, then close its result. The lane never closes a
 * result: it deposits what the work produced and signals completion, also once the discard has begun, so the result
 * is always closed after the parent round and a close failure always reaches the discarder. Every path closes the
 * result exactly once (I12); the work closes whatever it opened when it fails, as the engine's apply path does.
 *
 * @param <T> what the work produces, closed on discard
 */
final class SpeculativeTask<T extends AutoCloseable> {

    private final Callable<T> work;
    /** Runs on the lane once a run has deposited its outcome (never for a task that did not run); may be null. */
    private final Runnable onFinished;
    private final CountDownLatch finished = new CountDownLatch(1);
    private T result;
    private Throwable failure;
    private boolean started;
    private boolean discarded;
    private boolean taken;

    private SpeculativeTask(Callable<T> work, Runnable onFinished) {
        this.work = Objects.requireNonNull(work, "work");
        this.onFinished = onFinished;
    }

    /**
     * Submits {@code work} to {@code lane}. A lane that refuses the task (it is stopping) leaves a task that never
     * runs and is already finished.
     */
    static <T extends AutoCloseable> SpeculativeTask<T> start(Executor lane, Callable<T> work) {
        return start(lane, work, null);
    }

    /**
     * As {@link #start(Executor, Callable)}; {@code onFinished} runs on the lane after a run has deposited its outcome,
     * so a reader it notifies sees the result (ADR-069 D6a: the engine judges an early announcement then). It must
     * not block, and its failure is ignored.
     */
    static <T extends AutoCloseable> SpeculativeTask<T> start(Executor lane, Callable<T> work, Runnable onFinished) {
        SpeculativeTask<T> task = new SpeculativeTask<>(work, onFinished);
        try {
            lane.execute(task::run);
        } catch (RejectedExecutionException stopping) {
            synchronized (task) {
                task.discarded = true;
                task.failure = stopping;
            }
            task.finished.countDown();
        }
        return task;
    }

    private void run() {
        synchronized (this) {
            if (discarded) {
                finished.countDown(); // cancelled before it started
                return;
            }
            started = true;
        }
        T produced = null;
        Throwable thrown = null;
        try {
            produced = work.call();
        } catch (Throwable workFailure) {
            thrown = workFailure;
        }
        synchronized (this) {
            // Deposited even when the discard has begun: the discarder closes it after the parent round (rule 2).
            result = produced;
            failure = thrown;
        }
        finished.countDown();
        if (onFinished != null) {
            try {
                onFinished.run();
            } catch (RuntimeException ignored) {
                // A notification only: the outcome is deposited and the discard order does not depend on it.
            }
        }
    }

    /**
     * The lane stopped (D3a rule 4) and dropped its queued work: a task that has not started never will, so it
     * finishes now as discarded, and nobody waits for it. A task that has started is left to finish.
     */
    void abandonIfNotStarted() {
        synchronized (this) {
            if (started) {
                return;
            }
            discarded = true;
            if (failure == null) {
                failure = new RejectedExecutionException("the execution lane stopped");
            }
        }
        finished.countDown();
    }

    /** True once the work has finished, failed, or will never run. */
    boolean done() {
        return finished.getCount() == 0;
    }

    /**
     * The finished result, handed over to the caller, who then owns and closes it; null while running, after a
     * failure or a discard, or once taken.
     */
    synchronized T take() {
        if (discarded || taken || result == null) {
            return null;
        }
        taken = true;
        return result;
    }

    /**
     * Waits until the work has finished, failed or will never run, then hands its result over as {@link #take} does.
     * The wait is at most one block's execution (D8). An interrupt is kept for the caller, after the wait.
     */
    T awaitAndTake() {
        boolean interrupted = false;
        while (!done()) {
            try {
                finished.await();
            } catch (InterruptedException interruption) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return take();
    }

    /**
     * The finished result without handing it over: the task still owns it and closes it on discard. Null while
     * running, after a failure or a discard, or once taken. The caller only reads it (its block), on the thread that
     * alone may discard or take this task.
     */
    synchronized T peek() {
        return discarded || taken || !done() ? null : result;
    }

    /** The work's failure, if it failed. */
    synchronized Throwable failure() {
        return failure;
    }

    /**
     * D3a rule 2: runs {@code closeParentRound}, then cancels the work or waits for it, then closes its result. The
     * wait is at most one block's execution (D8). A failure of {@code closeParentRound} or of a close is rethrown
     * after every step has run.
     */
    void discard(Runnable closeParentRound) {
        boolean running;
        synchronized (this) {
            discarded = true; // a run that has not started never starts
            running = started;
        }
        Throwable outcome = null;
        try {
            if (closeParentRound != null) {
                closeParentRound.run();
            }
        } catch (Throwable parentFailure) {
            outcome = parentFailure;
        }
        boolean interrupted = false;
        while (running) {
            try {
                finished.await();
                running = false;
            } catch (InterruptedException interruption) {
                interrupted = true; // the lane's stamp must be released before this thread moves on
            }
        }
        T owned;
        synchronized (this) {
            owned = taken ? null : result;
            result = null;
        }
        try {
            if (owned != null) {
                owned.close();
            }
        } catch (Throwable closeFailure) {
            outcome = merge(outcome, closeFailure);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (outcome instanceof Error error) {
            throw error;
        }
        if (outcome instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (outcome != null) {
            throw new IllegalStateException("Failed to discard a speculative execution", outcome);
        }
    }

    private static Throwable merge(Throwable primary, Throwable secondary) {
        if (primary == null) {
            return secondary;
        }
        if (primary != secondary) {
            primary.addSuppressed(secondary);
        }
        return primary;
    }
}
