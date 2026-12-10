package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AuthScheme;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.framework.runtime.appchain.ChainedExecutionHarness;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.lovelace;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.output;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.token;
import static org.yanoproject.x.assetpayments.ledger.AssetPaymentsStateMachineTest.transferBody;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-069 T1 on the payments ledger, the gate of its opt-in (D9, r6): the same payment blocks are executed and
 * committed serially and chained (N+1 on a candidate chained on N's prepared commit, then N and N+1 committed), through
 * the production system-input kernel and commit path. Block by block the two chains must stage the same operations,
 * including receipts (outcome records) and the outcome index, and end with byte-identical stores.
 *
 * <p>The pairs read and write the same balances in N and N+1, refuse an overdraw and a replay, reserve a withdrawal
 * and register accounts. A block carrying deposits is never speculated across (D4.2); the harness then runs serially,
 * as the engine would.</p>
 */
class AssetPaymentsChainedParityTest {
    static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();
    static final long EXPIRY = T0 + 600_000;

    @TempDir
    Path directory;

    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final TestWallet carol = TestWallet.of(3);
    final AssetPaymentsStateMachineTest deposits = new AssetPaymentsStateMachineTest();
    int nonce = 70_000;
    long sequence;

    IntentEnvelopeV1 env(TestWallet wallet, String action, byte[] body) {
        return envelope(wallet.accountId(), action, OWNER, ++nonce, EXPIRY, body);
    }

    Message transfer(TestWallet from, TestWallet to, long amount) {
        return intent(owner(from, env(from, AssetPaymentsContract.TRANSFER, transferBody(USDM, to, amount))));
    }

    Message register(TestWallet wallet) {
        return intent(owner(wallet, env(wallet, WalletAuthorizer.REGISTER_ACCOUNT, PaymentsBodies.REGISTER_ACCOUNT)));
    }

    /** The messages a block carries, numbered as {@link PaymentsHarness} numbers them. */
    List<AppMessage> messages(Message... messages) {
        List<AppMessage> appMessages = new ArrayList<>();
        for (Message message : messages) {
            long seq = ++sequence;
            appMessages.add(AppMessage.builder()
                    .messageId(AppMessage.computeMessageId(CHAIN, message.topic(), message.sender(), seq,
                            4_000_000_000L, message.body()))
                    .chainId(CHAIN).topic(message.topic()).sender(message.sender()).senderSeq(seq)
                    .expiresAt(4_000_000_000L).body(message.body())
                    .authScheme(AuthScheme.ED25519.getValue()).authProof(new byte[64]).build());
        }
        return appMessages;
    }

    static BigInteger balance(ChainedExecutionHarness harness, TestWallet wallet) {
        return harness.serialState(KEYS.exitLeafKey(USDM_VAULT, wallet.accountId()))
                .map(org.yanoproject.x.assets.contracts.ExitLeafV1::decode)
                .map(org.yanoproject.x.assets.contracts.ExitLeafV1::amount).orElse(BigInteger.ZERO);
    }

    @Test
    void chainedExecutionEqualsSerialExecutionBlockByBlock() {
        Map<String, String> settings = PaymentsHarness.settings();
        try (ChainedExecutionHarness harness = new ChainedExecutionHarness(directory,
                () -> PaymentsHarness.machine(settings), settings)) {
            harness.block(T0, messages(register(alice), register(bob), register(carol)));
            // Deposits are L1 observations: the pair runs serially (D4.2), and the barrier names the reason.
            assertThat(harness.pair(T0 + 1_000, messages(deposits.l1(
                            output(USDM_ADDRESS, alice, lovelace(1_500_000), token(USDM, 100)),
                            output(USDM_ADDRESS, bob, lovelace(1_500_000), token(USDM, 50)))),
                    T0 + 2_000, messages(transfer(alice, bob, 10))))
                    .contains("observation-inputs");

            // The same balances in N and N+1, both directions, and a refused overdraw in the child.
            assertThat(harness.pair(T0 + 3_000, messages(transfer(alice, bob, 7), transfer(bob, alice, 3)),
                    T0 + 4_000, messages(transfer(alice, bob, 5), transfer(bob, carol, 2),
                            transfer(carol, alice, 1_000))))
                    .as("transfers are plain").isEmpty();
            // A withdrawal reserved in N, and the same account spending in N+1; a replayed intent refused.
            Message replayed = transfer(bob, alice, 1);
            assertThat(harness.pair(T0 + 5_000, messages(intent(owner(alice, env(alice,
                                    AssetPaymentsContract.REQUEST_WITHDRAWAL, new PaymentsBodies.RequestWithdrawal(
                                            USDM_VAULT, alice.address(), BigInteger.valueOf(20),
                                            BigInteger.valueOf(1_000_000)).encode()))), replayed),
                    T0 + 6_000, messages(transfer(alice, carol, 4), replayed, register(TestWallet.of(4)))))
                    .isEmpty();
            // Many intents in both blocks, every pair of accounts.
            List<Message> parent = new ArrayList<>();
            List<Message> child = new ArrayList<>();
            TestWallet[] wallets = {alice, bob, carol};
            for (int round = 0; round < 6; round++) {
                for (TestWallet from : wallets) {
                    for (TestWallet to : wallets) {
                        if (from != to) {
                            (round % 2 == 0 ? parent : child).add(transfer(from, to, 1));
                        }
                    }
                }
            }
            assertThat(harness.pair(T0 + 7_000, messages(parent.toArray(Message[]::new)),
                    T0 + 8_000, messages(child.toArray(Message[]::new)))).isEmpty();
            // The payments really moved: the deposits credited and the transfers changed every balance.
            assertThat(balance(harness, alice)).isPositive().isLessThan(BigInteger.valueOf(100));
            assertThat(balance(harness, bob)).isPositive();
            assertThat(balance(harness, carol)).isPositive();
            harness.assertSameHeights();
            harness.closeAndCompareStores();
        }
    }
}
