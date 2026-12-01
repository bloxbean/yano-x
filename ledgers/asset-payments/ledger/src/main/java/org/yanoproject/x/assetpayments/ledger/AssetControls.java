package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.AssetControlsV1;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.ControlRecords;
import org.yanoproject.x.assetpayments.contracts.ControlRecords.ForcedTransferRecordV1;
import org.yanoproject.x.assetpayments.contracts.ControlRecords.IssuerFlagV1;
import org.yanoproject.x.assetpayments.contracts.IssuerCommandV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords.AccountRecordV1;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.Quantities;
import org.yanoproject.x.walletauth.CoseSign1Verifier;
import org.yanoproject.x.walletauth.WalletAuthException;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * ADR-066 Part A on the standalone machine: issuer commands (D3), what a freeze, a hold and an issuer pause refuse
 * (D4, D5a, D6), and the forced transfer (D5).
 *
 * <p><b>Order of checks</b> (D3, the 059-D14 receipts rule). {@link #authenticate} decides, against committed state
 * at the block, whether a command counts at all: it decodes, names this chain's {@code GatewayDomain} and a vault with
 * controls, is unexpired within the intent TTL bound, and carries at least the threshold of distinct verified keys of
 * the action's current authority (the role holder or the admin; for {@code RotateAdmin} the current admin's and the
 * new admin's). A command that fails writes nothing. The caller then skips a replay (marker or receipt of
 * {@code (vaultId, commandId)}), and only then {@link #execute} decides, writing the marker and one receipt either
 * way: {@code EXIT_MODE}, {@code ISSUER_POWER_ABSENT}, then the action's own checks. Asset status does not affect
 * issuer commands.
 *
 * <p><b>Effective only while set</b> (D2). A freeze or an issuer pause refuses only while its power bit is set in
 * {@code ap/controls}; members' {@code ASSET_CONTROLS_RELAX} makes existing entries inert.
 */
final class AssetControls {
    private final AssetPaymentsSettings settings;

    AssetControls(AssetPaymentsSettings settings) {
        this.settings = settings;
    }

    /** The vault's current controls, if it has any. */
    static Optional<AssetControlsV1> controls(AssetAccounts.Store state, Hash32 vaultId) {
        return state.get(AssetPaymentsContract.controlsKey(vaultId)).map(AssetControlsV1::decode);
    }

    /** D4: the account is frozen for the vault's asset, and the vault's {@code FREEZE} power is set. */
    static boolean frozen(AssetAccounts.Store state, Hash32 vaultId, byte[] accountId) {
        return state.get(AssetPaymentsContract.frozenKey(vaultId, accountId)).isPresent()
                && controls(state, vaultId).filter(c -> c.has(AssetControlsV1.FREEZE)).isPresent();
    }

    /** D5a: the issuer paused the asset, and the vault's {@code PAUSE} power is set. */
    static boolean issuerPaused(AssetAccounts.Store state, Hash32 vaultId) {
        return state.get(AssetPaymentsContract.issuerPauseKey(vaultId)).isPresent()
                && controls(state, vaultId).filter(c -> c.has(AssetControlsV1.PAUSE)).isPresent();
    }

    /** D6: members hold the account, for every asset. */
    static boolean held(AssetAccounts.Store state, byte[] accountId) {
        return state.get(AssetPaymentsContract.accountHoldKey(accountId)).isPresent();
    }

    /**
     * What a freeze, hold or issuer pause refuses of a transfer from {@code from} to {@code to} of the vault's asset
     * (D4, D5a, D6), or null: the pause, then the sender's hold and freeze, then the recipient's.
     */
    static String transferRefusal(AssetAccounts.Store state, Hash32 vaultId, byte[] from, byte[] to) {
        if (issuerPaused(state, vaultId)) return ControlRecords.ASSET_PAUSED_BY_ISSUER;
        if (held(state, from)) return ControlRecords.ACCOUNT_HELD;
        if (frozen(state, vaultId, from)) return ControlRecords.ACCOUNT_FROZEN;
        if (held(state, to)) return ControlRecords.RECIPIENT_HELD;
        if (frozen(state, vaultId, to)) return ControlRecords.RECIPIENT_FROZEN;
        return null;
    }

    /** What a freeze, hold or issuer pause refuses of a voluntary withdrawal (D4, D5a, D6), or null. */
    static String withdrawalRefusal(AssetAccounts.Store state, Hash32 vaultId, byte[] accountId) {
        if (issuerPaused(state, vaultId)) return ControlRecords.ASSET_PAUSED_BY_ISSUER;
        if (held(state, accountId)) return ControlRecords.ACCOUNT_HELD;
        if (frozen(state, vaultId, accountId)) return ControlRecords.ACCOUNT_FROZEN;
        return null;
    }

    // ------------------------------------------------------------------ authentication (D3 step 1)

    /** An authenticated command and the controls it was authenticated against. */
    record Authenticated(IssuerCommandV1 command, AssetControlsV1 controls) {
        IssuerCommandV1.Body body() {
            return command.body();
        }
    }

    /**
     * D3 step 1: the command, when it authenticates against committed {@code state} at {@code blockTimeMs}; empty when
     * it does not (malformed, another domain, a vault without controls, expired or beyond the TTL bound, or below
     * the threshold), and then it writes nothing.
     */
    Optional<Authenticated> authenticate(byte[] message, AssetAccounts.Store state, long blockTimeMs,
                                         boolean checkClock) {
        IssuerCommandV1 command;
        try {
            command = IssuerCommandV1.decode(message);
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
        IssuerCommandV1.Body body = command.body();
        if (!body.domainId().equals(settings.domainId())) return Optional.empty();
        Optional<AssetControlsV1> controls = controls(state, body.vaultId());
        if (controls.isEmpty()) return Optional.empty();
        if (checkClock && (blockTimeMs > body.notAfterMs()
                || body.notAfterMs() - blockTimeMs > settings.issuerMaxTtlMs())) {
            return Optional.empty();
        }
        List<byte[]> signers = signers(command);
        if (signers == null || !authorized(body.action(), controls.get(), signers)) return Optional.empty();
        return Optional.of(new Authenticated(command, controls.get()));
    }

    /** The distinct verified signing keys, or null when any signature does not verify over the exact body bytes. */
    private List<byte[]> signers(IssuerCommandV1 command) {
        byte[] body = command.body().encode();
        List<byte[]> signers = new ArrayList<>();
        for (IssuerCommandV1.Signature signature : command.signatures()) {
            CoseSign1Verifier.Verified verified;
            try {
                verified = CoseSign1Verifier.verify(signature.coseSign1(), signature.coseKey());
            } catch (WalletAuthException | IllegalArgumentException invalid) {
                return null;
            }
            if (!Arrays.equals(verified.payload(), body)
                    || !Arrays.equals(verified.credential().keyHash(), signature.keyHash())
                    || verified.credential().addressNetworkId() != settings.addressNetworkId()) {
                return null;
            }
            signers.add(signature.keyHash());
        }
        return signers;
    }

    /** D3: the role holder's or the admin's threshold; both admins' for RotateAdmin; the admin's for SetRole. */
    static boolean authorized(IssuerCommandV1.Action action, AssetControlsV1 controls, List<byte[]> signers) {
        boolean admin = controls.admin().satisfiedBy(signers);
        return switch (action) {
            case IssuerCommandV1.RotateAdmin rotate -> admin && rotate.newAdmin().satisfiedBy(signers);
            case IssuerCommandV1.SetRole ignored -> admin;
            default -> admin || action.authorizingRole().flatMap(role -> controls.roles().get(role))
                    .filter(holder -> holder.satisfiedBy(signers)).isPresent();
        };
    }

    // ------------------------------------------------------------------ execution (D3 step 3)

    /**
     * Decides an authenticated, unused command into {@code state} (the caller's staged action store, committed only
     * when this returns the empty string); returns the refusal code otherwise.
     */
    String execute(AssetAccounts.Store state, Authenticated authenticated, long height, boolean exitMode) {
        IssuerCommandV1.Body body = authenticated.body();
        AssetControlsV1 controls = authenticated.controls();
        IssuerCommandV1.Action action = body.action();
        if (exitMode) return "EXIT_MODE";
        boolean power = action.power() == 0 ? controls.powers() != 0 : controls.has(action.power());
        if (!power) return ControlRecords.ISSUER_POWER_ABSENT;
        Hash32 vaultId = body.vaultId();
        return switch (action) {
            case IssuerCommandV1.FreezeAccount freeze -> {
                state.put(AssetPaymentsContract.frozenKey(vaultId, freeze.account()),
                        new IssuerFlagV1(freeze.reasonHash(), body.commandId(), height).encode());
                indexFrozen(state, vaultId, freeze.account());
                yield "";
            }
            case IssuerCommandV1.UnfreezeAccount unfreeze -> {
                byte[] key = AssetPaymentsContract.frozenKey(vaultId, unfreeze.account());
                if (state.get(key).isEmpty()) yield "NOT_FROZEN";
                state.delete(key);
                yield "";
            }
            case IssuerCommandV1.ForcedTransfer transfer -> forcedTransfer(state, body, transfer, height);
            case IssuerCommandV1.RotateAdmin rotate -> {
                if (AssetControlsV1.thresholdTooLow(controls.powers(), rotate.newAdmin(),
                        controls.roles().forcedTransfer())) {
                    yield ControlRecords.THRESHOLD_TOO_LOW;
                }
                write(state, vaultId, controls.withAdmin(rotate.newAdmin()));
                yield "";
            }
            case IssuerCommandV1.SetRole set -> {
                if (set.role() == AssetControlsV1.Role.FORCED_TRANSFER
                        && AssetControlsV1.thresholdTooLow(controls.powers(), controls.admin(), set.holder())) {
                    yield ControlRecords.THRESHOLD_TOO_LOW;
                }
                write(state, vaultId, controls.withRole(set.role(), set.holder()));
                yield "";
            }
            case IssuerCommandV1.PauseTransfers pause -> {
                byte[] key = AssetPaymentsContract.issuerPauseKey(vaultId);
                if (pause.paused()) {
                    state.put(key, new IssuerFlagV1(pause.reasonHash(), body.commandId(), height).encode());
                } else {
                    if (state.get(key).isEmpty()) yield "NOT_PAUSED";
                    state.delete(key);
                }
                yield "";
            }
            // D6a (M1b): genesis cannot declare KYC in M1, so the power check above refuses this today.
            case IssuerCommandV1.SetKycPolicy kyc -> {
                write(state, vaultId, controls.withKyc(kyc.policy()));
                yield "";
            }
        };
    }

    /**
     * The vault's dense index of the accounts it ever froze ({@code ap/frozen-index/}), each listed once
     * ({@code ap/frozen-indexed/} marks it), so the frozen accounts can be listed without a scan of the store. It
     * grows only with distinct accounts an authenticated issuer froze; the list reads each one's current flag.
     */
    private static void indexFrozen(AssetAccounts.Store state, Hash32 vaultId, byte[] account) {
        byte[] marker = AssetPaymentsContract.frozenIndexedKey(vaultId, account);
        if (state.get(marker).isPresent()) return;
        long sequence = state.get(AssetPaymentsContract.frozenSequenceKey(vaultId))
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        state.put(AssetPaymentsContract.frozenIndexKey(vaultId, sequence), account);
        state.put(marker, PaymentsRecords.encodeU64s(sequence));
        state.put(AssetPaymentsContract.frozenSequenceKey(vaultId), PaymentsRecords.encodeU64s(sequence + 1));
    }

    private static void write(AssetAccounts.Store state, Hash32 vaultId, AssetControlsV1 controls) {
        state.put(AssetPaymentsContract.controlsKey(vaultId), controls.encode());
    }

    /**
     * D5: moves available balance of the vault's asset between two registered accounts through the checked transfer
     * operation, never a reserved amount, never to a frozen or held account, and writes the
     * {@link ForcedTransferRecordV1}. Allowed during an issuer pause (D5a) and whatever the asset status (D3).
     */
    private String forcedTransfer(AssetAccounts.Store state, IssuerCommandV1.Body body,
                                  IssuerCommandV1.ForcedTransfer transfer, long height) {
        Hash32 vaultId = body.vaultId();
        byte[] from = transfer.from();
        byte[] to = transfer.to();
        if (Arrays.equals(from, to)) return "SELF_TRANSFER";
        if (account(state, from).isEmpty()) return "UNKNOWN_ACCOUNT";
        Optional<AccountRecordV1> recipient = account(state, to);
        if (recipient.isEmpty()) return "UNKNOWN_RECIPIENT";
        BigInteger amount = transfer.amount();
        if (amount.signum() <= 0) return "BAD_AMOUNT";
        AssetAccounts accounts = new AssetAccounts(AssetPaymentsContract.PREFIX, state);
        // The exit leaf's amount is the available balance; reserved amounts live in claims, never in it (059-D7).
        BigInteger available = accounts.balance(vaultId, from).map(ExitLeafV1::amount).orElse(BigInteger.ZERO);
        if (available.compareTo(amount) < 0) return "INSUFFICIENT_BALANCE";
        if (held(state, to)) return ControlRecords.RECIPIENT_HELD;
        if (frozen(state, vaultId, to)) return ControlRecords.RECIPIENT_FROZEN;
        // D6a (M1b): with KYC set, the destination must hold a valid attestation (RECIPIENT_KYC_REQUIRED).
        BigInteger received = accounts.balance(vaultId, to).map(ExitLeafV1::amount).orElse(BigInteger.ZERO);
        if (received.add(amount).compareTo(Quantities.MAX_U64) > 0) return "BALANCE_OVERFLOW";
        accounts.transfer(vaultId, from, to, recipient.get().keyHash(), amount);
        long sequence = state.get(AssetPaymentsContract.forcedTransferSequenceKey())
                .map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0]).orElse(0L);
        state.put(AssetPaymentsContract.forcedTransferKey(sequence), new ForcedTransferRecordV1(vaultId,
                body.commandId(), from, to, amount, transfer.reasonHash(), height).encode());
        state.put(AssetPaymentsContract.forcedTransferSequenceKey(), PaymentsRecords.encodeU64s(sequence + 1));
        return "";
    }

    private static Optional<AccountRecordV1> account(AssetAccounts.Store state, byte[] accountId) {
        return state.get(AssetPaymentsContract.accountKey(accountId)).map(AccountRecordV1::decode);
    }
}
