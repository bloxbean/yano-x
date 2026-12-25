package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ADR-078 D6: which of a block's batches are skipped, so that a block executes at most
 * {@link AssetPaymentsContract#MAX_BATCH_LEGS_PER_BLOCK} batch legs. Decided from the block's messages alone, before
 * any signature is checked or state is read, so every member and both execution modes skip the same ones. A skipped
 * batch's legs are not counted, so a later smaller one may still fit.
 */
final class BatchLegBudget {
    static final BatchLegBudget NONE = new BatchLegBudget(Set.of(), 0);

    private final Set<Integer> skipped;
    private final int legs;

    private BatchLegBudget(Set<Integer> skipped, int legs) {
        this.skipped = skipped;
        this.legs = legs;
    }

    static BatchLegBudget of(List<AppMessage> messages) {
        Set<Integer> skipped = new HashSet<>();
        int legs = 0;
        for (int visible = 0; visible < messages.size(); visible++) {
            AppMessage message = messages.get(visible);
            if (!AssetPaymentsContract.INTENT_TOPIC.equals(message.getTopic())
                    || !PaymentsMessageV1.isBatch(message.getBody())) {
                continue;
            }
            int count = legs(message.getBody());
            if (legs + count > AssetPaymentsContract.MAX_BATCH_LEGS_PER_BLOCK) {
                skipped.add(visible);
            } else {
                legs += count;
            }
        }
        return skipped.isEmpty() && legs == 0 ? NONE : new BatchLegBudget(skipped, legs);
    }

    /** The legs of a kind-3 message; 0 when anything in it does not decode, and then it cannot authenticate. */
    private static int legs(byte[] body) {
        try {
            if (!(PaymentsMessageV1.decode(body) instanceof PaymentsMessageV1.Batch batch)) return 0;
            IntentEnvelopeV1 envelope = IntentEnvelopeV1.decode(batch.envelope());
            return AssetPaymentsContract.TRANSFER_BATCH.equals(envelope.action())
                    ? PaymentsBodies.TransferBatch.decode(envelope.body()).legs().size() : 0;
        } catch (RuntimeException malformed) {
            return 0;
        }
    }

    /** Whether the block's message at {@code visible} is a batch skipped for the budget. */
    boolean skips(int visible) {
        return skipped.contains(visible);
    }

    /** The batch legs this block executes. */
    int legs() {
        return legs;
    }
}
