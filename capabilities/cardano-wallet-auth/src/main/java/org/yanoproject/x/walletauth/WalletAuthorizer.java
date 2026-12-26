package org.yanoproject.x.walletauth;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Deterministic authorization of user intents (ADR-059 D13, I10, I11). Everything here is a pure
 * function of its inputs, so every member reaches the same decision. Single-use enforcement
 * (a replay window keyed by {@code IntentId}), cumulative usage and receipts are the consuming state machine's job;
 * this class returns the {@link Hash32 IntentId} it must record.
 */
public final class WalletAuthorizer {
    public static final String REGISTER_ACCOUNT = "REGISTER_ACCOUNT";
    public static final String ROTATE_OWNER = "ROTATE_OWNER";
    public static final String AUTHORIZE_SESSION = "AUTHORIZE_SESSION";
    public static final String REVOKE_SESSION = "REVOKE_SESSION";
    /** ADR-078: several transfers, signed by every payer; authorized only by {@link #authorizeBatch}. */
    public static final String TRANSFER_BATCH = "TRANSFER_BATCH";
    /** Actions a session key can never perform, whatever its grant lists (D13 §4, D14). */
    public static final java.util.Set<String> OWNER_ONLY =
            java.util.Set.of(REGISTER_ACCOUNT, ROTATE_OWNER, AUTHORIZE_SESSION, REVOKE_SESSION);
    private static final byte[] ACCOUNT_TAG = "acct\0".getBytes(StandardCharsets.US_ASCII);

    /** Looks up an account's current owner credential, if the account exists. */
    @FunctionalInterface
    public interface OwnerLookup {
        Optional<CardanoCredential> owner(byte[] accountId);
    }

    /** Looks up a registered, unrevoked session grant. */
    @FunctionalInterface
    public interface GrantLookup {
        Optional<SessionGrantV1> grant(Hash32 grantId);
    }

    /**
     * An authorized intent: its id, its decoded envelope and the credential or grant behind it. A batch (ADR-078) has
     * neither: {@code payerGrants} holds, for each payer in order, the grant behind its session signature, or empty
     * for an owner's. It is empty for every other intent.
     */
    public record Authorized(Hash32 intentId, IntentEnvelopeV1 envelope, Optional<CardanoCredential> owner,
                             Optional<SessionGrantV1> grant, List<Optional<SessionGrantV1>> payerGrants) {
        public Authorized {
            payerGrants = List.copyOf(payerGrants);
        }

        Authorized(Hash32 intentId, IntentEnvelopeV1 envelope, Optional<CardanoCredential> owner,
                   Optional<SessionGrantV1> grant) {
            this(intentId, envelope, owner, grant, List.of());
        }
    }

    private final IntentEnvelopeV1.Domain domain;
    private final long maxIntentTtlMs;

    public WalletAuthorizer(IntentEnvelopeV1.Domain domain, long maxIntentTtlMs) {
        this.domain = domain;
        if (maxIntentTtlMs <= 0) throw new IllegalArgumentException("max intent TTL must be positive");
        this.maxIntentTtlMs = maxIntentTtlMs;
    }

    /** {@code AccountId = blake2b-224("acct\0" ‖ credential kind ‖ key hash)}, fixed at registration. */
    public static byte[] accountId(CardanoCredential credential) {
        byte[] preimage = new byte[ACCOUNT_TAG.length + 1 + CardanoCredential.KEY_HASH_BYTES];
        System.arraycopy(ACCOUNT_TAG, 0, preimage, 0, ACCOUNT_TAG.length);
        preimage[ACCOUNT_TAG.length] = (byte) credential.kind().code();
        System.arraycopy(credential.keyHash(), 0, preimage, ACCOUNT_TAG.length + 1, CardanoCredential.KEY_HASH_BYTES);
        return Blake2bUtil.blake2bHash224(preimage);
    }

    /**
     * Authorizes an owner-signed intent from a CIP-30 {@code signData} result. For
     * {@code REGISTER_ACCOUNT} the account must not exist yet and its id must be derived from the
     * signing credential; for every other action the signing credential must equal the account's
     * registered owner.
     */
    public Authorized authorizeOwner(byte[] coseSign1, byte[] coseKey, OwnerLookup owners, long blockTimeMs) {
        CoseSign1Verifier.Verified verified = CoseSign1Verifier.verify(coseSign1, coseKey);
        IntentEnvelopeV1 envelope = IntentEnvelopeV1.decode(verified.payload());
        if (ROTATE_OWNER.equals(envelope.action())) {
            throw new WalletAuthException("ROTATE_OWNER needs both signatures; use authorizeRotation");
        }
        return authorizeOwnerVerified(verified, envelope, owners, blockTimeMs);
    }

    private Authorized authorizeOwnerVerified(CoseSign1Verifier.Verified verified, IntentEnvelopeV1 envelope,
                                              OwnerLookup owners, long blockTimeMs) {
        checkEnvelope(envelope, blockTimeMs);
        refuseBatch(envelope);
        if (!(envelope.authorizer() instanceof IntentEnvelopeV1.Owner)) {
            throw new WalletAuthException("a wallet signature must name the owner as authorizer");
        }
        CardanoCredential signer = verified.credential();
        if (signer.addressNetworkId() != domain.addressNetworkId()) {
            throw new WalletAuthException("address network id does not match the domain");
        }
        Optional<CardanoCredential> registered = owners.owner(envelope.accountId());
        if (REGISTER_ACCOUNT.equals(envelope.action())) {
            if (registered.isPresent()) {
                // Idempotent for the current owner (the ledger records a no-op); any other signer fails.
                if (!registered.get().sameAs(signer)) throw new WalletAuthException("account already registered");
            } else if (!Arrays.equals(accountId(signer), envelope.accountId())) {
                throw new WalletAuthException("account id is not derived from the signing credential");
            }
        } else {
            CardanoCredential owner = registered
                    .orElseThrow(() -> new WalletAuthException("unknown account"));
            if (!owner.sameAs(signer)) {
                throw new WalletAuthException("signer is not the account's registered owner");
            }
        }
        return new Authorized(GatewayIds.intentId(verified.payload()), envelope, Optional.of(signer), Optional.empty());
    }

    /**
     * Authorizes a session-signed intent: the envelope names {@code SESSION(grantId)}, the grant is
     * registered for the same account, not expired, grants the action, and its key signed the
     * exact envelope bytes. Amount limits are checked by the caller with
     * {@link SessionGrantV1#checkPayment}.
     */
    public Authorized authorizeSession(byte[] envelopeBytes, byte[] signature, GrantLookup grants, long blockTimeMs) {
        IntentEnvelopeV1 envelope = IntentEnvelopeV1.decode(envelopeBytes);
        checkEnvelope(envelope, blockTimeMs);
        refuseBatch(envelope);
        if (!(envelope.authorizer() instanceof IntentEnvelopeV1.Session session)) {
            throw new WalletAuthException("a session signature must name its grant");
        }
        SessionGrantV1 grant = sessionGrant(session.grantId(), envelope.accountId(), envelope.action(), envelopeBytes,
                signature, grants, blockTimeMs);
        return new Authorized(GatewayIds.intentId(envelopeBytes), envelope, Optional.empty(), Optional.of(grant));
    }

    /** The registered, live grant of {@code accountId} for {@code action} whose key signed the envelope bytes. */
    private static SessionGrantV1 sessionGrant(Hash32 grantId, byte[] accountId, String action, byte[] envelopeBytes,
                                               byte[] signature, GrantLookup grants, long blockTimeMs) {
        SessionGrantV1 grant = grants.grant(grantId)
                .orElseThrow(() -> new WalletAuthException("unknown or revoked grant"));
        if (!Arrays.equals(grant.accountId(), accountId)) {
            throw new WalletAuthException("grant belongs to another account");
        }
        if (blockTimeMs > grant.notAfterMs()) throw new WalletAuthException("session expired");
        if (OWNER_ONLY.contains(action)) throw new WalletAuthException(action + " needs the owner's signature");
        if (!grant.allows(action)) throw new WalletAuthException("action not granted to the session");
        if (!WalletEd25519.verify(signature, envelopeBytes, grant.sessionKey())) {
            throw new WalletAuthException("session signature does not verify");
        }
        return grant;
    }

    /**
     * Authorizes a {@code TRANSFER_BATCH} (ADR-078 D2). {@code payers} are those of the envelope's body, which the
     * caller decoded. The envelope names the first payer and its authorizer; there is one entry per payer, in order;
     * and entry <i>i</i> must verify for payer <i>i</i>: an owner's entry by the account's registered owner, a
     * session's by the key of the grant the payer names, which must be registered for that account, live and grant the
     * action. Each entry's type is checked before any signature. Amount limits are checked by the caller with
     * {@link SessionGrantV1#checkPayment}.
     */
    public Authorized authorizeBatch(byte[] envelopeBytes, List<BatchPayer> payers, List<BatchSignature> signatures,
                                     OwnerLookup owners, GrantLookup grants, long blockTimeMs) {
        IntentEnvelopeV1 envelope = checkBatch(envelopeBytes, payers, blockTimeMs);
        if (!entriesMatch(payers, signatures)) {
            throw new WalletAuthException("the signatures do not match the payers");
        }
        List<Optional<SessionGrantV1>> used = new ArrayList<>(payers.size());
        for (int i = 0; i < payers.size(); i++) {
            used.add(authorizePayer(envelopeBytes, payers.get(i), signatures.get(i), owners, grants, blockTimeMs));
        }
        return new Authorized(GatewayIds.intentId(envelopeBytes), envelope, Optional.empty(), Optional.empty(), used);
    }

    /** Every check of a batch that needs no signature: its envelope, and that it names the first payer. */
    public IntentEnvelopeV1 checkBatch(byte[] envelopeBytes, List<BatchPayer> payers, long blockTimeMs) {
        IntentEnvelopeV1 envelope = IntentEnvelopeV1.decode(envelopeBytes);
        if (!TRANSFER_BATCH.equals(envelope.action())) throw new WalletAuthException("not a TRANSFER_BATCH intent");
        checkEnvelope(envelope, blockTimeMs);
        if (payers.isEmpty() || !Arrays.equals(payers.getFirst().accountId(), envelope.accountId())
                || !payers.getFirst().authorizer().equals(envelope.authorizer())) {
            throw new WalletAuthException("the envelope must name the first payer and its authorizer");
        }
        return envelope;
    }

    /**
     * One payer's entry over the envelope bytes; returns the grant behind a session's, or empty for an owner's. Also
     * how a partly signed batch is checked before it is complete; only {@link #authorizeBatch} authorizes one.
     */
    public Optional<SessionGrantV1> authorizePayer(byte[] envelopeBytes, BatchPayer payer, BatchSignature signature,
                                                   OwnerLookup owners, GrantLookup grants, long blockTimeMs) {
        if (!entriesMatch(List.of(payer), List.of(signature))) {
            throw new WalletAuthException("the signature is not of the payer's authorizer");
        }
        return switch (signature) {
            case BatchSignature.Owner signed -> {
                CardanoCredential owner = owners.owner(payer.accountId())
                        .orElseThrow(() -> new WalletAuthException("unknown account"));
                CardanoCredential signer = CoseSign1Verifier.verifyDetached(signed.protectedHeader(),
                        signed.publicKey(), signed.signature(), envelopeBytes).credential();
                if (signer.addressNetworkId() != domain.addressNetworkId()) {
                    throw new WalletAuthException("address network id does not match the domain");
                }
                if (!owner.sameAs(signer)) {
                    throw new WalletAuthException("signer is not the account's registered owner");
                }
                yield Optional.empty();
            }
            case BatchSignature.Session signed -> Optional.of(sessionGrant(
                    ((IntentEnvelopeV1.Session) payer.authorizer()).grantId(), payer.accountId(), TRANSFER_BATCH,
                    envelopeBytes, signed.signature(), grants, blockTimeMs));
        };
    }

    /** Whether there is one entry per payer, each of the type the payer's authorizer names (ADR-078 D2, D6). */
    public static boolean entriesMatch(List<BatchPayer> payers, List<BatchSignature> signatures) {
        if (payers.size() != signatures.size()) return false;
        for (int i = 0; i < payers.size(); i++) {
            if (payers.get(i).authorizer() instanceof IntentEnvelopeV1.Owner
                    != signatures.get(i) instanceof BatchSignature.Owner) {
                return false;
            }
        }
        return true;
    }

    /** ADR-078 D2: one signature can never authorize a batch, so a lone copy cannot use up its id. */
    private static void refuseBatch(IntentEnvelopeV1 envelope) {
        if (TRANSFER_BATCH.equals(envelope.action())) {
            throw new WalletAuthException("TRANSFER_BATCH needs every payer's signature; use authorizeBatch");
        }
    }

    /**
     * {@code ROTATE_OWNER} (D14a): two CIP-8 signatures over the same envelope, the first by the
     * current owner and the second by the new credential. The action must be {@code ROTATE_OWNER},
     * and its body must be {@code [kind, key_hash]} naming exactly the second signer.
     */
    public Authorized authorizeRotation(byte[] currentSign1, byte[] currentKey, byte[] newSign1,
                                        byte[] newKey, OwnerLookup owners, long blockTimeMs) {
        CoseSign1Verifier.Verified first = CoseSign1Verifier.verify(currentSign1, currentKey);
        IntentEnvelopeV1 envelope = IntentEnvelopeV1.decode(first.payload());
        if (!ROTATE_OWNER.equals(envelope.action())) throw new WalletAuthException("not a ROTATE_OWNER intent");
        Authorized current = authorizeOwnerVerified(first, envelope, owners, blockTimeMs);
        CoseSign1Verifier.Verified second = CoseSign1Verifier.verify(newSign1, newKey);
        if (!Arrays.equals(second.payload(), first.payload())) {
            throw new WalletAuthException("the two rotation signatures cover different envelopes");
        }
        if (second.credential().addressNetworkId() != domain.addressNetworkId()) {
            throw new WalletAuthException("new credential is on another network");
        }
        CardanoCredential named = rotationTarget(envelope.body(), domain.addressNetworkId());
        if (!named.sameAs(second.credential())) {
            throw new WalletAuthException("the second signer is not the credential named in the body");
        }
        return new Authorized(current.intentId(), envelope, Optional.of(second.credential()), Optional.empty());
    }

    /** Encodes a {@code ROTATE_OWNER} body: {@code [kind_code, key_hash(28)]}. */
    public static byte[] rotationBody(CardanoCredential target) {
        co.nstant.in.cbor.model.Array array = new co.nstant.in.cbor.model.Array();
        array.add(org.yanoproject.x.assets.contracts.internal.AssetCbor.uint(target.kind().code()));
        array.add(org.yanoproject.x.assets.contracts.internal.AssetCbor.bstr(target.keyHash()));
        return org.yanoproject.x.assets.contracts.internal.AssetCbor.encode(array);
    }

    private static CardanoCredential rotationTarget(byte[] body, int networkId) {
        try {
            var items = org.yanoproject.x.assets.contracts.internal.AssetCbor.decodeArray(body, 2).getDataItems();
            long kind = org.yanoproject.x.assets.contracts.internal.AssetCbor.uintLong(items.get(0));
            if (kind > 1) throw new WalletAuthException("unknown credential kind");
            return new CardanoCredential(CardanoCredential.Kind.values()[(int) kind],
                    org.yanoproject.x.assets.contracts.internal.AssetCbor.bytes(items.get(1), 28, 28), networkId);
        } catch (IllegalArgumentException invalid) {
            throw new WalletAuthException("invalid ROTATE_OWNER body");
        }
    }

    private void checkEnvelope(IntentEnvelopeV1 envelope, long blockTimeMs) {
        if (blockTimeMs < 0) throw new WalletAuthException("block time must be non-negative");
        if (!envelope.domain().equals(domain)) {
            throw new WalletAuthException("intent is bound to another network, chain or application");
        }
        if (blockTimeMs > envelope.notAfterMs()) throw new WalletAuthException("intent expired");
        if (envelope.notAfterMs() - blockTimeMs > maxIntentTtlMs) {
            throw new WalletAuthException("intent expiry is further out than the maximum TTL");
        }
    }
}
