package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.framework.api.appchain.AppBlock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.EngineCluster.await;

/**
 * ADR-073 M0: the fixed proposer F (member A) goes down under continuous load, and the in-process cluster measures
 * blocks per minute with F healthy and with F down. This is the baseline of today's fixed-mode rule: with F down,
 * every height opens at view 0 with F as its leader, so every height pays one round timeout before the member after
 * F proposes at view 1.
 *
 * <p>Members run with {@code T = 5 s}, {@code block.interval-ms = 200} and {@code block.min-interval-ms = 0} under
 * continuous load. The figures are written to {@code build/adr073/outage-baseline.txt} and recorded in
 * {@code qa/adr073/}.</p>
 */
@Tag(FixedLeaderOutageTest.TAG)
@Timeout(1_800)
class FixedLeaderOutageTest {

    /** Run by {@code :framework:core:adr073OutageTest}, not by {@code test}: one run takes minutes. */
    static final String TAG = "adr073-outage";

    /** The base round timeout T of these runs. */
    static final long ROUND_TIMEOUT_MS = 5_000;
    static final long BLOCK_INTERVAL_MS = 200;
    /** Heights measured with F healthy. */
    static final int HEALTHY_HEIGHTS = 200;
    /** Wall clock measured with F down on today's rule (every height pays T). */
    static final long DOWN_WINDOW_MS = 60_000;

    @TempDir
    Path directory;

    private EngineCluster cluster;
    private ScheduledExecutorService loader;

    @AfterEach
    void tearDown() throws Exception {
        if (loader != null) {
            loader.shutdownNow();
        }
        if (cluster != null) {
            cluster.close();
        }
    }

    @Test
    void fourMembersThresholdThree() throws Exception {
        measure(4, 3);
    }

    @Test
    void threeMembersThresholdTwo() throws Exception {
        measure(3, 2);
    }

    private void measure(int size, int threshold) throws Exception {
        cluster = new EngineCluster(directory, size);
        cluster.threshold = threshold;
        cluster.roundTimeoutMs = ROUND_TIMEOUT_MS;
        cluster.blockIntervalMs = BLOCK_INTERVAL_MS;
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.start();
        startLoad();
        cluster.startTicking(50);

        long warm = 20;
        await("warm-up", 120_000, () -> cluster.engines[B].tipHeight() >= warm);
        await("healthy run", 300_000, () -> cluster.engines[B].tipHeight() >= warm + HEALTHY_HEIGHTS);
        double healthy = cluster.blocksPerMinute(B, warm, warm + HEALTHY_HEIGHTS);

        long h0 = cluster.engines[B].tipHeight() + 1;
        cluster.takeDown(A);
        Thread.sleep(DOWN_WINDOW_MS);
        long last = cluster.engines[B].tipHeight();
        assertThat(last).as("the chain advances with F down").isGreaterThan(h0 + 2);
        double down = cluster.blocksPerMinute(B, h0, last);

        // Today's rule: every height after the failure is proposed by the member after F, at view 1.
        for (long height = h0 + 1; height <= last; height++) {
            AppBlock block = cluster.ledgers.get(B).block(height).orElseThrow();
            assertThat(block.view()).as("view of height %d", height).isEqualTo(1);
            assertThat(block.proposer()).as("proposer of height %d", height)
                    .isEqualTo(cluster.signers.get(B).publicKey());
        }
        record(size, threshold, healthy, down, h0, last);
    }

    private void startLoad() {
        AtomicInteger next = new AtomicInteger(1);
        loader = Executors.newSingleThreadScheduledExecutor();
        loader.scheduleAtFixedRate(() -> {
            int lowest = Arrays.stream(cluster.upMembers()).map(member -> cluster.pools[member].size()).min()
                    .orElse(0);
            if (lowest < 200) {
                cluster.fill(next.getAndAdd(200), 200);
            }
        }, 0, 20, TimeUnit.MILLISECONDS);
    }

    private static void record(int size, int threshold, double healthy, double down, long h0, long last)
            throws IOException {
        String line = String.format(Locale.ROOT, "base-rule n=%d threshold=%d T=%dms interval=%dms "
                        + "healthy=%.1f blocks/min down=%.1f blocks/min (heights %d..%d with F down)%n",
                size, threshold, ROUND_TIMEOUT_MS, BLOCK_INTERVAL_MS, healthy, down, h0, last);
        System.out.print("ADR-073 " + line);
        Path out = Path.of("build", "adr073", "outage-baseline.txt");
        Files.createDirectories(out.getParent());
        Files.writeString(out, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
