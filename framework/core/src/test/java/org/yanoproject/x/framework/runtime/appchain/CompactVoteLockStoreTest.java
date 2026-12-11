package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * ADR-070 D10 and §9: a compact vote lock writes the lock, the envelope and the full bytes in one batch; the cutover
 * report carries the full bytes, and {@code downgrade-check} refuses while one is outstanding above the tip.
 */
class CompactVoteLockStoreTest {

    @TempDir
    Path directory;

    @Test
    void aCompactVoteLockIsReportedAndBlocksADowngradeUntilItIsGone() throws Exception {
        Path store = directory.resolve("store");
        byte[] hash = new byte[32];
        Arrays.fill(hash, (byte) 7);
        byte[] envelope = {1, 2, 3};
        byte[] value = {4, 5, 6};
        try (AppLedgerStore ledger = new AppLedgerStore(store.toString(), mock(Logger.class),
                TestStateCommitments.MPF)) {
            ledger.putVoteLockWithValue(1, 2, hash, envelope, value);
            assertThat(ledger.prepareVoteLock(1)).hasValueSatisfying(lock -> {
                assertThat(lock.view()).isEqualTo(2);
                assertThat(lock.blockHash()).isEqualTo(hash);
            });
            assertThat(ledger.voteLockEnvelope(1)).contains(envelope);
            assertThat(ledger.metaBytes(AppLedgerStore.lockedValueKey(1))).isEqualTo(value);
            // A leader's batch carries no envelope: it is written after the broadcast.
            ledger.putVoteLockWithValue(2, 0, hash, null, value);
            assertThat(ledger.voteLockEnvelope(2)).isEmpty();
        }

        JsonNode report = AppChainCutover.report(store, "compact-store", "ab".repeat(32), BuildIdentity.current());
        assertThat(report.path("lockedValues")).hasSize(2);
        assertThat(report.path("lockedValues").get(0).path("block").asText())
                .isEqualTo(HexUtil.encodeHexString(value));
        assertThat(AppChainCutover.outstandingCompactVoteLocks(store)).containsExactly(1L, 2L);
        assertThat(downgradeCheck(store)).isEqualTo(2);

        try (AppLedgerStore ledger = new AppLedgerStore(store.toString(), mock(Logger.class),
                TestStateCommitments.MPF)) {
            ledger.metaDelete(AppLedgerStore.lockedValueKey(1));
            ledger.metaDelete(AppLedgerStore.lockedValueKey(2));
        }
        assertThat(downgradeCheck(store)).isZero();
        assertThat(downgradeCheck(directory.resolve("never-created"))).isZero();
    }

    private static int downgradeCheck(Path store) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        return AppChainCutover.run(new String[]{"downgrade-check", "--store", store.toString()},
                new PrintWriter(out, true), new PrintWriter(err, true));
    }
}
