package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.FreezeAccount;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1.PauseTransfers;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies.TransferBatch;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.ledger.BatchFixture.Pay;
import org.yanoproject.x.assetpayments.ledger.BatchFixture.Signed;
import org.yanoproject.x.assetpayments.ledger.BatchFixture.Signer;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.topics.TopicRefusal;
import org.yanoproject.x.walletauth.BatchSignature;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.FREEZER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.PAUSER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.REASON;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.ADA_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.INTENT_DOMAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.Message;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.intent;

/** ADR-078 T2-T6: who may authorize a batch, that its legs pay as transfers do or not at all, and the leg budget. */
class TransferBatchTest {
    private static final String BATCH = AssetPaymentsContract.TRANSFER_BATCH;
    private static final String TRANSFER = AssetPaymentsContract.TRANSFER;
    private static final String NONE = "<no receipt>";

    private final TestWallet alice = TestWallet.of(1);
    private final TestWallet bob = TestWallet.of(2);
    private final TestWallet carol = TestWallet.of(3);
    private final TestWallet ghost = TestWallet.of(9);

    // ------------------------------------------------------------------ the swap and the payout

    @Test
    void aSwapMovesBothSidesInOneIntent() {
        BatchFixture fixture = funded();
        Signed swap = fixture.batch(new Pay(Signer.owner(alice), bob, USDM, 100),
                new Pay(Signer.owner(bob), alice, AssetId.ADA, 2_000_000));
        assertThat(fixture.run(swap)).isEmpty();
        assertThat(balances(fixture, alice)).containsExactly(900L, 12_000_000L);
        assertThat(balances(fixture, bob)).containsExactly(1_100L, 8_000_000L);
        PaymentsRecords.ReceiptV1 receipt = fixture.harness.receipt(swap.envelope()).orElseThrow();
        assertThat(receipt.outcome()).isEqualTo(PaymentsRecords.Outcome.ACCEPTED);
        assertThat(receipt.accountId()).isEqualTo(alice.accountId());
        assertThat(receipt.asset()).isEmpty();
        assertThat(receipt.amount()).isZero();
        fixture.harness.checkInvariants();
        // Single use, as a whole.
        Map<String, String> before = fixture.payments();
        fixture.ledger.block(swap.message());
        assertThat(fixture.payments()).isEqualTo(before);
        assertThat(fixture.counters()).containsEntry("intents.replayed", 1L)
                .containsEntry("intents.accepted.TRANSFER_BATCH", 1L);
    }

    @Test
    void aLegSpendsWhatAnEarlierLegReceived() {
        BatchFixture fixture = funded();
        fixture.ledger.register(ghost);
        Signer middle = Signer.owner(ghost);
        assertThat(fixture.run(fixture.batch(new Pay(Signer.owner(alice), ghost, USDM, 300),
                new Pay(middle, bob, USDM, 250)))).isEmpty();
        assertThat(balances(fixture, ghost)).containsExactly(50L, 0L);
        // In the other order the first leg has nothing to spend, and nothing happens.
        assertThat(fixture.run(fixture.batch(new Pay(middle, bob, USDM, 250),
                new Pay(Signer.owner(alice), ghost, USDM, 300)))).isEqualTo("INSUFFICIENT_BALANCE#1");
        assertThat(balances(fixture, ghost)).containsExactly(50L, 0L);
    }

    // ------------------------------------------------------------------ T2: authorization

    @Test
    void aBatchNotSignedByEveryPayerWritesNothingAndLeavesItsIdUsable() {
        BatchFixture fixture = funded();
        Signer session = fixture.session(bob, 0x41, 500, 1_000, BATCH);
        Signed batch = fixture.batch(new Pay(Signer.owner(alice), bob, USDM, 10), new Pay(session, carol, USDM, 5),
                new Pay(Signer.owner(carol), alice, AssetId.ADA, 7));
        byte[] bytes = batch.envelope().encode();
        List<BatchSignature> good = batch.signatures();
        byte[] otherBytes = fixture.batch(new Pay(Signer.owner(alice), bob, USDM, 11),
                new Pay(Signer.owner(carol), alice, AssetId.ADA, 7)).envelope().encode();
        Map<String, List<BatchSignature>> refused = new LinkedHashMap<>();
        refused.put("the first missing", List.of(good.get(1), good.get(2)));
        refused.put("the middle one missing", List.of(good.get(0), good.get(2)));
        refused.put("the last missing", List.of(good.get(0), good.get(1)));
        refused.put("one extra", List.of(good.get(0), good.get(1), good.get(2), good.get(2)));
        refused.put("two swapped", List.of(good.get(2), good.get(1), good.get(0)));
        refused.put("another account's signature", List.of(good.get(0), good.get(1), Signer.owner(bob).sign(bytes)));
        refused.put("over other bytes", List.of(good.get(0), good.get(1), Signer.owner(carol).sign(otherBytes)));
        refused.put("a session over other bytes", List.of(good.get(0), session.sign(otherBytes), good.get(2)));
        refused.put("an owner's entry for a session payer", List.of(good.get(0), Signer.owner(bob).sign(bytes),
                good.get(2)));
        refused.put("a session's entry for an owner payer", List.of(good.get(0), good.get(1), good.get(1)));
        refused.put("the owner's key as a session key", List.of(good.get(0),
                new BatchSignature.Session(WalletEd25519.sign(bytes, seed(bob))), good.get(2)));
        Map<String, String> before = fixture.payments();
        refused.forEach((name, signatures) -> {
            fixture.ledger.block(batch.with(signatures));
            assertThat(fixture.ledger.chain.reason(batch.envelope())).as(name).isEqualTo(NONE);
            assertThat(fixture.payments()).as(name).isEqualTo(before);
        });
        // The first payer's own signature, alone in the message of a single intent, cannot use up the id either.
        fixture.ledger.block(intent(PaymentsHarness.owner(alice, batch.envelope())));
        assertThat(fixture.payments()).isEqualTo(before);
        assertThat(fixture.run(batch)).isEmpty();
    }

    @Test
    void aBatchTravelsOnlyInItsOwnMessageKindAndThatKindCarriesNothingElse() {
        BatchFixture fixture = funded();
        Signer session = fixture.session(alice, 0x41, 500, 1_000, BATCH, TRANSFER);
        Signed byOwner = fixture.batch(new Pay(Signer.owner(alice), bob, USDM, 1),
                new Pay(Signer.owner(alice), carol, USDM, 1));
        Signed bySession = fixture.batch(new Pay(session, bob, USDM, 1), new Pay(session, carol, USDM, 1));
        Pay pay = new Pay(Signer.owner(alice), bob, USDM, 1);
        IntentEnvelopeV1 single = fixture.singleEnvelope(pay);
        List<Message> wrong = List.of(
                intent(PaymentsHarness.owner(alice, byOwner.envelope())),
                intent(PaymentsHarness.session(session.sessionSeed(), bySession.envelope())),
                intent(PaymentsHarness.rotation(alice, bob, byOwner.envelope())),
                intent(new PaymentsMessageV1.Batch(single.encode(), List.of(Signer.owner(alice)
                        .sign(single.encode())))));
        Map<String, String> before = fixture.payments();
        for (Message message : wrong) {
            assertThat(fixture.harness.machine.validate(message(message)).isAccepted()).isFalse();
            fixture.ledger.block(message);
            assertThat(fixture.payments()).isEqualTo(before);
        }
        // Another action with a batch's body in kind 3 is refused before any signature is checked.
        IntentEnvelopeV1 asTransfer = new IntentEnvelopeV1(INTENT_DOMAIN, TRANSFER, alice.accountId(),
                new IntentEnvelopeV1.Owner(), filled(16, 0x3f), byOwner.envelope().notAfterMs(),
                byOwner.envelope().body());
        Message disguised = new Signed(asTransfer, byOwner.payers()).message();
        long checked = WalletEd25519.computedVerdicts();
        assertThat(fixture.harness.machine.validate(message(disguised)).isAccepted()).isFalse();
        assertThat(WalletEd25519.computedVerdicts()).isEqualTo(checked);
        assertThat(fixture.run(byOwner)).isEmpty();
        assertThat(fixture.run(bySession)).isEmpty();
        fixture.ledger.block(intent(BatchFixture.single(pay, single)));
        assertThat(fixture.ledger.chain.reason(single)).isEmpty();
    }

    @Test
    void theEnvelopeMustBeForThisChainUnexpiredAndNameTheFirstPayer() {
        BatchFixture fixture = funded();
        Pay[] legs = {new Pay(Signer.owner(alice), bob, USDM, 1), new Pay(Signer.owner(bob), alice, USDM, 1)};
        Signed good = fixture.batch(legs);
        IntentEnvelopeV1 at = good.envelope();
        IntentEnvelopeV1.Domain d = INTENT_DOMAIN;
        List<IntentEnvelopeV1> wrong = new ArrayList<>();
        for (IntentEnvelopeV1.Domain domain : List.of(
                new IntentEnvelopeV1.Domain(d.networkMagic() + 1, 0, d.chainId(), d.genesisId(), d.applicationId()),
                new IntentEnvelopeV1.Domain(d.networkMagic(), 1, d.chainId(), d.genesisId(), d.applicationId()),
                new IntentEnvelopeV1.Domain(d.networkMagic(), 0, "other", d.genesisId(), d.applicationId()),
                new IntentEnvelopeV1.Domain(d.networkMagic(), 0, d.chainId(), Hash32.of(filled(32, 1)),
                        d.applicationId()),
                new IntentEnvelopeV1.Domain(d.networkMagic(), 0, d.chainId(), d.genesisId(), "other"))) {
            wrong.add(new IntentEnvelopeV1(domain, BATCH, at.accountId(), at.authorizer(), at.nonce(),
                    at.notAfterMs(), at.body()));
        }
        wrong.add(new IntentEnvelopeV1(d, BATCH, at.accountId(), at.authorizer(), at.nonce(), fixture.ledger.now(),
                at.body())); // expired at the next block
        wrong.add(new IntentEnvelopeV1(d, BATCH, at.accountId(), at.authorizer(), at.nonce(),
                fixture.ledger.now() + 10L * 365 * 24 * 3_600_000, at.body())); // past the maximum TTL
        wrong.add(new IntentEnvelopeV1(d, BATCH, bob.accountId(), at.authorizer(), at.nonce(), at.notAfterMs(),
                at.body()));
        wrong.add(new IntentEnvelopeV1(d, BATCH, at.accountId(), new IntentEnvelopeV1.Session(
                Hash32.of(filled(32, 2))), at.nonce(), at.notAfterMs(), at.body()));
        wrong.add(new IntentEnvelopeV1(d, BATCH, at.accountId(), at.authorizer(), at.nonce(), at.notAfterMs(),
                PaymentsBodies.REGISTER_ACCOUNT)); // a body that is no batch
        Map<String, String> before = fixture.payments();
        for (IntentEnvelopeV1 envelope : wrong) {
            fixture.ledger.block(new Signed(envelope, good.payers()).message());
            assertThat(fixture.payments()).isEqualTo(before);
            assertThat(fixture.ledger.chain.reason(envelope)).isEqualTo(NONE);
        }
        assertThat(fixture.run(good)).isEmpty();
    }

    @Test
    void aSessionPayerNeedsALiveGrantOfItsAccountThatListsTheBatch() {
        BatchFixture fixture = funded();
        Signer transfersOnly = fixture.session(alice, 0x41, 500, 1_000, TRANSFER);
        Signer bobs = fixture.session(bob, 0x42, 500, 1_000, BATCH);
        Signer shortLived = fixture.session(alice, 0x43, 500, 1_000, fixture.ledger.now() + 3_000, List.of(), BATCH);
        Signer revoked = fixture.session(alice, 0x44, 500, 1_000, BATCH);
        Signer unknown = Signer.session(alice, Hash32.of(filled(32, 5)), filled(32, 0x44));
        Signer anothers = Signer.session(alice, bobs.grantId(), bobs.sessionSeed());
        assertThat(fixture.run(paying(fixture, shortLived))).isEmpty(); // still live
        Signed signedBeforeRevocation = paying(fixture, revoked);
        assertThat(fixture.ledger.intent(alice, fixture.ledger.chain.env(alice, WalletAuthorizer.REVOKE_SESSION,
                new PaymentsBodies.RevokeSession(revoked.grantId()).encode()))).isEmpty();
        fixture.ledger.block();
        fixture.ledger.block(); // past the short-lived grant's expiry
        Map<String, String> before = fixture.payments();
        for (Signed batch : List.of(paying(fixture, transfersOnly), paying(fixture, unknown),
                paying(fixture, anothers), paying(fixture, shortLived), signedBeforeRevocation)) {
            assertThat(fixture.run(batch)).isEqualTo(NONE);
            assertThat(fixture.payments()).isEqualTo(before);
        }
        // A grant for batches alone pays legs and no single transfer.
        assertThat(fixture.run(paying(fixture, bobs))).isEmpty();
        Pay single = new Pay(bobs, carol, USDM, 1);
        IntentEnvelopeV1 envelope = fixture.singleEnvelope(single);
        fixture.ledger.block(intent(BatchFixture.single(single, envelope)));
        assertThat(fixture.ledger.chain.reason(envelope)).isEqualTo(NONE);
    }

    /** ADR-078 D4: rotation suspends a wallet's signature and ends a session's for good. */
    @Test
    void anOwnerRotationSuspendsAWalletSignatureAndEndsASessions() {
        BatchFixture fixture = funded();
        TestWallet next = TestWallet.of(0x17);
        Signer session = fixture.session(alice, 0x41, 500, 1_000, BATCH);
        Signed byOwner = paying(fixture, Signer.owner(alice));
        Signed bySession = paying(fixture, session);
        rotate(fixture, alice, next);
        assertThat(fixture.run(byOwner)).isEqualTo(NONE);
        assertThat(fixture.run(bySession)).isEqualTo(NONE);
        assertThat(fixture.run(paying(fixture, Signer.owner(alice, next)))).isEmpty();
        rotate(fixture, next, alice);
        assertThat(fixture.run(byOwner)).isEmpty();
        assertThat(fixture.run(bySession)).isEqualTo(NONE);
    }

    /** The registered owner and the grants are those at the batch's place in its block, whoever checked first. */
    @Test
    void anEarlierMessageOfTheSameBlockDecidesWhoMaySign() {
        for (int threads : new int[] {0, 4}) {
            BatchFixture fixture = funded(threads);
            TestWallet next = TestWallet.of(0x17);
            BatchFixture.Grant grant = fixture.grant(bob, 0x41, 500, 1_000, fixture.ledger.now() + 600_000, List.of(),
                    BATCH);
            IntentEnvelopeV1 rotation = fixture.ledger.chain.env(alice, WalletAuthorizer.ROTATE_OWNER,
                    WalletAuthorizer.rotationBody(next.credential()));
            IntentEnvelopeV1 revocation = fixture.ledger.chain.env(bob, WalletAuthorizer.REVOKE_SESSION,
                    new PaymentsBodies.RevokeSession(grant.signer().grantId()).encode());
            Signed[] batches = {paying(fixture, Signer.owner(alice)), paying(fixture, grant.signer()),
                    paying(fixture, grant.signer()), paying(fixture, Signer.owner(alice)),
                    paying(fixture, Signer.owner(alice, next)), paying(fixture, grant.signer())};
            List<Message> messages = new ArrayList<>(List.of(batches[0].message(), batches[1].message(),
                    grant.message(), batches[2].message(), intent(PaymentsHarness.rotation(alice, next, rotation)),
                    batches[3].message(), batches[4].message(), intent(PaymentsHarness.owner(bob, revocation)),
                    batches[5].message()));
            // Enough signatures for the parallel check ahead of the block.
            for (int i = 0; i < 40; i++) messages.add(paying(fixture, Signer.owner(carol)).message());
            fixture.ledger.block(messages.toArray(Message[]::new));
            assertThat(java.util.Arrays.stream(batches)
                    .map(batch -> fixture.ledger.chain.reason(batch.envelope())))
                    .containsExactly("", NONE, "", NONE, "", NONE);
        }
    }

    /** Admission refuses a batch once a grant of one payer has expired by the committed tip's time. */
    @Test
    void admissionRefusesABatchWithAnExpiredGrant() {
        BatchFixture fixture = funded();
        long expiry = fixture.ledger.now() + 60_000;
        Signer session = fixture.session(bob, 0x41, 500, 1_000, expiry, List.of(), BATCH);
        Signed batch = fixture.batch(new Pay(Signer.owner(alice), bob, USDM, 1), new Pay(session, alice, USDM, 1));
        assertThat(admit(fixture, batch, expiry).isAccepted()).isTrue();
        assertThat(admit(fixture, batch, expiry + 1).reason()).isEqualTo("EXPIRED");
    }

    private static AppStateMachine.AdmissionResult admit(BatchFixture fixture, Signed batch, long tipTimestamp) {
        return fixture.harness.machine.validateForBlock(message(batch.message()),
                new AdmissionContext(fixture.harness.height + 1, fixture.harness.writer(), tipTimestamp));
    }

    /** Entries are checked by position, so one key may sign for two accounts it both controls. */
    @Test
    void oneKeyMayServeTwoPayers() {
        BatchFixture fixture = funded();
        rotate(fixture, bob, bob, alice); // alice's key now owns bob's account too
        Signed batch = fixture.batch(new Pay(Signer.owner(alice), carol, USDM, 1),
                new Pay(Signer.owner(bob, alice), carol, USDM, 2));
        assertThat(batch.signatures().get(0)).isEqualTo(batch.signatures().get(1));
        assertThat(fixture.run(batch)).isEmpty();
        assertThat(balances(fixture, carol).getFirst()).isEqualTo(1_003L);
        // The same session key under a grant of each account.
        Signer one = fixture.session(alice, 0x55, 500, 1_000, BATCH);
        Signer two = fixture.session(carol, 0x55, 500, 1_000, BATCH);
        assertThat(fixture.run(fixture.batch(new Pay(one, bob, USDM, 1), new Pay(two, bob, USDM, 1)))).isEmpty();
    }

    // ------------------------------------------------------------------ T3: a batch is its transfers

    @Test
    void aBatchPaysExactlyWhatItsTransfersPayOneByOne() {
        Random random = new Random(78);
        int refusals = 0;
        for (int round = 0; round < 60; round++) {
            BatchFixture batched = funded();
            BatchFixture singly = funded();
            List<Signer> signersA = signers(batched);
            List<Signer> signersB = signers(singly);
            List<TestWallet> to = List.of(alice, bob, carol);
            int legs = 2 + random.nextInt(12);
            List<Pay> a = new ArrayList<>();
            List<Pay> b = new ArrayList<>();
            for (int i = 0; i < legs; i++) {
                int payer = random.nextInt(signersA.size());
                TestWallet recipient = to.get(random.nextInt(3));
                if (recipient == signersA.get(payer).account() && random.nextInt(10) > 0) {
                    recipient = to.get((payer / 2 + 1) % 3);
                }
                boolean usdm = random.nextInt(3) > 0;
                long amount = usdm ? 1 + random.nextInt(180) : 1 + random.nextInt(1_500_000);
                a.add(new Pay(signersA.get(payer), recipient, usdm ? USDM : AssetId.ADA, amount));
                b.add(new Pay(signersB.get(payer), recipient, usdm ? USDM : AssetId.ADA, amount));
            }
            // An account pays once per batch as one payer: keep only the first signer of each account.
            if (a.stream().map(Pay::from).distinct().map(signer -> signer.account()).distinct().count()
                    != a.stream().map(Pay::from).distinct().count()) {
                round--;
                continue;
            }
            Map<String, String> untouched = batched.payments();
            assertThat(untouched).isEqualTo(singly.payments());
            Signed batch = batched.batch(a.toArray(Pay[]::new));
            String verdict = batched.run(batch);
            String expected = "";
            for (int i = 0; i < b.size() && expected.isEmpty(); i++) {
                IntentEnvelopeV1 envelope = singly.singleEnvelope(b.get(i));
                singly.ledger.block(intent(BatchFixture.single(b.get(i), envelope)));
                String reason = singly.ledger.chain.reason(envelope);
                if (!reason.isEmpty()) expected = reason + "#" + (i + 1);
            }
            assertThat(verdict).as("round " + round).isEqualTo(expected);
            if (expected.isEmpty()) {
                assertThat(batched.payments()).as("round " + round).isEqualTo(singly.payments());
            } else {
                refusals++;
                assertThat(batched.payments()).as("round " + round).isEqualTo(untouched);
            }
            batched.harness.checkInvariants();
        }
        assertThat(refusals).isBetween(5, 55); // both outcomes were exercised
    }

    @Test
    void aSessionsLimitsHoldForOneLegForTheirSumAndAfterSingleTransfersOfTheSameBlock() {
        BatchFixture fixture = funded();
        Signer session = fixture.session(alice, 0x41, 50, 120, BATCH, TRANSFER);
        assertThat(fixture.run(fixture.batch(new Pay(session, bob, USDM, 50), new Pay(session, carol, USDM, 51))))
                .isEqualTo("SESSION_LIMIT#2"); // one leg above the per-payment limit
        assertThat(fixture.run(fixture.batch(new Pay(session, bob, USDM, 50), new Pay(session, carol, USDM, 50),
                new Pay(session, bob, USDM, 21)))).isEqualTo("SESSION_LIMIT#3"); // 121 in all
        // 40 by a single transfer, then a batch of 80, reaches 120 exactly; one more is refused, in one block.
        Signed fits = fixture.batch(new Pay(session, bob, USDM, 50), new Pay(session, carol, USDM, 30));
        Signed over = fixture.batch(new Pay(session, bob, USDM, 1), new Pay(session, carol, USDM, 1));
        fixture.ledger.block(fixture.single(new Pay(session, bob, USDM, 40)), fits.message(), over.message());
        assertThat(fixture.ledger.chain.reason(fits.envelope())).isEmpty();
        assertThat(fixture.ledger.chain.reason(over.envelope())).isEqualTo("SESSION_LIMIT#1");
        assertThat(fixture.harness.get(AssetPaymentsContract.usageKey(session.grantId(), USDM_VAULT))
                .map(PaymentsRecords::decodeAmount)).contains(BigInteger.valueOf(120));
        // The grant's recipients bound every leg.
        Signer toBob = fixture.session(alice, 0x42, 50, 120, fixture.ledger.now() + 3_600_000,
                List.of(bob.accountId()), BATCH);
        assertThat(fixture.run(fixture.batch(new Pay(toBob, bob, USDM, 1), new Pay(toBob, carol, USDM, 1))))
                .isEqualTo("SESSION_LIMIT#2");
    }

    // ------------------------------------------------------------------ T4: refusals

    @Test
    void aRefusedLegNamesItsPositionAndLeavesOnlyTheReplayEntryAndTheReceipt() {
        AssetId unknown = AssetId.ofHex("ee".repeat(28), "00");
        Pay good = new Pay(Signer.owner(alice), bob, AssetId.ADA, 1);
        record Refusal(String code, Consumer<BatchFixture> before, Pay leg) { }
        List<Refusal> refusals = List.of(
                new Refusal("UNKNOWN_ASSET", fixture -> { }, new Pay(good.from(), bob, unknown, 1)),
                new Refusal("SELF_TRANSFER", fixture -> { }, new Pay(good.from(), alice, USDM, 1)),
                new Refusal("UNKNOWN_RECIPIENT", fixture -> { }, new Pay(good.from(), ghost, USDM, 1)),
                new Refusal("INSUFFICIENT_BALANCE", fixture -> { }, new Pay(good.from(), bob, USDM, 1_001)),
                new Refusal("TRANSFERS_PAUSED", fixture -> fixture.ledger.govern(
                        new PaymentsGovernanceV1.AssetStatusChange(USDM_VAULT,
                                PaymentsRecords.AssetStatus.TRANSFERS_PAUSED)), new Pay(good.from(), bob, USDM, 1)),
                new Refusal(ControlRecords.ASSET_PAUSED_BY_ISSUER, fixture -> assertThat(fixture.ledger.run(
                        new PauseTransfers(true, REASON), PAUSER)).contains(""),
                        new Pay(good.from(), bob, USDM, 1)),
                new Refusal(ControlRecords.RECIPIENT_FROZEN, fixture -> assertThat(fixture.ledger.run(
                        new FreezeAccount(carol.accountId(), REASON), FREEZER)).contains(""),
                        new Pay(good.from(), carol, USDM, 1)),
                new Refusal(ControlRecords.ACCOUNT_FROZEN, fixture -> assertThat(fixture.ledger.run(
                        new FreezeAccount(alice.accountId(), REASON), FREEZER)).contains(""),
                        new Pay(good.from(), bob, USDM, 1)),
                new Refusal(ControlRecords.RECIPIENT_HELD, fixture -> fixture.ledger.govern(
                        new PaymentsGovernanceV1.AccountHold(carol.accountId(), REASON)),
                        new Pay(good.from(), carol, USDM, 1)),
                new Refusal(ControlRecords.ACCOUNT_HELD, fixture -> fixture.ledger.govern(
                        new PaymentsGovernanceV1.AccountHold(carol.accountId(), REASON)),
                        new Pay(Signer.owner(carol), bob, USDM, 1)));
        for (Refusal refusal : refusals) {
            BatchFixture fixture = funded();
            refusal.before().accept(fixture);
            for (int position : new int[] {1, 2, 33, 64}) {
                Pay[] legs = new Pay[64];
                java.util.Arrays.fill(legs, good);
                legs[position - 1] = refusal.leg();
                Signed batch = fixture.batch(legs);
                Map<String, String> before = fixture.payments();
                String name = refusal.code() + "#" + position;
                assertThat(fixture.run(batch)).isEqualTo(name);
                assertThat(fixture.payments()).as(name).isEqualTo(before);
                PaymentsRecords.ReceiptV1 receipt = fixture.harness.receipt(batch.envelope()).orElseThrow();
                assertThat(receipt.accountId()).isEqualTo(legs[0].from().account().accountId());
                assertThat(receipt.asset()).contains(refusal.leg().asset());
                assertThat(receipt.amount()).isEqualTo(BigInteger.valueOf(refusal.leg().amount()));
                // The refused batch is used up: its id answers as replayed.
                assertThat(fixture.harness.get(PaymentsHarness.INTENT_WINDOW.markerKey(
                        PaymentsHarness.intentId(batch.envelope()).bytes()))).as(name).isPresent();
            }
            assertThat(fixture.counters()).containsEntry("intents.rejected." + refusal.code(), 4L);
        }
    }

    /** The codes that need a setup of their own: KYC, a full recipient and a session's limits. */
    @Test
    void kycOverflowAndSessionLimitsAreRefusedAtTheirLegToo() {
        record Refusal(String code, Map<String, String> settings, Function<BatchFixture, Pay> leg) { }
        Pay toBob = new Pay(Signer.owner(alice), bob, USDM, 1);
        List<Refusal> refusals = List.of(
                new Refusal(ControlRecords.KYC_REQUIRED, AssetControlsKycTest.settings(true, false),
                        fixture -> toBob),
                new Refusal(ControlRecords.RECIPIENT_KYC_REQUIRED, AssetControlsKycTest.settings(false, true),
                        fixture -> toBob),
                new Refusal("BALANCE_OVERFLOW", ControlsFixture.settings(), fixture -> {
                    // bob holds 1,000 already and then the largest amount an account can hold
                    fixture.ledger.block(fixture.ledger.usdm(bob, Long.MAX_VALUE));
                    fixture.ledger.block(fixture.ledger.usdm(bob, Long.MAX_VALUE - 999));
                    return toBob;
                }),
                new Refusal("SESSION_LIMIT", ControlsFixture.settings(), fixture -> new Pay(
                        fixture.session(bob, 0x41, 50, 120, BATCH), carol, USDM, 51)),
                new Refusal("SESSION_LIMIT", ControlsFixture.settings(), fixture -> new Pay(
                        fixture.session(bob, 0x43, 50, 120, fixture.ledger.now() + 600_000,
                                List.of(alice.accountId()), BATCH), carol, USDM, 1)));
        for (Refusal refusal : refusals) {
            BatchFixture fixture = new BatchFixture(refusal.settings(), 0);
            fixture.fund(alice, bob, carol);
            Pay bad = refusal.leg().apply(fixture);
            for (int position : new int[] {1, 2, 17, 64}) {
                Pay[] legs = new Pay[64];
                java.util.Arrays.fill(legs, new Pay(Signer.owner(alice), bob, AssetId.ADA, 1));
                legs[position - 1] = bad;
                Map<String, String> before = fixture.payments();
                Signed batch = fixture.batch(legs);
                assertThat(fixture.run(batch)).isEqualTo(refusal.code() + "#" + position);
                assertThat(fixture.payments()).isEqualTo(before);
            }
        }
    }

    @Test
    void exitModeRefusesTheWholeBatchWithThePlainCode() {
        BatchFixture fixture = funded();
        fixture.ledger.block(fixture.ledger.chain.exitMode());
        Signed batch = paying(fixture, Signer.owner(alice));
        assertThat(fixture.run(batch)).isEqualTo("EXIT_MODE");
        PaymentsRecords.ReceiptV1 receipt = fixture.harness.receipt(batch.envelope()).orElseThrow();
        assertThat(receipt.asset()).isEqualTo(Optional.empty());
        assertThat(receipt.amount()).isZero();
    }

    // ------------------------------------------------------------------ T5, T6: blocks

    @Test
    void conflictingBatchesAndTransfersGiveTheSameStateSeriallyAndInParallel() {
        for (long seed = 1; seed <= 4; seed++) {
            BatchFixture serial = run(0, seed);
            for (int threads : new int[] {2, 8}) {
                BatchFixture parallel = run(threads, seed);
                assertThat(parallel.harness.digest()).as("seed " + seed).isEqualTo(serial.harness.digest());
                assertThat(parallel.harness.outcomes).isEqualTo(serial.harness.outcomes);
                assertThat(parallel.counters()).isEqualTo(serial.counters());
                assertThat(parallel.harness.executorRetries).isZero();
                assertThat(((AssetPaymentsStateMachine) parallel.harness.machine).parallelRuns()).isPositive();
            }
            assertThat(serial.counters()).containsKeys("intents.accepted.TRANSFER_BATCH", "intents.accepted.TRANSFER",
                    "intents.rejected.INSUFFICIENT_BALANCE");
            serial.harness.checkInvariants();
        }
    }

    private BatchFixture run(int threads, long seed) {
        BatchFixture fixture = funded(threads);
        List<Signer> signers = signers(fixture);
        List<TestWallet> to = List.of(alice, bob, carol);
        Random random = new Random(seed);
        for (int block = 0; block < 3; block++) {
            List<Message> messages = new ArrayList<>();
            for (int i = 0; i < 60; i++) {
                Signer from = signers.get(random.nextInt(6));
                Signer other = signers.get((signers.indexOf(from) + 2) % 6); // another account
                TestWallet recipient = to.get(random.nextInt(3));
                long amount = 1 + random.nextInt(450);
                messages.add(random.nextBoolean() ? fixture.single(new Pay(from, recipient, USDM, amount))
                        : fixture.batch(new Pay(from, other.account(), USDM, amount),
                        new Pay(other, from.account(), AssetId.ADA, amount),
                        new Pay(from, recipient == from.account() ? other.account() : recipient, USDM, 1))
                        .message());
            }
            messages.add(20, messages.get(3)); // a replay
            fixture.ledger.block(messages.toArray(Message[]::new));
        }
        return fixture;
    }

    @Test
    void aBlockExecutesAtMostItsLegBudgetAndASkippedBatchStaysUsable() {
        for (int threads : new int[] {0, 4}) {
            BatchFixture fixture = funded(threads);
            Signer payer = Signer.owner(alice);
            List<Message> messages = new ArrayList<>();
            // 78 batches of 64 legs are 4,992; the next one is over the budget, and 8 legs then fill it exactly.
            for (int i = 0; i < 78; i++) messages.add(payout(fixture, payer, 64).message());
            Signed skipped = payout(fixture, payer, 64);
            Signed fills = payout(fixture, payer, 8);
            Signed alsoSkipped = payout(fixture, payer, 2);
            // Entries that decode as no batch count nothing; a batch with bad signatures counts its legs.
            Message undecodable = intent(new PaymentsMessageV1.Batch(filled(40, 5), skipped.signatures()));
            messages.add(40, undecodable);
            messages.addAll(List.of(skipped.message(), undecodable, fills.message(), alsoSkipped.message()));
            Pay single = new Pay(payer, bob, AssetId.ADA, 1);
            IntentEnvelopeV1 transfer = fixture.singleEnvelope(single);
            messages.add(intent(BatchFixture.single(single, transfer)));
            fixture.ledger.block(messages.toArray(Message[]::new));

            assertThat(fixture.counters()).containsEntry("intents.accepted.TRANSFER_BATCH", 79L)
                    .containsEntry("intents.skippedOverLegBudget", 2L)
                    .containsEntry("intents.unauthenticated", 2L)
                    .containsEntry("intents.accepted.TRANSFER", 1L); // a budget for batches only
            assertThat(fixture.ledger.chain.reason(fills.envelope())).isEmpty();
            assertThat(fixture.ledger.chain.reason(transfer)).isEmpty();
            for (Signed later : List.of(skipped, alsoSkipped)) {
                assertThat(fixture.ledger.chain.reason(later.envelope())).isEqualTo(NONE);
                assertThat(fixture.run(later)).isEmpty(); // the same signed bytes, in a later block
            }
            assertThat(balances(fixture, bob).get(1)).isEqualTo(10_000_000L + 5_000 + 1 + 64 + 2);
        }
    }

    /** ADR-078 D6: on a protected topic, the same signed bytes go again under a fresh write proof. */
    @Test
    void aSkippedBatchIsResubmittedOnAProtectedTopicWithAFreshProof() {
        for (int threads : new int[] {0, 4}) {
            BatchFixture fixture = funded(threads);
            Signer payer = Signer.owner(alice);
            ProtectedTopic topic = new ProtectedTopic();
            fixture.harness.protectedTopic = topic;
            List<Message> messages = new ArrayList<>();
            for (int i = 0; i < 78; i++) messages.add(payout(fixture, payer, 64).message());
            Signed skipped = payout(fixture, payer, 64);
            messages.add(skipped.message());
            fixture.ledger.block(messages.toArray(Message[]::new));
            assertThat(fixture.counters()).containsEntry("intents.accepted.TRANSFER_BATCH", 78L)
                    .containsEntry("intents.skippedOverLegBudget", 1L);
            assertThat(fixture.ledger.chain.reason(skipped.envelope())).isEqualTo(NONE);

            // The write proof of the skipped message is used, so only a fresh one carries the bytes again.
            byte[] sent = fixture.harness.lastBody;
            assertThat(topic.check(sent, fixture.harness.lastTimestamp, Set.of()).refusal())
                    .isEqualTo(TopicRefusal.TOPIC_PROOF_REPLAYED);
            assertThat(fixture.run(skipped)).isEmpty();
            assertThat(fixture.harness.lastBody).isNotEqualTo(sent);
            assertThat(fixture.counters()).containsEntry("intents.accepted.TRANSFER_BATCH", 79L);
        }
    }

    @Test
    void aBatchWithInvalidSignaturesStillCountsItsLegs() {
        BatchFixture fixture = funded();
        Signer payer = Signer.owner(alice);
        List<Message> messages = new ArrayList<>();
        for (int i = 0; i < 78; i++) {
            Signed batch = payout(fixture, payer, 64);
            messages.add(batch.with(List.of(Signer.owner(bob).sign(batch.envelope().encode()))));
        }
        Signed skipped = payout(fixture, payer, 9);
        messages.add(skipped.message());
        fixture.ledger.block(messages.toArray(Message[]::new));
        assertThat(fixture.counters()).containsEntry("intents.unauthenticated", 78L)
                .containsEntry("intents.skippedOverLegBudget", 1L);
    }

    /** The count comes from the envelope alone, even when the list of signatures does not decode. */
    @Test
    void aBatchWhoseSignaturesDoNotDecodeStillCountsItsLegs() {
        for (int threads : new int[] {0, 4}) {
            BatchFixture fixture = funded(threads);
            Signer session = fixture.session(alice, 0x41, 500, 1_000, BATCH);
            List<Message> messages = new ArrayList<>();
            for (int i = 0; i < 78; i++) messages.add(payout(fixture, Signer.owner(alice), 64).message());
            Message valid = payout(fixture, session, 8).message();
            byte[] body = java.util.Arrays.copyOf(valid.body(), valid.body().length - 68); // [[1, h'64 bytes']]
            body[body.length - 1] = (byte) 0x80; // []
            assertThatThrownBy(() -> PaymentsMessageV1.decode(body)).isInstanceOf(IllegalArgumentException.class);
            Signed last = paying(fixture, Signer.owner(alice));
            messages.addAll(List.of(new Message(valid.topic(), body, valid.sender()), last.message()));
            fixture.ledger.block(messages.toArray(Message[]::new));
            assertThat(fixture.ledger.chain.reason(last.envelope())).isEqualTo(NONE);
            assertThat(fixture.counters()).containsEntry("intents.skippedOverLegBudget", 1L);
        }
    }

    /** ADR-078 D6: no signature is checked for a skipped batch, one that counts 0, or one whose entries do not match. */
    @Test
    void skippedAndMismatchedBatchesCostNoSignatureCheck() {
        for (int threads : new int[] {0, 4}) {
            BatchFixture fixture = funded(threads);
            fixture.ledger.chain.nonce = 10_000 + 1_000 * threads; // no signature this node has checked before
            Signer payer = Signer.owner(alice);
            List<Message> messages = new ArrayList<>();
            for (int i = 0; i < 78; i++) messages.add(payout(fixture, payer, 64).message());
            for (int i = 0; i < 70; i++) {
                messages.add(payout(fixture, payer, 64).message()); // skipped
                Signed mismatched = paying(fixture, payer); // two legs: the budget has room for four of these
                if (i < 4) messages.add(mismatched.with(List.of(new BatchSignature.Session(filled(64, 1)))));
                messages.add(intent(new PaymentsMessageV1.Batch(filled(40, 5), mismatched.signatures())));
            }
            long before = WalletEd25519.computedVerdicts();
            fixture.ledger.block(messages.toArray(Message[]::new));
            assertThat(WalletEd25519.computedVerdicts() - before).isEqualTo(78);
            assertThat(fixture.counters()).containsEntry("intents.skippedOverLegBudget", 70L);
        }
    }

    /** A block of few messages but many batch signatures is checked ahead in parallel, once each. */
    @Test
    void aBatchsSignaturesAreCheckedOnce() {
        BatchFixture fixture = funded();
        Signer session = fixture.session(bob, 0x41, 500, 1_000, BATCH);
        fixture.ledger.chain.nonce = 20_000; // no signature this node has checked before
        List<Message> messages = new ArrayList<>();
        for (int i = 0; i < 35; i++) {
            messages.add(fixture.batch(new Pay(Signer.owner(alice), bob, USDM, 1), new Pay(session, alice, USDM, 1))
                    .message());
        }
        long before = WalletEd25519.computedVerdicts();
        fixture.ledger.block(messages.toArray(Message[]::new));
        assertThat(WalletEd25519.computedVerdicts() - before).isEqualTo(70);
        assertThat(fixture.counters()).containsEntry("intents.accepted.TRANSFER_BATCH", 35L);
    }

    /** ADR-067 D13: the predicted keys cover every key a batch reads and writes, but the window's own. */
    @Test
    void theKeysABatchReadsArePredicted() {
        BatchFixture fixture = funded();
        Signer session = fixture.session(bob, 0x41, 500, 1_000, BATCH);
        List<String> predicted = new ArrayList<>();
        List<String> read = new ArrayList<>();
        Signed batch = fixture.batch(new Pay(Signer.owner(alice), bob, USDM, 5), new Pay(session, alice, AssetId.ADA, 5),
                new Pay(session, carol, USDM, 5));
        fixture.harness.prefetch = keys -> keys.forEach(key -> predicted.add(hex(key)));
        fixture.harness.failRead = key -> {
            read.add(hex(key));
            return false;
        };
        fixture.ledger.block(batch.message());
        fixture.harness.failRead = key -> false;
        assertThat(fixture.ledger.chain.reason(batch.envelope())).isEmpty();
        assertThat(predicted).doesNotHaveDuplicates();
        for (byte[] key : List.of(AssetPaymentsContract.accountKey(alice.accountId()),
                AssetPaymentsContract.accountKey(bob.accountId()), AssetPaymentsContract.accountKey(carol.accountId()),
                AssetPaymentsContract.grantKey(session.grantId()),
                AssetPaymentsContract.usageKey(session.grantId(), USDM_VAULT),
                AssetPaymentsContract.usageKey(session.grantId(), ADA_VAULT),
                PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, carol.accountId()),
                PaymentsHarness.KEYS.exitLeafKey(ADA_VAULT, alice.accountId()),
                AssetPaymentsContract.frozenKey(USDM_VAULT, carol.accountId()))) {
            assertThat(predicted).contains(hex(key));
            assertThat(read).contains(hex(key));
        }
    }

    @Test
    void theAttestationsABatchReadsArePredicted() {
        BatchFixture fixture = new BatchFixture(AssetControlsKycTest.settings(true, true), 0);
        fixture.fund(alice, bob, carol);
        List<Message> attestations = new ArrayList<>();
        for (TestWallet wallet : List.of(alice, bob, carol)) {
            attestations.add(AssetControlsKycTest.attest(AssetControlsKycTest.V2, wallet, 1,
                    AssetControlsKycTest.FAR));
        }
        fixture.ledger.block(attestations.toArray(Message[]::new));
        List<String> predicted = new ArrayList<>();
        List<String> read = new ArrayList<>();
        fixture.harness.prefetch = keys -> keys.forEach(key -> predicted.add(hex(key)));
        fixture.harness.failRead = key -> {
            read.add(hex(key));
            return false;
        };
        assertThat(fixture.run(paying(fixture, Signer.owner(alice)))).isEmpty();
        fixture.harness.failRead = key -> false;
        for (TestWallet wallet : List.of(alice, bob, carol)) {
            String key = hex(AssetPaymentsContract.kycKey(wallet.accountId(), AssetControlsKycTest.V2.keyHash()));
            assertThat(read).contains(key);
            assertThat(predicted).containsOnlyOnce(key);
        }
    }

    // ------------------------------------------------------------------ helpers

    private BatchFixture funded() {
        return funded(0);
    }

    private BatchFixture funded(int threads) {
        BatchFixture fixture = new BatchFixture(threads);
        fixture.fund(alice, bob, carol);
        return fixture;
    }

    /** For each account its owner and a session with grants for both actions: indexes 2a and 2a + 1. */
    private List<Signer> signers(BatchFixture fixture) {
        List<Signer> signers = new ArrayList<>();
        int seed = 0x61;
        for (TestWallet wallet : List.of(alice, bob, carol)) {
            signers.add(Signer.owner(wallet));
            signers.add(fixture.session(wallet, seed++, 150, 400, BATCH, TRANSFER));
        }
        return signers;
    }

    /** Two legs paid by {@code payer}, of 1 USDM each, to the other two accounts. */
    private Signed paying(BatchFixture fixture, Signer payer) {
        List<TestWallet> to = List.of(alice, bob, carol).stream().filter(wallet -> wallet != payer.account()).toList();
        return fixture.batch(new Pay(payer, to.get(0), USDM, 1), new Pay(payer, to.get(1), USDM, 1));
    }

    /** {@code legs} payments of 1 lovelace from {@code payer} to bob. */
    private Signed payout(BatchFixture fixture, Signer payer, int legs) {
        Pay[] pays = new Pay[legs];
        java.util.Arrays.fill(pays, new Pay(payer, bob, AssetId.ADA, 1));
        return fixture.batch(pays);
    }

    private static void rotate(BatchFixture fixture, TestWallet from, TestWallet to) {
        TestWallet account = TestWallet.of(1);
        rotate(fixture, account, from, to);
    }

    private static void rotate(BatchFixture fixture, TestWallet account, TestWallet from, TestWallet to) {
        IntentEnvelopeV1 rotation = fixture.ledger.chain.env(account, WalletAuthorizer.ROTATE_OWNER,
                WalletAuthorizer.rotationBody(to.credential()));
        fixture.ledger.block(intent(PaymentsHarness.rotation(from, to, rotation)));
        assertThat(fixture.ledger.chain.reason(rotation)).isEmpty();
    }

    /** The account's USDM and ADA. */
    private static List<Long> balances(BatchFixture fixture, TestWallet wallet) {
        return List.of(fixture.harness.balance(USDM_VAULT, wallet).longValueExact(),
                fixture.harness.balance(ADA_VAULT, wallet).longValueExact());
    }

    private static byte[] seed(TestWallet wallet) {
        return wallet.seed();
    }

    private static String hex(byte[] key) {
        return java.util.HexFormat.of().formatHex(key);
    }

    private static com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage message(Message message) {
        return com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage.builder().messageId(new byte[32])
                .chainId(PaymentsHarness.CHAIN).topic(message.topic()).sender(message.sender()).senderSeq(1)
                .expiresAt(4_000_000_000L).body(message.body()).authScheme(0).authProof(new byte[64]).build();
    }
}
