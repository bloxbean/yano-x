package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.topics.TopicKeys;
import org.yanoproject.x.framework.api.appchain.topics.TopicPayloadMessage;
import org.yanoproject.x.framework.api.appchain.topics.TopicState;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;
import org.yanoproject.x.framework.api.appchain.topics.TopicWireCodec;
import org.yanoproject.x.framework.api.appchain.topics.TopicWriteRules;

import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The intent topic as a protected topic with one writer: messages carry real write proofs, and the framework's own
 * topic rules check each one and give the payload that the ledger reads.
 */
final class ProtectedTopic implements AppStateReader {
    private static final String TOPIC = AssetPaymentsContract.INTENT_TOPIC;
    private static final String GENERATION = "ab".repeat(32);

    private final byte[] seed = new byte[32];
    private final TopicWire.KeySet writers;
    private final Map<String, byte[]> state = new HashMap<>();
    private long nonce;

    ProtectedTopic() {
        seed[0] = 7;
        writers = new TopicWire.KeySet(1, List.of(HexFormat.of().formatHex(
                KeyGenUtil.getPublicKeyFromPrivateKey(seed))));
        put(TopicKeys.config(), TopicWireCodec.encodeConfig(new TopicWire.Config(1, 1, new TopicWire.Settings(true,
                null, false, false, 3_600_000, 3_600_000, 4, 100, 10, 1, 600))));
        TopicWire.Policy policy = new TopicWire.Policy(new TopicWire.Writers(writers), null, null, null, null);
        put(TopicKeys.entry(TOPIC), TopicWireCodec.encodeEntryRecord(new TopicWire.EntryRecord(TOPIC,
                new TopicWire.ActiveRevision(1, 1, 1, new TopicWire.EntryContent(writers, policy, false)), 1, 0, 1)));
    }

    /** The payload with a fresh write proof in front. */
    byte[] frame(byte[] payload, long timestamp) {
        String unique = String.format("%032x", ++nonce);
        long notAfter = timestamp + 60_000;
        byte[] statement = TopicWireCodec.encodeWriteStatement(new TopicWire.WriteStatement(PaymentsHarness.CHAIN,
                GENERATION, TOPIC, HexFormat.of().formatHex(Blake2bUtil.blake2bHash256(payload)), unique, notAfter,
                null));
        byte[] signature = CryptoConfiguration.INSTANCE.getSigningProvider().sign(statement, seed);
        return TopicWireCodec.encodeFrame(new TopicWire.Frame(payload, new TopicWire.WriterProof(unique, notAfter,
                List.of(new TopicWire.Signature(writers.keys().getFirst(), signature)), null)));
    }

    TopicWriteRules.Result check(byte[] body, long timestamp, Set<String> earlier) {
        return TopicWriteRules.check(TOPIC, body, PaymentsHarness.CHAIN, GENERATION, timestamp,
                new TopicState(this, 65_536), earlier);
    }

    /** What the ledger reads of a block's messages; their write proofs are used from then on. */
    Map<Integer, AppMessage> views(AppBlock block) {
        Map<Integer, AppMessage> views = new HashMap<>();
        Set<String> statements = new HashSet<>();
        for (int i = 0; i < block.messages().size(); i++) {
            AppMessage message = block.messages().get(i);
            if (!TOPIC.equals(message.getTopic())) continue;
            TopicWriteRules.Result result = check(message.getBody(), block.timestamp(), statements);
            if (!result.allowed()) throw new IllegalStateException(result.refusal() + ": " + result.detail());
            statements.add(result.statementHash());
            views.put(i, TopicPayloadMessage.of(message, result));
        }
        statements.forEach(statement -> put(TopicKeys.used(statement), new byte[] {1}));
        return views;
    }

    private void put(byte[] key, byte[] value) {
        state.put(HexFormat.of().formatHex(key), value);
    }

    @Override
    public Optional<byte[]> get(byte[] key) {
        return Optional.ofNullable(state.get(HexFormat.of().formatHex(key)));
    }

    @Override
    public byte[] stateRoot() {
        return new byte[32];
    }
}
