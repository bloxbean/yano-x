package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-067 D13 (P1): an executor attempt's counters and log events are held until the runtime keeps the attempt; a
 * discarded attempt (one a serial attempt replaces) publishes nothing, and its WARN events are never logged.
 */
class LedgerDiagnosticsAttemptTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Long> counters(LedgerDiagnostics diagnostics) {
        return (Map<String, Long>) diagnostics.snapshot().get("counters");
    }

    @Test
    void aKeptAttemptPublishesItsCountsAndEventsOnceAndADiscardedOneNothing() {
        LedgerDiagnostics diagnostics = new LedgerDiagnostics();
        List<String> logged = new ArrayList<>();
        List<Runnable> kept = new ArrayList<>();

        // Attempt 1 at height 5 aborts: a serial attempt of the same height replaces it.
        diagnostics.beginAttempt(5, 1, kept::add);
        diagnostics.count("intents.accepted.TRANSFER");
        diagnostics.event(() -> logged.add("aborted attempt's WARN"));
        assertThat(counters(diagnostics)).isEmpty();
        assertThat(logged).isEmpty();
        diagnostics.begin(5);
        diagnostics.count("intents.accepted.TRANSFER");
        diagnostics.event(() -> logged.add("serial WARN"));
        diagnostics.end(Map.of(), "ACTIVE");
        kept.getFirst().run(); // a late signal for the replaced attempt publishes nothing
        assertThat(counters(diagnostics)).containsEntry("intents.accepted.TRANSFER", 1L);
        assertThat(logged).containsExactly("serial WARN");

        // Attempt 2 at height 6, its effect-result callback and apply, kept by the runtime.
        kept.clear();
        diagnostics.beginAttempt(6, 2, kept::add);
        diagnostics.count("batches.closed");
        diagnostics.beginAttempt(6, 2, kept::add);
        diagnostics.count("intents.accepted.TRANSFER");
        diagnostics.event(() -> logged.add("kept attempt's WARN"));
        diagnostics.end(Map.of(), "ACTIVE");
        assertThat(kept).hasSize(1);
        assertThat(counters(diagnostics)).containsEntry("intents.accepted.TRANSFER", 1L);
        kept.getFirst().run();
        assertThat(counters(diagnostics)).containsEntry("intents.accepted.TRANSFER", 2L)
                .containsEntry("batches.closed", 1L);
        assertThat(logged).containsExactly("serial WARN", "kept attempt's WARN");
        assertThat(diagnostics.snapshot()).containsEntry("height", 6L);
    }
}
