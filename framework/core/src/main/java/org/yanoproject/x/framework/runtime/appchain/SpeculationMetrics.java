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
 *
 * <p>M3 adds:</p>
 * <ul>
 *   <li>{@code announced}: early sends, a speculative block announced before its parent committed (D6a), and
 *       {@code announceRefused{reason}}, a built block that a pre-announcement check kept back (it is then published
 *       at the parent's commit, as in M2);</li>
 *   <li>{@code held.hit} and {@code held.miss}: an early proposal held under #155 that opened this node's round when
 *       its parent committed, or that did not (evicted, dropped at the release, rejected or never opened);</li>
 *   <li>{@code preExecution}: a member's pre-execution of an early block (D6c): {@code attempts}, {@code built},
 *       {@code barrier{reason}}, and at the proposal's execution {@code hit} (the cached result was used),
 *       {@code miss} (an entry existed but its key or bytes differ, or its execution failed), {@code none} (no
 *       entry) and {@code mismatch} (the cached root differs from the header's; executed serially, I4);</li>
 *   <li>{@code votes.buffered} and {@code votes.replayed} (D6b);</li>
 *   <li>{@code rootMismatches} and {@code serialVerifierAlerts}: proposals, re-proposals and catch-up blocks whose
 *       state root differs from this node's execution, and the alerts a {@code leader} member (the serial verifier
 *       of M3's first release, Q6) raised for them.</li>
 * </ul>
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
    private long announced;
    private long lastAnnouncedHeight = -1;
    private final TreeMap<String, Long> announceRefused = new TreeMap<>();
    private long heldHits;
    private long heldMisses;
    private long preExecutionAttempts;
    private long preExecutionBuilt;
    private long preExecutionNanos;
    private final TreeMap<String, Long> preExecutionBarriers = new TreeMap<>();
    private long cacheHits;
    private long cacheMisses;
    private long cacheNone;
    private long cacheMismatches;
    private long votesBuffered;
    private long votesReplayed;
    private long rootMismatches;
    private long serialVerifierAlerts;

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

    synchronized void announced(long height) {
        announced++;
        lastAnnouncedHeight = height;
    }

    synchronized void announceRefused(String reason) {
        announceRefused.merge(reason, 1L, Long::sum);
    }

    synchronized void heldHit() {
        heldHits++;
    }

    synchronized void heldMiss(long count) {
        heldMisses += Math.max(0, count);
    }

    synchronized void preExecutionAttempt() {
        preExecutionAttempts++;
    }

    synchronized void preExecutionBuilt(long executionNanos) {
        preExecutionBuilt++;
        preExecutionNanos += Math.max(0, executionNanos);
    }

    synchronized void preExecutionBarrier(String reason) {
        preExecutionBarriers.merge(reason, 1L, Long::sum);
    }

    synchronized void cacheHit() {
        cacheHits++;
    }

    synchronized void cacheMiss() {
        cacheMisses++;
    }

    synchronized void cacheNone() {
        cacheNone++;
    }

    synchronized void cacheMismatch() {
        cacheMismatches++;
    }

    synchronized void votesBuffered() {
        votesBuffered++;
    }

    synchronized void votesReplayed(long count) {
        votesReplayed += Math.max(0, count);
    }

    synchronized void rootMismatch(boolean alert) {
        rootMismatches++;
        if (alert) {
            serialVerifierAlerts++;
        }
    }

    synchronized long announcedCount() {
        return announced;
    }

    synchronized long announceRefusedCount(String reason) {
        return announceRefused.getOrDefault(reason, 0L);
    }

    synchronized long heldHits() {
        return heldHits;
    }

    synchronized long heldMisses() {
        return heldMisses;
    }

    synchronized long preExecutionBuiltCount() {
        return preExecutionBuilt;
    }

    synchronized long preExecutionBarrierCount(String reason) {
        return preExecutionBarriers.getOrDefault(reason, 0L);
    }

    synchronized long cacheHits() {
        return cacheHits;
    }

    synchronized long cacheMisses() {
        return cacheMisses;
    }

    synchronized long cacheMismatches() {
        return cacheMismatches;
    }

    synchronized long votesBufferedCount() {
        return votesBuffered;
    }

    synchronized long votesReplayedCount() {
        return votesReplayed;
    }

    synchronized long rootMismatchCount() {
        return rootMismatches;
    }

    synchronized long serialVerifierAlertCount() {
        return serialVerifierAlerts;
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
        status.put("announced", announced);
        status.put("lastAnnouncedHeight", lastAnnouncedHeight);
        status.put("announceRefused", Map.copyOf(announceRefused));
        Map<String, Object> held = new LinkedHashMap<>();
        held.put("hit", heldHits);
        held.put("miss", heldMisses);
        status.put("held", held);
        Map<String, Object> preExecution = new LinkedHashMap<>();
        preExecution.put("attempts", preExecutionAttempts);
        preExecution.put("built", preExecutionBuilt);
        preExecution.put("execMs", TimeUnit.NANOSECONDS.toMillis(preExecutionNanos));
        preExecution.put("barrier", Map.copyOf(preExecutionBarriers));
        preExecution.put("hit", cacheHits);
        preExecution.put("miss", cacheMisses);
        preExecution.put("none", cacheNone);
        preExecution.put("mismatch", cacheMismatches);
        status.put("preExecution", preExecution);
        Map<String, Object> votes = new LinkedHashMap<>();
        votes.put("buffered", votesBuffered);
        votes.put("replayed", votesReplayed);
        status.put("votes", votes);
        status.put("rootMismatches", rootMismatches);
        status.put("serialVerifierAlerts", serialVerifierAlerts);
        return status;
    }
}
