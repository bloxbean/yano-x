package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.api.TransactionEvaluator;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.backend.blockfrost.service.BFBackendService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.Hash32;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * {@link L1} over a Blockfrost-compatible API: a Yano node's {@code /api/v1/}, Blockfrost, or Yaci Store. The optional
 * project id is sent as Blockfrost's {@code project_id} header and never logged. Address listings are taken at one
 * L1 point (the latest block hash is read before and after the paged scan), as the QA tool does.
 */
public final class BlockfrostL1 implements L1 {
    private static final Logger LOG = LoggerFactory.getLogger(BlockfrostL1.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int PAGE = 100;
    static final int MAX_PAGES = 1_000;
    static final int LISTING_ATTEMPTS = 5;
    private static final long PARAMS_TTL_MS = 60_000;

    private final String base;
    private final String projectId;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final BFBackendService backend;
    private volatile ProtocolParams params;
    private volatile long paramsAt;
    private volatile boolean cborServed = true;

    public BlockfrostL1(String baseUrl, String projectId) {
        this.base = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        this.projectId = projectId == null || projectId.isBlank() ? null : projectId;
        this.backend = new BFBackendService(base, this.projectId == null ? "exit-app" : this.projectId);
    }

    @Override
    public Tip tip() {
        JsonNode block = json(get("blocks/latest"), "blocks/latest");
        if (!block.hasNonNull("slot") || !block.hasNonNull("hash")) {
            throw new Unavailable("the L1 API does not report its latest block");
        }
        return new Tip(block.path("slot").asLong(), block.path("time").asLong() * 1000, block.path("hash").asText());
    }

    @Override
    public List<ResolvedOutput> outputsAt(byte[] address) {
        String bech32 = Codec.bech32(address);
        for (int attempt = 0; attempt < LISTING_ATTEMPTS; attempt++) {
            String before = tip().hash();
            List<ResolvedOutput> listed = scan(bech32);
            if (before.equals(tip().hash())) return listed;
        }
        throw new Unavailable("the L1 listing of " + bech32 + " did not stabilize: a block landed during each of "
                + LISTING_ATTEMPTS + " scans; retry");
    }

    private List<ResolvedOutput> scan(String bech32) {
        List<ResolvedOutput> out = new ArrayList<>();
        for (int page = 1; ; page++) {
            if (page > MAX_PAGES) {
                throw new Unavailable("address " + bech32 + " holds more than " + MAX_PAGES * PAGE + " outputs");
            }
            HttpResponse<String> response = get("addresses/" + bech32 + "/utxos?count=" + PAGE + "&page=" + page);
            if (response.statusCode() == 404 && page == 1) return out;
            JsonNode list = json(response, "the listing of " + bech32);
            if (!list.isArray()) throw new Unavailable("the L1 listing of " + bech32 + " is not a list");
            for (JsonNode node : list) out.add(resolved(node, null));
            if (list.size() < PAGE) return out;
        }
    }

    @Override
    public Optional<ResolvedOutput> unspent(ResolvedOutput.Outpoint outpoint) {
        HttpResponse<String> response = get("utxos/" + outpoint.txIdHex() + "/" + outpoint.index());
        if (response.statusCode() == 200) return Optional.of(resolved(json(response, "utxos"), null));
        // Blockfrost has no outpoint route: the transaction's outputs say whether one is consumed.
        HttpResponse<String> tx = get("txs/" + outpoint.txIdHex() + "/utxos");
        if (tx.statusCode() == 404) return Optional.empty();
        for (JsonNode output : json(tx, "txs/utxos").path("outputs")) {
            if (output.path("output_index").asInt(-1) != outpoint.index()) continue;
            boolean known = output.has("consumed_by_tx");
            if (!known || !output.get("consumed_by_tx").isNull()) return Optional.empty();
            return Optional.of(resolved(output, outpoint.txIdHex()));
        }
        return Optional.empty();
    }

    @Override
    public ProtocolParams protocolParams() {
        ProtocolParams cached = params;
        if (cached != null && System.currentTimeMillis() - paramsAt < PARAMS_TTL_MS) return cached;
        try {
            Result<ProtocolParams> result = backend.getEpochService().getProtocolParameters();
            if (!result.isSuccessful() || result.getValue() == null) {
                throw new Unavailable("the L1 API serves no protocol parameters: " + result.getResponse());
            }
            params = result.getValue();
            paramsAt = System.currentTimeMillis();
            return params;
        } catch (Unavailable unavailable) {
            throw unavailable;
        } catch (Exception failure) {
            throw new Unavailable("the L1 API serves no protocol parameters", failure);
        }
    }

    @Override
    public TransactionEvaluator evaluator() {
        return (cbor, utxos) -> backend.getTransactionService().evaluateTx(cbor);
    }

    @Override
    public Optional<BigInteger> rewardBalance(byte[] rewardAddress) {
        HttpResponse<String> response = get("accounts/" + Codec.bech32(rewardAddress));
        if (response.statusCode() == 404) return Optional.empty();
        String amount = json(response, "accounts").path("withdrawable_amount").asText("");
        if (!amount.matches("\\d+")) throw new Unavailable("the L1 API reports no withdrawable amount");
        return Optional.of(new BigInteger(amount));
    }

    @Override
    public Optional<TxIo> transaction(Hash32 txId) {
        HttpResponse<String> response = get("txs/" + txId.hex() + "/utxos");
        if (response.statusCode() == 404) return Optional.empty();
        JsonNode tx = json(response, "txs/utxos");
        List<ResolvedOutput> inputs = new ArrayList<>();
        for (JsonNode input : tx.path("inputs")) {
            if (input.path("reference").asBoolean(false) || input.path("collateral").asBoolean(false)) continue;
            inputs.add(resolved(input, null));
        }
        List<ResolvedOutput> outputs = new ArrayList<>();
        for (JsonNode output : tx.path("outputs")) {
            if (output.path("collateral").asBoolean(false)) continue;
            outputs.add(resolved(output, txId.hex()));
        }
        return Optional.of(new TxIo(inputs, outputs));
    }

    @Override
    public Optional<byte[]> transactionCbor(Hash32 txId) {
        if (!cborServed) return Optional.empty();
        try {
            HttpResponse<String> response = get("txs/" + txId.hex() + "/cbor");
            if (response.statusCode() != 200) {
                cborServed = response.statusCode() != 404 && response.statusCode() != 405;
                return Optional.empty();
            }
            return Optional.of(Codec.HEX.parseHex(JSON.readTree(response.body()).path("cbor").asText()));
        } catch (RuntimeException | java.io.IOException unavailable) {
            return Optional.empty();
        }
    }

    @Override
    public Hash32 submit(byte[] signedCbor) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + "tx/submit"))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/cbor")
                .POST(HttpRequest.BodyPublishers.ofByteArray(signedCbor));
        if (projectId != null) request.header("project_id", projectId);
        HttpResponse<String> response = send(request.build());
        if (response.statusCode() >= 300) {
            throw new Rejected("L1 rejected the transaction (HTTP " + response.statusCode() + "): "
                    + abbreviate(response.body()));
        }
        String id = response.body().replace("\"", "").trim();
        if (!id.matches("[0-9a-f]{64}")) throw new Unavailable("the L1 API answered the submission with no tx id");
        return Hash32.ofHex(id);
    }

    /** L1 refused a submitted transaction (HTTP 400 to the browser, with L1's reason). */
    public static final class Rejected extends RuntimeException {
        public Rejected(String message) {
            super(message);
        }
    }

    @Override
    public Optional<Long> confirmedSlot(Hash32 txId) {
        HttpResponse<String> response = get("txs/" + txId.hex());
        if (response.statusCode() == 404) return Optional.empty();
        JsonNode tx = json(response, "txs");
        return tx.hasNonNull("slot") ? Optional.of(tx.get("slot").asLong()) : Optional.empty();
    }

    /**
     * What this L1 API serves of what the builder needs (B5), as {@code capability -> served}; logged at startup.
     * {@code probeAddress} is an address with outputs (the exit-mode thread's), so a transaction can be followed.
     */
    public Map<String, Boolean> probe(byte[] probeAddress, Optional<byte[]> rewardAddress) {
        Map<String, Boolean> served = new LinkedHashMap<>();
        served.put("blocks/latest", ok(this::tip));
        served.put("protocol parameters", ok(this::protocolParams));
        List<ResolvedOutput> outputs = new ArrayList<>();
        served.put("addresses/{a}/utxos", ok(() -> outputs.addAll(outputsAt(probeAddress))));
        if (!outputs.isEmpty()) {
            ResolvedOutput sample = outputs.getFirst();
            served.put("utxos/{tx}/{ix} or consumed_by_tx", ok(() -> unspent(sample.outpoint()).orElseThrow()));
            served.put("txs/{h}/utxos", ok(() -> transaction(sample.outpoint().txId()).orElseThrow()));
            served.put("txs/{h}/cbor", ok(() -> transactionCbor(sample.outpoint().txId()).orElseThrow()));
            served.put("txs/{h}", ok(() -> confirmedSlot(sample.outpoint().txId()).orElseThrow()));
        }
        rewardAddress.ifPresent(reward -> served.put("accounts/{reward}", ok(() -> rewardBalance(reward))));
        served.forEach((capability, ok) -> {
            if (!ok) LOG.warn("L1 API at {} does not serve {}", base, capability);
        });
        LOG.info("L1 API probe at {}: {} (evaluate and tx/submit are not probed: they would need a transaction)",
                base, served);
        return served;
    }

    private static boolean ok(java.util.function.Supplier<?> read) {
        try {
            read.get();
            return true;
        } catch (RuntimeException missing) {
            return false;
        }
    }

    // ------------------------------------------------------------------ JSON

    static ResolvedOutput resolved(JsonNode node, String txIdHex) {
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        BigInteger lovelace = BigInteger.ZERO;
        for (JsonNode amount : node.path("amount")) {
            String unit = amount.path("unit").asText();
            BigInteger quantity = new BigInteger(amount.path("quantity").asText());
            if (unit.equals("lovelace")) {
                lovelace = quantity;
            } else if (unit.length() >= 56) {
                assets.merge(AssetId.ofHex(unit.substring(0, 56), unit.substring(56)), quantity, BigInteger::add);
            }
        }
        Optional<byte[]> datum = node.hasNonNull("inline_datum")
                ? Optional.of(Codec.HEX.parseHex(node.get("inline_datum").asText())) : Optional.empty();
        Optional<ResolvedOutput.ReferenceScript> script = Optional.empty();
        if (node.hasNonNull("reference_script_hash")) {
            String ref = node.path("script_ref").asText("");
            script = Optional.of(new ResolvedOutput.ReferenceScript(Codec.HEX.parseHex(
                    node.get("reference_script_hash").asText()), ref.length() / 2, Optional.empty()));
        }
        String tx = node.hasNonNull("tx_hash") ? node.get("tx_hash").asText() : txIdHex;
        return new ResolvedOutput(new ResolvedOutput.Outpoint(Hash32.ofHex(tx), node.path("output_index").asInt()),
                Codec.bech32(node.path("address").asText(), "address"), lovelace, assets, datum, script);
    }

    // ------------------------------------------------------------------ HTTP

    private HttpResponse<String> get(String path) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20))
                .GET();
        if (projectId != null) request.header("project_id", projectId);
        return send(request.build());
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Unavailable("interrupted");
        } catch (java.io.IOException unreachable) {
            throw new Unavailable("the L1 API is unreachable: " + unreachable.getMessage(), unreachable);
        }
    }

    private static JsonNode json(HttpResponse<String> response, String what) {
        if (response.statusCode() != 200) {
            throw new Unavailable("the L1 API answered " + what + " with HTTP " + response.statusCode());
        }
        try {
            return JSON.readTree(response.body());
        } catch (java.io.IOException malformed) {
            throw new Unavailable("the L1 API answered " + what + " with malformed JSON");
        }
    }

    private static String abbreviate(String body) {
        return body == null ? "" : body.length() > 2_000 ? body.substring(0, 2_000) + "…" : body;
    }
}
