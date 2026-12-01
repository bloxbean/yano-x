package org.yanoproject.x.assetpayments.ledger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.assetpayments.contracts.KycAttestationV1;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiResponse;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.assetpayments.ledger.AssetControlsKycTest.CLAIMS;
import static org.yanoproject.x.assetpayments.ledger.AssetControlsKycTest.UNKNOWN;
import static org.yanoproject.x.assetpayments.ledger.AssetControlsKycTest.V1;
import static org.yanoproject.x.assetpayments.ledger.AssetControlsKycTest.V2;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.CHAIN;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.EURC_VAULT;
import static org.yanoproject.x.assetpayments.ledger.PaymentsHarness.USDM_VAULT;

/**
 * ADR-066 D6a through the payments domain API: an account's KYC per asset, the known verifiers and the assets that
 * trust each, and the attestation encoder and assembler a verifier service or the UI uses, with the ledger's
 * pre-checks.
 */
class AssetControlsKycDomainApiTest {
    static final HexFormat HEX = HexFormat.of();
    /** The API judges validity by this node's clock, so an attestation here expires in 2100. */
    static final long FUTURE = 4_102_444_800_000L;
    final ObjectMapper json = new ObjectMapper();
    final TestWallet alice = TestWallet.of(1);
    final TestWallet bob = TestWallet.of(2);
    final TestWallet carol = TestWallet.of(3);
    final ControlsFixture.Ledger ledger = new ControlsFixture.Ledger(AssetControlsKycTest.settings(true, false));
    final AssetPaymentsDomainApi api = AssetControlsDomainApiTest.api(ledger.ledger);

    JsonNode call(String routeId, DomainHttpMethod method, Map<String, String> path, Map<String, List<String>> query,
                  Object body, int status) throws Exception {
        Map<String, String> parameters = new LinkedHashMap<>(path);
        parameters.put("chain_id", CHAIN);
        DomainApiResponse response = api.handle(new DomainApiRequest(routeId, method, "chains/" + CHAIN
                + "/payments/x", parameters, query, body == null ? new byte[0] : json.writeValueAsBytes(body)));
        JsonNode node = json.readTree(response.body());
        assertThat(response.status()).as(node.toString()).isEqualTo(status);
        return node;
    }

    JsonNode get(String routeId, Map<String, String> path) throws Exception {
        return call(routeId, DomainHttpMethod.GET, path, Map.of(), null, 200);
    }

    Map<String, Object> request(TestWallet verifier, TestWallet account, long seq, long expires) {
        return Map.of("account", HEX.formatHex(account.accountId()), "verifier", HEX.formatHex(verifier.keyHash()),
                "seq", seq, "issuedAtMs", PaymentsHarness.T0, "expiresAtMs", expires, "claimsHash", CLAIMS.hex());
    }

    /** Encodes, signs with {@code signer} and assembles; returns the assembler's answer. */
    JsonNode assemble(TestWallet verifier, TestWallet signer, TestWallet account, long seq, long expires, int status)
            throws Exception {
        JsonNode encoded = call(AssetPaymentsDomainApi.KYC_ENCODE, DomainHttpMethod.POST, Map.of(), Map.of(),
                request(verifier, account, seq, expires), 200);
        byte[] body = HEX.parseHex(encoded.path("bodyHex").asText());
        byte[][] cose = signer.signData(body);
        return call(AssetPaymentsDomainApi.KYC_MESSAGE, DomainHttpMethod.POST, Map.of(), Map.of(),
                Map.of("bodyHex", HEX.formatHex(body), "coseSign1Hex", HEX.formatHex(cose[0]), "coseKeyHex",
                        HEX.formatHex(cose[1])), status);
    }

    @Test
    void aVerifierEncodesSignsAndAssemblesAnAttestationThatTheLedgerStores() throws Exception {
        ledger.register(alice);
        long far = FUTURE;
        JsonNode message = assemble(V1, V1, alice, 1, far, 200);
        assertThat(message.path("topic").asText()).isEqualTo(KycAttestationV1.TOPIC);
        byte[] bytes = HEX.parseHex(message.path("bodyHex").asText());
        assertThat(KycAttestationV1.decode(bytes).body().seq()).isEqualTo(1);
        ledger.block(new PaymentsHarness.Message(KycAttestationV1.TOPIC, bytes));
        assertThat(AssetControlsKycTest.entry(ledger, alice, V1)).isPresent();
        // The ledger's refusals, told before submitting.
        assertThat(assemble(V1, V1, alice, 1, far, 409).path("error").asText()).isEqualTo("STALE_SEQ");
        assertThat(assemble(UNKNOWN, UNKNOWN, alice, 1, far, 422).path("error").asText())
                .isEqualTo("UNKNOWN_VERIFIER");
        assertThat(assemble(V1, V1, carol, 1, far, 422).path("error").asText()).isEqualTo("UNKNOWN_ACCOUNT");
        assertThat(assemble(V1, V2, alice, 2, far, 422).path("error").asText()).isEqualTo("NOT_AUTHORIZED");
        assertThat(assemble(V1, V1, alice, 2, 0, 200).path("revocation").asBoolean()).isTrue();
    }

    @Test
    void anAccountSeesItsKycPerAssetAndTheKnownVerifiersAreListed() throws Exception {
        ledger.register(alice, bob);
        ledger.block(AssetControlsKycTest.attest(V2, alice, 1, FUTURE));
        JsonNode kyc = get(AssetPaymentsDomainApi.ACCOUNT_KYC, Map.of("account_id", HEX.formatHex(alice.accountId())));
        JsonNode usdm = kyc.path("assets").get(0);
        assertThat(usdm.path("vaultId").asText()).isEqualTo(USDM_VAULT.hex());
        assertThat(usdm.path("requireSender").asBoolean()).isTrue();
        assertThat(usdm.path("verified").asBoolean()).isTrue();
        assertThat(usdm.path("attestations")).hasSize(2);
        JsonNode eurc = kyc.path("assets").get(1);
        assertThat(eurc.path("vaultId").asText()).isEqualTo(EURC_VAULT.hex());
        assertThat(eurc.path("verified").asBoolean()).isFalse();
        assertThat(eurc.path("canSendByKyc").asBoolean()).isFalse();
        // The account controls route applies KYC to canSend too.
        JsonNode controls = get(AssetPaymentsDomainApi.ACCOUNT_CONTROLS, Map.of("account_id",
                HEX.formatHex(alice.accountId()))).path("assets");
        assertThat(controls.get(0).path("canSend").asBoolean()).isTrue();
        assertThat(controls.get(1).path("canSend").asBoolean()).isFalse();
        JsonNode verifiers = get(AssetPaymentsDomainApi.KYC_VERIFIERS, Map.of()).path("verifiers");
        assertThat(verifiers).hasSize(2);
        for (JsonNode verifier : verifiers) {
            List<String> trustedBy = json.convertValue(verifier.path("trustedBy"), List.class);
            if (verifier.path("verifier").asText().equals(HEX.formatHex(V1.keyHash()))) {
                assertThat(trustedBy).containsExactly(USDM_VAULT.hex(), EURC_VAULT.hex());
            } else {
                assertThat(trustedBy).containsExactly(USDM_VAULT.hex());
            }
        }
    }
}
