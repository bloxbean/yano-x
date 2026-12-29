package org.yanoproject.x.walletauth;

import java.util.Arrays;

/**
 * One payer's signature over a batch intent's envelope (ADR-078 D2). The message carries the envelope once, so an entry
 * holds only what differs between signers.
 */
public sealed interface BatchSignature {
    int SIGNATURE_BYTES = 64;

    byte[] signature();

    /**
     * An owner's CIP-30 {@code signData} result without its payload: the protected header exactly as signed, the
     * public key of the {@code COSE_Key} and the signature.
     */
    record Owner(byte[] protectedHeader, byte[] publicKey, byte[] signature) implements BatchSignature {
        public static final int MAX_PROTECTED_BYTES = 256;

        public Owner {
            if (protectedHeader == null || protectedHeader.length == 0
                    || protectedHeader.length > MAX_PROTECTED_BYTES) {
                throw new IllegalArgumentException("protected header must be 1-256 bytes");
            }
            if (publicKey == null || publicKey.length != 32) {
                throw new IllegalArgumentException("public key must be 32 bytes");
            }
            protectedHeader = protectedHeader.clone();
            publicKey = publicKey.clone();
            signature = requireSignature(signature);
        }

        @Override public byte[] protectedHeader() { return protectedHeader.clone(); }
        @Override public byte[] publicKey() { return publicKey.clone(); }
        @Override public byte[] signature() { return signature.clone(); }

        @Override
        public boolean equals(Object other) {
            return other instanceof Owner that && Arrays.equals(protectedHeader, that.protectedHeader)
                    && Arrays.equals(publicKey, that.publicKey) && Arrays.equals(signature, that.signature);
        }

        @Override
        public int hashCode() {
            return Arrays.deepHashCode(new Object[] {protectedHeader, publicKey, signature});
        }
    }

    /** A session key's Ed25519 signature over the envelope bytes; the body names its grant. */
    record Session(byte[] signature) implements BatchSignature {
        public Session {
            signature = requireSignature(signature);
        }

        @Override public byte[] signature() { return signature.clone(); }

        @Override
        public boolean equals(Object other) {
            return other instanceof Session that && Arrays.equals(signature, that.signature);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(signature);
        }
    }

    private static byte[] requireSignature(byte[] signature) {
        if (signature == null || signature.length != SIGNATURE_BYTES) {
            throw new IllegalArgumentException("signature must be 64 bytes");
        }
        return signature.clone();
    }
}
