package org.yanoproject.x.assets.cardano.gateway;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assets.cardano.gateway.AssetSettlementExecutorTest.claim;

class AssemblyClaimsTest {
    @Test
    void refreshReadsOnlyOutstandingAndNewClaimsAndRebuildsOnRewind() {
        var ledger = new AssetSettlementExecutorTest.Ledger();
        var first = claim(3, 1, 1);
        var second = claim(3, 2, 2);
        var vault = first.vaultId();
        ledger.reserve(first);
        ledger.resolve(first.claimId(), ClaimStatus.PAID);
        var reads = new AtomicInteger();
        var source = new CommittedClaims((path, args) -> {
            if (path.equals(SettlementQueries.CLAIM)) reads.incrementAndGet();
            return ledger.answer(path, args);
        });
        var assembly = new OwnerAssembly(0, new AssetSettlementSettings.SlotClock(0, 0, 1000), Optional.empty());
        var l1 = new NodeL1View(() -> null);
        var old = Hash32.of(ShardMirror.of(3, List.of(first.claimId())).root());
        var index = source.refresh().orElseThrow();
        assertThat(index.mirror(vault, Set.of(vault), 3, old, assembly, l1)).isPresent();
        ledger.reserve(second);
        assertThat(source.refresh().orElseThrow().reserved(vault)).hasSize(1);
        assertThat(reads.get()).isEqualTo(2);
        ledger.resolve(second.claimId(), ClaimStatus.PAID_MISMATCH);
        index = source.refresh().orElseThrow();
        assertThat(index.reserved(vault)).isEmpty();
        assertThat(reads.get()).isEqualTo(3);
        var latest = Hash32.of(ShardMirror.of(3, List.of(first.claimId(), second.claimId())).root());
        assertThat(index.mirror(vault, Set.of(vault), 3, old, assembly, l1)).isEmpty();
        assertThat(index.mirror(vault, Set.of(vault), 3, latest, assembly, l1)).isPresent();
        ledger.leaves.remove(second.claimId());
        assertThat(source.refresh().orElseThrow().mirror(vault, Set.of(vault), 3, old, assembly, l1)).isPresent();
        ledger.leaves.clear();
        ledger.reserve(second);
        assertThat(source.refresh().orElseThrow().reserved(vault)).hasSize(1);
        ledger.status.clear();
        assertThat(source.refresh()).isEmpty();
        ledger.reserve(second);
        ledger.reserve(first);
        ledger.resolve(first.claimId(), ClaimStatus.PAID);
        for (var rebuilt : List.of(source, new CommittedClaims(ledger::answer))) {
            assertThat(rebuilt.refresh().orElseThrow().mirror(vault, Set.of(vault), 3, old, assembly, l1)).isPresent();
        }
    }
}
