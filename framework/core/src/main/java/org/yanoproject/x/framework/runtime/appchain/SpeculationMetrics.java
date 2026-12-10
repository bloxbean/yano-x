package org.yanoproject.x.framework.runtime.appchain;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * ADR-069 D11: node-local counters of leader speculation, read by engine status and metrics from any thread. Every
 * reason is a fixed label ({@link PipelineBarrier.Reason#label()}, {@link AppChainEngine} discard and recheck
 * reasons), so the key set stays bounded.
 *
 * <ul>
 *   <li>{@code attempts}: the engine judged whether to build the next block speculatively;</li>
 *   <li>{@code barrier{reason}}: an attempt that built nothing, and why (D4, D3a {@code lock}, or a D2
 *       precondition);</li>
 *   <li>{@code built}: a speculative execution finished on the lane;</li>
 *   <li>{@code hits}: a speculative block was published ({@code leader}) or its serial execution matched it
 *       ({@code shadow});</li>
 *   <li>{@code published}: a speculative selection went out as a proposal (in {@code shadow}, with its serial
 *       result);</li>
 *   <li>{@code discarded{reason}}: a speculation that was built or building and was not published (D7, D6d);</li>
 *   <li>{@code divergence}: a speculative result whose serial execution gave another result (D9, {@code shadow});
 *       </li>
 *   <li>{@code laneExecMs} and {@code laneWaitMs}: time the lane spent executing, and time the engine thread waited
 *       for it (D8).</li>
 * </ul>
 *
 * <p>The member side of D11 is here too: the validation and the execution time of each proposal this node voted on,
 * recorded separately, so the prepare phase can be split into the part M3 may move before the parent's commit
 * (execution) and the part it cannot (validation).</p>
 */
final class SpeculationMetrics {
    private long attempts;
    private long built;
    private long hits;
    private long published;
    private long divergence;
    private long laneExecNanos;
    private long laneWaitNanos;
    private final TreeMap<String, Long> barriers = new TreeMap<>();
    private final TreeMap<String, Long> discarded = new TreeMap<>();
    private long proposalsJudged;
    private long proposalValidationNanos;
    private long proposalExecutionNanos;
    private String tripped;
    private long lastPublishedHeight = -1;

    synchronized void attempt() {
        attempts++;
    }

    synchronized void barrier(String reason) {
        barriers.merge(reason, 1L, Long::sum);
    }

    synchronized void built(long executionNanos) {
        built++;
        laneExecNanos += Math.max(0, executionNanos);
    }

    synchronized void laneFailed(long executionNanos) {
        laneExecNanos += Math.max(0, executionNanos);
    }

    synchronized void laneWait(long waitNanos) {
        laneWaitNanos += Math.max(0, waitNanos);
    }

    synchronized void hit() {
        hits++;
    }

    synchronized void published(long height) {
        published++;
        lastPublishedHeight = height;
    }

    synchronized void discarded(String reason) {
        discarded.merge(reason, 1L, Long::sum);
    }

    synchronized void divergence() {
        divergence++;
    }

    synchronized void tripped(String reason) {
        if (tripped == null) {
            tripped = reason;
        }
    }

    synchronized void proposalJudged(long validationNanos, long executionNanos) {
        proposalsJudged++;
        proposalValidationNanos += Math.max(0, validationNanos);
        proposalExecutionNanos += Math.max(0, executionNanos);
    }

    synchronized long discardedCount(String reason) {
        return discarded.getOrDefault(reason, 0L);
    }

    synchronized long barrierCount(String reason) {
        return barriers.getOrDefault(reason, 0L);
    }

    synchronized long hits() {
        return hits;
    }

    synchronized long publishedCount() {
        return published;
    }

    synchronized long divergenceCount() {
        return divergence;
    }

    synchronized long builtCount() {
        return built;
    }

    /** The counters as status values; {@code mode} is the configured value, {@code tripped} why it stopped. */
    synchronized Map<String, Object> snapshot(String mode) {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("mode", mode);
        status.put("active", !"off".equals(mode) && tripped == null);
        status.put("tripped", tripped == null ? "" : tripped);
        status.put("attempts", attempts);
        status.put("built", built);
        status.put("hits", hits);
        status.put("published", published);
        status.put("lastPublishedHeight", lastPublishedHeight);
        status.put("divergence", divergence);
        status.put("barrier", Map.copyOf(barriers));
        status.put("discarded", Map.copyOf(discarded));
        status.put("laneExecMs", TimeUnit.NANOSECONDS.toMillis(laneExecNanos));
        status.put("laneWaitMs", TimeUnit.NANOSECONDS.toMillis(laneWaitNanos));
        Map<String, Object> member = new LinkedHashMap<>();
        member.put("proposalsJudged", proposalsJudged);
        member.put("validationMs", TimeUnit.NANOSECONDS.toMillis(proposalValidationNanos));
        member.put("executionMs", TimeUnit.NANOSECONDS.toMillis(proposalExecutionNanos));
        status.put("member", member);
        return status;
    }
}
