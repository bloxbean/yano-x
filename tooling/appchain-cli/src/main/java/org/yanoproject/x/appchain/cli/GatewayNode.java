package org.yanoproject.x.appchain.cli;

import org.yanoproject.x.appchain.formats.SealedApp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;

/**
 * A gateway chain's node-local executor settings (ADR-072 D5): the L1 slot clock, which every member needs to bound
 * what it co-signs, and the reference-script outpoints {@code gateway verify} writes after deploy. They live in
 * {@code gateway/<app>/<chain>.node.json} and reach {@code config/node.yaml} through {@link NodeConfig}, like the
 * anchoring role; {@code config/local.yaml} stays the operator's own.
 */
final class GatewayNode {
    static final String EXECUTOR = "effects.executors.asset-settlement.";
    static final String SEED_TX = "gateway.seed-tx";
    static final String EXECUTOR_ENABLED = "effects.executor.enabled";
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private GatewayNode() {
    }

    static boolean planned(SealedApp.ChainGenesis chain) {
        return chain.settings().containsKey(SEED_TX);
    }

    static Path file(NodeDir node, String app, String chain) {
        return node.path("gateway", app, chain + ".node.json");
    }

    /** The executor settings this node adds for a planned chain, keys relative to the chain prefix. */
    static Map<String, String> chainSettings(NodeDir node, String network, String app,
                                             SealedApp.ChainGenesis chain) {
        Map<String, String> settings = new TreeMap<>();
        if (!planned(chain)) return settings;
        // ADR-072 D5: every member runs the settlement executor from the start: it co-signs, runs the forced-inbox
        // guard and reconciliation, and settles once gateway verify or gateway role has written its outpoints.
        settings.put(EXECUTOR_ENABLED, "true");
        slotClock(node, network).forEach((key, value) -> settings.put(EXECUTOR + key, value));
        stored(node, app, chain.id()).forEach((key, value) -> settings.put(EXECUTOR + key, value));
        return settings;
    }

    /** The stored executor settings (relative to {@code effects.executors.asset-settlement.}). */
    static Map<String, String> stored(NodeDir node, String app, String chain) {
        Path file = file(node, app, chain);
        if (!Files.isRegularFile(file)) return Map.of();
        try {
            return JSON.readValue(file.toFile(), new TypeReference<TreeMap<String, String>>() { });
        } catch (IOException error) {
            throw CliException.failure("Cannot read " + file + ": " + error.getMessage());
        }
    }

    static void store(NodeDir node, String app, String chain, Map<String, String> values) {
        Map<String, String> merged = new TreeMap<>(stored(node, app, chain));
        merged.putAll(values);
        try {
            NodeDir.write(file(node, app, chain), JSON.writeValueAsString(merged) + "\n");
        } catch (IOException error) {
            throw CliException.failure("Cannot write " + file(node, app, chain) + ": " + error.getMessage());
        }
    }

    /**
     * The L1 slot clock of the network: a public network's Shelley start, or DevKit's from its genesis (slot zero at
     * its system start).
     */
    static Map<String, String> slotClock(NodeDir node, String network) {
        long zeroTime;
        long zeroSlot;
        long length = 1000;
        switch (network) {
            case "mainnet" -> {
                zeroTime = 1_596_059_091_000L;
                zeroSlot = 4_492_800L;
            }
            case "preprod" -> {
                zeroTime = 1_655_769_600_000L;
                zeroSlot = 86_400L;
            }
            case "preview" -> {
                zeroTime = 1_666_656_000_000L;
                zeroSlot = 0;
            }
            case DevKit.NETWORK -> {
                Path shelley = DevKit.directory(node).resolve("shelley-genesis.json");
                DevKit.SlotClock clock;
                try {
                    clock = DevKit.slotClock(Files.readAllBytes(shelley));
                } catch (IOException error) {
                    throw CliException.failure("Cannot read DevKit's Shelley genesis " + shelley + ": "
                            + error.getMessage());
                }
                zeroTime = clock.zeroTimeMs();
                zeroSlot = clock.zeroSlot();
                length = clock.lengthMs();
            }
            default -> throw CliException.failure("A gateway runs on devkit, preview, preprod or mainnet, not "
                    + network);
        }
        return Map.of("slot.zero-time-ms", Long.toString(zeroTime), "slot.zero-slot", Long.toString(zeroSlot),
                "slot.length-ms", Long.toString(length));
    }
}
