package org.yanoproject.x.framework.api.appchain.replay;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.Admission;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.ExpiryDomain;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.SweepReport;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.api.appchain.replay.ReplayWindowTest.ascii;
import static org.yanoproject.x.framework.api.appchain.replay.ReplayWindowTest.id;

/**
 * ADR-071 T24: sustained fan-out after expiry. Messages that each insert many window ids (up to the 32-authorization
 * case, counted through the same block work as derived commands) run for several expiry spans; the live marker count
 * stays bounded by the ids of one span plus one block's budget, and no expired marker outlives its block's sweep.
 */
class ReplayWindowFanOutTest {
    private static final long BLOCK_MS = 1_000;
    private static final long SPAN_MS = 60_000;
    private static final int MESSAGES_PER_BLOCK = 20;
    private static final int MAX_IDS_PER_MESSAGE = 32;
    private static final int BLOCKS = 300;

    private final ReplayWindow window = ReplayWindow.of(ascii("ns/"), "auth", ExpiryDomain.TIME_MS);

    @Test
    void liveMarkersStayBoundedAtThirtyTwoIdsPerMessage() {
        run(new Random(1), true);
    }

    @Test
    void liveMarkersStayBoundedUnderVaryingFanOut() {
        for (int seed = 2; seed <= 6; seed++) {
            run(new Random(seed), false);
        }
    }

    private void run(Random random, boolean fullFanOut) {
        MemoryStore state = new MemoryStore();
        byte[] markerPrefix = ascii("ns/rw/auth/m/");
        Deque<long[]> recent = new ArrayDeque<>();  // [now, ids inserted] of the blocks in the last span
        int next = 0;
        long maxLive = 0;
        long maxLiveFirstHalf = 0;
        for (int height = 1; height <= BLOCKS; height++) {
            long now = height * BLOCK_MS;
            long expiry = now + SPAN_MS;
            ReplayWindow.BlockWork block = window.open(state, now);
            for (int m = 0; m < MESSAGES_PER_BLOCK; m++) {
                int fanOut = fullFanOut ? MAX_IDS_PER_MESSAGE : 1 + random.nextInt(MAX_IDS_PER_MESSAGE);
                for (int a = 0; a < fanOut; a++) {
                    assertThat(block.insert(id(next++), expiry)).isEqualTo(Admission.ADMITTED);
                }
            }
            SweepReport report = block.close();
            assertThat(report.budget()).isEqualTo(Math.max(ReplayWindow.MIN_SWEEP_BUDGET, 2 * report.inserted()));

            recent.addLast(new long[] {now, report.inserted()});
            while (recent.peekFirst()[0] + SPAN_MS < now) {
                recent.removeFirst();
            }
            long idsOfOneSpan = recent.stream().mapToLong(entry -> entry[1]).sum();
            long live = state.countWithPrefix(markerPrefix);
            assertThat(live).as("height %d", height).isLessThanOrEqualTo(idsOfOneSpan + report.budget());
            // Every block's budget is at least twice what expires in it, so nothing expired stays behind.
            assertThat(live).as("height %d", height).isEqualTo(idsOfOneSpan);

            maxLive = Math.max(maxLive, live);
            if (height <= BLOCKS / 2) {
                maxLiveFirstHalf = Math.max(maxLiveFirstHalf, live);
            }
        }
        if (fullFanOut) {
            // A plateau: one span of ids (61 blocks of 640), reached in the first span and never exceeded.
            assertThat(maxLive).isEqualTo(maxLiveFirstHalf).isEqualTo(61L * MESSAGES_PER_BLOCK * MAX_IDS_PER_MESSAGE);
        }
        long buckets = state.countWithPrefix(ascii("ns/rw/auth/b/"));
        assertThat(buckets).isEqualTo(recent.size());
    }
}
