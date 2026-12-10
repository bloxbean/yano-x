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
 *
 * <p>ADR-070 D4 extends it for a block a member is rebuilding from a compact proposal: such a target (at most one,
 * the open height's rebuild) also keeps the commits (one per member) and the first prepared certificate for that
 * exact block, so that a quorum that formed while this member was still rebuilding is not lost to it. They are handed
 * back with {@link #takeCertified} when the round opens and go through the unchanged handlers.</p>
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
    /** ADR-070 D4: targets being rebuilt from a compact proposal, which also keep commits and a prepared QC. */
    private final java.util.Set<Key> rebuildTargets = new java.util.HashSet<>();
    /** ADR-070 D4: buffered commits per rebuild target, by voter, in arrival order. */
    private final Map<Key, Map<String, AppMessage>> commits = new LinkedHashMap<>();
    /** ADR-070 D4: the first prepared certificate seen per rebuild target. */
    private final Map<Key, AppMessage> preparedQcs = new LinkedHashMap<>();

    /** This node holds the block {@code blockHash} at {@code height}, a child of {@code prevHash}. */
    void hold(long height, byte[] blockHash, byte[] prevHash) {
        targets.put(Key.of(height, blockHash), prevHash.clone());
    }

    /** ADR-070 D4: this node is rebuilding {@code blockHash} at {@code height}; its early votes are kept. */
    void holdForRebuild(long height, byte[] blockHash, byte[] prevHash) {
        hold(height, blockHash, prevHash);
        rebuildTargets.add(Key.of(height, blockHash));
    }

    /** The block is no longer held (an evicted hold, a discarded or void block): its votes go too. */
    void release(long height, byte[] blockHash) {
        Key key = Key.of(height, blockHash);
        targets.remove(key);
        votes.remove(key);
        dropCertified(key);
    }

    private void dropCertified(Key key) {
        rebuildTargets.remove(key);
        commits.remove(key);
        preparedQcs.remove(key);
    }

    /** True while {@code blockHash} at {@code height} is a rebuild target (ADR-070 D4). */
    boolean rebuilding(long height, byte[] blockHash) {
        return rebuildTargets.contains(Key.of(height, blockHash));
    }

    /**
     * ADR-070 D4: buffers a commit by {@code voter} for a rebuild target, the first per member.
     *
     * @return true when it was buffered
     */
    boolean offerCommit(long height, byte[] blockHash, String voter, AppMessage envelope) {
        Key key = Key.of(height, blockHash);
        if (!rebuildTargets.contains(key)) {
            return false;
        }
        return commits.computeIfAbsent(key, ignored -> new LinkedHashMap<>()).putIfAbsent(voter, envelope) == null;
    }

    /**
     * ADR-070 D4: buffers the first prepared certificate for a rebuild target.
     *
     * @return true when it was buffered
     */
    boolean offerPrepared(long height, byte[] blockHash, AppMessage envelope) {
        Key key = Key.of(height, blockHash);
        return rebuildTargets.contains(key) && preparedQcs.putIfAbsent(key, envelope) == null;
    }

    /**
     * ADR-070 D4: the round for {@code blockHash} at {@code height} opened; returns its buffered prepared certificate
     * (first) and commits, in arrival order, and forgets them. Call before {@link #open}.
     */
    List<AppMessage> takeCertified(long height, byte[] blockHash) {
        Key key = Key.of(height, blockHash);
        List<AppMessage> replay = new ArrayList<>();
        AppMessage qc = preparedQcs.remove(key);
        if (qc != null) {
            replay.add(qc);
        }
        Map<String, AppMessage> buffered = commits.remove(key);
        if (buffered != null) {
            replay.addAll(buffered.values());
        }
        rebuildTargets.remove(key);
        return replay;
    }

    /** Buffered commits and prepared certificates, over every rebuild target. */
    int certifiedSize() {
        return commits.values().stream().mapToInt(Map::size).sum() + preparedQcs.size();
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
        dropCertifiedWhere(key -> key.height() <= height);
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
        dropCertifiedWhere(key -> !targets.containsKey(key));
    }

    private void dropCertifiedWhere(java.util.function.Predicate<Key> which) {
        rebuildTargets.removeIf(which);
        commits.keySet().removeIf(which);
        preparedQcs.keySet().removeIf(which);
    }

    void clear() {
        targets.clear();
        votes.clear();
        rebuildTargets.clear();
        commits.clear();
        preparedQcs.clear();
    }

    /** Buffered votes, over every held block. */
    int size() {
        return votes.values().stream().mapToInt(Map::size).sum();
    }

    int targets() {
        return targets.size();
    }
}
