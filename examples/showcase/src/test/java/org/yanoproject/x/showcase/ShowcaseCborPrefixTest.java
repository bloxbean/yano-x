package org.yanoproject.x.showcase;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Q2: a persisted release record is read with a decoder that decodes the whole input and returns its first item, so
 * a well-formed item after the record (here {@code f8 14}) was read before the pre-decode check and still is.
 */
class ShowcaseCborPrefixTest {
    @Test
    void aReleaseRecordWithATrailingItemIsStillRead() {
        ShowcaseReleaseStateMachine.ReleaseRecord record = new ShowcaseReleaseStateMachine.ReleaseRecord(
                ShowcaseReleaseStateMachine.STATUS_PENDING, 7, 0, 0, new byte[0], new byte[0], new byte[32], "a-1");
        byte[] encoded = record.encode();
        byte[] trailing = Arrays.copyOf(encoded, encoded.length + 2);
        trailing[encoded.length] = (byte) 0xf8;
        trailing[encoded.length + 1] = 0x14;
        assertThat(ShowcaseReleaseStateMachine.ReleaseRecord.decode(trailing).approvalId()).isEqualTo("a-1");
    }
}
