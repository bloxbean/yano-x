package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.DBOptions;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteBatch;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.observation.ObservationProfileV1;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-069 T1 serial reference harness. Two ledgers execute the same blocks through the production system-input
 * kernel and commit path:
 *
 * <ul>
 *   <li>the <b>serial</b> chain commits each block before the next one opens its candidate;</li>
 *   <li>the <b>chained</b> chain executes a pair (N, N+1) the speculative way when D4 finds N plain: N on the
 *       committed state, then N+1 on a candidate chained on N's prepared commit (D3), and only then commits N and
 *       N+1. When N is not plain it falls back to the serial order, as the engine would.</li>
 * </ul>
 *
 * <p>Parity is always judged against the serial chain, an independent execution of the same bytes on a fresh store,
 * never against values the chained path derived ({@code §9.1}). {@link #closeAndCompareStores()} compares every
 * column family of the two databases byte for byte: MPF nodes, blocks, tip metadata, message and query indexes,
 * effect, observation and outcome rows.
 */
final class ChainedExecutionHarness implements AutoCloseable {

    static final String CHAIN = "chained-parity";
    /** The ledger's MPF node column family. */
    static final String MPF_NODES = "mpf_nodes";
    private static final byte[] SENDER = Arrays.copyOf("sender".getBytes(StandardCharsets.UTF_8), 32);

    /** What happens to N while the chained child executes. */
    enum MidRead {
        /** N commits after the child is prepared, as the engine's publication at N's commit would. */
        NONE,
        /** N commits, and its prepared commit closes, in the middle of the child's reads (at an {@code h:} body). */
        COMMIT_PARENT
    }

    /** A machine whose {@code h:} body runs the chain's mid-read hook. */
    interface Hooked {
        void bind(Supplier<Runnable> hook);
    }

    /** One executed but uncommitted block. */
    record Executed(AppBlock block, byte[] hash, StagedStateCommit commit, SystemInputKernel.Result inputs) {
    }

    final Chain serial;
    final Chain chained;
    private final Path serialPath;
    private final Path chainedPath;
    private boolean closed;

    ChainedExecutionHarness(Path directory, Supplier<? extends AppStateMachine> machines,
                            Map<String, String> settings) {
        this(directory, machines, settings, Chain::defaultKernel);
    }

    /** With the system-input kernel {@code kernels} builds for the chain's configuration (one per chain). */
    ChainedExecutionHarness(Path directory, Supplier<? extends AppStateMachine> machines,
                            Map<String, String> settings, Function<AppChainConfig, SystemInputKernel> kernels) {
        this.serialPath = directory.resolve("serial");
        this.chainedPath = directory.resolve("chained");
        this.serial = new Chain(serialPath, machines.get(), settings, kernels);
        this.chained = new Chain(chainedPath, machines.get(), settings, kernels);
    }

    /** Both chains commit one block serially. */
    void block(long timestamp, String... bodies) {
        serial.commitSerially(serial.next(timestamp, bodies));
        chained.commitSerially(chained.next(timestamp, bodies));
    }

    /**
     * The serial chain commits N then N+1; the chained chain builds N+1 on N's prepared commit when N is plain.
     *
     * @return the D4 reason N was not plain, or empty when the pair ran chained
     */
    Optional<PipelineBarrier.Reason> pair(long parentTime, String[] parentBodies, long childTime,
                                         String[] childBodies, MidRead midRead) {
        serial.commitSerially(serial.next(parentTime, parentBodies));
        serial.commitSerially(serial.next(childTime, childBodies));
        return chained.chainedPair(parentTime, parentBodies, childTime, childBodies, midRead);
    }

    Optional<PipelineBarrier.Reason> pair(long parentTime, String[] parentBodies, long childTime,
                                         String[] childBodies) {
        return pair(parentTime, parentBodies, childTime, childBodies, MidRead.NONE);
    }

    /** Persisted per-height facts both chains must agree on while open. */
    void assertSameHeights() {
        assertThat(chained.store.tipHeight()).isEqualTo(serial.store.tipHeight());
        for (long height = 1; height <= serial.store.tipHeight(); height++) {
            AppBlock expected = serial.store.block(height).orElseThrow();
            AppBlock actual = chained.store.block(height).orElseThrow();
            assertThat(AppBlockCodec.serialize(actual)).as("block bytes at %d", height)
                    .isEqualTo(AppBlockCodec.serialize(expected));
            assertThat(chained.store.outcomeRecordsAt(height)).as("outcome records at %d", height)
                    .isEqualTo(serial.store.outcomeRecordsAt(height));
        }
        assertThat(chained.store.stateRoot()).isEqualTo(serial.store.stateRoot());
        assertThat(chained.store.tipHash()).isEqualTo(serial.store.tipHash());
        // Per block, every operation the commit staged into its batch, in order (review item 5).
        assertThat(chained.stagedOperations.keySet()).isEqualTo(serial.stagedOperations.keySet());
        serial.stagedOperations.forEach((height, operations) -> assertThat(chained.stagedOperations.get(height))
                .as("operations staged at height %d", height).isEqualTo(operations));
    }

    /** Closes both ledgers and compares every column family of the two databases, key by key. */
    void closeAndCompareStores() {
        close();
        Map<String, Map<String, String>> expected = dump(serialPath);
        Map<String, Map<String, String>> actual = dump(chainedPath);
        assertThat(actual.keySet()).isEqualTo(expected.keySet());
        for (String family : expected.keySet()) {
            assertThat(actual.get(family)).as("column family %s", family).isEqualTo(expected.get(family));
        }
        assertThat(expected.get(MPF_NODES)).as("the comparison covers the MPF node set").isNotEmpty();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            serial.close();
            chained.close();
        }
    }

    /** Every key and value of every column family under {@code path}, opened read-only, hex encoded. */
    static Map<String, Map<String, String>> dump(Path path) {
        RocksDB.loadLibrary();
        HexFormat hex = HexFormat.of();
        Map<String, Map<String, String>> families = new TreeMap<>();
        List<byte[]> names;
        try (Options options = new Options()) {
            names = RocksDB.listColumnFamilies(options, path.toString());
        } catch (RocksDBException failure) {
            throw new IllegalStateException(failure);
        }
        List<ColumnFamilyDescriptor> descriptors = names.stream().map(ColumnFamilyDescriptor::new).toList();
        List<ColumnFamilyHandle> handles = new ArrayList<>();
        try (DBOptions options = new DBOptions();
             RocksDB db = RocksDB.openReadOnly(options, path.toString(), descriptors, handles)) {
            for (int index = 0; index < handles.size(); index++) {
                Map<String, String> rows = new TreeMap<>();
                try (RocksIterator rowsIterator = db.newIterator(handles.get(index))) {
                    for (rowsIterator.seekToFirst(); rowsIterator.isValid(); rowsIterator.next()) {
                        rows.put(hex.formatHex(rowsIterator.key()), hex.formatHex(rowsIterator.value()));
                    }
                }
                families.put(new String(names.get(index), StandardCharsets.UTF_8), rows);
            }
        } catch (RocksDBException failure) {
            throw new IllegalStateException(failure);
        } finally {
            handles.forEach(ColumnFamilyHandle::close);
        }
        return families;
    }

    /** One ledger, its machine, and the production system-input kernel. */
    static final class Chain implements AutoCloseable {
        final AppLedgerStore store;
        final AppStateMachine machine;
        final SystemInputKernel kernel;
        /** Run by an {@code h:} body during apply; set only while the chained child executes. */
        Runnable hook = () -> { };
        /**
         * Per committed height, the operations of its batch as RocksDB recorded them (the batch representation
         * without its 8-byte sequence number), hex encoded.
         */
        final Map<Long, String> stagedOperations = new TreeMap<>();
        private byte[] prevHash = AppBlock.GENESIS_PREV_HASH;
        private long height;
        private long sequence;

        Chain(Path path, AppStateMachine machine, Map<String, String> settings,
              Function<AppChainConfig, SystemInputKernel> kernels) {
            this.store = new AppLedgerStore(path.toString(), LoggerFactory.getLogger(ChainedExecutionHarness.class));
            this.machine = machine;
            if (machine instanceof Hooked hooked) {
                hooked.bind(() -> hook);
            }
            String member = "11".repeat(32);
            AppChainConfig config = AppChainConfig.builder(CHAIN)
                    .signingKeyHex("22".repeat(32))
                    .memberKeysHex(Set.of(member))
                    .proposerKeyHex(member)
                    .maxBlockMessages(100)
                    .stateCommitmentIdentity(TestStateCommitments.MPF)
                    .pluginSettings(new LinkedHashMap<>(settings))
                    .build();
            this.kernel = kernels.apply(config);
        }

        static SystemInputKernel defaultKernel(AppChainConfig config) {
            EffectsSettings effects = EffectsSettings.from(config);
            return new SystemInputKernel(effects,
                    new ConsensusProfileGuard(effects.consensusProfile(config)),
                    new ObservationProfileGuard(ObservationProfileV1.disabled()));
        }

        /** The next unexecuted block (state root placeholder) on this chain's current parent. */
        AppBlock next(long timestamp, String... bodies) {
            return unexecuted(++height, prevHash, timestamp, bodies);
        }

        /** The next unexecuted block on {@code parent}, which is executed but not yet committed. */
        AppBlock childOf(Executed parent, long timestamp, String... bodies) {
            return unexecuted(++height, parent.hash(), timestamp, bodies);
        }

        private AppBlock unexecuted(long blockHeight, byte[] parentHash, long timestamp, String... bodies) {
            List<AppMessage> messages = new ArrayList<>();
            for (String body : bodies) {
                long seq = ++sequence;
                byte[] payload = body.getBytes(StandardCharsets.UTF_8);
                byte[] id = AppMessage.computeMessageId(CHAIN, "t", SENDER, seq, 4_000_000_000L, payload);
                messages.add(AppMessage.builder().messageId(id).chainId(CHAIN).topic("t").sender(SENDER)
                        .senderSeq(seq).expiresAt(4_000_000_000L).body(payload).authScheme(0)
                        .authProof(new byte[64]).build());
            }
            return new AppBlock(AppBlock.BLOCK_VERSION, CHAIN, blockHeight, parentHash, 0, new byte[0], timestamp,
                    AppBlockCodec.messagesRoot(messages), new byte[32], messages, new byte[32],
                    FinalityCert.empty());
        }

        /** Executes {@code block} on {@code candidate} and prepares it; the candidate is consumed either way. */
        Executed execute(AppBlock block, CandidateState candidate) {
            StagedStateCommit staged = null;
            try {
                new StateCommitmentGuard(store.stateCommitmentIdentity()).apply(block.height(), candidate);
                SystemInputKernel.Result inputs = kernel.apply(machine,
                        AppBlockExecutionContext.fromValidatedBlock(block), candidate, store.fxReader(),
                        store.observationReader());
                staged = (StagedStateCommit) candidate.prepare();
                AppBlock applied = new AppBlock(block.version(), block.chainId(), block.height(),
                        block.consensusContextDigest(), block.view(), block.prevHash(), block.l1Slot(),
                        block.l1BlockHash(), block.timestamp(), block.messagesRoot(), staged.stateRoot(),
                        block.messages(), block.proposer(), block.justification(), block.cert());
                return new Executed(applied, AppBlockCodec.blockHash(applied), staged, inputs);
            } catch (RuntimeException | Error failure) {
                if (staged != null) {
                    staged.close();
                } else {
                    candidate.discard();
                }
                throw failure;
            }
        }

        /** Commits {@code executed} through the engine's commit order, then closes its prepared commit. */
        void commit(Executed executed) {
            try (WriteBatch batch = new WriteBatch()) {
                store.stageFx(batch, executed.block().height(), executed.inputs().effects());
                store.stageObservations(batch, executed.block().height(), executed.inputs().observations());
                store.stageOutcomes(batch, executed.block().height(), executed.inputs().outcomes());
                store.commitBlock(executed.block(), executed.hash(), executed.commit(), batch, List.of());
                byte[] representation = batch.data();
                stagedOperations.put(executed.block().height(),
                        HexFormat.of().formatHex(Arrays.copyOfRange(representation, 8, representation.length)));
                prevHash = executed.hash();
            } catch (RocksDBException failure) {
                throw new IllegalStateException(failure);
            } finally {
                executed.commit().close();
            }
        }

        private CandidateState committedCandidate(long target) {
            byte[] root = store.stateRoot();
            return store.stateBackend().beginCandidate(store.tipHeight(), root != null ? root : new byte[32],
                    target);
        }

        void commitSerially(AppBlock block) {
            Executed executed = execute(block, committedCandidate(block.height()));
            commit(executed);
            prevHash = executed.hash();
        }

        Optional<PipelineBarrier.Reason> chainedPair(long parentTime, String[] parentBodies, long childTime,
                                                    String[] childBodies, MidRead midRead) {
            AppBlock parentBlock = next(parentTime, parentBodies);
            Executed parent = execute(parentBlock, committedCandidate(parentBlock.height()));
            Optional<PipelineBarrier.Reason> barrier = PipelineBarrier.check(new PipelineBarrier.Parent(
                    parent.block(), parent.inputs(), true, machine.speculativeExecution(), false, false, false,
                    false));
            if (barrier.isPresent()) {
                commit(parent);
                prevHash = parent.hash();
                commitSerially(next(childTime, childBodies));
                return barrier;
            }
            MpfAuthenticatedStateBackend backend = (MpfAuthenticatedStateBackend) store.stateBackend();
            AppBlock childBlock = unexecuted(++height, parent.hash(), childTime, childBodies);
            CandidateState child = backend.tryBeginCandidateOn(parent.commit(), childBlock.height())
                    .orElseThrow(() -> new AssertionError("a chained candidate must open without contention"));
            boolean[] parentCommitted = {false};
            if (midRead == MidRead.COMMIT_PARENT) {
                hook = () -> {
                    commit(parent); // commits N and closes its prepared commit, between the child's reads
                    parentCommitted[0] = true;
                };
            }
            Executed executedChild;
            try {
                executedChild = execute(childBlock, child);
            } catch (RuntimeException | Error failure) {
                parent.commit().close();
                throw failure;
            } finally {
                hook = () -> { };
            }
            if (midRead == MidRead.COMMIT_PARENT) {
                assertThat(parentCommitted[0]).as("the child carried an h: body").isTrue();
            } else {
                commit(parent);
            }
            commit(executedChild);
            prevHash = executedChild.hash();
            return Optional.empty();
        }

        @Override
        public void close() {
            store.close();
        }
    }
}
