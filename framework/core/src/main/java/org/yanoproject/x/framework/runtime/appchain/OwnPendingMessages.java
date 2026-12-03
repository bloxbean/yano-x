package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The messages this node accepted (answered 202 for, or injected itself) and pooled, until they are finalized, expire
 * or are given up (ADR 008.1.1, I1.2b). In memory only: a restart of this node forgets them.
 *
 * <p>A message whose seq falls at or below this node's finalized floor without being finalized is an orphan: no
 * honest proposer can include it any more. The runtime then signs the same topic, body and expiry again under a new
 * seq and records an alias from the old id to the new one, kept until the message expires.
 *
 * <p>Every method holds this object's monitor briefly and never calls out. The runtime may call {@link #track} while
 * it holds its own-sequence lock; it never takes that lock while holding this monitor.
 */
final class OwnPendingMessages {

    /** A tracked message and how many times it was already sequenced again. */
    record Pending(AppMessage message, int resequenced) { }

    private record Alias(String currentIdHex, long expiresAt) { }

    /** Bound on alias hops followed by a lookup; each hop is one re-sequencing, itself bounded. */
    private static final int MAX_ALIAS_HOPS = 16;

    private final int capacity;
    private final TreeMap<Long, Pending> bySeq = new TreeMap<>();
    private final Map<String, Long> seqById = new HashMap<>();
    private final LinkedHashMap<String, Alias> aliases = new LinkedHashMap<>();
    private final LinkedHashMap<String, Long> droppedStale = new LinkedHashMap<>();

    /**
     * @param capacity memory backstop for each of the pending, alias and dropped-stale sets; the oldest entry goes
     *                 first. The pool capacity is a natural value: every tracked message was admitted to the pool.
     */
    OwnPendingMessages(int capacity) {
        this.capacity = Math.max(1, capacity);
    }

    /**
     * Track a newly pooled own message. With {@code replaces}, the message carries {@code replaces} again under a
     * new seq: the old entry is dropped and an alias from its id to the new id is kept until expiry.
     */
    synchronized void track(AppMessage message, AppMessage replaces) {
        int resequenced = 0;
        if (replaces != null) {
            Pending old = removeLocked(replaces.getMessageIdHex());
            resequenced = (old == null ? 0 : old.resequenced()) + 1;
            aliases.put(replaces.getMessageIdHex(), new Alias(message.getMessageIdHex(), message.getExpiresAt()));
            trim(aliases);
        }
        bySeq.put(message.getSenderSeq(), new Pending(message, resequenced));
        seqById.put(message.getMessageIdHex(), message.getSenderSeq());
        while (bySeq.size() > capacity) {
            removeLocked(bySeq.firstEntry().getValue().message().getMessageIdHex());
        }
    }

    /** Forget finalized ids (any sender; ids of other senders are simply absent). */
    synchronized void finalized(List<AppMessage> messages) {
        if (bySeq.isEmpty()) {
            return;
        }
        for (AppMessage message : messages) {
            removeLocked(message.getMessageIdHex());
        }
    }

    /** Up to {@code limit} tracked messages with a seq at or below {@code floor}, lowest seq first. */
    synchronized List<Pending> atOrBelow(long floor, int limit) {
        List<Pending> result = new ArrayList<>();
        for (Pending pending : bySeq.headMap(floor, true).values()) {
            if (result.size() >= limit) {
                break;
            }
            result.add(pending);
        }
        return result;
    }

    /** Stop tracking an id (finalized, expired or given up). */
    synchronized void forget(String messageIdHex) {
        removeLocked(messageIdHex);
    }

    /** Stop tracking an id and remember until its expiry that it can never be finalized. */
    synchronized void dropStale(AppMessage message) {
        removeLocked(message.getMessageIdHex());
        droppedStale.put(message.getMessageIdHex(), message.getExpiresAt());
        trim(droppedStale);
    }

    /** Forget everything pending (admin drain): nothing drained is sequenced again. Aliases stay. */
    synchronized int clearPending() {
        int dropped = bySeq.size();
        bySeq.clear();
        seqById.clear();
        return dropped;
    }

    /** Drop expired pending entries, aliases and tombstones. @return pending entries that expired */
    synchronized int sweepExpired(long nowSeconds) {
        int expired = 0;
        for (Iterator<Pending> iterator = bySeq.values().iterator(); iterator.hasNext();) {
            AppMessage message = iterator.next().message();
            if (message.isExpired(nowSeconds)) {
                iterator.remove();
                seqById.remove(message.getMessageIdHex());
                expired++;
            }
        }
        aliases.values().removeIf(alias -> alias.expiresAt() < nowSeconds);
        droppedStale.values().removeIf(expiresAt -> expiresAt < nowSeconds);
        return expired;
    }

    /** The id now carrying {@code messageIdHex}: itself unless it was re-sequenced (alias chain followed). */
    synchronized String currentId(String messageIdHex) {
        String current = messageIdHex;
        for (int hop = 0; hop < MAX_ALIAS_HOPS; hop++) {
            Alias alias = aliases.get(current);
            if (alias == null) {
                break;
            }
            current = alias.currentIdHex();
        }
        return current;
    }

    synchronized boolean isPending(String messageIdHex) {
        return seqById.containsKey(messageIdHex);
    }

    synchronized boolean isDroppedStale(String messageIdHex) {
        return droppedStale.containsKey(messageIdHex);
    }

    synchronized int pendingCount() {
        return bySeq.size();
    }

    synchronized int aliasCount() {
        return aliases.size();
    }

    private Pending removeLocked(String messageIdHex) {
        Long seq = seqById.remove(messageIdHex);
        return seq == null ? null : bySeq.remove(seq);
    }

    private <V> void trim(LinkedHashMap<String, V> map) {
        while (map.size() > capacity) {
            Iterator<String> oldest = map.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
    }
}
