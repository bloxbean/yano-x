package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies.Transfer;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies.TransferBatch;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.walletauth.BatchPayer;
import org.yanoproject.x.walletauth.BatchSignature;
import org.yanoproject.x.walletauth.CoseSign1Verifier;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.ADA_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.Message;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;

/** ADR-078: batches built as clients build them, over a ledger with issuer controls on USDM. */
final class BatchFixture {
    /** How one payer of a batch signs: its owner's wallet, or a session key under a grant. */
    record Signer(TestWallet account, TestWallet owner, Hash32 grantId, byte[] sessionSeed) {
        static Signer owner(TestWallet wallet) {
            return new Signer(wallet, wallet, null, null);
        }

        /** {@code account}, whose registered owner is now {@code owner}. */
        static Signer owner(TestWallet account, TestWallet owner) {
            return new Signer(account, owner, null, null);
        }

        static Signer session(TestWallet account, Hash32 grantId, byte[] seed) {
            return new Signer(account, null, grantId, seed);
        }

        BatchPayer payer() {
            return new BatchPayer(account.accountId(), grantId == null ? new IntentEnvelopeV1.Owner()
                    : new IntentEnvelopeV1.Session(grantId));
        }

        BatchSignature sign(byte[] envelope) {
            if (grantId != null) return new BatchSignature.Session(WalletEd25519.sign(envelope, sessionSeed));
            byte[][] cose = owner.signData(envelope);
            return CoseSign1Verifier.detach(cose[0], cose[1], envelope);
        }
    }

    record Pay(Signer from, TestWallet to, AssetId asset, long amount) {
        Transfer transfer() {
            return new Transfer(asset, to.accountId(), BigInteger.valueOf(amount));
        }
    }

    /** A batch, signed by its payers in order. */
    record Signed(IntentEnvelopeV1 envelope, List<Signer> payers) {
        List<BatchSignature> signatures() {
            byte[] bytes = envelope.encode();
            return payers.stream().map(payer -> payer.sign(bytes)).toList();
        }

        Message message() {
            return with(signatures());
        }

        Message with(List<BatchSignature> signatures) {
            return PaymentsHarness.intent(new PaymentsMessageV1.Batch(envelope.encode(), signatures));
        }
    }

    final ControlsFixture.Ledger ledger;
    final PaymentsHarness harness;

    BatchFixture() {
        this(0);
    }

    /** With {@code threads}, every block is applied under the parallel executor. */
    BatchFixture(int threads) {
        this(ControlsFixture.settings(), threads);
    }

    BatchFixture(Map<String, String> settings, int threads) {
        ledger = new ControlsFixture.Ledger(settings);
        harness = ledger.ledger.withoutReference();
        harness.executorThreads = threads;
    }

    void fund(TestWallet... wallets) {
        ledger.register(wallets);
        for (TestWallet wallet : wallets) {
            List<Message> deposits = new ArrayList<>(List.of(ledger.usdm(wallet, 1_000)));
            deposits.addAll(List.of(ledger.ada(wallet, 10_000_000)));
            ledger.block(deposits.toArray(Message[]::new));
        }
    }

    Signed batch(Pay... legs) {
        return batch(ledger.now() + 600_000, legs);
    }

    Signed batch(long notAfterMs, Pay... legs) {
        List<Signer> payers = Arrays.stream(legs).map(Pay::from).distinct().toList();
        TransferBatch body = new TransferBatch(payers.stream().map(Signer::payer).toList(), Arrays.stream(legs)
                .map(leg -> new TransferBatch.Leg(payers.indexOf(leg.from()), leg.transfer())).toList());
        BatchPayer first = body.payers().getFirst();
        return new Signed(PaymentsHarness.envelope(first.accountId(), AssetPaymentsContract.TRANSFER_BATCH,
                first.authorizer(), ++ledger.chain.nonce, notAfterMs, body.encode()), payers);
    }

    /** The same payment as an intent of its own. */
    Message single(Pay pay) {
        return PaymentsHarness.intent(single(pay, singleEnvelope(pay)));
    }

    IntentEnvelopeV1 singleEnvelope(Pay pay) {
        return PaymentsHarness.envelope(pay.from().account().accountId(), AssetPaymentsContract.TRANSFER,
                pay.from().payer().authorizer(), ++ledger.chain.nonce, ledger.now() + 600_000,
                pay.transfer().encode());
    }

    static PaymentsMessageV1 single(Pay pay, IntentEnvelopeV1 envelope) {
        return pay.from().grantId() == null ? PaymentsHarness.owner(pay.from().owner(), envelope)
                : PaymentsHarness.session(pay.from().sessionSeed(), envelope);
    }

    /** Applies one batch in its own block; returns its receipt's reason ("" accepted, "<no receipt>" none). */
    String run(Signed batch) {
        ledger.block(batch.message());
        return ledger.chain.reason(batch.envelope());
    }

    /** A session of {@code wallet} for {@code actions}: per payment and cumulative limits on USDM, wide ones on ADA. */
    Signer session(TestWallet wallet, int seedByte, long perPayment, long cumulative, String... actions) {
        return session(wallet, seedByte, perPayment, cumulative, ledger.now() + 3_600_000, List.of(), actions);
    }

    Signer session(TestWallet wallet, int seedByte, long perPayment, long cumulative, long notAfterMs,
                   List<byte[]> recipients, String... actions) {
        Grant grant = grant(wallet, seedByte, perPayment, cumulative, notAfterMs, recipients, actions);
        ledger.block(grant.message());
        assertThat(ledger.chain.reason(grant.envelope())).isEmpty();
        return grant.signer();
    }

    /** A grant not yet in a block, and the session it authorizes. */
    record Grant(Signer signer, IntentEnvelopeV1 envelope, Message message) {
    }

    Grant grant(TestWallet wallet, int seedByte, long perPayment, long cumulative, long notAfterMs,
                List<byte[]> recipients, String... actions) {
        byte[] seed = PaymentsHarness.filled(32, seedByte);
        IntentEnvelopeV1 grant = ledger.chain.env(wallet, WalletAuthorizer.AUTHORIZE_SESSION,
                new PaymentsBodies.AuthorizeSession(KeyGenUtil.getPublicKeyFromPrivateKey(seed), List.of(actions),
                        List.of(new SessionGrantV1.Limit(USDM_VAULT, BigInteger.valueOf(perPayment),
                                BigInteger.valueOf(cumulative)), new SessionGrantV1.Limit(ADA_VAULT,
                                BigInteger.valueOf(5_000_000), BigInteger.valueOf(50_000_000))), recipients,
                        notAfterMs).encode());
        return new Grant(Signer.session(wallet, PaymentsHarness.intentId(grant), seed), grant,
                PaymentsHarness.intent(PaymentsHarness.owner(wallet, grant)));
    }

    /** The whole state except the replay window's keys. */
    Map<String, String> payments() {
        String window = java.util.HexFormat.of().formatHex("ap/rw/".getBytes(
                java.nio.charset.StandardCharsets.US_ASCII));
        Map<String, String> out = new LinkedHashMap<>();
        harness.state.forEach((key, value) -> {
            if (!key.startsWith(window)) out.put(key, java.util.HexFormat.of().formatHex(value));
        });
        return out;
    }

    Map<String, Long> counters() {
        return AssetPaymentsExecutorParityTest.counters((AssetPaymentsStateMachine) harness.machine);
    }
}
