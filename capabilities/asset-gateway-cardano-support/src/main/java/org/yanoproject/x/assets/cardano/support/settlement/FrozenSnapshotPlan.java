package org.yanoproject.x.assets.cardano.support.settlement;

import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.VaultOutputShape;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Which state proofs a user's exits need once the operators are gone (ADR-059 D8g §7): the keys a
 * {@code frozen-snapshot} saves for a set of holders, per dedicated vault and for the open vault's named lanes. The
 * caller fetches each key's proof once, verifies it ({@link NodeStateProofs#proves}, {@link UserExits#provesAbsent})
 * and aborts the whole snapshot if any cannot be verified; a key may legitimately be absent (a holder with nothing in
 * a vault, a deposit never recorded), and its verified absence is saved too.
 */
public final class FrozenSnapshotPlan {
    private FrozenSnapshotPlan() {
    }

    /**
     * One holder: the signing wallet's key hash, which reserved claims and refundable deposits are matched by, and the
     * account id the exit leaves are keyed by (after an owner rotation, the stable account of an older key).
     */
    public record Holder(byte[] keyHash, byte[] accountId) {
        public Holder {
            keyHash = Objects.requireNonNull(keyHash, "key hash").clone();
            accountId = Objects.requireNonNull(accountId, "account id").clone();
        }

        @Override
        public byte[] keyHash() {
            return keyHash.clone();
        }

        @Override
        public byte[] accountId() {
            return accountId.clone();
        }
    }

    /** One key to save, what it is, and the reserved claim it proves, if it is one (its lane is remembered). */
    public record Entry(byte[] key, String what, Optional<ClaimLeafV1> claim) {
        public Entry {
            key = Objects.requireNonNull(key, "key").clone();
            Objects.requireNonNull(what, "what");
            Objects.requireNonNull(claim, "claim");
        }

        @Override
        public byte[] key() {
            return key.clone();
        }
    }

    /**
     * A dedicated vault's keys (ADR-059 D8f-D9): each holder's exit leaf
     * {@code exitKeyPrefix ‖ vaultId ‖ accountId}; each {@code RESERVED} claim of this vault paying a holder's key; and
     * the record of every deposit-shaped output at the vault address, which serves {@code accept-proved} (a
     * {@code CREDITED} record) and the refunds (an {@code UNCREDITED} record, or its absence) alike.
     *
     * @param reserved     the committed {@code RESERVED} claims (any vault: only this vault's are kept)
     * @param vaultOutputs the outputs at the vault address
     */
    public static List<Entry> dedicated(VaultPins pins, byte[] exitKeyPrefix, List<Holder> holders,
                                        List<ClaimLeafV1> reserved, List<ResolvedOutput> vaultOutputs) {
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (Holder holder : holders) {
            add(entries, UserExits.concat(UserExits.concat(exitKeyPrefix, pins.vaultId().bytes()), holder.accountId()),
                    "the exit leaf of account " + hex(holder.accountId()) + " in vault " + pins.vaultId().hex(),
                    Optional.empty());
            for (ClaimLeafV1 leaf : reserved) {
                if (leaf.vaultId().equals(pins.vaultId())
                        && UserExits.paysKey(leaf.recipient(), holder.keyHash(), pins.addressNetworkId())) {
                    add(entries, UserExits.concat(pins.claimKeyPrefix(), leaf.claimId().bytes()),
                            "claim " + leaf.claimId().hex(), Optional.of(leaf));
                }
            }
        }
        for (ResolvedOutput out : vaultOutputs) {
            boolean deposit = out.sameAddress(pins.vaultAddress()) && out.inlineDatum()
                    .map(datum -> VaultOutputShape.classify(datum) == VaultOutputShape.DEPOSIT).orElse(false);
            if (deposit) {
                add(entries, DedicatedUserExits.depositKey(pins, out), "deposit " + out.outpoint(), Optional.empty());
            }
        }
        return List.copyOf(entries.values());
    }

    /**
     * The open vault's keys (ADR-065 D16): each holder's exit leaf in each named lane; each open-vault
     * {@code RESERVED} claim paying a holder's key; the record of each open-vault deposit refundable to a holder's
     * key; and the record of every outstanding deposit of a named lane, for {@code accept-proved}.
     *
     * @param reserved    the committed {@code RESERVED} claims of the open vault's lanes
     * @param openOutputs the outputs at the open vault's address
     */
    public static List<Entry> openVault(OpenVaultPins pins, List<Holder> holders, List<AssetId> lanes,
                                        List<ClaimLeafV1> reserved, List<ResolvedOutput> openOutputs) {
        Map<String, Entry> entries = new LinkedHashMap<>();
        List<ResolvedOutput> deposits = new ArrayList<>();
        for (ResolvedOutput out : openOutputs) {
            if (out.sameAddress(pins.address()) && out.inlineDatum()
                    .map(datum -> VaultOutputShape.classifyOpen(datum) == VaultOutputShape.DEPOSIT).orElse(false)) {
                deposits.add(out);
            }
        }
        for (Holder holder : holders) {
            for (AssetId lane : lanes) {
                add(entries, UserExits.concat(UserExits.concat(pins.exitKeyPrefix(), pins.laneId(lane).bytes()),
                        holder.accountId()), "the exit leaf of account " + hex(holder.accountId()) + " in lane " + lane,
                        Optional.empty());
            }
            for (ClaimLeafV1 leaf : reserved) {
                if (UserExits.paysKey(leaf.recipient(), holder.keyHash(), pins.addressNetworkId())) {
                    add(entries, UserExits.concat(pins.claimKeyPrefix(), leaf.claimId().bytes()),
                            "claim " + leaf.claimId().hex(), Optional.of(leaf));
                }
            }
            for (ResolvedOutput deposit : deposits) {
                boolean refundable;
                try {
                    refundable = Arrays.equals(OpenVaultTxBuilder.refundPins(deposit.inlineDatum().orElseThrow())
                            .refundKeyHash(), holder.keyHash());
                } catch (PayoutTxBuilder.BuildException noRefundPins) {
                    refundable = false;
                }
                if (refundable) {
                    add(entries, OpenVaultTxBuilder.depositKey(pins, deposit), "deposit " + deposit.outpoint(),
                            Optional.empty());
                }
            }
        }
        for (AssetId lane : lanes) {
            Hash32 id = pins.laneId(lane);
            for (ResolvedOutput deposit : deposits) {
                if (!deposit.assets().isEmpty() && pins.laneOf(deposit.assets()).equals(id)) {
                    add(entries, OpenVaultTxBuilder.depositKey(pins, deposit), "deposit " + deposit.outpoint(),
                            Optional.empty());
                }
            }
        }
        return List.copyOf(entries.values());
    }

    private static void add(Map<String, Entry> entries, byte[] key, String what, Optional<ClaimLeafV1> claim) {
        entries.putIfAbsent(hex(key), new Entry(key, what, claim));
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}
