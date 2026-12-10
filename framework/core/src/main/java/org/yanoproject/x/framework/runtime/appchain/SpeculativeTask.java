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
 * the parent's stamp, then cancel the work or wait for it to finish, then close its result. A result produced after
 * the discard began is closed by the lane itself. Every path closes the result exactly once (I12); the work closes
 * whatever it opened when it fails, as the engine's apply path does.
 *
 * @param <T> what the work produces, closed on discard
 */
final class SpeculativeTask<T extends AutoCloseable> {

    private final Callable<T> work;
    private final CountDownLatch finished = new CountDownLatch(1);
    private T result;
    private Throwable failure;
    private boolean started;
    private boolean discarded;
    private boolean taken;

    private SpeculativeTask(Callable<T> work) {
        this.work = Objects.requireNonNull(work, "work");
    }

    /**
     * Submits {@code work} to {@code lane}. A lane that refuses the task (it is stopping) leaves a task that never
     * runs and is already finished.
     */
    static <T extends AutoCloseable> SpeculativeTask<T> start(Executor lane, Callable<T> work) {
        SpeculativeTask<T> task = new SpeculativeTask<>(work);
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
        try {
            produced = work.call();
        } catch (Throwable thrown) {
            synchronized (this) {
                failure = thrown;
            }
        }
        T orphan = null;
        synchronized (this) {
            if (discarded) {
                orphan = produced; // discarded while it ran: the lane closes what it made
            } else {
                result = produced;
            }
        }
        try {
            closeQuietly(orphan);
        } finally {
            finished.countDown();
        }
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
        synchronized (this) {
            discarded = true; // a run that has not started never starts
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
        boolean running;
        synchronized (this) {
            running = started;
        }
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

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Throwable ignored) {
            // Discarded while running: nobody is left to report this to, and the lane must keep serving.
            if (ignored instanceof VirtualMachineError fatal) {
                throw fatal;
            }
        }
    }
}
