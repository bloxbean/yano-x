package org.yanoproject.x.assetpayments.ledger;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Node-local diagnostics of the {@code asset-payments} ledger (ADR-059 D15a), exposed through
 * {@code operationalStatus()} and never read by any transition. Every count is of what this node executed: a block
 * height that runs again (a round that did not finalize, then the finalized one) replaces its counts instead of adding
 * to them, and a restart starts from zero. A speculative execution of the next height (ADR-069) that is discarded
 * leaves nothing: whatever runs next runs at that height or below it, and replaces it.
 *
 * <p>Counters are keyed {@code <area>.<what>[.<reason>]}, for example {@code deposits.uncredited.DEPOSITS_PAUSED},
 * {@code payouts.mismatch.RECIPIENT} or {@code dropped.deposit}; reasons are the contracts' enum names, so the key set
 * is bounded. {@code paidLatencyMs} is the reservation-to-{@code PAID} time of each confirmed claim, from the claim
 * leaf's {@code reservedAtMs} to the confirming block's timestamp (both block times). The per-vault backlog and the
 * domain status are read from state after each executed block.
 */
final class LedgerDiagnostics {
    /** Counts of heights that can no longer execute again. */
    private final TreeMap<String, Long> totals = new TreeMap<>();
    private final long[] latencyTotals = new long[3];
    /**
     * The latest execution of each height that may still execute again, by height (ADR-069 D9): the open height and
     * the one speculated beyond it. A height that executes again replaces its entry and discards every later one,
     * which was speculative, so a discarded execution leaves nothing behind.
     */
    private final TreeMap<Long, Execution> pending = new TreeMap<>();
    private Map<String, Object> foldedVaults = Map.of();
    private String foldedDomainStatus = "UNKNOWN";
    private long currentHeight = -1;

    /** One execution of one height: its counts, latencies and, once it ended, its backlog and domain status. */
    private static final class Execution {
        final TreeMap<String, Long> counts = new TreeMap<>();
        final long[] latency = new long[3];
        boolean sealed;
        Map<String, Object> vaults = Map.of();
        String domainStatus = "UNKNOWN";
    }

    /**
     * Starts the counts of one block height, or continues them within the same execution (an effect result runs
     * before {@code apply}). A height that already ended runs anew and replaces its own counts; every higher height
     * counted so far was a speculative execution that no longer stands and is dropped. Heights two or more below are
     * final for this node and fold into the totals.
     */
    synchronized void begin(long height) {
        Execution current = pending.get(height);
        if (height == currentHeight && current != null && !current.sealed) {
            return;
        }
        pending.tailMap(height, true).clear();
        var finished = pending.headMap(height - 1, false);
        finished.values().forEach(this::fold);
        finished.clear();
        pending.put(height, new Execution());
        currentHeight = height;
    }

    /** The block finished; its backlog and domain status as of its end. */
    synchronized void end(Map<String, Object> vaultBacklog, String domain) {
        Execution current = currentExecution();
        current.sealed = true;
        current.vaults = Map.copyOf(vaultBacklog);
        current.domainStatus = domain;
    }

    synchronized void count(String key) {
        currentExecution().counts.merge(key, 1L, Long::sum);
    }

    synchronized void paidAfter(long latencyMs) {
        long latency = Math.max(0, latencyMs);
        long[] pendingLatency = currentExecution().latency;
        pendingLatency[0]++;
        pendingLatency[1] = saturatedAdd(pendingLatency[1], latency);
        pendingLatency[2] = Math.max(pendingLatency[2], latency);
    }

    synchronized Map<String, Object> snapshot() {
        TreeMap<String, Long> counters = new TreeMap<>(totals);
        long[] latency = latencyTotals.clone();
        Map<String, Object> vaults = foldedVaults;
        String domainStatus = foldedDomainStatus;
        for (Execution execution : pending.values()) {
            execution.counts.forEach((key, value) -> counters.merge(key, value, LedgerDiagnostics::saturatedAdd));
            latency[0] += execution.latency[0];
            latency[1] = saturatedAdd(latency[1], execution.latency[1]);
            latency[2] = Math.max(latency[2], execution.latency[2]);
            if (execution.sealed) {
                vaults = execution.vaults;
                domainStatus = execution.domainStatus;
            }
        }
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("scope", "node-local; counts of executed blocks since start, a re-executed height replaces its own");
        status.put("height", currentHeight);
        status.put("counters", Map.copyOf(counters));
        status.put("paidLatencyMs", Map.of("count", latency[0], "sum", latency[1], "max", latency[2]));
        status.put("domainStatus", domainStatus);
        status.put("vaults", vaults);
        return status;
    }

    /** Counts outside any begun height (none in practice) go to a scratch execution, never to another height. */
    private Execution currentExecution() {
        Execution current = pending.get(currentHeight);
        if (current == null) {
            current = new Execution();
            pending.put(currentHeight, current);
        }
        return current;
    }

    /** {@code reserved} and {@code reservedLovelace} as strings, so u128 values survive JSON. */
    static Map<String, Object> backlog(String ticker, BigInteger reserved, BigInteger reservedLovelace,
                                       BigInteger available, long queuedClaims) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("ticker", ticker);
        entry.put("reserved", reserved.toString());
        entry.put("reservedLovelace", reservedLovelace.toString());
        entry.put("available", available.toString());
        entry.put("queuedClaims", queuedClaims);
        return entry;
    }

    private void fold(Execution execution) {
        execution.counts.forEach((key, value) -> totals.merge(key, value, LedgerDiagnostics::saturatedAdd));
        latencyTotals[0] += execution.latency[0];
        latencyTotals[1] = saturatedAdd(latencyTotals[1], execution.latency[1]);
        latencyTotals[2] = Math.max(latencyTotals[2], execution.latency[2]);
        if (execution.sealed) {
            foldedVaults = execution.vaults;
            foldedDomainStatus = execution.domainStatus;
        }
    }

    private static long saturatedAdd(long a, long b) {
        long sum = a + b;
        return ((a ^ sum) & (b ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }
}
