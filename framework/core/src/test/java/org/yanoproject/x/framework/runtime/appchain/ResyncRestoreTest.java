package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.plugins.PluginProviderRegistry;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-068 §8 resync on real runtimes and stores. A healthy donor store is snapshotted offline; a stranded store of
 * the same member is replaced by that snapshot, with its own records exported to a sidecar first. The first start of K2's restored store verifies the manifest, binds the store, discards K1's
 * records above the tip, imports K2's own from its sidecar, and only then writes the verified marker.
 */
@Timeout(120)
class ResyncRestoreTest {
    private static final String CHAIN_ID = "resync";
    private static final long MAGIC = 424244;
    /** One member: the healthy donor store and the stranded member's restored seat are the same key. */
    private static final byte[] SEED = filled(31);
    private static final String MEMBER = key(SEED);
    private static final String OTHER = key(filled(33));
    private static final byte[] DONOR_OBSERVATION = "donor-journal".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OWN_OBSERVATION = "own-journal".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path directory;
    private StateCommitmentIdentity identity;

    /**
     * The restored store passes manifest verification with the sidecar beside it; the donor's records above the tip
     * are gone, the member's own are in, and its sink resumes no later than the snapshot's tip.
     */
    @Test
    void restoredStoreKeepsOnlyItsOwnRecordsAndPassesVerification() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path base = directory.resolve("member");
        Path store = strandedStoreReplacedBySnapshot(base, snapshot, 2);

        assertThat(AppChainCutover.verifySnapshot(store, CHAIN_ID, Set.of(MEMBER))).isEqualTo(2);
        start(base);

        assertThat(store.resolve(SnapshotManifest.VERIFIED_MARKER)).exists();
        assertThat(store.resolve(SnapshotManifest.RESTORE_IN_PROGRESS)).doesNotExist();
        try (AppLedgerStore ledger = open(store)) {
            // The donor's promises and progress above the tip: gone.
            assertThat(ledger.metaBytes("vote_lock_3")).isNull();
            assertThat(ledger.metaBytes("consensus_highest_prepared_3")).isNull();
            assertThat(ledger.observationRuntimeGet(DONOR_OBSERVATION)).isNull();
            // This member's own, from its sidecar.
            assertThat(ledger.metaBytes("consensus_timeout_3_1_" + MEMBER)).as("the stranded store's own, not the donor's")
                    .isEqualTo(new byte[]{7});
            assertThat(ledger.metaBytes("vote_lock_4")).isEqualTo(new byte[]{8});
            assertThat(ledger.observationRuntimeGet(OWN_OBSERVATION)).isEqualTo(new byte[]{9});
            assertThat(ledger.metaLong("sink_cursor_ab", -1)).as("own cursor 5, never past the tip").isEqualTo(2);
        }
    }

    /** A sidecar record that conflicts with a record the restored store keeps aborts the start. */
    @Test
    void conflictingSidecarRecordAbortsTheStartAndTheRetryNeedsAFreshCopy() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path base = directory.resolve("member");
        // Exported against a lower height: it carries a record at height 2, where the donor holds another value.
        Path store = strandedStoreReplacedBySnapshot(base, snapshot, 1);

        assertStartRefused(base, "conflicts with a record the restored store holds");
        assertThat(store.resolve(SnapshotManifest.VERIFIED_MARKER)).doesNotExist();
        assertStartRefused(base, "was interrupted after the store was opened");

        // The operator copies the snapshot again with a sidecar exported above the snapshot's tip.
        recopy(snapshot, store);
        Files.delete(ResyncSidecar.pathFor(store));
        exportFrom(strandedStore(), 2, store);
        start(base);
        assertThat(store.resolve(SnapshotManifest.VERIFIED_MARKER)).exists();
    }

    /** A crash after the import reached disk, before the verified marker: the next start refuses clearly. */
    @Test
    void crashBetweenTheImportAndTheVerifiedMarkerIsRefusedUntilRecopied() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path base = directory.resolve("member");
        Path store = strandedStoreReplacedBySnapshot(base, snapshot, 2);

        AppLedgerRuntime crashing = runtime(base);
        crashing.injectAfterResyncImport(() -> {
            throw new IllegalStateException("crash after the import");
        });
        try {
            assertThatThrownBy(crashing::start).hasStackTraceContaining("crash after the import");
        } finally {
            crashing.close();
        }
        assertThat(store.resolve(SnapshotManifest.VERIFIED_MARKER)).doesNotExist();
        assertStartRefused(base, "Copy the snapshot (and its resync sidecar) into place again");

        recopy(snapshot, store);
        start(base);
        assertThat(store.resolve(SnapshotManifest.VERIFIED_MARKER)).exists();
    }

    /** A sidecar of another member, or one exported above the snapshot's tip, refuses the start. */
    @Test
    void sidecarOfAnotherMemberOrAboveTheTipIsRefused() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path base = directory.resolve("member");
        Path store = strandedStoreReplacedBySnapshot(base, snapshot, 2);
        Files.delete(ResyncSidecar.pathFor(store));
        new ResyncSidecar(CHAIN_ID, OTHER, 2, Map.of(), Map.of(), Map.of()).write(store);
        assertStartRefused(base, "holds member " + OTHER + "'s records");

        recopy(snapshot, store);
        Files.delete(ResyncSidecar.pathFor(store));
        new ResyncSidecar(CHAIN_ID, MEMBER, 5, Map.of(), Map.of(), Map.of()).write(store);
        assertStartRefused(base, "past this snapshot's tip 2");
    }

    /** A copied snapshot whose file was changed fails the offline check before any start. */
    @Test
    void verifySnapshotRefusesAChangedFile() throws Exception {
        Path snapshot = donorSnapshotWithPromises();
        Path copy = directory.resolve("copy").resolve(CHAIN_ID);
        copyTree(snapshot, copy);
        try (Stream<Path> files = Files.list(copy)) {
            Path sst = files.filter(file -> file.getFileName().toString().endsWith(".sst")).findFirst()
                    .orElseThrow();
            Files.write(sst, new byte[]{1}, java.nio.file.StandardOpenOption.APPEND);
        }

        assertThatThrownBy(() -> AppChainCutover.verifySnapshot(copy, CHAIN_ID, Set.of(MEMBER)))
                .hasMessageContaining("do not match the manifest");
    }

    /**
     * The export finds where the stranded store forked from the snapshot, and the restored member's sink resumes
     * before that height, so its consumer receives the group's block there.
     */
    @Test
    void exportFindsTheForkHeightAndTheSinkResumesBeforeIt() throws Exception {
        Path donorBase = directory.resolve("donor");
        runTo(donorBase, 1, "d");
        Path atOne = directory.resolve("snapshot-at-one");
        AppLedgerRuntime donor = runtime(donorBase, SEED);
        try {
            donor.start();
            donor.snapshot(atOne.toString());
        } finally {
            donor.close();
        }
        // The stranded copy finalizes its own block at height 2; the donor finalizes another one.
        Path strandedBase = directory.resolve("stranded");
        Path stranded = strandedBase.resolve(CHAIN_ID);
        copyTree(atOne, stranded);
        AppChainCutover.adopt(stranded, CutoverMarker.genesis(CHAIN_ID), MEMBER);
        runTo(strandedBase, 2, "forked");
        try (AppLedgerStore ledger = open(stranded)) {
            ledger.metaPutLong("sink_cursor_ab", 2);
        }
        runTo(donorBase, 2, "canonical");
        Path snapshot = directory.resolve("snapshot");
        AppChainCutover.snapshot(donorBase.resolve(CHAIN_ID), snapshot, CHAIN_ID,
                new AppMessageSigner(HexFormat.of().formatHex(SEED)));

        ResyncSidecar sidecar = AppChainCutover.exportSidecar(stranded, CHAIN_ID, MEMBER, snapshot);

        assertThat(sidecar.aboveHeight).isEqualTo(2);
        assertThat(sidecar.forkHeight).isEqualTo(2);
        Path base = directory.resolve("member");
        Path store = base.resolve(CHAIN_ID);
        Files.createDirectories(base);
        Files.move(ResyncSidecar.pathFor(stranded), ResyncSidecar.pathFor(store));
        copyTree(snapshot, store);
        AppChainCutover.adopt(store, CutoverMarker.genesis(CHAIN_ID), MEMBER);
        start(base);
        try (AppLedgerStore ledger = open(store)) {
            assertThat(ledger.metaLong("sink_cursor_ab", -1)).as("before the fork height").isEqualTo(1);
        }
    }

    /** Run (or resume) a runtime on {@code base} until its tip reaches {@code height}. */
    private void runTo(Path base, long height, String label) throws Exception {
        AppLedgerRuntime node = runtime(base, SEED);
        try {
            node.start();
            identity = node.stateCommitmentIdentity().orElseThrow();
            for (int message = 0; node.tipHeight() < height && message < 50; message++) {
                node.submit("orders", (label + message).getBytes(StandardCharsets.UTF_8));
                long next = node.tipHeight() + 1;
                long deadline = System.currentTimeMillis() + 5_000;
                while (node.tipHeight() < next && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
            }
            assertThat(node.tipHeight()).isEqualTo(height);
        } finally {
            node.close();
        }
    }

    // ------------------------------------------------------------------

    /**
     * The donor runs to height 2, stops, holds records above its tip (its promises: a vote lock, its own timeout, a
     * prepared certificate, its view and a record at the tip that a lower export would collide with), its
     * observation journal and a sink cursor; then an offline snapshot of its stopped store.
     */
    private Path donorSnapshotWithPromises() throws Exception {
        Path donorBase = directory.resolve("donor");
        AppLedgerRuntime donor = runtime(donorBase, SEED);
        try {
            donor.start();
            identity = donor.stateCommitmentIdentity().orElseThrow();
            for (int message = 0; donor.tipHeight() < 2 && message < 50; message++) {
                donor.submit("orders", ("m" + message).getBytes(StandardCharsets.UTF_8));
                long next = donor.tipHeight() + 1;
                long deadline = System.currentTimeMillis() + 5_000;
                while (donor.tipHeight() < next && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
            }
            assertThat(donor.tipHeight()).isEqualTo(2);
        } finally {
            donor.close();
        }
        Path donorStore = donorBase.resolve(CHAIN_ID);
        try (AppLedgerStore ledger = open(donorStore)) {
            ledger.metaPutBytesSync("vote_lock_3", new byte[]{1});
            ledger.metaPutBytesSync("consensus_timeout_3_1_" + MEMBER, new byte[]{2});
            ledger.metaPutBytesSync("consensus_highest_prepared_3", new byte[]{3});
            ledger.metaPutBytesSync("vote_lock_2", new byte[]{4});
            ledger.metaPutLong("sink_cursor_ab", 2);
            ledger.observationRuntimePutSync(DONOR_OBSERVATION, new byte[]{5});
        }
        Path snapshot = directory.resolve("snapshot");
        AppChainCutover.snapshot(donorStore, snapshot, CHAIN_ID, new AppMessageSigner(
                HexFormat.of().formatHex(SEED)));
        return snapshot;
    }

    /** The stranded member's stopped store, with its own records. */
    private Path strandedStore() throws Exception {
        Path stranded = directory.resolve("stranded-original").resolve(CHAIN_ID);
        if (!Files.exists(stranded)) {
            try (AppLedgerStore ledger = new AppLedgerStore(stranded.toString(), LoggerFactory.getLogger(getClass()),
                    TestStateCommitments.MPF)) {
                ledger.metaPutBytesSync("consensus_timeout_3_1_" + MEMBER, new byte[]{7});
                ledger.metaPutBytesSync("vote_lock_4", new byte[]{8});
                ledger.metaPutBytesSync("vote_lock_2", new byte[]{6}); // collides with the donor's below its tip
                ledger.metaPutLong("sink_cursor_ab", 5);
                ledger.observationRuntimePutSync(OWN_OBSERVATION, new byte[]{9});
            }
        }
        return stranded;
    }

    /**
     * §8 steps 3 and 4: export the stranded member's own records above {@code above}, move its store aside, copy the
     * snapshot into the store path with the sidecar beside it, and adopt the donor's (genesis) marker.
     */
    private Path strandedStoreReplacedBySnapshot(Path base, Path snapshot, long above) throws Exception {
        Path store = base.resolve(CHAIN_ID);
        exportFrom(strandedStore(), above, store);
        copyTree(snapshot, store);
        AppChainCutover.adopt(store, CutoverMarker.genesis(CHAIN_ID), MEMBER);
        return store;
    }

    private void exportFrom(Path strandedStore, long above, Path restoredStore) throws Exception {
        ResyncSidecar sidecar = AppChainCutover.exportSidecar(strandedStore, CHAIN_ID, MEMBER, above);
        Files.createDirectories(ResyncSidecar.pathFor(restoredStore).getParent());
        Files.move(ResyncSidecar.pathFor(strandedStore), ResyncSidecar.pathFor(restoredStore));
        assertThat(sidecar.member).isEqualTo(MEMBER);
    }

    private void recopy(Path snapshot, Path store) throws Exception {
        try (Stream<Path> paths = Files.walk(store)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
        copyTree(snapshot, store);
    }

    private void start(Path base) throws Exception {
        AppLedgerRuntime member = runtime(base);
        try {
            member.start();
            assertThat(member.tipHeight()).isEqualTo(2);
        } finally {
            member.close();
        }
    }

    private void assertStartRefused(Path base, String reason) {
        AppLedgerRuntime member = runtime(base);
        try {
            assertThatThrownBy(member::start).hasStackTraceContaining(reason);
        } finally {
            member.close();
        }
    }

    private AppLedgerStore open(Path store) {
        return new AppLedgerStore(store.toString(), LoggerFactory.getLogger(getClass()), identity);
    }

    private AppLedgerRuntime runtime(Path base) {
        return runtime(base, SEED);
    }

    private AppLedgerRuntime runtime(Path base, byte[] seed) {
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexFormat.of().formatHex(seed))
                .memberKeysHex(Set.of(MEMBER))
                .proposerKeyHex(MEMBER)
                .threshold(1)
                .blockIntervalMs(50)
                .stateMachineId("resync")
                .stateCommitmentIdentity(TestStateCommitments.MPF)
                .ledgerPath(base.toString())
                .pluginSettings(Map.of(AppLedgerOperatingProfile.SETTING, AppLedgerOperatingProfile.STANDALONE.id()))
                .build();
        return new AppLedgerRuntime(config, MAGIC, null, new Machine(), base.toString(),
                PluginProviderRegistry.empty(), LoggerFactory.getLogger(getClass()));
    }

    private static void copyTree(Path source, Path target) throws Exception {
        try (Stream<Path> paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.copy(path, destination);
                }
            }
        }
    }

    private static String key(byte[] seed) {
        return HexFormat.of().formatHex(KeyGenUtil.getPublicKeyFromPrivateKey(seed));
    }

    private static byte[] filled(int fill) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, (byte) fill);
        return bytes;
    }

    private static final class Machine implements AppStateMachine {
        @Override
        public String id() {
            return "resync";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            context.messages().forEach(message -> writer.put(message.getMessageId(), message.getBody()));
        }
    }
}
