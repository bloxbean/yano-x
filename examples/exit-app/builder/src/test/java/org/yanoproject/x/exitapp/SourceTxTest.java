package org.yanoproject.x.exitapp;

import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.CborEncoder;
import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.serializers.BlockSerializer;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.contracts.Hash32;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link SourceTx}: a transaction body cut out of a block as the block's exact bytes. */
class SourceTxTest {
    private static final HexFormat HEX = HexFormat.of();
    /** A devnet transaction; its block (slot 33397) was fetched over N2N block-fetch as {@code [era, block]}. */
    static final Hash32 DEVNET_TX = Hash32.ofHex("dbcdda62cf6a0c9b0b1ec8ea067b1bf098733fa61a5b3c05b6f4f2d50a0f38c1");

    static byte[] devnetBlock() throws IOException {
        try (InputStream in = SourceTxTest.class.getResourceAsStream("/n2n/block-slot-33397.hex")) {
            assertThat(in).as("the captured block").isNotNull();
            return HEX.parseHex(new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim());
        }
    }

    @Test
    void theBodyOfARealBlockHashesToItsTxId() throws Exception {
        byte[] block = devnetBlock();
        byte[] body = SourceTx.body(block, DEVNET_TX);
        assertThat(Blake2bUtil.blake2bHash256(body)).isEqualTo(DEVNET_TX.bytes());
        assertThat(HEX.formatHex(block)).contains(HEX.formatHex(body));

        // Every transaction Yaci finds in the block is cut out with the same id.
        Block parsed = BlockSerializer.INSTANCE.deserialize(block);
        List<String> ids = parsed.getTransactionBodies().stream().map(TransactionBody::getTxHash).toList();
        assertThat(ids).hasSize(2).contains(DEVNET_TX.hex());
        for (String id : ids) {
            assertThat(Blake2bUtil.blake2bHash256(SourceTx.body(block, Hash32.ofHex(id)))).isEqualTo(HEX.parseHex(id));
        }
    }

    @Test
    void theTransactionShapeKeepsTheBodyBytesAsElementZero() throws Exception {
        byte[] body = SourceTx.body(devnetBlock(), DEVNET_TX);
        byte[] tx = SourceTx.transaction(body);
        assertThat(tx[0]).isEqualTo((byte) 0x84);
        assertThat(SourceTx.end(tx, 0, 0)).isEqualTo(tx.length);
        assertThat(SourceTx.end(tx, 1, 0)).isEqualTo(1 + body.length);
        List<DataItem> items = ((Array) CborDecoder.decode(tx).getFirst()).getDataItems();
        assertThat(items).hasSize(4);
    }

    @Test
    void aTag24WrappedBlockIsRead() throws Exception {
        byte[] block = devnetBlock();
        byte[] wrapped = Codec.concat(HEX.parseHex("d81859"), new byte[] {(byte) (block.length >>> 8),
                (byte) block.length}, block);
        assertThat(SourceTx.body(wrapped, DEVNET_TX)).isEqualTo(SourceTx.body(block, DEVNET_TX));
    }

    /**
     * Non-canonical encodings in a synthetic block: indefinite arrays and byte strings, over-long integer heads, a
     * tag. The cut body is the block's bytes, so its hash is the id; a canonical re-encoding would not be.
     */
    @Test
    void nonCanonicalBodiesAreCutExactly() throws Exception {
        byte[] first = HEX.parseHex("b90003" // map of 3, length in two bytes
                + "1800" + "9f" + "825820" + "11".repeat(32) + "1900" + "00" + "ff" // 0: [[id, ix]] indefinite
                + "01" + "81" + "82" + "5f4161416aff" + "1a000f4240" // 1: [[address in chunks, 1000000]]
                + "02" + "1b0000000000000064"); // 2: fee 100 in eight bytes
        byte[] second = HEX.parseHex("a3" + "00" + "d90102" + "81" + "825820" + "22".repeat(32) + "00" // tag 258
                + "01" + "80" + "02" + "1864");
        byte[] block = Codec.concat(HEX.parseHex("8207" + "85" + "828040"), // [era 7, [header,
                HEX.parseHex("9f"), first, second, HEX.parseHex("ff"), // bodies indefinite,
                HEX.parseHex("9fa0a0ff" + "a0" + "80")); // witness sets, aux, invalid]]
        Hash32 firstId = Hash32.of(Blake2bUtil.blake2bHash256(first));
        Hash32 secondId = Hash32.of(Blake2bUtil.blake2bHash256(second));

        assertThat(SourceTx.body(block, firstId)).isEqualTo(first);
        assertThat(SourceTx.body(block, secondId)).isEqualTo(second);
        DataItem decoded = CborDecoder.decode(first).getFirst();
        ByteArrayOutputStream canonical = new ByteArrayOutputStream();
        new CborEncoder(canonical).encode(decoded);
        assertThat(Blake2bUtil.blake2bHash256(canonical.toByteArray())).as("re-encoding changes the id")
                .isNotEqualTo(firstId.bytes());
    }

    @Test
    void aBlockWithoutTheTransactionOrNotABlockIsRefused() throws Exception {
        Hash32 other = Hash32.ofHex("ab".repeat(32));
        assertThatThrownBy(() -> SourceTx.body(devnetBlock(), other)).isInstanceOf(SourceTx.NotFound.class)
                .hasMessageContaining("no transaction body");
        byte[] block = devnetBlock();
        // Cut inside tx_bodies: the bodies cannot be walked.
        int bodiesEnd = SourceTx.end(block, SourceTx.end(block, 3, 0), 0);
        assertThatThrownBy(() -> SourceTx.body(Arrays.copyOf(block, bodiesEnd - 1), DEVNET_TX))
                .isInstanceOf(SourceTx.NotFound.class);
        assertThatThrownBy(() -> SourceTx.body(HEX.parseHex("8201" + "83808080"), DEVNET_TX))
                .isInstanceOf(SourceTx.NotFound.class).hasMessageContaining("Byron");
        assertThatThrownBy(() -> SourceTx.body(HEX.parseHex("a0"), DEVNET_TX)).isInstanceOf(SourceTx.NotFound.class);
        assertThatThrownBy(() -> SourceTx.body(HEX.parseHex("8207" + "83" + "808080"), DEVNET_TX))
                .isInstanceOf(SourceTx.NotFound.class).hasMessageContaining("post-Byron");
        byte[] deep = new byte[SourceTx.MAX_DEPTH + 10];
        Arrays.fill(deep, (byte) 0x81);
        assertThatThrownBy(() -> SourceTx.body(Codec.concat(HEX.parseHex("8207" + "84" + "80" + "81"), deep),
                DEVNET_TX)).isInstanceOf(SourceTx.NotFound.class);
    }

    /**
     * Nothing after {@code tx_bodies} is read: a cut or extended tail (witness sets, auxiliary data, trailing bytes)
     * does not change the body served, whose hash is the id either way.
     */
    @Test
    void whatFollowsTheBodiesIsNotRead() throws Exception {
        byte[] block = devnetBlock();
        byte[] body = SourceTx.body(block, DEVNET_TX);
        assertThat(SourceTx.body(Arrays.copyOf(block, block.length - 7), DEVNET_TX)).isEqualTo(body);
        assertThat(SourceTx.body(Codec.concat(block, HEX.parseHex("00")), DEVNET_TX)).isEqualTo(body);
    }

    /**
     * The captured block rebuilt with the other transaction's witness set and auxiliary data nested 300 deep, deeper
     * than {@link SourceTx#MAX_DEPTH}: the target body is still served, plain and tag-24 wrapped.
     */
    @Test
    void anotherTransactionsDeeplyNestedWitnessesAndMetadataDoNotHideTheBody() throws Exception {
        byte[] block = devnetBlock();
        assertThat(HEX.formatHex(block, 0, 3)).as("[era, [5 fields").isEqualTo("820785");
        int bodiesEnd = SourceTx.end(block, SourceTx.end(block, 3, 0), 0);
        List<String> ids = BlockSerializer.INSTANCE.deserialize(block).getTransactionBodies().stream()
                .map(TransactionBody::getTxHash).toList();
        int other = ids.indexOf(ids.stream().filter(id -> !id.equals(DEVNET_TX.hex())).findFirst().orElseThrow());
        int target = ids.indexOf(DEVNET_TX.hex());
        String deep = "81".repeat(300) + "00";
        String[] witnesses = new String[2];
        witnesses[target] = "a0";
        witnesses[other] = "a1" + "04" + deep; // plutus_data nested 300 deep
        String aux = "a1" + "0" + other + "a1" + "1902a2" + deep; // {other: {674: deep metadata}}
        byte[] rebuilt = Codec.concat(Arrays.copyOfRange(block, 0, bodiesEnd),
                HEX.parseHex("82" + witnesses[0] + witnesses[1] + aux + "80"));

        assertThatThrownBy(() -> SourceTx.end(rebuilt, 0, 0)).as("the whole block is deeper than the limit")
                .isInstanceOf(IllegalArgumentException.class);
        byte[] body = SourceTx.body(rebuilt, DEVNET_TX);
        assertThat(Blake2bUtil.blake2bHash256(body)).isEqualTo(DEVNET_TX.bytes());
        assertThat(body).isEqualTo(SourceTx.body(block, DEVNET_TX));
        byte[] wrapped = Codec.concat(HEX.parseHex("d8185a"), ByteBuffer.allocate(4).putInt(rebuilt.length)
                .array(), rebuilt);
        assertThat(SourceTx.body(wrapped, DEVNET_TX)).isEqualTo(body);
    }
}
