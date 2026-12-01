package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assets.cardano.support.settlement.ExitAppFixtures.*;

/**
 * Where a build's {@code inputTxs} come from: the L1 API's {@code txs/{h}/cbor} first, else the transaction's block
 * over N2N with the body cut out, else the build is refused.
 */
class InputTxsTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final L1.BlockPoint POINT = new L1.BlockPoint(33_397, "43".repeat(32));
    private static Deployment deployment;
    private static ExitAppFixtures.Dedicated world;

    /** A source transaction's body, a block holding it, and a built transaction spending its output 0. */
    private static final byte[] BODY = HEX.parseHex("a3" + "00" + "81" + "825820" + "33".repeat(32) + "00"
            + "01" + "80" + "02" + "1a0001e240");
    private static final Hash32 SOURCE = Hash32.of(Blake2bUtil.blake2bHash256(BODY));
    private static final byte[] BLOCK = Codec.concat(HEX.parseHex("8207" + "85" + "828040" + "81"), BODY,
            HEX.parseHex("81a0" + "a0" + "80"));

    @BeforeAll
    static void world() {
        world = new ExitAppFixtures.Dedicated(TOKEN);
        deployment = TestChain.deployment(TestChain.dedicatedManifest(world), Deployment.EscapeScripts.NONE);
    }

    /** A block source that records each point asked. */
    static final class FakeBlocks implements SourceTxs.Blocks {
        final List<L1.BlockPoint> asked = new ArrayList<>();
        byte[] block = BLOCK;
        boolean down;

        @Override
        public byte[] block(L1.BlockPoint point) {
            asked.add(point);
            if (down) throw new L1.Unavailable("the N2N peer is unreachable: test");
            return block;
        }
    }

    static byte[] spending(Hash32 txId) throws Exception {
        TransactionBody body = TransactionBody.builder().inputs(new ArrayList<>(List.of(new TransactionInput(
                txId.hex(), 0)))).outputs(new ArrayList<>()).fee(BigInteger.valueOf(200_000)).build();
        return Transaction.builder().body(body).build().serialize();
    }

    static ExitPlanner planner(TestChain.FakeL1 l1, Optional<SourceTxs.Blocks> blocks) {
        return new ExitPlanner(deployment, l1, () -> NOW_MS, ExitPlanner.Settings.DEFAULT, blocks);
    }

    static ExitPlanner.Wallet noUtxos() {
        return new ExitPlanner.Wallet(List.of(), FEE_ADDRESS);
    }

    @Test
    void theL1ApiIsAskedFirst() throws Exception {
        TestChain.FakeL1 l1 = new TestChain.FakeL1(world);
        l1.blocks.put(SOURCE, POINT);
        FakeBlocks blocks = new FakeBlocks();

        List<byte[]> served = planner(l1, Optional.of(blocks)).inputTxs(spending(SOURCE), noUtxos());

        assertThat(served).singleElement().isEqualTo(TestChain.sourceCbor(SOURCE));
        assertThat(blocks.asked).isEmpty();
    }

    @Test
    void withoutTxsCborTheBodyIsCutFromTheBlockOverN2nAndCached() throws Exception {
        TestChain.FakeL1 l1 = new TestChain.FakeL1(world);
        l1.servesCbor = false;
        l1.blocks.put(SOURCE, POINT);
        FakeBlocks blocks = new FakeBlocks();
        ExitPlanner planner = planner(l1, Optional.of(blocks));

        List<byte[]> served = planner.inputTxs(spending(SOURCE), noUtxos());

        byte[] expected = Codec.concat(HEX.parseHex("84"), BODY, HEX.parseHex("a0f5f6"));
        assertThat(served).singleElement().isEqualTo(expected);
        assertThat(blocks.asked).containsExactly(POINT);
        assertThat(l1.cborRequests).containsExactly(SOURCE);
        // Element 0 is the body as the block carries it, so the page's check (its hash is the tx id) holds.
        assertThat(Blake2bUtil.blake2bHash256(java.util.Arrays.copyOfRange(served.getFirst(), 1,
                1 + BODY.length))).isEqualTo(SOURCE.bytes());

        assertThat(planner.inputTxs(spending(SOURCE), noUtxos())).singleElement().isEqualTo(expected);
        assertThat(blocks.asked).as("cached by tx id").hasSize(1);
    }

    @Test
    void withoutTxsCborOrAPeerTheBuildIsRefused() throws Exception {
        TestChain.FakeL1 l1 = new TestChain.FakeL1(world);
        l1.servesCbor = false;
        l1.blocks.put(SOURCE, POINT);

        assertThatThrownBy(() -> planner(l1, Optional.empty()).inputTxs(spending(SOURCE), noUtxos()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining(SOURCE.hex())
                .hasMessageContaining("no N2N peer is configured").hasMessageContaining("--n2n");
    }

    @Test
    void whenTheN2nPeerFailsTooTheBuildIsRefused() throws Exception {
        TestChain.FakeL1 l1 = new TestChain.FakeL1(world);
        l1.servesCbor = false;
        l1.blocks.put(SOURCE, POINT);
        FakeBlocks down = new FakeBlocks();
        down.down = true;
        assertThatThrownBy(() -> planner(l1, Optional.of(down)).inputTxs(spending(SOURCE), noUtxos()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("nor the N2N peer served it");

        FakeBlocks wrong = new FakeBlocks();
        wrong.block = HEX.parseHex("8207" + "85" + "828040" + "80" + "80" + "a0" + "80");
        assertThatThrownBy(() -> planner(l1, Optional.of(wrong)).inputTxs(spending(SOURCE), noUtxos()))
                .isInstanceOf(UserExits.Refused.class).hasMessageContaining("nor the N2N peer served it");
        assertThat(wrong.asked).containsExactly(POINT);

        TestChain.FakeL1 unknown = new TestChain.FakeL1(world);
        unknown.servesCbor = false;
        FakeBlocks unasked = new FakeBlocks();
        assertThatThrownBy(() -> planner(unknown, Optional.of(unasked)).inputTxs(spending(SOURCE), noUtxos()))
                .isInstanceOf(UserExits.Refused.class);
        assertThat(unasked.asked).as("no block is known for the transaction").isEmpty();
    }

    @Test
    void theProbeNamesTheSourceInUse() {
        TestChain.FakeL1 l1 = new TestChain.FakeL1(world);
        l1.blocks.put(SOURCE, POINT);
        assertThat(planner(l1, Optional.of(new FakeBlocks())).sources().probe(SOURCE))
                .isEqualTo(SourceTxs.Source.L1_CBOR);
        l1.servesCbor = false;
        assertThat(planner(l1, Optional.of(new FakeBlocks())).sources().probe(SOURCE)).isEqualTo(SourceTxs.Source.N2N);
        assertThat(planner(l1, Optional.empty()).sources().probe(SOURCE)).isEqualTo(SourceTxs.Source.NONE);
    }
}
