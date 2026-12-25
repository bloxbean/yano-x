#!/usr/bin/env python3
"""ADR-078 T1: codec vectors for TRANSFER_BATCH and FEATURE_ACTIVATE, from an encoder that shares nothing with the Java.

Writes ledgers/asset-payments/contracts/src/test/resources/asset-payments/batch-vectors-v1.json, which
TransferBatchCodecTest reads. Signatures are filler bytes: these vectors cover the encodings, not authorization.
"""
import json
import pathlib

OUT = (pathlib.Path(__file__).resolve().parents[2]
       / "ledgers/asset-payments/contracts/src/test/resources/asset-payments/batch-vectors-v1.json")


def head(major, value):
    if value < 24:
        return bytes([major << 5 | value])
    for code, size in ((24, 1), (25, 2), (26, 4), (27, 8)):
        if value < 1 << (8 * size):
            return bytes([major << 5 | code]) + value.to_bytes(size, "big")
    raise ValueError(value)


def cbor(value):
    if isinstance(value, bytes):
        return head(2, len(value)) + value
    if isinstance(value, str):
        return head(3, len(value.encode())) + value.encode()
    if isinstance(value, int):
        return head(0, value)
    return head(4, len(value)) + b"".join(cbor(item) for item in value)


def account(index):
    return bytes([0xA0 + index]) * 28


OWNER = [0]
ADA = [b"", b""]
USDM = [b"\xf0" * 28, b"USDM"]
GRANT = b"\x9a" * 32


def batch(payers, legs):
    return [1, payers, legs]


SWAP = batch([[account(0), OWNER], [account(1), [1, GRANT]]],
             [[0, account(1), USDM, 25], [1, account(0), ADA, 1_500_000]])
LARGEST = batch([[account(i), [1, bytes([i]) * 32]] for i in range(16)],
                [[i % 16, account(20), [b"\xf0" * 28, b"\x54" * 32], 2 ** 64 - 1 - i] for i in range(64)])
SIGNATURES = [[0, b"\xa2\x01\x27\x67address\x58\x1d\x60" + b"\x11" * 28, b"\x22" * 32, b"\x33" * 64],
              [1, b"\x44" * 64]]


def vectors():
    envelope_bytes = b"\x05" * 40  # opaque to the message codec
    return {
        "description": "ADR-078 codec vectors from qa/adr078/batch_vectors.py",
        "swapBodyHex": cbor(SWAP).hex(),
        "largestBodyHex": cbor(LARGEST).hex(),
        "messageEnvelopeHex": envelope_bytes.hex(),
        "messageHex": cbor([1, 3, envelope_bytes, SIGNATURES]).hex(),
        "invalidBodies": {
            "version 2": cbor([2] + SWAP[1:]).hex(),
            "one leg": cbor(batch(SWAP[1][:1], SWAP[2][:1])).hex(),
            "65 legs": cbor(batch(LARGEST[1], LARGEST[2] + [LARGEST[2][15]])).hex(),
            "17 payers": cbor(batch([[account(i), OWNER] for i in range(17)],
                                    [[i, account(30), ADA, 1] for i in range(17)])).hex(),
            "duplicate payer": cbor(batch([[account(0), OWNER], [account(0), [1, GRANT]]], SWAP[2])).hex(),
            "payers out of first-use order": cbor(batch(SWAP[1], SWAP[2][::-1])).hex(),
            "a payer without a leg": cbor(batch(SWAP[1], [SWAP[2][0], SWAP[2][0]])).hex(),
            "a payer index out of range": cbor(batch(SWAP[1], SWAP[2] + [[2, account(0), ADA, 1]])).hex(),
            "a zero amount": cbor(batch(SWAP[1], [SWAP[2][0], [1, account(0), ADA, 0]])).hex(),
            "an unknown authorizer": cbor(batch([[account(0), OWNER], [account(1), [2]]], SWAP[2])).hex(),
            "an extra leg field": cbor(batch(SWAP[1], [SWAP[2][0], SWAP[2][1] + [0]])).hex(),
            "a trailing byte": (cbor(SWAP) + b"\x00").hex(),
        },
        "invalidMessages": {
            "no signature": cbor([1, 3, envelope_bytes, []]).hex(),
            "17 signatures": cbor([1, 3, envelope_bytes, [SIGNATURES[1]] * 17]).hex(),
            "a short public key": cbor([1, 3, envelope_bytes, [[0, b"\xa0", b"\x22" * 31, b"\x33" * 64]]]).hex(),
            "a 257-byte protected header": cbor([1, 3, envelope_bytes, [[0, b"\xa0" * 257, b"\x22" * 32,
                                                                       b"\x33" * 64]]]).hex(),
            "an unknown signature kind": cbor([1, 3, envelope_bytes, [[2, b"\x44" * 64]]]).hex(),
        },
    }


if __name__ == "__main__":
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(vectors(), indent=2) + "\n")
    print(OUT, "largest body", len(cbor(LARGEST)), "bytes")
