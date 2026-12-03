package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.model.Amount;
import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.gateway.AssetVaultDepositObserverProvider;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observer;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;
import org.yanoproject.x.walletauth.WalletSignatureBatch;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-059 D13 §1: a block's wallet signatures are verified in parallel before the ordered rules, and the block's
 * outcome is the one checking them one by one gives. The harness's parity check applies every block to the frozen
 * reference machine too, which verifies each signature in order, and compares their writes, receipts and state.
 */
class AssetPaymentsWalletSignatureBatchTest {
    private static final IntentEnvelopeV1.Owner OWNER = new IntentEnvelopeV1.Owner();
    private static final long EXPIRY = T0 + 60_000;

    private final TestWallet alice = TestWallet.of(1);
    private final TestWallet bob = TestWallet.of(2);
    private final L1Observer observer = new AssetVaultDepositObserverProvider().create(OBSERVER, observerSettings());
    private int nonce;

    @Test
    void aParallelCheckedBlockDecidesEveryIntentAsTheOrderedRulesDo() {
        Scenario first = new Scenario();
        Scenario second = new Scenario();
        assertThat(first.batched).isGreaterThanOrEqualTo(WalletSignatureBatch.PARALLEL_THRESHOLD);

        first.valid.forEach(envelope -> assertThat(first.ledger.receipt(envelope).orElseThrow().outcome())
                .isEqualTo(PaymentsRecords.Outcome.ACCEPTED));
        first.forged.forEach(envelope -> assertThat(first.ledger.receipt(envelope)).isEmpty());
        assertThat(first.ledger.balance(USDM_VAULT, bob)).isEqualTo(BigInteger.valueOf(first.valid.size() - 1));
        // The same block on another ledger: the same state, whatever order the parallel checks finished in.
        assertThat(second.ledger.digest()).isEqualTo(first.ledger.digest());
    }

    /** A funded account with a session grant, then one block of intents valid and forged. */
    private final class Scenario {
        final PaymentsHarness ledger = new PaymentsHarness();
        final List<IntentEnvelopeV1> valid = new ArrayList<>();
        final List<IntentEnvelopeV1> forged = new ArrayList<>();
        final int batched;

        Scenario() {
            nonce = 0;
            ledger.block(T0, register(alice), register(bob));
            ledger.block(T0 + 1_000, deposit(alice, 1_000));
            byte[] sessionSeed = HexFormat.of().parseHex("33".repeat(32));
            IntentEnvelopeV1 grantIntent = grantIntent(sessionSeed);
            ledger.block(T0 + 2_000, intent(owner(alice, grantIntent)));
            Hash32 grant = intentId(grantIntent);

            byte[] laterSeed = HexFormat.of().parseHex("44".repeat(32));
            IntentEnvelopeV1 laterGrant = grantIntent(laterSeed);
            IntentEnvelopeV1.Session later = new IntentEnvelopeV1.Session(intentId(laterGrant));
            IntentEnvelopeV1.Session session = new IntentEnvelopeV1.Session(grant);
            byte[] otherSeed = HexFormat.of().parseHex("55".repeat(32));

            List<Message> block = new ArrayList<>();
            // A grant authorized in this block: the signatures under it are not batched and are verified in order.
            block.add(intent(owner(alice, laterGrant)));
            valid.add(laterGrant);
            for (int i = 0; i < 80; i++) {
                IntentEnvelopeV1 pay = transfer(session, 1);
                block.add(intent(session(sessionSeed, pay)));
                valid.add(pay);
            }
            for (int i = 0; i < 10; i++) {
                IntentEnvelopeV1 pay = transfer(session, 1);
                PaymentsMessageV1.Session signed = session(sessionSeed, pay);
                byte[] signature = signed.signature();
                signature[i % 64] ^= 1;
                block.add(intent(new PaymentsMessageV1.Session(signed.envelope(), signature)));
                forged.add(pay);
                IntentEnvelopeV1 wrongKey = transfer(session, 1);
                block.add(intent(session(otherSeed, wrongKey)));
                forged.add(wrongKey);
            }
            // Validly signed but expired at the block's time: refused before its signature, not checked ahead.
            IntentEnvelopeV1 expired = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER, session, ++nonce,
                    T0 + 2_500, transferBody(bob, 1));
            block.add(intent(session(sessionSeed, expired)));
            forged.add(expired);
            for (int i = 0; i < 5; i++) {
                IntentEnvelopeV1 pay = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER, OWNER, ++nonce,
                        EXPIRY, transferBody(bob, 1));
                block.add(intent(owner(alice, pay)));
                valid.add(pay);
                IntentEnvelopeV1 forgedPay = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER, OWNER,
                        ++nonce, EXPIRY, transferBody(bob, 1));
                PaymentsMessageV1.Owner signed = owner(alice, forgedPay);
                byte[] sign1 = signed.coseSign1();
                sign1[sign1.length - 1 - i] ^= 1;
                block.add(intent(new PaymentsMessageV1.Owner(sign1, signed.coseKey())));
                forged.add(forgedPay);
            }
            for (int i = 0; i < 10; i++) {
                IntentEnvelopeV1 pay = transfer(later, 1);
                block.add(intent(session(laterSeed, pay)));
                valid.add(pay);
            }
            batched = 80 + 20 + 10 + 1;
            ledger.block(T0 + 3_000, block.toArray(Message[]::new));
        }
    }

    private Message register(TestWallet wallet) {
        return intent(owner(wallet, envelope(wallet.accountId(), WalletAuthorizer.REGISTER_ACCOUNT, OWNER, ++nonce,
                EXPIRY, PaymentsBodies.REGISTER_ACCOUNT)));
    }

    private IntentEnvelopeV1 grantIntent(byte[] sessionSeed) {
        byte[] sessionKey = KeyGenUtil.getPublicKeyFromPrivateKey(sessionSeed);
        return envelope(alice.accountId(), WalletAuthorizer.AUTHORIZE_SESSION, OWNER, ++nonce, EXPIRY,
                new PaymentsBodies.AuthorizeSession(sessionKey, List.of(AssetPaymentsContract.TRANSFER),
                        List.of(new SessionGrantV1.Limit(USDM_VAULT, BigInteger.TEN, BigInteger.valueOf(10_000))),
                        List.of(), T0 + 50_000).encode());
    }

    private IntentEnvelopeV1 transfer(IntentEnvelopeV1.Session who, long amount) {
        return envelope(alice.accountId(), AssetPaymentsContract.TRANSFER, who, ++nonce, EXPIRY,
                transferBody(bob, amount));
    }

    private static byte[] transferBody(TestWallet to, long amount) {
        return new PaymentsBodies.Transfer(USDM, to.accountId(), BigInteger.valueOf(amount)).encode();
    }

    private Message deposit(TestWallet beneficiary, long tokens) {
        String datum = HexFormat.of().formatHex(new DepositDatumV1(beneficiary.accountId(), beneficiary.address(),
                beneficiary.keyHash()).encode());
        String policy = HexFormat.of().formatHex(USDM.policyId());
        TransactionOutput output = TransactionOutput.builder().address(USDM_ADDRESS).amounts(List.of(
                Amount.builder().unit("lovelace").quantity(BigInteger.valueOf(1_500_000)).build(),
                Amount.builder().unit(policy + "." + HexFormat.of().formatHex(USDM.assetName())).policyId(policy)
                        .assetNameBytes(USDM.assetName()).quantity(BigInteger.valueOf(tokens)).build()))
                .inlineDatum(datum).build();
        TransactionBody tx = TransactionBody.builder().txHash("40".repeat(32)).outputs(List.of(output)).build();
        return observer.observe(1_000, filled(32, 0xb1), Block.builder().transactionBodies(List.of(tx)).build())
                .stream().map(PaymentsHarness::deposit).findFirst().orElseThrow();
    }
}
