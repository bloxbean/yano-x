package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AssetStatus;
import org.yanoproject.x.assets.contracts.AssetDepositClaimV1;
import org.yanoproject.x.assets.contracts.DepositAdmission.Reason;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.assets.contracts.VaultOutputShape;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.OpenVaultFixture.*;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.*;

/**
 * ADR-065 D13: {@link OpenVaultViews} mirrors the ledger's {@code CLAIM_DEPOSIT} / {@code RELEASE_DEPOSIT} checks and
 * its admission (the state machine itself is consensus code and is not shared). Every refusal code is predicted by the
 * view and then produced by the real ledger's receipt; a source guard keeps the two code sets equal.
 */
class OpenVaultViewsAgreementTest {
    static final Path MACHINE = Path.of("src/main/java/org/yanoproject/x/assetpayments/ledger/"
            + "AssetPaymentsStateMachine.java");
    static final Path VIEWS = Path.of("src/main/java/org/yanoproject/x/assetpayments/ledger/OpenVaultViews.java");
    /** Codes the ledger emits that the domain API checks before the views (session-signed, malformed body). */
    static final Set<String> CHECKED_BEFORE = Set.of("OWNER_ONLY", "BAD_BODY");

    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final TestWallet carol = TestWallet.of(4);
    final TestWallet dave = TestWallet.of(5);
    final Set<String> seen = new TreeSet<>();
    Chain chain;

    @BeforeEach
    void setUp() {
        chain = new Chain(new PaymentsHarness(openSettings()));
        chain.block(chain.register(alice), chain.register(bob));
    }

    String view(TestWallet signer, Hash32 depositId, boolean claim) {
        OpenVaultViews.DepositActions actions = OpenVaultViews.DepositActions.decode(chain.ledger.query(
                OpenVaultViews.DEPOSIT_ACTIONS, OpenVaultViews.depositActionsRequest(depositId,
                        Optional.of(signer.accountId()))));
        return claim ? actions.claim() : actions.release();
    }

    /** The view's verdict now, then the ledger's receipt for the same intent: both must be {@code expected}. */
    void agree(TestWallet signer, Hash32 depositId, boolean claim, String expected) {
        String predicted = view(signer, depositId, claim);
        IntentEnvelopeV1 envelope = claim ? chain.claim(signer, depositId) : chain.release(signer, depositId);
        chain.block(chain.owner(signer, envelope));
        String receipt = chain.reason(envelope);
        assertThat(predicted).as("view, " + (claim ? "claim " : "release ") + expected).isEqualTo(expected);
        assertThat(receipt).as("ledger, " + (claim ? "claim " : "release ") + expected).isEqualTo(expected);
        seen.add(expected);
    }

    List<String> probe(Hash32 vaultId, TestWallet beneficiary) {
        return OpenVaultViews.decodeCodes(chain.ledger.query(OpenVaultViews.CREDIT_PROBE, OpenVaultViews
                .probeRequest(vaultId, beneficiary.accountId(), BigInteger.TEN, BigInteger.valueOf(1_500_000))));
    }

    @Test
    void everyClaimAndReleaseRefusalIsPredictedByTheViewAndWrittenByTheLedger() throws IOException {
        Hash32 unknown = Hash32.ofHex("ee".repeat(32));
        agree(alice, unknown, true, "UNKNOWN_DEPOSIT");
        agree(alice, unknown, false, "UNKNOWN_DEPOSIT");
        Observed small = chain.deposit(alice, Map.of(NEWT, BigInteger.TEN));
        Observed big = chain.deposit(alice, Map.of(NEWT, Quantities.MAX_U64.subtract(BigInteger.TEN)));
        Observed over = chain.deposit(alice, Map.of(NEWT, BigInteger.ONE));
        chain.block(small.message(), big.message(), over.message());

        agree(alice, small.depositId(), true, "LANE_NOT_LISTED");
        agree(bob, small.depositId(), true, "NOT_BENEFICIARY");
        agree(bob, small.depositId(), false, "NOT_BENEFICIARY");
        chain.list(NEWT, "NEWT");
        agree(alice, small.depositId(), true, "LANE_NOT_FUNDED");
        chain.block(chain.topUp(NEWT_LANE, FLOOR).message());
        agree(alice, small.depositId(), true, "NOT_BOOTSTRAPPED");
        chain.block(chain.shardBootstrap());
        agree(alice, small.depositId(), true, "NOT_ANCHORED");
        chain.block(chain.anchor(true, MEMBERS, 2), chain.anchor(false, MEMBERS, 2));
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.DEPOSITS_PAUSED));
        agree(alice, small.depositId(), true, "DEPOSITS_PAUSED");
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.ACTIVE));
        agree(alice, small.depositId(), true, "");
        agree(alice, big.depositId(), true, "");
        agree(alice, over.depositId(), true, "BALANCE_OVERFLOW");
        agree(alice, small.depositId(), true, "NOT_HELD");
        agree(alice, small.depositId(), false, "NOT_RELEASABLE");
        agree(alice, over.depositId(), false, "");

        // A dedicated vault's record is never released (its owner registers first: admission authorizes only then).
        Hash32 tx = chain.nextTx();
        Hash32 dedicated = GatewayIds.depositId(USDM_VAULT, tx, 0);
        AssetDepositClaimV1 claim = new AssetDepositClaimV1(dedicated, USDM_VAULT, tx, 0, 1_000, Hash32.of(L1_BLOCK),
                VaultOutputShape.DEPOSIT, new AssetDepositClaimV1.Account(carol.accountId()), BigInteger.TEN,
                BigInteger.valueOf(1_500_000), 0, Hash32.of(filled(32, 0xee)));
        chain.block(deposit(new L1Observation(OBSERVER, new L1Observation.TransactionAnchor(tx.bytes()), 0, 1_000,
                L1_BLOCK, claim.encode())));
        assertThat(view(carol, dedicated, false)).isEqualTo(OpenVaultViews.ACCOUNT_NOT_REGISTERED);
        chain.block(chain.register(carol));
        agree(carol, dedicated, false, "NOT_OPEN_VAULT");

        // W13: an open-vault UNKNOWN_BENEFICIARY record is releasable once its owner registers, not before.
        Observed orphan = chain.deposit(dave, Map.of(NEWT, BigInteger.TEN));
        chain.block(orphan.message());
        assertThat(chain.record(orphan.depositId()).reason()).isEqualTo(Reason.UNKNOWN_BENEFICIARY);
        assertThat(view(dave, orphan.depositId(), false)).isEqualTo(OpenVaultViews.ACCOUNT_NOT_REGISTERED);
        chain.block(chain.register(dave));
        agree(dave, orphan.depositId(), false, "");
        assertThat(chain.record(orphan.depositId()).reason()).isEqualTo(Reason.RELEASED);

        Observed late = chain.deposit(bob, Map.of(TOKE, BigInteger.TEN));
        chain.block(late.message(), chain.exitMode());
        agree(bob, late.depositId(), true, "EXIT_MODE");
        agree(bob, late.depositId(), false, "EXIT_MODE");

        // Every receipt code of the two actions is covered, except those the API checks first and a claim's
        // UNKNOWN_BENEFICIARY, which no signed claim can reach (its signer is registered by admission).
        Set<String> expected = new TreeSet<>(ledgerCodes());
        expected.removeAll(CHECKED_BEFORE);
        expected.remove("UNKNOWN_BENEFICIARY");
        expected.add("");
        assertThat(seen).containsAll(expected);
    }

    @Test
    void theCreditProbeMatchesWhatAdmissionRecords() {
        chain.list(NEWT, "NEWT");
        // Held: listed but not creditable, or not listed at all.
        assertThat(probe(NEWT_LANE, alice)).containsExactly("LANE_NOT_FUNDED", "NOT_BOOTSTRAPPED", "NOT_ANCHORED");
        assertThat(probe(TOKE_LANE, alice)).containsExactly("LANE_NOT_LISTED");
        Observed held = chain.deposit(alice, Map.of(NEWT, BigInteger.TEN));
        Observed unlisted = chain.deposit(alice, Map.of(TOKE, BigInteger.TEN));
        chain.block(held.message(), unlisted.message());
        assertThat(chain.record(held.depositId()).reason()).isEqualTo(Reason.PENDING_LISTING);
        assertThat(chain.record(unlisted.depositId()).reason()).isEqualTo(Reason.PENDING_LISTING);
        // Credited: every gate open.
        chain.block(chain.topUp(NEWT_LANE, FLOOR).message());
        chain.openGate();
        assertThat(probe(NEWT_LANE, alice)).isEmpty();
        Observed credited = chain.deposit(alice, Map.of(NEWT, BigInteger.TEN));
        chain.block(credited.message());
        assertThat(chain.record(credited.depositId()).status()).isEqualTo(DepositRecordV1.Status.CREDITED);
        // Paused.
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.DEPOSITS_PAUSED));
        assertThat(probe(NEWT_LANE, alice)).containsExactly("DEPOSITS_PAUSED");
        Observed paused = chain.deposit(alice, Map.of(NEWT, BigInteger.TEN));
        chain.block(paused.message());
        assertThat(chain.record(paused.depositId()).reason()).isEqualTo(Reason.DEPOSITS_PAUSED);
        // An unregistered beneficiary's credit is refused at admission.
        chain.govern(new PaymentsGovernanceV1.AssetStatusChange(NEWT_LANE, AssetStatus.ACTIVE));
        assertThat(probe(NEWT_LANE, dave)).containsExactly("UNKNOWN_BENEFICIARY");
        Observed orphan = chain.deposit(dave, Map.of(NEWT, BigInteger.TEN));
        chain.block(orphan.message());
        assertThat(chain.record(orphan.depositId()).reason()).isEqualTo(Reason.UNKNOWN_BENEFICIARY);
    }

    /**
     * The receipt codes the ledger can write for {@code CLAIM_DEPOSIT} and {@code RELEASE_DEPOSIT}, read from its
     * source, equal the codes the view can report (less those the API checks first, and the view's admission code).
     */
    @Test
    void theMirrorCanEmitExactlyTheLedgersCodes() throws IOException {
        Set<String> ledger = new TreeSet<>(ledgerCodes());
        ledger.removeAll(CHECKED_BEFORE);
        Set<String> mirror = new TreeSet<>();
        Matcher literal = Pattern.compile("\"([A-Z][A-Z_]+)\"").matcher(Files.readString(VIEWS));
        while (literal.find()) mirror.add(literal.group(1));
        Matcher reason = Pattern.compile("Reason\\.([A-Z][A-Z_]+)\\.name\\(\\)").matcher(Files.readString(VIEWS));
        while (reason.find()) mirror.add(reason.group(1));
        mirror.remove(OpenVaultViews.ACCOUNT_NOT_REGISTERED);
        assertThat(mirror).isEqualTo(ledger);
    }

    /** claimDeposit's and releaseDeposit's rejections, creditGate's gates, refuseCredit's reasons and the freeze. */
    static Set<String> ledgerCodes() throws IOException {
        String source = Files.readString(MACHINE);
        Set<String> codes = new TreeSet<>();
        for (String method : List.of("private Result claimDeposit(", "private Result releaseDeposit(")) {
            Matcher rejected = Pattern.compile("Result\\.rejected\\(\"([A-Z_]+)\"\\)").matcher(body(source, method));
            while (rejected.find()) codes.add(rejected.group(1));
        }
        Matcher gate = Pattern.compile("return \"([A-Z_]+)\";").matcher(body(source, "private String creditGate("));
        while (gate.find()) codes.add(gate.group(1));
        Matcher credit = Pattern.compile("DepositAdmission\\.Reason\\.([A-Z_]+)")
                .matcher(body(source, "private Optional<DepositAdmission.Reason> refuseCredit("));
        while (credit.find()) codes.add(credit.group(1));
        assertThat(body(source, "private Result execute(")).contains("Result.rejected(\"EXIT_MODE\")");
        codes.add("EXIT_MODE");
        return codes;
    }

    static String body(String source, String signature) {
        int start = source.indexOf(signature);
        assertThat(start).as(signature).isNotNegative();
        return source.substring(start, source.indexOf("\n    }\n", start));
    }
}
