package org.yanoproject.x.assetpayments.contracts;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies.Transfer;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies.TransferBatch;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.Command;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.DecisionV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.Feature;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.FeatureActivate;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.Outcome;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.walletauth.BatchPayer;
import org.yanoproject.x.walletauth.BatchSignature;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-078 T1: the batch codecs against vectors of a second encoder ({@code qa/adr078/batch_vectors.py}). */
class TransferBatchCodecTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final AssetId USDM = AssetId.ofHex("f0".repeat(28), "5553444d");

    private final Map<String, String> vectors = vectors();

    @Test
    void theBodyIsTheSecondEncodersBytes() {
        TransferBatch swap = new TransferBatch(List.of(new BatchPayer(account(0), new IntentEnvelopeV1.Owner()),
                new BatchPayer(account(1), new IntentEnvelopeV1.Session(Hash32.of(filled(32, 0x9a))))),
                List.of(leg(0, 1, USDM, BigInteger.valueOf(25)), leg(1, 0, AssetId.ADA,
                        BigInteger.valueOf(1_500_000))));
        assertThat(HEX.formatHex(swap.encode())).isEqualTo(vectors.get("swapBodyHex"));
        assertThat(TransferBatch.decode(HEX.parseHex(vectors.get("swapBodyHex")))).isEqualTo(swap);

        List<BatchPayer> payers = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            payers.add(new BatchPayer(account(i), new IntentEnvelopeV1.Session(Hash32.of(filled(32, i)))));
        }
        AssetId longest = AssetId.ofHex("f0".repeat(28), "54".repeat(32));
        List<TransferBatch.Leg> legs = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            legs.add(leg(i % 16, 20, longest, new BigInteger("18446744073709551615").subtract(BigInteger.valueOf(i))));
        }
        TransferBatch largest = new TransferBatch(payers, legs);
        assertThat(HEX.formatHex(largest.encode())).isEqualTo(vectors.get("largestBodyHex"));
        assertThat(largest.encode().length).isLessThanOrEqualTo(IntentEnvelopeV1.MAX_BATCH_BODY_BYTES);
        assertThat(TransferBatch.decode(largest.encode())).isEqualTo(largest);
    }

    @Test
    void theMessageIsTheSecondEncodersBytes() {
        byte[] header = concat("a201276761646472657373581d60", filled(28, 0x11));
        PaymentsMessageV1.Batch batch = new PaymentsMessageV1.Batch(HEX.parseHex(vectors.get("messageEnvelopeHex")),
                List.of(new BatchSignature.Owner(header, filled(32, 0x22), filled(64, 0x33)),
                        new BatchSignature.Session(filled(64, 0x44))));
        assertThat(HEX.formatHex(batch.encode())).isEqualTo(vectors.get("messageHex"));
        assertThat(PaymentsMessageV1.decode(batch.encode())).isEqualTo(batch);
        assertThat(PaymentsMessageV1.isBatch(batch.encode())).isTrue();
        assertThat(PaymentsMessageV1.isBatch(new PaymentsMessageV1.Session(filled(4, 1), filled(64, 1)).encode()))
                .isFalse();
        assertThat(PaymentsMessageV1.isBatch(new byte[] {(byte) 0x84, 1, 3})).isFalse();
    }

    /** ADR-078 D7: the command, the state and every decision record a {@code FEATURE_ACTIVATE} can leave. */
    @Test
    void theFeatureRecordsAreTheSecondEncodersBytes() {
        Command activate = new Command(7, new FeatureActivate(0xFFFF_FFFFL, Long.MAX_VALUE));
        assertThat(HEX.formatHex(activate.encode())).isEqualTo(vectors.get("activateHex"));
        assertThat(Command.decode(activate.encode())).isEqualTo(activate);
        Command withdraw = new Command(8, new FeatureActivate(1, 0));
        assertThat(HEX.formatHex(withdraw.encode())).isEqualTo(vectors.get("withdrawHex"));
        assertThat(Command.decode(withdraw.encode())).isEqualTo(withdraw);

        List<Feature> features = List.of(new Feature(1, 21), new Feature(300, 20),
                new Feature(0xFFFF_FFFFL, Long.MAX_VALUE));
        assertThat(HEX.formatHex(PaymentsGovernanceV1.encodeFeatures(features))).isEqualTo(vectors.get("featuresHex"));
        assertThat(PaymentsGovernanceV1.decodeFeatures(HEX.parseHex(vectors.get("featuresHex")))).isEqualTo(features);

        List<String> decisions = vectors.keySet().stream().filter(name -> name.startsWith("decisions.")).toList();
        assertThat(decisions).hasSize(6);
        for (String name : decisions) {
            String reason = name.substring("decisions.".length());
            boolean applied = reason.equals("APPLIED");
            DecisionV1 decision = new DecisionV1(7, activate.encode(), 500, 1_800_000_000_000L,
                    List.of(filled(32, 1), filled(32, 2)), Optional.empty(), 0, 0,
                    applied ? Outcome.APPLIED : Outcome.REFUSED, applied ? "" : reason);
            assertThat(HEX.formatHex(decision.encode())).as(name).isEqualTo(vectors.get(name));
            assertThat(DecisionV1.decode(decision.encode())).isEqualTo(decision);
        }
        for (String name : vectors.keySet()) {
            byte[] bytes = name.startsWith("invalid") ? HEX.parseHex(vectors.get(name)) : null;
            if (name.startsWith("invalidCommands.")) {
                assertThatThrownBy(() -> Command.decode(bytes)).as(name).isInstanceOf(IllegalArgumentException.class);
            } else if (name.startsWith("invalidFeatures.")) {
                assertThatThrownBy(() -> PaymentsGovernanceV1.decodeFeatures(bytes)).as(name)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void everyOtherFormIsRefused() {
        List<String> bodies = vectors.keySet().stream().filter(name -> name.startsWith("invalidBodies.")).toList();
        List<String> messages = vectors.keySet().stream().filter(name -> name.startsWith("invalidMessages."))
                .toList();
        assertThat(bodies).hasSize(12);
        assertThat(messages).hasSize(5);
        for (String name : bodies) {
            assertThatThrownBy(() -> TransferBatch.decode(HEX.parseHex(vectors.get(name)))).as(name)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String name : messages) {
            assertThatThrownBy(() -> PaymentsMessageV1.decode(HEX.parseHex(vectors.get(name)))).as(name)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    /** ADR-078 D2: only a TRANSFER_BATCH envelope takes a body above 4,096 bytes. */
    @Test
    void theLargerBodyLimitIsTheBatchsAlone() {
        IntentEnvelopeV1.Domain domain = new IntentEnvelopeV1.Domain(42, 0, "payments-1",
                Hash32.of(filled(32, 0x6c)), "asset-payments");
        IntentEnvelopeV1 batch = envelope(domain, AssetPaymentsContract.TRANSFER_BATCH, 8_192);
        assertThat(IntentEnvelopeV1.decode(batch.encode())).isEqualTo(batch);
        assertThatThrownBy(() -> envelope(domain, AssetPaymentsContract.TRANSFER_BATCH, 8_193))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(envelope(domain, AssetPaymentsContract.TRANSFER, 4_096)).isNotNull();
        assertThatThrownBy(() -> envelope(domain, AssetPaymentsContract.TRANSFER, 4_097))
                .isInstanceOf(IllegalArgumentException.class);
        // The same limit on decoding: rename the action inside encoded bytes of a large body.
        byte[] renamed = batch.encode();
        byte[] action = "TRANSFER_BATCH".getBytes(StandardCharsets.US_ASCII);
        int at = new String(renamed, StandardCharsets.ISO_8859_1).indexOf("TRANSFER_BATCH");
        System.arraycopy("TRANSFER_BATCX".getBytes(StandardCharsets.US_ASCII), 0, renamed, at, action.length);
        assertThatThrownBy(() -> IntentEnvelopeV1.decode(renamed)).isInstanceOf(RuntimeException.class);
    }

    private static IntentEnvelopeV1 envelope(IntentEnvelopeV1.Domain domain, String action, int bodyBytes) {
        // [bytes]: an array header and a three-byte string header, then the filler.
        byte[] body = concat("8159%04x".formatted(bodyBytes - 4), filled(bodyBytes - 4, 7));
        return new IntentEnvelopeV1(domain, action, account(0), new IntentEnvelopeV1.Owner(), filled(16, 1), 1, body);
    }

    private static TransferBatch.Leg leg(int payer, int to, AssetId asset, BigInteger amount) {
        return new TransferBatch.Leg(payer, new Transfer(asset, account(to), amount));
    }

    private static byte[] account(int index) {
        return filled(28, 0xa0 + index);
    }

    private static byte[] filled(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static byte[] concat(String prefixHex, byte[] tail) {
        return HEX.parseHex(prefixHex + HEX.formatHex(tail));
    }

    /** The file's hex strings by name, those of a nested object as {@code object.name}. */
    private static Map<String, String> vectors() {
        String text;
        try (var in = TransferBatchCodecTest.class.getResourceAsStream("/asset-payments/batch-vectors-v1.json")) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
        Map<String, String> out = new LinkedHashMap<>();
        String object = "";
        Matcher line = Pattern.compile("^\\s*\"([^\"]+)\": (?:\"([^\"]*)\"|\\{),?$|^\\s*},?$", Pattern.MULTILINE)
                .matcher(text);
        while (line.find()) {
            if (line.group(1) == null) object = "";
            else if (line.group(2) == null) object = line.group(1) + ".";
            else out.put(object + line.group(1), line.group(2));
        }
        return out;
    }
}
