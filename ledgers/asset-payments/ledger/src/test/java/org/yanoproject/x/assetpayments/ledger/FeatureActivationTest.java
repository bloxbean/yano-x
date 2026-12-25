package org.yanoproject.x.assetpayments.ledger;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.Command;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.DecisionV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.Feature;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.FeatureActivate;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.Outcome;
import org.yanoproject.x.framework.api.appchain.AppStateReader;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.MEMBERS;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.Message;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.T0;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.governance;

/** ADR-078 T7 and the single-node part of T8: governed activation, and a build that does not know a feature. */
class FeatureActivationTest {
    private static final String LAG = "machines.asset-payments.feature-governance.min-activation-lag";

    private final PaymentsHarness ledger = harness(Set.of());
    private long sequence;

    private static PaymentsHarness harness(Set<Long> known) {
        return harness(known, AssetPaymentsPayoutTest.settings());
    }

    private static PaymentsHarness harness(Set<Long> known, Map<String, String> settings) {
        PaymentsHarness harness = new PaymentsHarness(settings);
        ((AssetPaymentsStateMachine) harness.machine).features = new LedgerFeatures(known);
        return harness;
    }

    private void idle(int blocks) {
        for (int i = 0; i < blocks; i++) ledger.block(T0 + ledger.height);
    }

    /** Decides one activation in the next block; returns the refusal reason, or "" when it applied. */
    private String decide(long feature, long height) {
        Command command = new Command(sequence, new FeatureActivate(feature, height));
        ledger.block(T0 + ledger.height, governance(0, command), governance(1, command));
        DecisionV1 decision = ledger.get(AssetPaymentsContract.governanceHistoryKey(sequence)).map(DecisionV1::decode)
                .orElseThrow();
        assertThat(decision).isEqualTo(new DecisionV1(sequence, command.encode(), ledger.height, ledger.lastTimestamp,
                List.of(MEMBERS.get(0), MEMBERS.get(1)), Optional.empty(), 0, 0,
                decision.reason().isEmpty() ? Outcome.APPLIED : Outcome.REFUSED, decision.reason()));
        sequence++;
        return decision.reason();
    }

    private static List<Feature> recorded(PaymentsHarness ledger) {
        return ledger.get(AssetPaymentsContract.featuresKey()).map(PaymentsGovernanceV1::decodeFeatures)
                .orElse(List.of());
    }

    @Test
    void theLagCountsFromTheDecidingBlockAndTheListStaysSorted() {
        long next = ledger.height + 1;
        assertThat(decide(9, next + 19)).isEqualTo("TOO_SOON");
        assertThat(recorded(ledger)).isEmpty();
        next = ledger.height + 1;
        assertThat(decide(9, next + 20)).isEmpty();
        assertThat(decide(3, 1_000)).isEmpty();
        assertThat(decide(3_000_000_000L, Long.MAX_VALUE)).isEmpty();
        assertThat(recorded(ledger)).containsExactly(new Feature(3, 1_000), new Feature(9, next + 20),
                new Feature(3_000_000_000L, Long.MAX_VALUE));
    }

    @Test
    void aPendingFeatureIsPostponedOrWithdrawnUntilTheBlockBeforeItsHeight() {
        long height = ledger.height + 1 + 20;
        assertThat(decide(7, height)).isEmpty();
        assertThat(decide(7, height)).isEqualTo("NOT_LATER");
        assertThat(decide(7, height - 1)).isEqualTo("NOT_LATER");
        assertThat(decide(8, 0)).isEqualTo("NOT_PENDING");
        idle((int) (height - 2 - ledger.height));
        assertThat(ledger.height + 1).isEqualTo(height - 1);
        assertThat(decide(7, height + 1)).isEmpty(); // one block later, one block before the height: no lag applies
        assertThat(recorded(ledger)).containsExactly(new Feature(7, height + 1));
        assertThat(ledger.height + 1).isEqualTo(height);
        assertThat(decide(7, 0)).isEmpty();
        assertThat(ledger.get(AssetPaymentsContract.featuresKey())).isEmpty(); // no empty list is stored
        assertThat(decide(7, 0)).isEqualTo("NOT_PENDING");
        // Withdrawn, it needs the full lag again.
        assertThat(decide(7, ledger.height + 1 + 19)).isEqualTo("TOO_SOON");
        assertThat(decide(7, ledger.height + 1 + 20)).isEmpty();
    }

    @Test
    void anActiveFeatureIsNeverChanged() {
        PaymentsHarness newer = harness(Set.of(7L));
        long height = newer.height + 1 + 20;
        Command activate = new Command(0, new FeatureActivate(7, height));
        newer.block(T0, governance(0, activate), governance(1, activate));
        while (newer.height < height - 1) newer.block(T0 + newer.height);
        long decided = 1;
        // The deciding block is the first active one, then a later one.
        for (long change : new long[] {0, height + 100, height, 0}) {
            Command command = new Command(decided, new FeatureActivate(7, change));
            newer.block(T0 + newer.height, governance(0, command), governance(1, command));
            assertThat(newer.get(AssetPaymentsContract.governanceHistoryKey(decided)).map(DecisionV1::decode)
                    .orElseThrow().reason()).isEqualTo("ALREADY_ACTIVE");
            decided++;
        }
        assertThat(recorded(newer)).containsExactly(new Feature(7, height));
    }

    @Test
    void atMost64FeaturesAreRecordedAndTwoDecisionsOfOneBlockBothCount() {
        List<Message> messages = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            Command command = new Command(i, new FeatureActivate(100 + i, 10_000));
            messages.add(governance(0, command));
            messages.add(governance(1, command));
        }
        ledger.block(T0, messages.toArray(Message[]::new));
        assertThat(recorded(ledger)).hasSize(64);
        sequence = 65;
        assertThat(ledger.get(AssetPaymentsContract.governanceHistoryKey(64)).map(DecisionV1::decode).orElseThrow()
                .reason()).isEqualTo("TOO_MANY_FEATURES");
        assertThat(decide(500, 5)).isEqualTo("TOO_SOON"); // checked first
        assertThat(decide(163, 20_000)).isEmpty(); // a full list still takes a postponement
        assertThat(decide(100, 0)).isEmpty();
        assertThat(decide(500, 10_000)).isEmpty();
    }

    /** B8, B9: both builds write the same state up to the height; there the one without the feature stops. */
    @Test
    void aBuildThatDoesNotKnowAnActiveFeatureStopsAndCatchesUpOnceUpgraded() {
        PaymentsHarness newer = harness(Set.of(7L));
        long height = ledger.height + 1 + 20;
        Command activate = new Command(0, new FeatureActivate(7, height));
        for (PaymentsHarness build : List.of(ledger, newer)) {
            build.block(T0, governance(0, activate), governance(1, activate));
        }
        while (ledger.height < height - 1) {
            for (PaymentsHarness build : List.of(ledger, newer)) build.block(T0 + build.height);
            assertThat(ledger.state).containsExactlyEntriesOf(newer.state);
        }
        // From here on the builds differ from the frozen reference, which has no stop rule.
        ledger.withoutReference();
        newer.withoutReference();
        Command pause = new Command(1, new PaymentsGovernanceV1.Pause());
        TreeMap<String, byte[]> before = new TreeMap<>(ledger.state);
        for (Message[] block : List.of(new Message[0], new Message[] {governance(0, pause), governance(1, pause)})) {
            assertThatThrownBy(() -> ledger.block(T0 + height, block)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("feature 7 (active from height " + height + ")");
            assertThat(ledger.state).containsExactlyEntriesOf(before);
            assertThat(ledger.height).isEqualTo(height - 1);
        }
        // A restart is refused exactly when the next block needs the feature.
        AssetPaymentsStateMachine restarted = (AssetPaymentsStateMachine) PaymentsHarness.machine(
                AssetPaymentsPayoutTest.settings());
        restarted.init(committed(ledger, height - 2), null);
        assertThatThrownBy(() -> restarted.init(committed(ledger, height - 1), null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("feature 7");
        restarted.features = new LedgerFeatures(Set.of(7L));
        restarted.init(committed(ledger, height - 1), null);
        // Upgraded, it executes the same blocks to the same state.
        ledger.machine = restarted;
        for (PaymentsHarness build : List.of(ledger, newer)) {
            build.block(T0 + height, governance(0, pause), governance(1, pause));
        }
        assertThat(ledger.state).containsExactlyEntriesOf(newer.state);
    }

    @Test
    void theLagIsABoundedConsensusSetting() {
        Map<String, String> settings = AssetPaymentsPayoutTest.settings();
        AssetPaymentsSettings defaults = AssetPaymentsSettings.parse(CHAIN, settings);
        assertThat(defaults.minActivationLag()).isEqualTo(20);
        settings.put(LAG, "20");
        assertThat(AssetPaymentsSettings.parse(CHAIN, settings).digest()).isEqualTo(defaults.digest());
        settings.put(LAG, "3");
        assertThat(AssetPaymentsSettings.parse(CHAIN, settings).digest()).isNotEqualTo(defaults.digest());
        PaymentsHarness quick = harness(Set.of(), settings);
        Command activate = new Command(0, new FeatureActivate(7, quick.height + 1 + 3));
        quick.block(T0, governance(0, activate), governance(1, activate));
        assertThat(recorded(quick)).hasSize(1);
        for (String outside : List.of("0", "100001")) {
            settings.put(LAG, outside);
            assertThatThrownBy(() -> AssetPaymentsSettings.parse(CHAIN, settings))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("min-activation-lag");
        }
    }

    private static AppStateReader committed(PaymentsHarness ledger, long height) {
        return new AppStateReader() {
            @Override public Optional<byte[]> get(byte[] key) {
                return Optional.ofNullable(ledger.state.get(HexFormat.of().formatHex(key)));
            }
            @Override public byte[] stateRoot() { return new byte[32]; }
            @Override public long committedHeight() { return height; }
        };
    }
}
