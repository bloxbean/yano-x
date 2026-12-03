package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTick;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Pending verified app messages awaiting sequencing (FIFO by arrival).
 * Dedup against the pool itself is by message id; dedup against finalized
 * history is the caller's job (ledger message index). TTL expiry is swept
 * on drain and on a periodic tick.
 */
final class AppMsgPool {
    private final LinkedHashMap<String, AppMessage> pending = new LinkedHashMap<>();
    private final int maxSize;
    private final int maxTicks;
    private final LongSupplier tickClock;
    private final Map<String, TickEntry> ticksBySender = new LinkedHashMap<>();
    private record TickEntry(long anchor, String messageId, long retainedUntil) { }

    /** Outcome of {@link #add} — callers surface FULL (backpressure) vs DUPLICATE. */
    enum AddResult { ADDED, FULL, DUPLICATE }

    AppMsgPool(int maxSize) {
        this(maxSize, 0);
    }

    AppMsgPool(int maxSize, int maxTicks) {
        this(maxSize, maxTicks, System::nanoTime);
    }

    AppMsgPool(int maxSize, int maxTicks, LongSupplier tickClock) {
        if (maxTicks < 0 || (maxTicks > 0 && maxSize < 4)) {
            throw new IllegalArgumentException("A tick-capable message pool requires at least four entries");
        }
        this.maxSize = Math.max(1, maxSize);
        this.maxTicks = Math.min(maxTicks, Math.max(0, this.maxSize / 4));
        this.tickClock = tickClock;
    }

    synchronized AddResult add(AppMessage message) {
        return add(message, maxSize);
    }

    /**
     * Add unless the pool already holds {@code limit} messages (capped at the capacity). Local submissions pass a
     * soft limit below the capacity, so relayed copies keep headroom (ADR 008.1.1, I1.2b).
     */
    synchronized AddResult add(AppMessage message, int limit) {
        if (ObservationTopics.TICK.equals(message.getTopic())) return addTick(message);
        if (pending.containsKey(message.getMessageIdHex())) {
            return AddResult.DUPLICATE;
        }
        if (pending.size() >= Math.min(limit, maxSize)) {
            return AddResult.FULL;
        }
        pending.put(message.getMessageIdHex(), message);
        return AddResult.ADDED;
    }

    private AddResult addTick(AppMessage message) {
        sweepExpired();
        final ObservationTick tick;
        try {
            tick = ObservationTick.decode(message.getBody());
        } catch (IllegalArgumentException malformed) {
            return AddResult.FULL;
        }
        String sender = HexUtil.encodeHexString(message.getSender());
        TickEntry previous = ticksBySender.get(sender);
        // Only the latest hint per member is useful. Retain the dedup watermark
        // briefly after finalization too; changing the envelope seq is no escape.
        if (previous != null && tick.anchorValue() <= previous.anchor()) return AddResult.DUPLICATE;
        if (maxTicks == 0 || (previous == null && ticksBySender.size() >= maxTicks)) return AddResult.FULL;
        if (pending.size() >= maxSize && (previous == null || !pending.containsKey(previous.messageId()))) {
            return AddResult.FULL;
        }
        if (previous != null) pending.remove(previous.messageId());
        pending.put(message.getMessageIdHex(), message);
        ticksBySender.put(sender, new TickEntry(tick.anchorValue(), message.getMessageIdHex(),
                tickClock.getAsLong() + 60_000_000_000L));
        return AddResult.ADDED;
    }

    int capacity() {
        return maxSize;
    }

    synchronized boolean contains(String messageIdHex) {
        return pending.containsKey(messageIdHex);
    }

    /**
     * Per-message serialized-envelope overhead beyond the body (message-id 32B,
     * sender 32B, auth proof 64B, chain-id, topic, seqs, CBOR framing). Used to
     * ESTIMATE the serialized block size so selection tracks the wire size, not
     * just summed bodies. The engine still serializes-and-trims for the exact
     * guarantee (block-bytes fix).
     */
    static final int ENVELOPE_OVERHEAD_BYTES = 220;

    /**
     * Oldest-first snapshot of up to {@code maxMessages} messages whose estimated
     * serialized size (body + envelope overhead) stays within {@code maxBytes},
     * skipping expired ones and, without removing them, those {@code selectable}
     * rejects (so a message that is not yet includable cannot block the queue).
     */
    synchronized List<AppMessage> drainCandidates(int maxMessages, long maxBytes,
                                                  Predicate<AppMessage> selectable) {
        sweepExpired();
        List<AppMessage> selected = new ArrayList<>();
        long bytes = 0;
        for (AppMessage message : pending.values()) {
            if (selected.size() >= maxMessages) {
                break;
            }
            if (!selectable.test(message)) {
                continue;
            }
            long cost = message.getSize() + ENVELOPE_OVERHEAD_BYTES;
            if (bytes + cost > maxBytes && !selected.isEmpty()) {
                break;
            }
            selected.add(message);
            bytes += cost;
        }
        return selected;
    }

    /** Remove finalized messages (called after a block commits). */
    synchronized void remove(List<AppMessage> messages) {
        for (AppMessage message : messages) {
            pending.remove(message.getMessageIdHex());
        }
    }

    /**
     * Remove every message whose sender-seq is at or below its sender's finalized floor (called after a block
     * commits). Such a message can never be finalized: the proposer drops it and enforcing followers reject it
     * (ADR 008.1 I1.2), so keeping it only takes room from live messages (ADR 008.1.1, I1.2b). Ticks keep their
     * own replay domain and dedup watermark and are left to the proposer.
     *
     * @param floorsBySender the ordinary-domain finalized floor of each sender whose floor the block raised, keyed
     *                       by {@code ByteBuffer.wrap(sender)}
     * @return the removed messages, oldest first
     */
    synchronized List<AppMessage> removeAtOrBelowFloors(Map<ByteBuffer, Long> floorsBySender) {
        if (floorsBySender.isEmpty() || pending.isEmpty()) {
            return List.of();
        }
        List<AppMessage> removed = new ArrayList<>();
        for (var iterator = pending.values().iterator(); iterator.hasNext();) {
            AppMessage message = iterator.next();
            if (message.getSenderSeq() <= 0 || !AppLedgerStore.ordinarySeqDomain(message.getTopic())) {
                continue;
            }
            Long floor = floorsBySender.get(ByteBuffer.wrap(message.getSender()));
            if (floor != null && message.getSenderSeq() <= floor) {
                iterator.remove();
                removed.add(message);
            }
        }
        return removed;
    }

    synchronized void sweepExpired() {
        long now = System.currentTimeMillis() / 1000;
        pending.values().removeIf(m -> m.isExpired(now));
        long monotonicNow = tickClock.getAsLong();
        ticksBySender.values().removeIf(tick -> {
            if (monotonicNow - tick.retainedUntil() < 0) return false;
            pending.remove(tick.messageId());
            return true;
        });
    }

    /** Drop everything pending (admin drain, ADR 006 E5.4). @return dropped count */
    synchronized int clear() {
        int dropped = pending.size();
        pending.clear();
        ticksBySender.clear();
        return dropped;
    }

    synchronized int size() {
        return pending.size();
    }
}
