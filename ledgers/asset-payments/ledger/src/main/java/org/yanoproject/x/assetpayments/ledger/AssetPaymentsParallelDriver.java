package org.yanoproject.x.assetpayments.ledger;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.outcomes.AppOutcomeEmitter;
import org.yanoproject.x.framework.api.appchain.parallel.CommitHook;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutionSupport;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelExecutor;
import org.yanoproject.x.framework.api.appchain.parallel.ParallelTask;
import org.yanoproject.x.framework.api.appchain.parallel.TaskOutput;
import org.yanoproject.x.framework.api.appchain.parallel.TaskView;
import org.yanoproject.x.framework.api.appchain.transition.AfterCommitEvents;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.VerifierFailures;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Optional;
import java.util.function.Function;

/**
 * The payments ledger's opt-in to the framework's parallel block executor (ADR-067 D13, milestone M3). Node-local and
 * off by default: it runs only when the node's {@code execution.parallel.mode} hands the standalone ledger an executor,
 * and a block's outputs are the serial driver's, byte for byte. Everything the opt-in adds lives here; removing this
 * class and its three call sites in {@link AssetPaymentsStateMachine} leaves the serial ledger.
 *
 * <p><b>The block.</b> The serial prologue (genesis, the marker prunes, the read-ahead, the wallet signature pass) and
 * the serial epilogue (the settlement flush, the backlog) are the machine's own. Between them, the messages run in
 * block order: a maximal sequence of consecutive {@code asset-intent} messages is one executor run (the executor runs a
 * run shorter than {@code min-run} in order); every other message of this ledger (an L1 observation, a governance,
 * issuer or KYC command) is a barrier, applied serially on the live state, since it writes what every intent reads;
 * a message on a topic this ledger does not handle does nothing on either path and is skipped.</p>
 *
 * <p><b>Tasks and merges.</b> An intent's task is the serial driver's decision ({@link
 * AssetPaymentsStateMachine#decideIntent}) against the task's view: it reads only through the view and writes, emits
 * and counts nothing. Its commit hook is the serial driver's merge ({@link AssetPaymentsStateMachine#mergeIntent})
 * through the hook's writer: it appends the used-intent queue entry against the live queue, commits the intent's
 * writes, emits its receipts and counts it. The serial driver runs the same two steps, so there is one code path.
 * The queue keys are commit-only (D3.6): only the merge reads and writes them, and their value decides only whether the
 * merge drops the intent. The claim sequence, balances, markers and every other key stay ordinary: a task's writes
 * depend on them.</p>
 *
 * <p><b>Speculation.</b> An authorization that absorbs a verifier exception as a rejection marks its task's result as
 * unusable speculatively ({@link VerifierFailures}), so the executor runs that intent again in order. A decision that
 * overflows the stack is carried to the merge, which throws it where the serial driver would.</p>
 */
final class AssetPaymentsParallelDriver {
    /** The commit-only keys (ADR-067 D3.6): the used-intent pruning queue's entries and its metadata. */
    static final List<byte[]> COMMIT_ONLY_PREFIXES = List.of(
            concat(AssetPaymentsContract.PREFIX, "used-queue/"),
            AssetPaymentsContract.usedQueueMetaKey());

    private final AssetPaymentsStateMachine machine;
    private final AssetPaymentsKernel intents;
    /** Executor runs this driver handed over, for tests and the benchmark; node-local. */
    private long runs;

    AssetPaymentsParallelDriver(AssetPaymentsStateMachine machine, AssetPaymentsKernel intents) {
        this.machine = machine;
        this.intents = intents;
    }

    /** The opt-in a standalone ledger declares; a composite component stays serial (ADR-067 D15). */
    static ParallelExecutionSupport support(boolean standalone) {
        return standalone ? ParallelExecutionSupport.optimistic(COMMIT_ONLY_PREFIXES) : ParallelExecutionSupport.SERIAL;
    }

    /** The block's executor, when the runtime bound one for this standalone ledger. */
    static Optional<ParallelExecutor> executor(AppBlockExecutionContext context, boolean standalone) {
        return standalone ? context.parallelExecutor() : Optional.empty();
    }

    /**
     * ADR-067 D13 (P1): starts this attempt's diagnostics. An executor attempt's are buffered until the runtime keeps
     * it; every other attempt records as before.
     */
    static void beginDiagnostics(LedgerDiagnostics diagnostics, AppBlockExecutionContext context, boolean standalone) {
        long height = context.block().height();
        Optional<ParallelExecutor> executor = executor(context, standalone);
        if (executor.isPresent()) {
            diagnostics.beginAttempt(height, executor.get().attempt(), executor.get()::onAttemptKept);
        } else {
            diagnostics.begin(height);
        }
    }

    long runs() {
        return runs;
    }

    /**
     * The block's messages, in order, with each run of consecutive intents handed to {@code executor}. {@code writer}
     * is the writer {@code apply} received, and {@code state} passes through to it unbuffered, so no write is held
     * across a run.
     */
    void applyMessages(AppBlockExecutionContext context, ParallelExecutor executor, AppStateWriter writer,
                       AssetAccounts.Store state, AppBlock block, List<AppMessage> messages,
                       AfterCommitEvents.Subscription after) {
        AppOutcomeEmitter outcomes = context.outcomes();
        CommitHook<AssetPaymentsStateMachine.IntentDecision> hook = (index, writes, decision, hookWriter) ->
                machine.mergeIntent(decision, StagedStore.over(hookWriter), block.height(), outcomes);
        int visible = 0;
        while (visible < messages.size()) {
            String topic = messages.get(visible).getTopic();
            if (!AssetPaymentsContract.INTENT_TOPIC.equals(topic)) {
                if (machine.handles(topic)) {
                    machine.applyMessage(context, state, block, messages, visible, after); // a barrier
                }
                visible++;
                continue;
            }
            List<IntentTask> run = new ArrayList<>();
            Map<AssetId, Optional<Hash32>> vaults = new ConcurrentHashMap<>();
            for (; visible < messages.size(); visible++) {
                AppMessage message = messages.get(visible);
                if (AssetPaymentsContract.INTENT_TOPIC.equals(message.getTopic())) {
                    run.add(new IntentTask(message, context.originalMessageIndex(visible), block, vaults));
                } else if (machine.handles(message.getTopic())) {
                    break;
                }
            }
            runs++;
            executor.run(writer, run, hook);
        }
    }

    /** One intent: the serial driver's decision against the task's view. */
    private final class IntentTask implements ParallelTask<AssetPaymentsStateMachine.IntentDecision> {
        private final AppMessage message;
        private final int originalIndex;
        private final AppBlock block;
        /** Each asset's vault at the run's start, shared by the run's predictions. */
        private final Map<AssetId, Optional<Hash32>> vaults;

        IntentTask(AppMessage message, int originalIndex, AppBlock block, Map<AssetId, Optional<Hash32>> vaults) {
            this.message = message;
            this.originalIndex = originalIndex;
            this.block = block;
            this.vaults = vaults;
        }

        @Override
        public TaskOutput<AssetPaymentsStateMachine.IntentDecision> execute(TaskView view) {
            AssetAccounts.Store store = StagedStore.readOnly(view);
            try {
                return TaskOutput.of(VerifierFailures.reportingTo(view::invalidateSpeculation,
                        () -> machine.decideIntent(store, message, originalIndex, block)));
            } catch (StackOverflowError overflow) {
                // Thread-dependent: only an in-order execution may decide it, and then the merge throws it.
                view.invalidateSpeculation();
                return TaskOutput.of(new AssetPaymentsStateMachine.IntentDecision.Overflowed(overflow));
            }
        }

        @Override
        public Collection<byte[]> predictedKeys(AppStateReader base) {
            AssetAccounts.Store store = StagedStore.readOnly(base);
            Function<AssetId, Optional<Hash32>> resolve = asset -> vaults.computeIfAbsent(asset, unresolved -> {
                try {
                    return intents.resolvedVault(store, unresolved);
                } catch (RuntimeException | StackOverflowError unreadable) {
                    return Optional.empty();
                }
            });
            try {
                return dependencyKeys(PaymentsMessageV1.decode(message.getBody()), resolve);
            } catch (RuntimeException | StackOverflowError malformed) {
                return List.of(); // the task decides it as the serial driver does
            }
        }
    }

    /**
     * ADR-067 D13: the keys through which {@code message} may depend on an earlier intent of its run, from its
     * unverified envelope: the sender's account record and the intent's used marker; for a session intent, the grant;
     * for a transfer, the sender's and the recipient's exit leaves under the resolved vault and a session's usage key;
     * for a withdrawal, the claim sequence. It leaves out keys that many intents only read (registry, controls, holds),
     * which would make every intent depend on the first. Advice only: a wrong or missing key changes no outcome.
     */
    static List<byte[]> dependencyKeys(PaymentsMessageV1 message, Function<AssetId, Optional<Hash32>> vaults) {
        List<byte[]> keys = new ArrayList<>(7);
        try {
            byte[] envelopeBytes = AssetPaymentsKernel.unverifiedEnvelope(message);
            IntentEnvelopeV1 envelope = IntentEnvelopeV1.decode(envelopeBytes);
            byte[] from = envelope.accountId();
            keys.add(AssetPaymentsContract.accountKey(from));
            keys.add(AssetPaymentsContract.usedKey(GatewayIds.intentId(envelopeBytes)));
            Optional<Hash32> grant = envelope.authorizer() instanceof IntentEnvelopeV1.Session session
                    ? Optional.of(session.grantId()) : Optional.empty();
            grant.ifPresent(id -> keys.add(AssetPaymentsContract.grantKey(id)));
            if (AssetPaymentsContract.REQUEST_WITHDRAWAL.equals(envelope.action())) {
                keys.add(AssetPaymentsContract.claimSequenceKey());
            } else if (AssetPaymentsContract.TRANSFER.equals(envelope.action())) {
                PaymentsBodies.Transfer body = PaymentsBodies.Transfer.decode(envelope.body());
                Optional<Hash32> vault = vaults.apply(body.asset());
                if (vault.isPresent()) {
                    keys.add(KEYS.exitLeafKey(vault.get(), from));
                    keys.add(KEYS.exitLeafKey(vault.get(), body.toAccount()));
                    grant.ifPresent(id -> keys.add(AssetPaymentsContract.usageKey(id, vault.get())));
                }
            }
        } catch (RuntimeException | StackOverflowError undecodable) {
            // Predicted no further: the task decides the message as the serial driver does.
        }
        return keys;
    }

    /** Key derivation only: {@link AssetAccounts} key functions never read their store. */
    private static final AssetAccounts KEYS = new AssetAccounts(AssetPaymentsContract.PREFIX,
            new AssetAccounts.Store() {
                @Override public Optional<byte[]> get(byte[] key) { throw new UnsupportedOperationException(); }
                @Override public void put(byte[] key, byte[] value) { throw new UnsupportedOperationException(); }
                @Override public void delete(byte[] key) { throw new UnsupportedOperationException(); }
            });

    private static byte[] concat(byte[] prefix, String suffix) {
        byte[] tail = suffix.getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[prefix.length + tail.length];
        System.arraycopy(prefix, 0, out, 0, prefix.length);
        System.arraycopy(tail, 0, out, prefix.length, tail.length);
        return out;
    }
}
