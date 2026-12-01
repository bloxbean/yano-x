package org.yanoproject.x.exitapp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The bytes of the transactions that created a build's inputs (the build's {@code inputTxs}). The page authenticates
 * each one itself (blake2b-256 of element 0 is the tx id) and reads only element 0, so any source will do:
 * <ol>
 *   <li>the L1 API's {@code txs/{h}/cbor}, first;</li>
 *   <li>else, when a node-to-node peer is configured, the transaction's block ({@code txs/{h}}: block hash and slot)
 *       fetched over block-fetch, with the body cut out as the block's exact bytes and returned as
 *       {@code [body, {}, true, null]}.</li>
 * </ol>
 * Bytes fetched over N2N are cached by tx id (bounded, least recently used out).
 */
final class SourceTxs {
    private static final Logger LOG = LoggerFactory.getLogger(SourceTxs.class);
    static final int MAX_CACHED = 1_024;

    /** Fetches one block's CBOR by its point. */
    @FunctionalInterface
    interface Blocks {
        /**
         * The CBOR of the block at {@code point}, as block-fetch delivers it.
         *
         * @throws L1.Unavailable when the peer cannot be reached or does not serve the block
         */
        byte[] block(L1.BlockPoint point);

        /** Where blocks come from, for logs and refusals. */
        default String describe() {
            return "the N2N peer";
        }
    }

    /** Which source serves transaction bytes (the startup probe's answer). */
    enum Source {
        L1_CBOR("txs/{h}/cbor"), N2N("N2N block-fetch"), NONE("neither");

        final String label;

        Source(String label) {
            this.label = label;
        }
    }

    private final L1 l1;
    private final Optional<Blocks> blocks;
    private final Map<Hash32, byte[]> cache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Hash32, byte[]> eldest) {
            return size() > MAX_CACHED;
        }
    };

    SourceTxs(L1 l1, Optional<Blocks> blocks) {
        this.l1 = l1;
        this.blocks = blocks;
    }

    boolean n2n() {
        return blocks.isPresent();
    }

    /** What to configure when a source is missing, for a refusal. */
    String sourcesTried() {
        return blocks.map(b -> "neither the L1 API's txs/{h}/cbor nor " + b.describe() + " served it")
                .orElse("the L1 API does not serve txs/{h}/cbor and no N2N peer is configured (--n2n)");
    }

    /** The bytes of transaction {@code txId}: element 0 is its body exactly as on chain. Empty if no source has it. */
    Optional<byte[]> of(Hash32 txId) {
        return fetch(txId).map(found -> found.bytes);
    }

    /** Which source serves the bytes of {@code sample}, a confirmed transaction. */
    Source probe(Hash32 sample) {
        return fetch(sample).map(found -> found.source).orElse(Source.NONE);
    }

    private record Found(byte[] bytes, Source source) {
    }

    private Optional<Found> fetch(Hash32 txId) {
        synchronized (cache) {
            byte[] cached = cache.get(txId);
            if (cached != null) return Optional.of(new Found(cached.clone(), Source.N2N));
        }
        Optional<byte[]> served = l1.transactionCbor(txId);
        if (served.isPresent()) return Optional.of(new Found(served.get(), Source.L1_CBOR));
        if (blocks.isEmpty()) return Optional.empty();
        try {
            Optional<L1.BlockPoint> point = l1.transactionBlock(txId);
            if (point.isEmpty()) {
                LOG.warn("the L1 API reports no block for transaction {} (txs/{h})", txId.hex());
                return Optional.empty();
            }
            byte[] tx = SourceTx.transaction(SourceTx.body(blocks.get().block(point.get()), txId));
            synchronized (cache) {
                cache.put(txId, tx.clone());
            }
            return Optional.of(new Found(tx, Source.N2N));
        } catch (L1.Unavailable | SourceTx.NotFound failed) {
            LOG.warn("transaction {} could not be read over N2N: {}", txId.hex(), failed.getMessage());
            return Optional.empty();
        }
    }
}
