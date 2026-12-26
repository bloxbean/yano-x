package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies.Transfer;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies.TransferBatch;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.framework.runtime.appchain.parallel.ParallelExecutionMode;
import org.yanoproject.x.framework.runtime.appchain.StateMachineConformance.CorpusMessage;
import org.yanoproject.x.walletauth.BatchPayer;
import org.yanoproject.x.walletauth.BatchSignature;
import org.yanoproject.x.walletauth.CoseSign1Verifier;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsExecutorStoreBenchmark.median;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsExecutorStoreBenchmark.message;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsExecutorStoreBenchmark.pass;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM;

/**
 * ADR-078 T11: how long a block takes to execute and commit on the real state store when it is full of batches (5,000
 * legs in batches of 64, from one and from 16 payers each), against blocks of 1,000 and 5,000 transfers over the same
 * accounts. Not a test; run its {@code main} with the test runtime class path and {@code -Dpayments.parity=false}.
 * Arguments: blocks (5), repetitions (3). Every signature is a wallet's. "New" signatures were not seen before on this
 * node; "known" ones are in its memory, as after admission.
 */
public final class TransferBatchBlockBenchmark {
    private static final int ACCOUNTS = 1_000;
    private static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();

    private TransferBatchBlockBenchmark() {
    }

    public static void main(String[] arguments) {
        int blocks = arguments.length > 0 ? Integer.parseInt(arguments[0]) : 5;
        int repetitions = arguments.length > 1 ? Integer.parseInt(arguments[1]) : 3;
        List<TestWallet> wallets = IntStream.range(0, 2 * ACCOUNTS + 1)
                .mapToObj(AssetPaymentsExecutorBenchmark::wallet).toList();
        List<List<CorpusMessage>> setup = AssetPaymentsExecutorStoreBenchmark.script(ACCOUNTS, 0, 0);
        System.out.printf("ms per block, medians of %d x %d blocks, %d cores%n", repetitions, blocks,
                Runtime.getRuntime().availableProcessors());
        System.out.printf("%-28s %22s %22s %22s%n", "", "serial, new signatures", "serial, known", "8 threads, known");
        List<Double> setups = new ArrayList<>();
        for (int i = 0; i < 4; i++) setups.add(pass(setup, 8, ParallelExecutionMode.OFF)[0] / 2);
        double base = median(setups.subList(1, 4));
        int variant = 0;
        for (String shape : List.of("1,000 transfers", "5,000 transfers", "79 batches, 1 payer each",
                "79 batches, 16 payers each")) {
            List<Double> checked = new ArrayList<>();
            List<Double> serial = new ArrayList<>();
            List<Double> parallel = new ArrayList<>();
            for (int repetition = 0; repetition <= repetitions; repetition++) {
                variant++; // other amounts, so that this repetition's signatures were never seen
                List<List<CorpusMessage>> script = new ArrayList<>(setup);
                for (int block = 0; block < blocks; block++) {
                    script.add(block(shape, wallets, BigInteger.valueOf(variant), 5_000 + block * 5_000));
                }
                // A pass applies the script twice, the second time in the given mode.
                double[] pass = pass(script, 8, ParallelExecutionMode.OFF);
                double first = pass[0];
                int paid = blocks * (shape.startsWith("1") ? 1 : 5) * variant;
                if (pass[2] != AssetPaymentsExecutorStoreBenchmark.FUNDED + paid) {
                    throw new IllegalStateException("not every payment was made: " + pass[2]);
                }
                double known = pass(script, 8, ParallelExecutionMode.OFF)[0] / 2;
                double executor = pass(script, 8, ParallelExecutionMode.ON)[0] - known;
                if (repetition == 0) continue; // a warm-up
                checked.add((first - known - base) / blocks);
                serial.add((known - base) / blocks);
                parallel.add((executor - base) / blocks);
            }
            System.out.printf("%-28s %22.1f %22.1f %22.1f   samples %s%n", shape, median(checked), median(serial),
                    median(parallel), Stream.of(checked, serial, parallel).map(samples -> samples.stream()
                            .map(Math::round).toList()).toList());
        }
    }

    private static List<CorpusMessage> block(String shape, List<TestWallet> wallets, BigInteger amount,
                                             int nonce) {
        List<CorpusMessage> out = new ArrayList<>();
        if (shape.endsWith("transfers")) {
            int count = shape.startsWith("5") ? 5_000 : 1_000;
            for (int i = 0; i < count; i++) {
                out.add(message(wallets.get(i % ACCOUNTS), AssetPaymentsContract.TRANSFER,
                        transfer(wallets.get(ACCOUNTS + i % ACCOUNTS), amount).encode(), nonce + i));
            }
            return out;
        }
        int payers = shape.contains("16") ? 16 : 1;
        int paid = 0;
        for (int batch = 0; paid < AssetPaymentsContract.MAX_BATCH_LEGS_PER_BLOCK; batch++) {
            int legs = Math.min(TransferBatch.MAX_LEGS, AssetPaymentsContract.MAX_BATCH_LEGS_PER_BLOCK - paid);
            Map<TestWallet, Integer> from = new LinkedHashMap<>();
            List<TransferBatch.Leg> body = new ArrayList<>();
            for (int leg = 0; leg < legs; leg++, paid++) {
                TestWallet payer = wallets.get((batch * payers + leg % payers) % ACCOUNTS);
                from.putIfAbsent(payer, from.size());
                body.add(new TransferBatch.Leg(from.get(payer),
                        transfer(wallets.get(ACCOUNTS + paid % ACCOUNTS), amount)));
            }
            out.add(batch(List.copyOf(from.keySet()), body, nonce + batch));
        }
        return out;
    }

    private static Transfer transfer(TestWallet to, BigInteger amount) {
        return new Transfer(USDM, to.accountId(), amount);
    }

    static CorpusMessage batch(List<TestWallet> payers, List<TransferBatch.Leg> legs, int nonce) {
        IntentEnvelopeV1 envelope = PaymentsHarness.envelope(payers.getFirst().accountId(),
                AssetPaymentsContract.TRANSFER_BATCH, OWNER, nonce, AssetPaymentsExecutorStoreBenchmark.NOT_AFTER,
                new TransferBatch(payers.stream().map(payer -> new BatchPayer(payer.accountId(), OWNER)).toList(),
                        legs).encode());
        byte[] bytes = envelope.encode();
        List<BatchSignature> signatures = payers.stream().<BatchSignature>map(payer -> {
            byte[][] cose = payer.signData(bytes);
            return CoseSign1Verifier.detach(cose[0], cose[1], bytes);
        }).toList();
        return new CorpusMessage(AssetPaymentsContract.INTENT_TOPIC,
                new PaymentsMessageV1.Batch(bytes, signatures).encode());
    }
}
