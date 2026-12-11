package org.yanoproject.x.zk;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.ByteString;
import co.nstant.in.cbor.model.DataItem;
import co.nstant.in.cbor.model.UnicodeString;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.yaci.core.util.CborSerializationUtil;
import org.yanoproject.x.framework.api.appchain.transition.StateMutation;
import org.yanoproject.x.framework.api.appchain.transition.TransitionContext;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlan;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Objects;

/**
 * ZkGate's private record of each verified message's block position (one MPF key per message, plus a tip).
 *
 * <p>ADR-071 D4 removed this index from the framework: every chain proves a message's finality with the per-block
 * entry and the message path. ZkGate is experimental and not refactored by that ADR, so it keeps the record as its
 * own state, with its per-message growth.</p>
 */
final class FinalizedMessageIndex {
    static final int SCHEMA_VERSION = 1;
    static final String LOGICAL_NAMESPACE = "~yano/finalized-message/v1/";
    static final byte[] NAMESPACE = LOGICAL_NAMESPACE.getBytes(StandardCharsets.US_ASCII);
    static final byte[] TIP_KEY = key("tip".getBytes(StandardCharsets.US_ASCII));

    private FinalizedMessageIndex() {
    }

    static TransitionPlan planMessage(TransitionContext context) {
        return TransitionPlan.mutations(List.of(messageMutation(context)));
    }

    static TransitionPlan planTip(long height) {
        return TransitionPlan.mutations(List.of(StateMutation.put(TIP_KEY,
                CborSerializationUtil.serialize(new UnsignedInteger(height)))));
    }

    static MessageRecord decode(byte[] value) {
        Array array = (Array) CborSerializationUtil.deserializeOne(value);
        List<DataItem> fields = array.getDataItems();
        if (fields.size() != 5
                || ((UnsignedInteger) fields.get(0)).getValue().intValueExact() != SCHEMA_VERSION) {
            throw new IllegalArgumentException("invalid finalized-message index record");
        }
        return new MessageRecord(
                ((UnsignedInteger) fields.get(1)).getValue().longValueExact(),
                ((UnsignedInteger) fields.get(2)).getValue().intValueExact(),
                ((UnicodeString) fields.get(3)).getString(),
                ((ByteString) fields.get(4)).getBytes());
    }

    /** The state key of a message's record: {@code sha256(namespace || messageId)}. */
    static byte[] messageKey(byte[] messageId) {
        if (messageId == null || messageId.length != 32) {
            throw new IllegalArgumentException("messageId must contain 32 bytes");
        }
        return key(messageId);
    }

    private static StateMutation messageMutation(TransitionContext context) {
        Array value = new Array();
        value.add(new UnsignedInteger(SCHEMA_VERSION));
        value.add(new UnsignedInteger(context.height()));
        value.add(new UnsignedInteger(context.originalMessageIndex()));
        value.add(new UnicodeString(context.topic()));
        value.add(new ByteString(context.sender()));
        return StateMutation.put(messageKey(context.messageId()), CborSerializationUtil.serialize(value));
    }

    private static byte[] key(byte[] suffix) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(NAMESPACE);
            return digest.digest(suffix);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    record MessageRecord(long height, int originalMessageIndex, String topic, byte[] sender) {
        MessageRecord {
            if (height < 0 || originalMessageIndex < 0) {
                throw new IllegalArgumentException("message position must be non-negative");
            }
            topic = Objects.requireNonNull(topic, "topic");
            sender = Objects.requireNonNull(sender, "sender").clone();
        }

        @Override public byte[] sender() { return sender.clone(); }
    }
}
