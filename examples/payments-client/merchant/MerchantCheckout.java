import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.client.AppChainClient;
import org.yanoproject.x.client.PaymentMilestones;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/** Server-side integration. Keep the merchant token out of customer applications. */
public final class MerchantCheckout {
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private final URI service;
    private final String token;

    public MerchantCheckout(URI service, String token) {
        this.service = service;
        this.token = token;
    }

    /** Persist the full order before sending it. In particular, never recalculate expiry on retry. */
    public URI checkout(Map<String, Object> order) throws IOException, InterruptedException {
        return service.resolve(post("/invoices", order).required("checkout").asText());
    }

    public JsonNode withdrawal(String invoiceId, String claimId) throws IOException, InterruptedException {
        return post("/payouts", Map.of("id", invoiceId, "claim", claimId));
    }

    private JsonNode post(String path, Object body) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(service.resolve(path))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build();
        HttpResponse<String> result;
        try {
            result = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpTimeoutException timeout) {
            result = http.send(request, HttpResponse.BodyHandlers.ofString());
        }
        if (result.statusCode() != 200) throw new IOException("Checkout HTTP " + result.statusCode());
        return mapper.readTree(result.body());
    }

    /** Use the merchant's pinned domain, attempt nonce and independently selected root at the requested height. */
    public static Optional<PaymentsRecords.ReceiptV1> accepted(AppChainClient client, String source,
            IntentEnvelopeV1.Domain domain, byte[] envelopeBytes, String nonce, PaymentsBodies.Transfer expected,
            long height, byte[] trustedRoot) {
        var envelope = IntentEnvelopeV1.decode(envelopeBytes);
        if (!domain.equals(envelope.domain()) || !"TRANSFER".equals(envelope.action())
                || !HexFormat.of().formatHex(envelope.nonce()).equals(nonce)
                || !Arrays.equals(expected.encode(), envelope.body())) {
            throw new IllegalArgumentException("Transfer does not match checkout");
        }
        var id = GatewayIds.intentId(envelopeBytes);
        return client.outcomeProof(source, id.bytes(), height).map(proof -> {
            var result = PaymentMilestones.verifyOutcome(proof, source, id.hex(), trustedRoot);
            var record = result.record().orElseThrow(() -> new IllegalArgumentException(result.reason()));
            var receipt = PaymentsRecords.ReceiptV1.decode(record.body());
            if (!receipt.intentId().equals(id) || !receipt.action().equals("TRANSFER")
                    || !Arrays.equals(envelope.accountId(), receipt.accountId())
                    || !receipt.amount().equals(expected.amount())
                    || !receipt.asset().equals(Optional.of(expected.asset()))
                    || receipt.height() != record.height() || receipt.outcome() != PaymentsRecords.Outcome.ACCEPTED) {
                throw new IllegalArgumentException("No matching accepted payment");
            }
            return receipt;
        });
    }
}
