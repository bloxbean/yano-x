package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies.Transfer;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies.TransferBatch;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance.CorpusMessage;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.KEYS;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;

/**
 * ADR-078 T5 on the production commit path: blocks of conflicting batches, transfers and replays have the same state
 * root at every height in serial and in parallel execution and after a restart.
 */
class TransferBatchConformanceTest {
    private static final int ACCOUNTS = 6;
    private static final int PER_BLOCK = 70;

    @Test
    void conflictingBatchesAndTransfersHaveTheSameRootsSeriallyInParallelAndAfterARestart() {
        List<TestWallet> wallets = IntStream.range(0, 2 * ACCOUNTS + 1)
                .mapToObj(AssetPaymentsExecutorBenchmark::wallet).toList();
        List<List<CorpusMessage>> script = AssetPaymentsExecutorStoreBenchmark.script(ACCOUNTS, 0, 0);
        Random random = new Random(78);
        int nonce = 1_000;
        for (int block = 0; block < 4; block++) {
            List<CorpusMessage> messages = new ArrayList<>();
            for (int i = 0; i < PER_BLOCK - 1; i++) {
                int from = random.nextInt(ACCOUNTS);
                int other = (from + 1 + random.nextInt(ACCOUNTS - 1)) % ACCOUNTS;
                // Each account holds 1,000,000,000, so that many of these are refused at some leg.
                long amount = 1 + random.nextInt(700_000_000);
                messages.add(random.nextBoolean()
                        ? AssetPaymentsExecutorStoreBenchmark.message(wallets.get(from), AssetPaymentsContract.TRANSFER,
                        transfer(wallets.get(other), amount).encode(), nonce++)
                        : TransferBatchBlockBenchmark.batch(List.of(wallets.get(from), wallets.get(other)), List.of(
                        new TransferBatch.Leg(0, transfer(wallets.get(other), amount)),
                        new TransferBatch.Leg(1, transfer(wallets.get(from), amount / 2)),
                        new TransferBatch.Leg(0, transfer(wallets.get(ACCOUNTS + 1), 1))), nonce++));
            }
            messages.add(30, messages.get(3)); // a replay
            script.add(messages);
        }
        StateMachineConformance.Result result = StateMachineConformance.builder(
                        new AssetPaymentsIngressConformanceTest.StableChainProvider())
                .chainId(CHAIN).settings(PaymentsHarness.settings())
                .blocks(script.size()).messagesPerBlock(PER_BLOCK)
                .runs(3).parallelThreads(4, 4, 8)
                .parallelModes(ParallelExecutionMode.OFF, ParallelExecutionMode.ON, ParallelExecutionMode.ON)
                .stateProbe("paid by batches only", KEYS.exitLeafKey(USDM_VAULT, wallets.get(ACCOUNTS + 1).accountId()))
                .restartAtHeight(4)
                .messageGenerator((height, index, ignored) -> {
                    List<CorpusMessage> planned = script.get((int) height - 1);
                    return index < planned.size() ? planned.get(index)
                            : new CorpusMessage("noop", new byte[] {(byte) index});
                })
                .run();
        assertThat(result.deterministic()).as(result.describeDivergence()).isTrue();
        String leaf = result.outcomesPerRun().getLast().get((long) script.size()).stateValues()
                .get("paid by batches only");
        long accepted = ExitLeafV1.decode(HexFormat.of().parseHex(leaf)).amount().longValueExact() - 1_000_000_000L;
        long batches = script.stream().skip(2).flatMap(List::stream)
                .filter(message -> message.body()[2] == 3).distinct().count();
        assertThat(accepted).isBetween(10L, batches - 10); // both outcomes were exercised
    }

    private static Transfer transfer(TestWallet to, long amount) {
        return new Transfer(USDM, to.accountId(), BigInteger.valueOf(amount));
    }
}
