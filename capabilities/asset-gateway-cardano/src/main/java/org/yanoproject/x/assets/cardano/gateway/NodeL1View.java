package org.yanoproject.x.assets.cardano.gateway;

import com.bloxbean.cardano.client.address.Address;
import org.yanoproject.api.rollback.RollbackCapableStore;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.AssetAmount;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayPlutus;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.VaultReconciliation;
import org.yanoproject.x.assets.contracts.AnchorObservationV1;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.GatewayDatums;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * This node's own L1 UTxO view in the settlement core's protocol-neutral form (ADR-059 D8h §1: every input is resolved
 * against the member's own view). Reads are bounded pages; an unavailable view resolves nothing, so the body check
 * refuses and the builder retries.
 */
final class NodeL1View {
    static final int PAGE = 100;
    static final int MAX_PAGES = 50;

    private final Supplier<UtxoState> view;

    NodeL1View(Supplier<UtxoState> view) {
        this.view = view;
    }

    Optional<ResolvedOutput> resolve(ResolvedOutput.Outpoint outpoint) {
        UtxoState state = view.get();
        if (state == null) return Optional.empty();
        try {
            return state.getUtxo(outpoint.txIdHex(), outpoint.index()).map(NodeL1View::convert);
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /** What a point read of the view established. */
    enum Read {
        PRESENT,
        ABSENT,
        /** The read failed, or the view could not show that an empty answer is a real absence. */
        UNKNOWN
    }

    /**
     * The slot of the last L1 block applied to this node's UTxO view; empty when the view cannot tell (no view, a
     * disabled store, no applied point yet, which the store reports as a negative slot, or a failed read). It moves
     * only as blocks are applied, so a stale view reports a stale tip.
     */
    OptionalLong appliedTipSlot() {
        UtxoState state = view.get();
        if (!(state instanceof RollbackCapableStore store)) return OptionalLong.empty();
        try {
            if (!state.isEnabled()) return OptionalLong.empty();
            long slot = store.getLatestAppliedSlot();
            return slot < 0 ? OptionalLong.empty() : OptionalLong.of(slot);
        } catch (RuntimeException unavailable) {
            return OptionalLong.empty();
        }
    }

    /**
     * The last L1 block applied to this node's UTxO view, slot <b>and</b> block hash, read under the store's own
     * exclusion; empty when either is unknown (no view, a disabled store, no applied point yet, a store that does not
     * name the block hash, or a failed read). The reconciliation (D15) names this point, so a scan whose point cannot
     * be established is never compared.
     */
    Optional<VaultReconciliation.L1Point> appliedPoint() {
        UtxoState state = view.get();
        if (!(state instanceof RollbackCapableStore store)) return Optional.empty();
        try {
            if (!state.isEnabled()) return Optional.empty();
            RollbackCapableStore.AppliedPoint point = store.readAtLatestAppliedPoint(applied -> applied);
            if (point == null || point.slot() < 0 || point.blockHash() == null) return Optional.empty();
            return Optional.of(new VaultReconciliation.L1Point(point.slot(), point.blockHash()));
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /**
     * Whether the view has ever held {@code outpoint}, spent or unspent: the output of a transaction it applied. The
     * host's point reads answer empty on a failure too, so an empty answer is {@link Read#ABSENT} only while the
     * applied tip can be read, and {@link Read#UNKNOWN} otherwise.
     */
    Read known(ResolvedOutput.Outpoint outpoint) {
        UtxoState state = view.get();
        if (state == null) return Read.UNKNOWN;
        try {
            if (state.getUtxoSpentOrUnspent(new Outpoint(outpoint.txIdHex(), outpoint.index())).isPresent()) {
                return Read.PRESENT;
            }
        } catch (RuntimeException unavailable) {
            return Read.UNKNOWN;
        }
        return appliedTipSlot().isPresent() ? Read.ABSENT : Read.UNKNOWN;
    }

    /** The most outputs at a vault address that one payout's custody scan reads. */
    static final int MAX_CUSTODY_SCAN = 100_000;

    /**
     * The accepted custody (V10) at the vault address that no pending submission spends, across every page of the
     * address up to {@link #MAX_CUSTODY_SCAN} outputs. The builder's usefulness selection then chooses within
     * {@code max-vault-inputs}: stopping at a prefix whose sum covers a batch could miss the one output that pays it in
     * few inputs (Codex #1).
     */
    List<ResolvedOutput> custody(VaultPins pins, Set<ResolvedOutput.Outpoint> held) {
        List<ResolvedOutput> custody = new ArrayList<>();
        for (int firstPage = 1; firstPage <= MAX_CUSTODY_SCAN / PAGE; firstPage += MAX_PAGES) {
            Window window = window(pins.vaultAddress(), firstPage);
            for (ResolvedOutput out : window.outputs()) {
                if (!held.contains(out.outpoint()) && PayoutTxBuilder.accepted(out, pins)) custody.add(out);
            }
            if (!window.more()) break;
        }
        return custody;
    }

    /**
     * Every output at the address, for the reconciliation (D15): empty unless the whole address was read, so a view
     * that is unavailable, a read that fails, an output this node cannot represent, or more than
     * {@link #MAX_CUSTODY_SCAN} outputs never pass for a complete scan.
     */
    Optional<List<ResolvedOutput>> scan(byte[] rawAddress) {
        UtxoState state = view.get();
        if (state == null) return Optional.empty();
        String bech32 = new Address(rawAddress).toBech32();
        List<ResolvedOutput> out = new ArrayList<>();
        try {
            for (int page = 1; page <= MAX_CUSTODY_SCAN / PAGE; page++) {
                List<Utxo> utxos = state.getUtxosByAddress(bech32, page, PAGE);
                for (Utxo utxo : utxos) out.add(convert(utxo));
                if (utxos.size() < PAGE) return Optional.of(out);
            }
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    /** One complete read of an address at one named point (ADR-065 Q32). */
    record PinnedScan(VaultReconciliation.L1Point point, List<ResolvedOutput> outputs) {
        PinnedScan {
            outputs = List.copyOf(outputs);
        }
    }

    /**
     * Every output at the address, read at one named L1 point (ADR-065 Q32): the read runs inside the store's
     * {@code readAtLatestAppliedPoint}, the host's point-pinned read, and every output it returns must have been created
     * at or before that point's slot, so an apply (or an apply and a rollback) that lands during the read is detected
     * rather than mixed into the scan. Empty when the store cannot name its point, the read is incomplete or fails, or
     * an output post-dates the point. Residual limit: a host whose pinned read is not exclusive could still let an
     * output spent and restored by an intervening apply and rollback be missed; callers also compare the point read
     * before and after their whole pass.
     */
    Optional<PinnedScan> scanPinned(byte[] rawAddress) {
        UtxoState state = view.get();
        if (!(state instanceof RollbackCapableStore store)) return Optional.empty();
        String bech32 = new Address(rawAddress).toBech32();
        try {
            if (!state.isEnabled()) return Optional.empty();
            return store.readAtLatestAppliedPoint(applied -> {
                if (applied == null || applied.slot() < 0 || applied.blockHash() == null) {
                    return Optional.<PinnedScan>empty();
                }
                List<ResolvedOutput> out = new ArrayList<>();
                for (int page = 1; page <= MAX_CUSTODY_SCAN / PAGE; page++) {
                    List<Utxo> utxos = state.getUtxosByAddress(bech32, page, PAGE);
                    for (Utxo utxo : utxos) {
                        if (utxo.slot() > applied.slot()) return Optional.<PinnedScan>empty();
                        out.add(convert(utxo));
                    }
                    if (utxos.size() < PAGE) {
                        return Optional.of(new PinnedScan(new VaultReconciliation.L1Point(applied.slot(),
                                applied.blockHash()), out));
                    }
                }
                return Optional.<PinnedScan>empty();
            });
        } catch (RuntimeException unavailable) {
            return Optional.empty();
        }
    }

    /** The exit-mode thread as one complete read establishes it (ADR-065 Q30). */
    enum ThreadMode { NORMAL, EXIT, UNKNOWN }

    /**
     * The pinned exit-mode thread, from a complete read of the thread address with no page cap: exactly one output
     * holding the thread token, with a {@code NORMAL} or {@code EXIT} datum; {@link ThreadMode#UNKNOWN} when the read
     * is incomplete or fails, or the thread is not there exactly once with one of those datums.
     */
    ThreadMode exitModeThread(VaultPins pins) {
        byte[] address = new byte[29];
        address[0] = (byte) (0x70 | pins.addressNetworkId());
        System.arraycopy(pins.exitModeScriptHash(), 0, address, 1, 28);
        Optional<PinnedScan> scan = scanPinned(address);
        if (scan.isEmpty()) return ThreadMode.UNKNOWN;
        List<ResolvedOutput> threads = scan.get().outputs().stream()
                .filter(out -> out.quantityOf(pins.exitModeToken()).equals(BigInteger.ONE)).toList();
        if (threads.size() != 1 || threads.getFirst().inlineDatum().isEmpty()) return ThreadMode.UNKNOWN;
        byte[] datum = threads.getFirst().inlineDatum().get();
        if (OpenVaultTxBuilder.isExitMode(datum)) return ThreadMode.EXIT;
        try {
            if (GatewayPlutus.isNormalMode(com.bloxbean.cardano.client.plutus.spec.PlutusData.deserialize(datum))) {
                return ThreadMode.NORMAL;
            }
        } catch (Exception malformed) {
            return ThreadMode.UNKNOWN;
        }
        return ThreadMode.UNKNOWN;
    }

    /** The first {@link #MAX_PAGES} pages of outputs at the address. */
    List<ResolvedOutput> at(byte[] rawAddress) {
        return window(rawAddress, 1).outputs();
    }

    /**
     * One window of outputs at the address: up to {@link #MAX_PAGES} pages from {@code firstPage}; {@code more} when
     * the window ended on a full page, so later pages may hold more.
     */
    record Window(List<ResolvedOutput> outputs, boolean more) {
    }

    Window window(byte[] rawAddress, int firstPage) {
        UtxoState state = view.get();
        List<ResolvedOutput> out = new ArrayList<>();
        if (state == null) return new Window(out, false);
        String bech32 = new Address(rawAddress).toBech32();
        for (int page = firstPage; page < firstPage + MAX_PAGES; page++) {
            List<Utxo> utxos = state.getUtxosByAddress(bech32, page, PAGE);
            for (Utxo utxo : utxos) {
                try {
                    out.add(convert(utxo));
                } catch (RuntimeException unreadable) {
                    // An output this node cannot represent is never selected.
                }
            }
            if (utxos.size() < PAGE) return new Window(out, false);
        }
        return new Window(out, true);
    }

    /** The live anchor: the one output at the pinned anchor script carrying the thread token with an accepted datum. */
    Optional<Anchored> anchor(VaultPins pins) {
        byte[] address = new byte[29];
        address[0] = (byte) (0x70 | pins.addressNetworkId());
        System.arraycopy(pins.anchor().scriptHash(), 0, address, 1, 28);
        VaultPins.Anchor pinned = pins.anchor();
        for (ResolvedOutput out : at(address)) {
            if (!out.quantityOf(pins.anchorToken()).equals(BigInteger.ONE)) continue;
            Optional<AnchorObservationV1.Anchored> datum = out.inlineDatum().flatMap(bytes ->
                    GatewayDatums.acceptedAnchorV2(bytes, pinned.genesisId(), pinned.applicationId(),
                            pinned.commitmentProfile(), pinned.formatFingerprint()));
            if (datum.isPresent()) return Optional.of(new Anchored(out, datum.get()));
        }
        return Optional.empty();
    }

    record Anchored(ResolvedOutput output, AnchorObservationV1.Anchored datum) {
    }

    Optional<ResolvedOutput> exitMode(VaultPins pins) {
        byte[] address = new byte[29];
        address[0] = (byte) (0x70 | pins.addressNetworkId());
        System.arraycopy(pins.exitModeScriptHash(), 0, address, 1, 28);
        return at(address).stream().filter(out -> out.quantityOf(pins.exitModeToken()).equals(BigInteger.ONE))
                .findFirst();
    }

    Optional<ResolvedOutput> shard(VaultPins pins, int shard) {
        return at(pins.shardAddress()).stream()
                .filter(out -> out.quantityOf(pins.shardToken(shard)).equals(BigInteger.ONE)).findFirst();
    }

    static ResolvedOutput convert(Utxo utxo) {
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        if (utxo.assets() != null) {
            for (AssetAmount asset : utxo.assets()) {
                if (asset.quantity().signum() <= 0) continue;
                assets.merge(AssetId.of(HexFormat.of().parseHex(asset.policyId()),
                        HexFormat.of().parseHex(asset.assetName() == null ? "" : asset.assetName())),
                        asset.quantity(), BigInteger::add);
            }
        }
        Optional<ResolvedOutput.ReferenceScript> script = Optional.empty();
        if (utxo.referenceScriptHash() != null && !utxo.referenceScriptHash().isBlank()) {
            int size = utxo.scriptRef() == null ? 0 : utxo.scriptRef().length() / 2;
            script = Optional.of(new ResolvedOutput.ReferenceScript(
                    HexFormat.of().parseHex(utxo.referenceScriptHash()), size, Optional.empty()));
        }
        return new ResolvedOutput(new ResolvedOutput.Outpoint(Hash32.ofHex(utxo.outpoint().txHash()),
                utxo.outpoint().index()), new Address(utxo.address()).getBytes(), utxo.lovelace(), assets,
                Optional.ofNullable(utxo.inlineDatum()), script);
    }
}
