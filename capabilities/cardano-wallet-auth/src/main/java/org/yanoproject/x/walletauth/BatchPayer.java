package org.yanoproject.x.walletauth;

import java.util.Arrays;
import java.util.Objects;

/** A payer of a batch intent and who signs for it, both named inside the signed body (ADR-078 D1, D2). */
public record BatchPayer(byte[] accountId, IntentEnvelopeV1.Authorizer authorizer) {
    public BatchPayer {
        if (accountId == null || accountId.length != IntentEnvelopeV1.ACCOUNT_ID_BYTES) {
            throw new IllegalArgumentException("account id must be 28 bytes");
        }
        Objects.requireNonNull(authorizer, "authorizer");
        accountId = accountId.clone();
    }

    @Override
    public byte[] accountId() {
        return accountId.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof BatchPayer that && Arrays.equals(accountId, that.accountId)
                && authorizer.equals(that.authorizer);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(accountId) + authorizer.hashCode();
    }
}
