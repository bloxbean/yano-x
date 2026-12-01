package org.yanoproject.x.eutxo.contracts;

import co.nstant.in.cbor.CborDecoder;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.proofs.cbor.CborBounds;

import java.io.ByteArrayInputStream;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The pre-decode check for general Cardano data leaves well-formedness to the decoder: for forms the decoder reads
 * in its own way (a two-byte simple value below 32, an indefinite length on an integer or a tag, a break that closes
 * nothing, a break at a map value), the check accepts exactly what the decoder accepts.
 */
class CborInputSizeAgreementTest {
    static final List<String> FORMS = List.of("f800", "a101f800", "8201f800", "f81f", "1f", "3f", "df01", "9f1fff",
            "bf1f01ff", "bf01ff", "bf00ff", "81bf01ff", "bf01ff02ffff", "bf0102ff", "ff", "81ff", "8101ff", "a1ff01",
            "9f81ffff", "5f4101ff", "5f01ff", "7f6161ff", "1c", "fc", "c201", "d9d80101");

    static boolean decoderAccepts(byte[] bytes) {
        try {
            new CborDecoder(new ByteArrayInputStream(bytes)).decode();
            return true;
        } catch (Exception refused) {
            return false;
        }
    }

    static boolean checkAccepts(byte[] bytes) {
        try {
            CborBounds.requireWithinInputSize(bytes);
            return true;
        } catch (IllegalArgumentException refused) {
            return false;
        }
    }

    @Test
    void theInputSizeCheckAndTheDecoderAgreeOnEveryForm() {
        for (String form : FORMS) {
            byte[] bytes = HexFormat.of().parseHex(form);
            assertThat(checkAccepts(bytes)).as(form).isEqualTo(decoderAccepts(bytes));
        }
    }

    /** Puts {@code tags} one-byte tags before the item that follows the leading array header. */
    static byte[] tagged(byte[] encoded, int tags) {
        byte[] out = new byte[encoded.length + tags];
        out[0] = encoded[0];
        java.util.Arrays.fill(out, 1, 1 + tags, (byte) 0xc6);
        System.arraycopy(encoded, 1, out, 1 + tags, encoded.length - 1);
        return out;
    }

    /**
     * Y2: fixed-shape bridge governance keeps the default depth bound: a command with 129 tags around its version,
     * or a params record with 129 tags around its first field, is refused before decoding.
     */
    @Test
    void bridgeGovernanceKeepsTheDefaultDepthBound() {
        EutxoBridgeParams params = EutxoBridgeParams.defaults();
        byte[] command = new EutxoBridgeParamsGovernanceV1.Command(EutxoBridgeParamsGovernanceV1.VERSION, params, 10)
                .encode();
        assertThat(command[0]).isEqualTo((byte) 0x83);
        byte[] deep = tagged(command, 129);
        assertThat(deep).hasSizeLessThanOrEqualTo(EutxoBridgeParamsGovernanceV1.MAX_COMMAND_BYTES);
        assertThatThrownBy(() -> EutxoBridgeParamsGovernanceV1.decode(deep))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EutxoBridgeParams.decode(tagged(params.encode(), 129)))
                .isInstanceOf(RuntimeException.class);
        assertThat(EutxoBridgeParamsGovernanceV1.decode(command).params()).isEqualTo(params);
    }
}
