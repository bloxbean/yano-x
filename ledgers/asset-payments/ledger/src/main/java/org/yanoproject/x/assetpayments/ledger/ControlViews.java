package org.yanoproject.x.assetpayments.ledger;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * ADR-066 D9: the read-only committed views of the asset controls behind the payments domain API. Each reads one
 * root-fixed snapshot and returns the stored records exactly, so a client can verify each against its state key.
 *
 * <pre>
 * asset-payments/controls          vault_id(32)              -> [controls / h'', issuer_pause / h'']
 * asset-payments/account-controls  account_id(28)            -> [hold / h'', [* [vault_id, frozen / h'']]]
 *                                                                (one entry per genesis vault that declares controls)
 * asset-payments/issuer-receipt    [vault_id, command_id]    -> [receipt / h'']
 * asset-payments/forced-transfers  [account_id / h'', before, limit]
 *                                                             -> [[* [sequence, record]], next_before, scanned]
 * </pre>
 *
 * <p>{@code forced-transfers} scans the dense {@code ap/forced-transfer/} sequence newest first from {@code before}
 * (exclusive; 0 means from the newest), at most {@link #MAX_SCAN} records per call, keeping those that involve the
 * account (or all, for an empty account); {@code next_before} is 0 once the scan reached the first record.
 */
final class ControlViews {
    static final String CONTROLS = "asset-payments/controls";
    static final String ACCOUNT_CONTROLS = "asset-payments/account-controls";
    static final String ISSUER_RECEIPT = "asset-payments/issuer-receipt";
    static final String FORCED_TRANSFERS = "asset-payments/forced-transfers";
    static final int MAX_SCAN = 2_048;
    static final int MAX_PAGE = 64;

    private final AssetPaymentsSettings settings;

    ControlViews(AssetPaymentsSettings settings) {
        this.settings = settings;
    }

    Optional<byte[]> query(String path, byte[] request, AssetAccounts.Store state) {
        return switch (path) {
            case CONTROLS -> {
                Hash32 vaultId = Hash32.of(request);
                yield Optional.of(pair(state.get(AssetPaymentsContract.controlsKey(vaultId)),
                        state.get(AssetPaymentsContract.issuerPauseKey(vaultId))));
            }
            case ACCOUNT_CONTROLS -> Optional.of(accountControls(state, account(request)));
            case ISSUER_RECEIPT -> {
                List<DataItem> items = AssetCbor.decodeArray(request, 2).getDataItems();
                Array out = new Array();
                out.add(AssetCbor.bstr(state.get(AssetPaymentsContract.issuerReceiptKey(
                        Hash32.of(AssetCbor.bytes(items.get(0), 32, 32)),
                        Hash32.of(AssetCbor.bytes(items.get(1), 32, 32)))).orElse(new byte[0])));
                yield Optional.of(AssetCbor.encode(out));
            }
            case FORCED_TRANSFERS -> Optional.of(forcedTransfers(state, request));
            default -> Optional.empty();
        };
    }

    /** The genesis vaults that declare controls, in registry order. */
    List<Hash32> controlledVaults() {
        return settings.vaults().stream().filter(vault -> vault.controls().isPresent())
                .map(PaymentsRecords.RegistryEntryV1::vaultId).toList();
    }

    private byte[] accountControls(AssetAccounts.Store state, byte[] accountId) {
        Array out = new Array();
        out.add(AssetCbor.bstr(state.get(AssetPaymentsContract.accountHoldKey(accountId)).orElse(new byte[0])));
        Array vaults = new Array();
        for (Hash32 vaultId : controlledVaults()) {
            Array entry = new Array();
            entry.add(AssetCbor.bstr(vaultId.bytes()));
            entry.add(AssetCbor.bstr(state.get(AssetPaymentsContract.frozenKey(vaultId, accountId))
                    .orElse(new byte[0])));
            vaults.add(entry);
        }
        out.add(vaults);
        return AssetCbor.encode(out);
    }

    private byte[] forcedTransfers(AssetAccounts.Store state, byte[] request) {
        List<DataItem> items = AssetCbor.decodeArray(request, 3).getDataItems();
        byte[] accountId = AssetCbor.bytes(items.get(0), 0, 28);
        if (accountId.length != 0 && accountId.length != 28) throw new IllegalArgumentException("account id");
        long before = AssetCbor.uintLong(items.get(1));
        long limit = AssetCbor.uintLong(items.get(2));
        if (limit < 1 || limit > MAX_PAGE) throw new IllegalArgumentException("limit is 1..64");
        long count = state.get(AssetPaymentsContract.forcedTransferSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        long sequence = before == 0 ? count : Math.min(before, count);
        int scanned = 0;
        Array matches = new Array();
        while (sequence > 0 && scanned < MAX_SCAN && matches.getDataItems().size() < limit) {
            sequence--;
            scanned++;
            Optional<byte[]> bytes = state.get(AssetPaymentsContract.forcedTransferKey(sequence));
            if (bytes.isEmpty()) continue;
            if (accountId.length != 0
                    && !ControlRecords.ForcedTransferRecordV1.decode(bytes.get()).involves(accountId)) {
                continue;
            }
            Array entry = new Array();
            entry.add(AssetCbor.uint(sequence));
            entry.add(AssetCbor.bstr(bytes.get()));
            matches.add(entry);
        }
        Array out = new Array();
        out.add(matches);
        out.add(AssetCbor.uint(sequence));
        out.add(AssetCbor.uint(scanned));
        return AssetCbor.encode(out);
    }

    // ------------------------------------------------------------------ request and response codecs

    static byte[] receiptRequest(Hash32 vaultId, Hash32 commandId) {
        Array array = new Array();
        array.add(AssetCbor.bstr(vaultId.bytes()));
        array.add(AssetCbor.bstr(commandId.bytes()));
        return AssetCbor.encode(array);
    }

    static byte[] forcedTransfersRequest(Optional<byte[]> accountId, long before, int limit) {
        Array array = new Array();
        array.add(AssetCbor.bstr(accountId.orElse(new byte[0])));
        array.add(AssetCbor.uint(before));
        array.add(AssetCbor.uint(limit));
        return AssetCbor.encode(array);
    }

    /** {@code [a / h'', b / h'']}. */
    record Pair(Optional<byte[]> first, Optional<byte[]> second) {
        static Pair decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 2).getDataItems();
            return new Pair(optional(items.get(0)), optional(items.get(1)));
        }
    }

    record VaultFlag(Hash32 vaultId, Optional<byte[]> frozen) { }

    record AccountControls(Optional<byte[]> hold, List<VaultFlag> vaults) {
        static AccountControls decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 2).getDataItems();
            List<VaultFlag> vaults = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(1), 0, AssetPaymentsContract.MAX_VAULTS).getDataItems()) {
                List<DataItem> entry = AssetCbor.array(item, 2, 2).getDataItems();
                vaults.add(new VaultFlag(Hash32.of(AssetCbor.bytes(entry.get(0), 32, 32)), optional(entry.get(1))));
            }
            return new AccountControls(optional(items.get(0)), vaults);
        }
    }

    record ForcedTransfer(long sequence, byte[] record) { }

    record ForcedTransfers(List<ForcedTransfer> records, long nextBefore, long scanned) {
        static ForcedTransfers decode(byte[] payload) {
            List<DataItem> items = AssetCbor.decodeArray(payload, 3).getDataItems();
            List<ForcedTransfer> records = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(0), 0, MAX_PAGE).getDataItems()) {
                List<DataItem> entry = AssetCbor.array(item, 2, 2).getDataItems();
                records.add(new ForcedTransfer(AssetCbor.uintLong(entry.get(0)),
                        AssetCbor.bytes(entry.get(1), 1, AssetCbor.MAX_WIRE_BYTES)));
            }
            return new ForcedTransfers(records, AssetCbor.uintLong(items.get(1)), AssetCbor.uintLong(items.get(2)));
        }
    }

    private static byte[] pair(Optional<byte[]> first, Optional<byte[]> second) {
        Array out = new Array();
        out.add(AssetCbor.bstr(first.orElse(new byte[0])));
        out.add(AssetCbor.bstr(second.orElse(new byte[0])));
        return AssetCbor.encode(out);
    }

    private static Optional<byte[]> optional(DataItem item) {
        byte[] value = AssetCbor.bytes(item, 0, AssetCbor.MAX_WIRE_BYTES);
        return value.length == 0 ? Optional.empty() : Optional.of(value);
    }

    private static byte[] account(byte[] request) {
        if (request == null || request.length != 28) throw new IllegalArgumentException("account id is 28 bytes");
        return request.clone();
    }
}
