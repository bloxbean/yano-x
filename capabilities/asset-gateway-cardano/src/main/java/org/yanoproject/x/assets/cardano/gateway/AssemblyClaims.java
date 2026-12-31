package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer;
import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.SettlementBatchV1;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Derived from the finalized, append-only reservation log. A new executor starts empty. Refresh reads only
 * outstanding reservations and new entries. No partial refresh escapes the assembly lock. L1 can roll back
 * independently, so every use of a trie still requires an exact live datum match.
 */
final class AssemblyClaims {
    private record Bucket(Hash32 vault, int shard) {}
    private final Map<Hash32, SettlementQueries.ClaimView> outstanding = new LinkedHashMap<>();
    private final Map<Bucket, List<Hash32>> paid = new HashMap<>();
    private final Map<Bucket, Mirror> mirrors = new HashMap<>();
    private long next;
    private Hash32 last;

    boolean update(CommittedClaims source) {
        var count = source.payload(SettlementQueries.CLAIM_COUNT, new byte[0]).map(SettlementQueries::decodeCount);
        if (count.isEmpty()) return false;
        if (next > count.get() || (last != null && !last.equals(at(source, next - 1)))) {
            outstanding.clear();
            paid.clear();
            mirrors.clear();
            last = null;
            next = 0;
        }
        for (Hash32 id : List.copyOf(outstanding.keySet())) {
            if (!observe(source, id)) return false;
        }
        while (next < count.get()) {
            Hash32 id = at(source, next);
            if (id == null || !observe(source, id)) return false;
            last = id;
            next++;
        }
        return true;
    }

    private static Hash32 at(CommittedClaims source, long sequence) {
        return source.payload(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(sequence))
                .filter(bytes -> bytes.length == Hash32.BYTES).map(Hash32::of).orElse(null);
    }

    private boolean observe(CommittedClaims source, Hash32 id) {
        var found = source.claim(id);
        if (found.isEmpty()) return false;
        var view = found.get();
        if (view.status().status() == ClaimStatus.RESERVED) {
            outstanding.put(id, view);
        } else {
            outstanding.remove(id);
            var bucket = new Bucket(view.leaf().vaultId(), SettlementBatchV1.shardOf(id));
            paid.computeIfAbsent(bucket, ignored -> new ArrayList<>()).add(id);
        }
        return true;
    }

    List<ExitRelayer.Candidate> reserved(Hash32 vault) {
        return outstanding.values().stream().filter(view -> view.leaf().vaultId().equals(vault))
                .map(view -> new ExitRelayer.Candidate(view.leaf(), ClaimStatus.RESERVED)).toList();
    }

    Optional<ShardMirror> mirror(Hash32 setId, Set<Hash32> vaults, int shard, Hash32 root,
                                 OwnerAssembly assembly, NodeL1View l1) {
        Bucket key = new Bucket(setId, shard);
        Mirror state = mirrors.computeIfAbsent(key, ignored -> new Mirror(shard));
        try {
            // A listed lane joins the shared set with its own cursor. Never retain a removed lane's inserts.
            if (!vaults.containsAll(state.positions.keySet())) {
                state = new Mirror(shard);
                mirrors.put(key, state);
            }
            for (Hash32 id : state.optimistic) state.trie.discard(id);
            state.optimistic.clear();
            for (Hash32 vault : vaults) {
                List<Hash32> entries = paid.getOrDefault(new Bucket(vault, shard), List.of());
                for (int i = state.positions.getOrDefault(vault, 0); i < entries.size(); i++) {
                    state.trie.insert(entries.get(i));
                }
                state.positions.put(vault, entries.size());
            }
            var pending = assembly.inserts(setId, shard, state.trie::contains, l1);
            if (state.trie.matches(root)) return Optional.of(state.trie);
            for (Hash32 id : pending) {
                if (!state.trie.contains(id)) {
                    state.trie.insert(id);
                    state.optimistic.add(id);
                }
            }
            return state.trie.matches(root) ? Optional.of(state.trie) : Optional.empty();
        } catch (RuntimeException failure) {
            mirrors.remove(key);
            throw failure;
        }
    }

    private static final class Mirror {
        final ShardMirror trie;
        final Map<Hash32, Integer> positions = new HashMap<>();
        final List<Hash32> optimistic = new ArrayList<>();

        Mirror(int shard) {
            trie = new ShardMirror(shard);
        }
    }
}
