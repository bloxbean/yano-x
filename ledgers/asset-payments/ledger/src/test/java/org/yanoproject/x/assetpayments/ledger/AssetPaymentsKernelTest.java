package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.effects.EffectId;
import org.yanoproject.x.framework.api.appchain.effects.EffectIntent;
import org.yanoproject.x.framework.api.appchain.transition.CommandDescriptor;
import org.yanoproject.x.framework.api.appchain.transition.RuleFact;
import org.yanoproject.x.framework.api.appchain.transition.RuleValueView;
import org.yanoproject.x.framework.api.appchain.transition.TransitionContext;
import org.yanoproject.x.framework.api.appchain.transition.TransitionDecision;
import org.yanoproject.x.framework.api.appchain.transition.TransitionKernel;
import org.yanoproject.x.framework.api.appchain.transition.TransitionPlans;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.SessionGrantV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;

import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.FREEZER;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.Ledger;
import static org.yanoproject.x.assetpayments.ledger.ControlsFixture.REASON;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.envelope;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.filled;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.intentId;

/**
 * ADR-066 D7: the payments kernel as a composite component would call it ({@code transitionKernel()}): intents only,
 * a pure decision whose approved plan is exactly what the standalone machine commits, business refusals as
 * {@code Rejected(code)} that write nothing, the D8 verified facts and value views, the wire descriptors with the
 * signed parts as evidence, and the component-mode amount bound.
 */
class AssetPaymentsKernelTest {
    static final BigInteger TWO_63 = BigInteger.ONE.shiftLeft(63);
    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);

    @SuppressWarnings("unchecked")
    static TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel(Ledger ledger) {
        return (TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts>) ledger.ledger.machine
                .transitionKernel().orElseThrow();
    }

    /** A copy of the ledger's committed state as a component view, with reads failing where {@code failing} says. */
    static final class View implements AppStateWriter {
        final TreeMap<String, byte[]> state;
        Predicate<byte[]> failing = key -> false;

        View(PaymentsHarness ledger) {
            state = new TreeMap<>();
            ledger.state.forEach((key, value) -> state.put(key, value.clone()));
        }

        @Override public Optional<byte[]> get(byte[] key) {
            if (failing.test(key)) throw new IllegalStateException("store unavailable");
            return Optional.ofNullable(state.get(HexFormat.of().formatHex(key))).map(byte[]::clone);
        }
        @Override public byte[] stateRoot() { return new byte[32]; }
        @Override public void put(byte[] key, byte[] value) { state.put(HexFormat.of().formatHex(key), value.clone()); }
        @Override public void delete(byte[] key) { state.remove(HexFormat.of().formatHex(key)); }
    }

    static boolean same(TreeMap<String, byte[]> left, TreeMap<String, byte[]> right) {
        return left.keySet().equals(right.keySet()) && left.entrySet().stream()
                .allMatch(entry -> java.util.Arrays.equals(entry.getValue(), right.get(entry.getKey())));
    }

    /** The context of the next block, at its height and block time. */
    static TransitionContext next(Ledger ledger) {
        return new TransitionContext(ledger.ledger.height + 1, ledger.now() + 1_000, 0, new byte[32],
                AssetPaymentsContract.INTENT_TOPIC, filled(32, 0x5e));
    }

    static PaymentsMessageV1 decode(PaymentsHarness.Message message) {
        return PaymentsMessageV1.decode(message.body());
    }

    Ledger funded(Map<String, String> settings) {
        Ledger ledger = new Ledger(settings);
        ledger.register(alice, bob);
        ledger.block(ledger.usdm(alice, 100));
        return ledger;
    }

    @Test
    void theKernelDeclaresIntentsOnlyWithTheSignedPartsAsEvidence() {
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(new Ledger());
        assertThat(kernel.commands()).extracting(CommandDescriptor::commandName)
                .containsExactly("owner", "session", "rotation");
        for (CommandDescriptor command : kernel.commands()) {
            assertThat(command.layout()).isEqualTo(CommandDescriptor.Layout.ARRAY);
            assertThat(command.fields().subList(0, 2)).extracting(CommandDescriptor.Field::name)
                    .containsExactly("version", "kind");
            assertThat(command.fields().subList(0, 2)).allMatch(field -> field.role() == CommandDescriptor.Role.DATA);
            assertThat(command.fields().subList(2, command.fields().size()))
                    .allMatch(field -> field.role() == CommandDescriptor.Role.EVIDENCE
                            && field.type() == org.yanoproject.x.framework.api.appchain.transition.TransitionScalars
                            .Type.BYTES);
        }
        assertThat(kernel.commands().get(2).fields()).hasSize(6);
        assertThat(kernel.ruleFacts()).extracting(RuleFact::name).containsExactly("action", "account",
                "ownerKeyHash", "viaSession", "asset", "toAccount", "vaultId", "recipient", "amount");
        assertThat(kernel.ruleValueViews()).extracting(RuleValueView::namespace)
                .containsExactly("account", "hold", "frozen", "kyc", "balance");
        assertThat(kernel.events()).isEmpty();
        assertThat(kernel.configuration().settings()).isEmpty();
        // The codec is the wire codec: what the ingress accepts is what the kernel decodes.
        PaymentsHarness.Message intent = new Ledger().chain.register(alice);
        assertThat(kernel.codec().encode(kernel.codec().decode(intent.body()))).isEqualTo(intent.body());
    }

    /** An approved plan is exactly what the standalone machine commits for the same intent at the same block. */
    @Test
    void anApprovedPlanIsWhatTheStandaloneMachineCommits() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        IntentEnvelopeV1 transfer = ledger.transfer(alice, USDM, bob, 30);
        PaymentsHarness.Message message = ledger.chain.owner(alice, transfer);
        View view = new View(ledger.ledger);
        TransitionContext context = next(ledger);
        AssetPaymentsKernel.Facts facts = kernel.facts(decode(message), context, view);
        TransitionDecision decision = kernel.decide(decode(message), context, facts);
        assertThat(decision).isInstanceOf(TransitionDecision.Approved.class);
        // The decision wrote nothing to its view.
        assertThat(same(view.state, ledger.ledger.state)).isTrue();
        var plan = ((TransitionDecision.Approved) decision).plan();
        assertThat(plan.receipts()).hasSize(1);
        assertThat(plan.consumptions()).anyMatch(write -> java.util.Arrays.equals(write.key(),
                AssetPaymentsContract.usedKey(intentId(transfer))));
        assertThat(plan.effects()).isEmpty();
        TransitionPlans.commit(plan, view, new AppEffectEmitter() {
            @Override public EffectId emit(EffectIntent intent) { throw new AssertionError("no effect"); }
            @Override public long pendingCount() { return 0; }
        });
        ledger.block(message);
        assertThat(ledger.chain.reason(transfer)).isEmpty();
        assertThat(view.state.keySet()).isEqualTo(ledger.ledger.state.keySet());
        view.state.forEach((key, value) -> assertThat(value).as(key).isEqualTo(ledger.ledger.state.get(key)));
        Map<String, Object> values = kernel.ruleFactValues(decode(message), context, facts);
        assertThat(values).containsEntry("action", AssetPaymentsContract.TRANSFER).containsEntry("asset",
                USDM.toString()).containsEntry("amount", 30L).containsEntry("viaSession", false);
        assertThat((byte[]) values.get("account")).isEqualTo(alice.accountId());
        assertThat((byte[]) values.get("toAccount")).isEqualTo(bob.accountId());
        assertThat((byte[]) values.get("vaultId")).isEqualTo(USDM_VAULT.bytes());
        assertThat((byte[]) values.get("ownerKeyHash")).isEqualTo(alice.keyHash());
    }

    /**
     * Business refusals (the ADR-066 freeze among them) are {@code Rejected(code)} and write nothing; the kernel keeps
     * the receipt's asset and amount beside the rejection for the standalone driver, which still consumes the intent.
     */
    @Test
    void aBusinessRefusalIsRejectedWithItsReceiptContextAndConsumesNothingInTheKernel() {
        Ledger ledger = funded(ControlsFixture.settings());
        ledger.block(ledger.issuer(new IssuerCommandV1.FreezeAccount(alice.accountId(), REASON),
                ledger.nextCommand(), FREEZER));
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        IntentEnvelopeV1 transfer = ledger.transfer(alice, USDM, bob, 7);
        PaymentsHarness.Message message = ledger.chain.owner(alice, transfer);
        View view = new View(ledger.ledger);
        TransitionContext context = next(ledger);
        AssetPaymentsKernel.Facts facts = kernel.facts(decode(message), context, view);
        TransitionDecision decision = kernel.decide(decode(message), context, facts);
        assertThat(decision).isInstanceOf(TransitionDecision.Rejected.class);
        assertThat(((TransitionDecision.Rejected) decision).rejection().code())
                .isEqualTo(ControlRecords.ACCOUNT_FROZEN);
        AssetPaymentsKernel.Decided decided = ((AssetPaymentsKernel) kernel).decideIntent(context, facts);
        assertThat(decided.disposition()).isEqualTo(AssetPaymentsKernel.Disposition.REFUSED);
        assertThat(decided.asset()).contains(USDM);
        assertThat(decided.amount()).isEqualTo(BigInteger.valueOf(7));
        assertThat(same(view.state, ledger.ledger.state)).isTrue();
        // Unconsumed: the same intent is still decided, not REPLAYED; the standalone machine consumes it.
        assertThat(view.get(AssetPaymentsContract.usedKey(intentId(transfer)))).isEmpty();
        ledger.block(message);
        assertThat(ledger.chain.reason(transfer)).isEqualTo(ControlRecords.ACCOUNT_FROZEN);
        assertThat(ledger.ledger.get(AssetPaymentsContract.usedKey(intentId(transfer)))).isPresent();
        View after = new View(ledger.ledger);
        assertThat(((TransitionDecision.Rejected) kernel.decide(decode(message), next(ledger),
                kernel.facts(decode(message), next(ledger), after))).rejection().code()).isEqualTo("REPLAYED");
    }

    @Test
    void anUnauthenticatedIntentIsRejectedAndASessionIntentCarriesViaSession() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        IntentEnvelopeV1 forged = ledger.transfer(alice, USDM, bob, 1);
        PaymentsHarness.Message wrongKey = PaymentsHarness.intent(PaymentsHarness.owner(bob, forged));
        TransitionContext context = next(ledger);
        View view = new View(ledger.ledger);
        assertThat(((TransitionDecision.Rejected) kernel.decide(decode(wrongKey), context,
                kernel.facts(decode(wrongKey), context, view))).rejection().code()).isEqualTo("UNAUTHENTICATED");

        byte[] seed = filled(32, 0x55);
        byte[] sessionKey = com.bloxbean.cardano.client.crypto.KeyGenUtil.getPublicKeyFromPrivateKey(seed);
        IntentEnvelopeV1 grant = ledger.chain.env(alice, WalletAuthorizer.AUTHORIZE_SESSION,
                new PaymentsBodies.AuthorizeSession(sessionKey, List.of(AssetPaymentsContract.TRANSFER),
                        List.of(new SessionGrantV1.Limit(USDM_VAULT, BigInteger.TEN, BigInteger.TEN)), List.of(),
                        ledger.now() + 600_000).encode());
        ledger.block(ledger.chain.owner(alice, grant));
        IntentEnvelopeV1 spend = envelope(alice.accountId(), AssetPaymentsContract.TRANSFER,
                new IntentEnvelopeV1.Session(intentId(grant)), ++ledger.chain.nonce, ledger.now() + 600_000,
                new PaymentsBodies.Transfer(USDM, bob.accountId(), BigInteger.TWO).encode());
        PaymentsHarness.Message session = PaymentsHarness.intent(PaymentsHarness.session(seed, spend));
        TransitionContext later = next(ledger);
        AssetPaymentsKernel.Facts facts = kernel.facts(decode(session), later, new View(ledger.ledger));
        assertThat(kernel.decide(decode(session), later, facts)).isInstanceOf(TransitionDecision.Approved.class);
        assertThat(kernel.ruleFactValues(decode(session), later, facts)).containsEntry("viaSession", true)
                .containsEntry("amount", 2L);
    }

    /**
     * D8: the component-mode kernel refuses an amount above 2^63-1 before rules run; 2^63-1 itself is decided as any
     * amount. The standalone machine has no such bound, so its parity holds above 2^63-1.
     */
    @Test
    void theComponentKernelRefusesAnAmountRulesCannotRepresent() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        Map<BigInteger, String> expected = Map.of(TWO_63.subtract(BigInteger.ONE), "INSUFFICIENT_BALANCE",
                TWO_63, AssetPaymentsKernel.AMOUNT_UNREPRESENTABLE,
                BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE), AssetPaymentsKernel.AMOUNT_UNREPRESENTABLE);
        for (Map.Entry<BigInteger, String> amount : expected.entrySet()) {
            IntentEnvelopeV1 transfer = ledger.chain.env(alice, AssetPaymentsContract.TRANSFER,
                    new PaymentsBodies.Transfer(USDM, bob.accountId(), amount.getKey()).encode());
            PaymentsMessageV1 message = decode(ledger.chain.owner(alice, transfer));
            TransitionContext context = next(ledger);
            AssetPaymentsKernel.Facts facts = kernel.facts(message, context, new View(ledger.ledger));
            assertThat(((TransitionDecision.Rejected) kernel.decide(message, context, facts)).rejection().code())
                    .as(amount.getKey().toString()).isEqualTo(amount.getValue());
            assertThat(kernel.ruleFactValues(message, context, facts).containsKey("amount"))
                    .isEqualTo(amount.getKey().compareTo(TWO_63) < 0);
            // Standalone: the same intent is decided on its balance, and consumed.
            assertThat(ledger.intent(alice, transfer)).isEqualTo("INSUFFICIENT_BALANCE");
        }
    }

    /** A failure of the store is never a decision: the store's own exception escapes from the kernel. */
    @Test
    void aStoreFailureEscapesTheKernel() {
        Ledger ledger = funded(ControlsFixture.uncontrolled());
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(ledger);
        IntentEnvelopeV1 transfer = ledger.transfer(alice, USDM, bob, 1);
        PaymentsMessageV1 message = decode(ledger.chain.owner(alice, transfer));
        TransitionContext context = next(ledger);
        View accountUnavailable = new View(ledger.ledger);
        byte[] account = AssetPaymentsContract.accountKey(alice.accountId());
        accountUnavailable.failing = key -> java.util.Arrays.equals(key, account);
        assertThatThrownBy(() -> kernel.facts(message, context, accountUnavailable))
                .isExactlyInstanceOf(IllegalStateException.class).hasMessage("store unavailable");
        View leafUnavailable = new View(ledger.ledger);
        AssetPaymentsKernel.Facts facts = kernel.facts(message, context, leafUnavailable);
        byte[] leaf = PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, alice.accountId());
        leafUnavailable.failing = key -> java.util.Arrays.equals(key, leaf);
        assertThatThrownBy(() -> kernel.decide(message, context, facts))
                .isExactlyInstanceOf(IllegalStateException.class).hasMessage("store unavailable");
    }

    /** D8 value views: exact keys, decoded fields, and the balance saturated at 2^63-1 with its flag. */
    @Test
    void valueViewsReadExactKeysAndSaturateTheBalance() {
        TransitionKernel<PaymentsMessageV1, AssetPaymentsKernel.Facts> kernel = kernel(new Ledger());
        byte[] account = alice.accountId();
        byte[] vaultAndAccount = TestWallet.cat(USDM_VAULT.bytes(), account);
        assertThat(kernel.ruleValueKey("balance", vaultAndAccount))
                .isEqualTo(PaymentsHarness.KEYS.exitLeafKey(USDM_VAULT, account));
        assertThat(kernel.ruleValueKey("frozen", vaultAndAccount))
                .isEqualTo(AssetPaymentsContract.frozenKey(USDM_VAULT, account));
        assertThat(kernel.ruleValueKey("hold", account)).isEqualTo(AssetPaymentsContract.accountHoldKey(account));
        assertThat(kernel.ruleValueKey("account", account)).isEqualTo(AssetPaymentsContract.accountKey(account));
        assertThat(kernel.ruleValueKey("kyc", TestWallet.cat(account, bob.keyHash())))
                .isEqualTo(AssetPaymentsContract.kycKey(account, bob.keyHash()));
        assertThatThrownBy(() -> kernel.ruleValueKey("balance", account)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> kernel.ruleValueKey("reserved", account))
                .isInstanceOf(IllegalArgumentException.class);

        byte[] stored = new ExitLeafV1(alice.keyHash(), USDM_VAULT, TWO_63, BigInteger.valueOf(2_000_000)).encode();
        assertThat(kernel.ruleValueFields("balance", vaultAndAccount, stored)).containsEntry("amount", Long.MAX_VALUE)
                .containsEntry("amountSaturated", true).containsEntry("minAdaCredit", 2_000_000L)
                .containsEntry("minAdaCreditSaturated", false);
        byte[] exact = new ExitLeafV1(alice.keyHash(), USDM_VAULT, TWO_63.subtract(BigInteger.ONE), BigInteger.ZERO)
                .encode();
        assertThat(kernel.ruleValueFields("balance", vaultAndAccount, exact)).containsEntry("amount", Long.MAX_VALUE)
                .containsEntry("amountSaturated", false);
        assertThat(kernel.ruleValueFields("balance", vaultAndAccount, new byte[] {0x01})).isEmpty();
        byte[] hold = new ControlRecords.AccountHoldV1(REASON, 3, 9).encode();
        assertThat(kernel.ruleValueFields("hold", account, hold)).containsEntry("decisionSequence", 3L)
                .containsEntry("height", 9L);
        PaymentsRecords.AccountRecordV1 record = new PaymentsRecords.AccountRecordV1(0, alice.keyHash(), 4, 1,
                List.of(Hash32.of(filled(32, 0x01))));
        assertThat(kernel.ruleValueFields("account", account, record.encode())).containsEntry("grants", 1L)
                .containsEntry("rotations", 1L).containsEntry("createdHeight", 4L);
        assertThat(AssetId.ADA.toString()).isEqualTo("lovelace");
    }
}
