package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;

/**
 * The builder's view of Cardano L1: a Blockfrost-compatible API ({@link BlockfrostL1}) in service, an in-memory chain
 * in tests. Nothing read here is trusted for more than it is: outputs are checked against the manifest's pins by the
 * planner and the support builders, and every script is evaluated before a transaction is returned.
 */
public interface L1 {
    /** The latest block: its slot, its time and its hash. */
    record Tip(long slot, long timeMs, String hash) {
    }

    /** The block a transaction is in: its slot and its hash (hex). */
    record BlockPoint(long slot, String blockHash) {
    }

    /** A transaction's spent inputs (resolved, with inline datums) and its outputs. */
    record TxIo(List<ResolvedOutput> inputs, List<ResolvedOutput> outputs) {
    }

    /** An L1 read or submission failed (unreachable, unexpected answer): the request fails with HTTP 502. */
    final class Unavailable extends RuntimeException {
        public Unavailable(String message) {
            super(message);
        }

        public Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    Tip tip();

    /** Every unspent output at {@code address}, read at one L1 point. */
    List<ResolvedOutput> outputsAt(byte[] address);

    /** The unspent output at {@code outpoint}; empty when it is spent or unknown. */
    Optional<ResolvedOutput> unspent(ResolvedOutput.Outpoint outpoint);

    ProtocolParams protocolParams();

    /** Phase-2 evaluation of a built transaction. */
    TransactionEvaluator evaluator();

    /** The withdrawable balance of a reward account (raw address bytes); empty when it is not registered. */
    Optional<BigInteger> rewardBalance(byte[] rewardAddress);

    /** The inputs and outputs of a confirmed transaction; empty when this source cannot show it. */
    Optional<TxIo> transaction(Hash32 txId);

    /** A confirmed transaction's CBOR; empty when this source does not serve it. */
    Optional<byte[]> transactionCbor(Hash32 txId);

    /** The block a confirmed transaction is in ({@code txs/{h}}: {@code block} and {@code slot}); empty if unknown. */
    Optional<BlockPoint> transactionBlock(Hash32 txId);

    /** Submits a signed transaction; returns its id. */
    Hash32 submit(byte[] signedCbor);

    /** The slot a transaction was included in; empty while it is not on chain. */
    Optional<Long> confirmedSlot(Hash32 txId);
}
