package org.yanoproject.x.framework.runtime.appchain;

import java.util.ArrayDeque;

/**
 * ADR-069 D2 start barrier {@code fast-commit} (r9): the leader speculates only while the recent proposal-to-commit
 * time of its own rounds exceeds the recent lane-path build time. Below that, a speculative child is ready later than
 * a serial build after the commit would be, so the lane would be the critical path; the leader then builds serially.
 *
 * <p>The lane-path build time is the selection plus the lane's execution once measured; until then, twice the serial
 * build time. Each is the mean of a small moving window ({@value #WINDOW} samples). With no commit or build sample yet
 * the leader builds serially; serial rounds keep feeding both windows, so the decision follows the load both ways.
 * Skipped rounds never refresh the lane window, so after {@value #WINDOW} consecutive serial builds the lane
 * samples are dropped as stale and the estimate falls back to twice the fresh serial mean: a node held serial by a
 * once-slow lane probes it again at most once every {@value #WINDOW} + 1 blocks.
 * Node-local and advisory: not speculating is the serial path, so no publication rule is involved.</p>
 */
class FastCommitGate {
    static final int WINDOW = 8;

    private final ArrayDeque<Long> commits = new ArrayDeque<>();
    private final ArrayDeque<Long> laneBuilds = new ArrayDeque<>();
    private final ArrayDeque<Long> serialBuilds = new ArrayDeque<>();
    /** Serial builds since the last lane build, while lane samples are held. */
    private int serialSinceLane;

    /** One of this leader's own rounds: from its proposal to its commit. */
    synchronized void recordCommit(long nanos) {
        add(commits, nanos);
    }

    /** One speculative build: its selection on the engine thread plus its execution on the lane. */
    synchronized void recordLaneBuild(long nanos) {
        add(laneBuilds, nanos);
        serialSinceLane = 0;
    }

    /** One serial build: selection and execution on the engine thread. */
    synchronized void recordSerialBuild(long nanos) {
        add(serialBuilds, nanos);
        if (!laneBuilds.isEmpty() && ++serialSinceLane >= WINDOW) {
            laneBuilds.clear(); // stale: no lane build refreshed it for a whole window
            serialSinceLane = 0;
        }
    }

    /**
     * True when the recent commit round-trip exceeds the recent (or estimated) lane-path build time. Overridable only
     * by tests that exercise speculation regardless of timing.
     */
    synchronized boolean speculate() {
        if (commits.isEmpty()) {
            return false;
        }
        long laneBuild;
        if (!laneBuilds.isEmpty()) {
            laneBuild = mean(laneBuilds);
        } else if (!serialBuilds.isEmpty()) {
            laneBuild = 2 * mean(serialBuilds);
        } else {
            return false;
        }
        return mean(commits) > laneBuild;
    }

    private static void add(ArrayDeque<Long> window, long nanos) {
        window.addLast(Math.max(0, nanos));
        while (window.size() > WINDOW) {
            window.removeFirst();
        }
    }

    private static long mean(ArrayDeque<Long> window) {
        long sum = 0;
        for (long value : window) {
            sum += value;
        }
        return sum / window.size();
    }
}
