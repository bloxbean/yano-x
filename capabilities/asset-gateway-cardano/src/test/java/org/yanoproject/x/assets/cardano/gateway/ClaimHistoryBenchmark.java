package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatusV1;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.yanoproject.x.assets.cardano.gateway.AssetSettlementExecutorTest.claim;

/** Synthetic committed-query fixture. No network, L1 submission, signing or disk I/O is timed. */
public final class ClaimHistoryBenchmark {
    private static final ClaimLeafV1 TEMPLATE = claim(0, 1, 1);
    private static final Hash32 VAULT = TEMPLATE.vaultId();
    private static final int ACTIVE = 16;
    private final int count;
    private long reads;

    private ClaimHistoryBenchmark(int count) {
        this.count = count;
    }

    private byte[] answer(String path, byte[] request) {
        reads++;
        return switch (path) {
            case SettlementQueries.CLAIM_COUNT -> SettlementQueries.encodeCount(count);
            case SettlementQueries.CLAIM_BY_SEQUENCE -> {
                int n = Math.toIntExact(SettlementQueries.decodeSequence(request));
                yield ByteBuffer.allocate(32).putInt(n).put(31, (byte) (n % 16)).array();
            }
            case SettlementQueries.CLAIM -> {
                int n = ByteBuffer.wrap(request).getInt();
                var id = Hash32.of(request);
                var leaf = new ClaimLeafV1(id, VAULT, TEMPLATE.kind(), TEMPLATE.value(), TEMPLATE.vaultLovelace(),
                        TEMPLATE.recipient(), 1, 1);
                var status = ClaimStatusV1.reserved(id, 1);
                if (n >= ACTIVE) status = status.resolve(ClaimStatus.PAID, VAULT, 2);
                yield SettlementQueries.encodeClaim(Optional.of(leaf.encode()), Optional.of(status.encode()));
            }
            default -> throw new IllegalArgumentException(path);
        };
    }

    private void measure(String phase, Runnable run) {
        reads = 0;
        long start = System.nanoTime();
        run.run();
        long elapsed = System.nanoTime() - start;
        Runtime vm = Runtime.getRuntime();
        System.out.printf(java.util.Locale.ROOT, "%d,%s,%d,%.3f,%d%n", count, phase, reads,
                elapsed / 1e6, (vm.totalMemory() - vm.freeMemory()) / 1048576);
    }

    private void run() {
        var source = new CommittedClaims(this::answer);
        var assembly = new OwnerAssembly(0, new AssetSettlementSettings.SlotClock(0, 0, 1000), Optional.empty());
        var l1 = new NodeL1View(() -> null);
        var roots = new java.util.ArrayList<Hash32>();
        measure("full-settle", () -> {
            var paid = source.paid(VAULT, 0).orElseThrow();
            roots.add(Hash32.of(ShardMirror.of(0, paid).root()));
        });
        measure("full-relay", () -> {
            var all = source.index().orElseThrow();
            if (all.reserved(VAULT).size() != ACTIVE
                    || !ShardMirror.of(0, all.paid(VAULT, 0)).matches(roots.getFirst())) {
                throw new AssertionError("relay parity");
            }
        });
        Runnable settle = () -> {
            var mirror = source.refresh().orElseThrow().mirror(VAULT, Set.of(VAULT), 0, roots.getFirst(),
                    assembly, l1).orElseThrow();
            if (!mirror.matches(roots.getFirst())) throw new AssertionError("settlement parity");
        };
        measure("cold-settle", settle);
        measure("warm-settle", settle);
        measure("warm-relay", () -> {
            var index = source.refresh().orElseThrow();
            if (index.reserved(VAULT).size() != ACTIVE) throw new AssertionError("reservation parity");
            index.mirror(VAULT, Set.of(VAULT), 0, roots.getFirst(), assembly, l1).orElseThrow();
        });
        measure("restart", () -> new CommittedClaims(this::answer).refresh().orElseThrow()
                .mirror(VAULT, Set.of(VAULT), 0, roots.getFirst(), assembly, l1).orElseThrow());
    }

    public static void main(String[] args) {
        System.out.println("claims,phase,reads,ms,usedHeapMiB");
        for (int n : List.of(1_000, 10_000, 100_000, 1_000_000)) new ClaimHistoryBenchmark(n).run();
    }
}
