package org.yanoproject.x.assetpayments.contracts;

import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generates the ADR-065 OV1 ledger vectors: the {@code ASSET_REGISTER} command, the deposit-action body and the
 * open-vault state records. The committed {@code open-vault-ledger-vectors.properties} is checked by
 * {@link OpenVaultLedgerCodecsTest} against this generator and recomputed by the gateway's independent Python verifier
 * ({@code verifyAssetPaymentsOpenVaultVectors}).
 */
public final class OpenVaultLedgerVectorGenerator {
    private OpenVaultLedgerVectorGenerator() {
    }

    static Hash32 id(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return Hash32.of(bytes);
    }

    static Map<String, String> vectors() {
        HexFormat hex = HexFormat.of();
        AssetId newt = AssetId.ofHex("e1".repeat(28), "4e455754");
        Map<String, String> out = new LinkedHashMap<>();
        out.put("governance.asset-register", hex.formatHex(new PaymentsGovernanceV1.Command(4,
                new PaymentsGovernanceV1.AssetRegister(newt, "NEWT", 6)).encode()));
        out.put("body.deposit-ref", hex.formatHex(new PaymentsBodies.DepositRef(id(0x33)).encode()));
        out.put("record.lanes", hex.formatHex(PaymentsRecords.encodeLanes(List.of(id(0x41), id(0x42)))));
        out.put("record.held", hex.formatHex(PaymentsRecords.encodeHeld(List.of(
                new PaymentsRecords.HeldEntry(id(0x51), id(0x41), newt)))));
        out.put("record.active-queues", hex.formatHex(new PaymentsRecords.ActiveQueuesV1(1, 3, List.of(
                new PaymentsRecords.ActiveQueue(id(0x61), 0x0005),
                new PaymentsRecords.ActiveQueue(id(0x41), 0x8000))).encode()));
        out.put("record.open-vault-gate", hex.formatHex(PaymentsRecords.OpenVaultGateV1.NONE
                .withShardBootstrap(id(0x71)).withAnchorBootstrap(id(0x72), 5).encode()));
        out.put("record.open-vault-gate-open", hex.formatHex(PaymentsRecords.OpenVaultGateV1.NONE
                .withShardBootstrap(id(0x71)).withAnchorBootstrap(id(0x72), 5).withAnchorAdvance(id(0x73)).encode()));
        out.put("record.exit-mode", hex.formatHex(new PaymentsRecords.ExitModeV1(id(0x81), id(0x82), 7, 8, 9)
                .encode()));
        return out;
    }

    public static void main(String[] args) {
        vectors().forEach((key, value) -> System.out.println(key + "=" + value));
    }
}
