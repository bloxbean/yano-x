package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ADR-069 D6b: prepare votes for a block this node holds but has not opened a round for yet. In M3 a member that
 * commits N votes for the early N+1 at once; a node whose own commit of N, or whose own publication of N+1, comes a
 * moment later would drop those votes, and the round would wait for re-sends.
 *
 * <ul>
 *   <li><b>Targets.</b> Only a vote for a block this node holds is buffered: the leader's announced block, or a
 *       member's #155-held early proposal. A target is the block's height, hash and parent hash.</li>
 *   <li><b>One vote per member per height.</b> The first vote a member sends for a height is kept; a second one,
 *       for the same or another target, replaces nothing.</li>
 *   <li><b>Replay.</b> When this node opens the round for a height, the votes for that round's block are handed back
 *       (the caller runs them through the unchanged vote checks, at the round view), and everything at that height
 *       and below is cleared.</li>
 *   <li><b>Commit.</b> Committing N keeps only the targets and votes at N+1 whose parent is the committed N; every
 *       other entry is cleared.</li>
 * </ul>
 *
 * <p>Votes are kept as received: nothing is verified here, and the buffer adds nothing a vote does not carry. Engine
 * thread only. Its size is bounded by the targets (at most the #155 hold plus one announced block) times the
 * members.</p>
 */
final class NextHeightPrepareBuffer {

    private record Key(long height, ByteBuffer blockHash) {
        static Key of(long height, byte[] blockHash) {
            return new Key(height, ByteBuffer.wrap(blockHash.clone()));
        }
    }

    /** Held blocks: key → their parent hash. */
    private final Map<Key, byte[]> targets = new LinkedHashMap<>();
    /** Buffered votes per held block, by voter (lower-case hex), in arrival order. */
    private final Map<Key, Map<String, AppMessage>> votes = new LinkedHashMap<>();

    /** This node holds the block {@code blockHash} at {@code height}, a child of {@code prevHash}. */
    void hold(long height, byte[] blockHash, byte[] prevHash) {
        targets.put(Key.of(height, blockHash), prevHash.clone());
    }

    /** The block is no longer held (an evicted hold, a discarded or void block): its votes go too. */
    void release(long height, byte[] blockHash) {
        Key key = Key.of(height, blockHash);
        targets.remove(key);
        votes.remove(key);
    }

    boolean holds(long height, byte[] blockHash) {
        return targets.containsKey(Key.of(height, blockHash));
    }

    /**
     * Buffers {@code envelope}, a prepare by {@code voter} for {@code blockHash} at {@code height}, if that block is
     * held and {@code voter} has no vote buffered at that height yet.
     *
     * @return true when it was buffered
     */
    boolean offer(long height, byte[] blockHash, String voter, AppMessage envelope) {
        Key key = Key.of(height, blockHash);
        if (!targets.containsKey(key)) {
            return false;
        }
        for (Map.Entry<Key, Map<String, AppMessage>> entry : votes.entrySet()) {
            if (entry.getKey().height() == height && entry.getValue().containsKey(voter)) {
                return false; // one vote per member per height: the first one stays
            }
        }
        votes.computeIfAbsent(key, ignored -> new LinkedHashMap<>()).put(voter, envelope);
        return true;
    }

    /**
     * The round for {@code height} opened on {@code blockHash}: returns the votes buffered for that block, in arrival
     * order, and clears every target and vote at {@code height} and below.
     */
    List<AppMessage> open(long height, byte[] blockHash) {
        Map<String, AppMessage> buffered = votes.get(Key.of(height, blockHash));
        List<AppMessage> replay = buffered == null ? List.of() : new ArrayList<>(buffered.values());
        targets.keySet().removeIf(key -> key.height() <= height);
        votes.keySet().removeIf(key -> key.height() <= height);
        return replay;
    }

    /**
     * {@code height} committed with {@code hash}: keeps the targets and votes at {@code height + 1} whose parent is
     * {@code hash} (they wait for that child's round), and clears everything else.
     */
    void committed(long height, byte[] hash) {
        Iterator<Map.Entry<Key, byte[]>> iterator = targets.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Key, byte[]> target = iterator.next();
            if (target.getKey().height() != height + 1 || !Arrays.equals(target.getValue(), hash)) {
                iterator.remove();
            }
        }
        votes.keySet().removeIf(key -> !targets.containsKey(key));
    }

    void clear() {
        targets.clear();
        votes.clear();
    }

    /** Buffered votes, over every held block. */
    int size() {
        return votes.values().stream().mapToInt(Map::size).sum();
    }

    int targets() {
        return targets.size();
    }
}
