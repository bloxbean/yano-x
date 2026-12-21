package org.yanoproject.x.execution.abi;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.execution.abi.cbor.CborException;
import org.yanoproject.x.execution.abi.v1.EntryInputs;
import org.yanoproject.x.execution.abi.v1.MessageInput;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EntryInputsTest {

    private static MessageInput message(byte[] id, long seq, long index) {
        return new MessageInput(id, "orders", new byte[32], seq, 0, new byte[] {1}, index);
    }

    /** validate-input carries no message id, sender-seq or block index: they are unknown at admission. */
    @Test
    void validateInputHasNoIdSeqOrIndex() {
        assertDoesNotThrow(() -> new EntryInputs.Validate("c", 1, message(new byte[0], 0, 0), new byte[0]));
        assertThrows(CborException.class, () -> new EntryInputs.Validate("c", 1, message(new byte[32], 0, 0), new byte[0]));
        assertThrows(CborException.class, () -> new EntryInputs.Validate("c", 1, message(new byte[0], 7, 0), new byte[0]));
        assertThrows(CborException.class, () -> new EntryInputs.Validate("c", 1, message(new byte[0], 0, 3), new byte[0]));
    }
}
