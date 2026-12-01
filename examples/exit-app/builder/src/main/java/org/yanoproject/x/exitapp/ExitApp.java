package org.yanoproject.x.exitapp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The exit app's builder service. Flags (each with an environment fallback):
 * <pre>
 *   --manifest &lt;file&gt;         EXIT_APP_MANIFEST       the deployment manifest (yano-x-exit-manifest/v1), required
 *   --l1 &lt;url&gt;               EXIT_APP_L1             a Blockfrost-compatible base URL (a Yano node's /api/v1/,
 *                                                     Blockfrost, Yaci Store), required
 *   --l1-project-id &lt;id&gt;     EXIT_APP_L1_PROJECT_ID  Blockfrost's project_id header, if the API needs one
 *   --node &lt;url&gt;             EXIT_APP_NODES          an app-chain node's /api/v1/app-chain/ base; repeatable
 *                                                     (comma-separated in the environment); optional
 *   --port &lt;n&gt;               EXIT_APP_PORT           default 8787
 *   --bind &lt;address&gt;         EXIT_APP_BIND           default 127.0.0.1
 *   --concurrency &lt;n&gt;        EXIT_APP_CONCURRENCY    concurrent discoveries and builds, default 4
 *   --shard-max-steps &lt;n&gt;    EXIT_APP_SHARD_MAX_STEPS shard spends one rebuild follows, default 100000
 *   --claim-scan-limit &lt;n&gt;   EXIT_APP_CLAIM_SCAN_LIMIT newest node claims a discovery reads, default 256
 *   --n2n &lt;host:port&gt;       EXIT_APP_N2N            a Cardano node-to-node peer; a source transaction the L1
 *                                                     API does not serve (txs/{h}/cbor) is cut from its block
 *                                                     fetched from this peer; optional
 *   --n2n-magic &lt;n&gt;          EXIT_APP_N2N_MAGIC      the peer's protocol magic, default the manifest's
 *                                                     networkMagic
 * </pre>
 * The service holds no key, signs nothing and accepts no private key. It refuses to start when the manifest is not
 * valid, when a pinned script does not re-derive from its parameters, or when the manifest's slot conversion
 * disagrees with the L1 tip by more than {@value #MAX_SLOT_SKEW} slots.
 */
public final class ExitApp {
    private static final Logger LOG = LoggerFactory.getLogger(ExitApp.class);
    static final int MAX_SLOT_SKEW = 5;

    /** The parsed configuration. The project id is never logged. */
    record Config(Path manifest, String l1, Optional<String> projectId, List<String> nodes, int port, String bind,
                  int concurrency, int shardMaxSteps, int claimScanLimit, Optional<Peer> n2n, Optional<Long> n2nMagic) {
        @Override
        public String toString() {
            return "Config[manifest=" + manifest + ", l1=" + l1 + ", projectId=" + (projectId.isPresent() ? "set"
                    : "unset") + ", nodes=" + nodes + ", n2n=" + n2n.map(Peer::toString).orElse("none") + ", port="
                    + port + ", bind=" + bind + "]";
        }
    }

    /** A node-to-node peer. */
    record Peer(String host, int port) {
        static Peer parse(String value) {
            int colon = value.lastIndexOf(':');
            String host = colon > 0 ? value.substring(0, colon).trim() : "";
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            int port = colon > 0 ? integer(value.substring(colon + 1), "the --n2n port") : -1;
            if (host.isEmpty() || port < 1 || port > 65_535) {
                throw new IllegalArgumentException("--n2n is host:port: " + value);
            }
            return new Peer(host, port);
        }

        @Override
        public String toString() {
            return (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
        }
    }

    private ExitApp() {
    }

    public static void main(String[] args) throws Exception {
        Config config;
        try {
            config = parse(args, System.getenv());
        } catch (IllegalArgumentException usage) {
            System.err.println(usage.getMessage());
            System.err.println("usage: exit-app-builder --manifest <file> --l1 <url> [--l1-project-id <id>]"
                    + " [--node <url>]... [--n2n <host:port> [--n2n-magic <n>]] [--port 8787] [--bind 127.0.0.1]");
            System.exit(2);
            return;
        }
        LOG.info("starting: {}", config);
        ExitManifest manifest = ExitManifest.read(config.manifest());
        Deployment deployment = Deployment.of(manifest, ManifestDerivations.escapeScripts(manifest));
        List<String> problems = ManifestDerivations.problems(deployment);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("the manifest's pinned scripts do not derive from its parameters:\n - "
                    + String.join("\n - ", problems));
        }
        if (deployment.scripts().exitMode().isEmpty() || deployment.scripts().inbox().isEmpty()) {
            throw new IllegalStateException("the exit-mode or inbox validator does not apply to its pinned hash");
        }
        BlockfrostL1 l1 = new BlockfrostL1(config.l1(), config.projectId().orElse(null));
        checkTime(deployment, l1.tip());
        l1.probe(deployment.exitPins().threadAddress(), deployment.open().map(open -> Codec.scriptReward(
                open.pins().open().exitDelegateHash(), deployment.networkId())));
        Nodes nodes = config.nodes().isEmpty() ? Nodes.NONE : new Nodes.Http(config.nodes(), manifest.chainId());
        Optional<SourceTxs.Blocks> blocks = config.n2n().map(peer -> new N2nBlocks(peer.host(), peer.port(),
                config.n2nMagic().orElse(manifest.networkMagic()), N2nBlocks.TIMEOUT));
        ExitPlanner planner = new ExitPlanner(deployment, l1, System::currentTimeMillis, new ExitPlanner.Settings(
                config.shardMaxSteps(), config.claimScanLimit(), ExitPlanner.Settings.DEFAULT.fundingTarget(),
                ExitPlanner.Settings.DEFAULT.maxFundingInputs()), blocks);
        probeSources(planner, deployment, config);
        String version = Optional.ofNullable(ExitApp.class.getPackage().getImplementationVersion()).orElse("dev");
        ApiServer server = new ApiServer(planner, nodes, version, config.concurrency());
        int port = server.start(config.bind(), config.port());
        LOG.info("exit-app builder {} for chain {} listening on http://{}:{}/api/ ({} node(s))", version,
                manifest.chainId(), config.bind(), port, config.nodes().size());
    }

    /**
     * Logs where source-transaction bytes ({@code inputTxs}) come from: the L1 API's {@code txs/{h}/cbor}, the N2N
     * peer, or neither (then every build that spends an input the wallet did not report is refused).
     */
    static SourceTxs.Source probeSources(ExitPlanner planner, Deployment deployment, Config config) {
        Optional<ResolvedOutput> sample;
        try {
            sample = planner.l1().outputsAt(deployment.exitPins().threadAddress()).stream().findFirst();
        } catch (RuntimeException unavailable) {
            sample = Optional.empty();
        }
        if (sample.isEmpty()) {
            LOG.warn("source transaction bytes: not probed (no output at the exit-mode thread address)");
            return SourceTxs.Source.NONE;
        }
        SourceTxs.Source source = planner.sources().probe(sample.get().outpoint().txId());
        String peer = config.n2n().map(p -> " (N2N peer " + p + ", magic "
                + config.n2nMagic().orElse(deployment.manifest().networkMagic()) + ")").orElse(" (no N2N peer)");
        if (source == SourceTxs.Source.NONE) {
            LOG.warn("source transaction bytes: {}{}: a build spending an input the wallet did not report is refused;"
                    + " serve txs/{h}/cbor or configure --n2n", source.label, peer);
        } else {
            LOG.info("source transaction bytes: {}{}", source.label, peer);
        }
        return source;
    }

    /** Refuses to start when the manifest's slot conversion is off the L1 tip by more than a few slots (B3). */
    static void checkTime(Deployment deployment, L1.Tip tip) {
        ExitManifest.TimeConfig time = deployment.time();
        long expected = time.slotToMs(tip.slot());
        long skew = Math.abs(expected - tip.timeMs());
        if (skew > MAX_SLOT_SKEW * time.slotLengthMs() + 1_000) {
            throw new IllegalStateException("the manifest's slot conversion puts L1 slot " + tip.slot() + " at "
                    + expected + " ms, but the L1 tip's time is " + tip.timeMs() + " ms: wrong network or slotConfig");
        }
    }

    static Config parse(String[] args, Map<String, String> env) {
        String manifest = env.get("EXIT_APP_MANIFEST");
        String l1 = env.get("EXIT_APP_L1");
        String projectId = env.get("EXIT_APP_L1_PROJECT_ID");
        List<String> nodes = new ArrayList<>();
        if (env.get("EXIT_APP_NODES") != null && !env.get("EXIT_APP_NODES").isBlank()) {
            nodes.addAll(Arrays.stream(env.get("EXIT_APP_NODES").split(",")).map(String::trim)
                    .filter(n -> !n.isEmpty()).toList());
        }
        int port = integer(env.getOrDefault("EXIT_APP_PORT", "8787"), "port");
        String bind = env.getOrDefault("EXIT_APP_BIND", "127.0.0.1");
        int concurrency = integer(env.getOrDefault("EXIT_APP_CONCURRENCY", "4"), "concurrency");
        int steps = integer(env.getOrDefault("EXIT_APP_SHARD_MAX_STEPS", "100000"), "shard-max-steps");
        int scan = integer(env.getOrDefault("EXIT_APP_CLAIM_SCAN_LIMIT", "256"), "claim-scan-limit");
        String n2n = env.get("EXIT_APP_N2N");
        String n2nMagic = env.get("EXIT_APP_N2N_MAGIC");
        boolean flagNodes = false;
        for (int i = 0; i < args.length; i++) {
            String flag = args[i];
            if (i + 1 >= args.length) throw new IllegalArgumentException(flag + " needs a value");
            String value = args[++i];
            switch (flag) {
                case "--manifest" -> manifest = value;
                case "--l1" -> l1 = value;
                case "--l1-project-id" -> projectId = value;
                case "--node" -> {
                    if (!flagNodes) nodes.clear();
                    flagNodes = true;
                    nodes.add(value);
                }
                case "--port" -> port = integer(value, "port");
                case "--bind" -> bind = value;
                case "--concurrency" -> concurrency = integer(value, "concurrency");
                case "--shard-max-steps" -> steps = integer(value, "shard-max-steps");
                case "--claim-scan-limit" -> scan = integer(value, "claim-scan-limit");
                case "--n2n" -> n2n = value;
                case "--n2n-magic" -> n2nMagic = value;
                default -> throw new IllegalArgumentException("unknown flag " + flag);
            }
        }
        if (manifest == null) throw new IllegalArgumentException("--manifest is required");
        if (l1 == null) throw new IllegalArgumentException("--l1 is required");
        for (String url : nodes) {
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                throw new IllegalArgumentException("--node is an http(s) URL: " + url);
            }
        }
        if (port < 0 || port > 65_535 || concurrency < 1 || steps < 1 || scan < 0) {
            throw new IllegalArgumentException("port, concurrency, shard-max-steps or claim-scan-limit out of range");
        }
        Optional<Peer> peer = Optional.ofNullable(n2n).filter(p -> !p.isBlank()).map(Peer::parse);
        Optional<Long> magic = Optional.ofNullable(n2nMagic).filter(m -> !m.isBlank()).map(m -> {
            try {
                long parsed = Long.parseLong(m.trim());
                if (parsed > 0 && parsed <= 0xffff_ffffL) return parsed;
            } catch (NumberFormatException invalid) {
                // Refused below.
            }
            throw new IllegalArgumentException("--n2n-magic is a positive 32-bit integer");
        });
        return new Config(Path.of(manifest), l1, Optional.ofNullable(projectId).filter(p -> !p.isBlank()),
                List.copyOf(nodes), port, bind, concurrency, steps, scan, peer, magic);
    }

    private static int integer(String value, String what) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(what + " is an integer");
        }
    }
}
