package org.yanoproject.x.appchain.cli;

import org.yanoproject.x.appchain.formats.SealedApp;

import com.bloxbean.cardano.client.common.model.Network;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.yanoproject.x.appchain.formats.Draft;
import org.yanoproject.x.appchain.formats.Ed25519;
import org.yanoproject.x.appchain.gateway.BlockfrostL1;
import org.yanoproject.x.appchain.gateway.Deployment;
import org.yanoproject.x.appchain.gateway.DeploymentRecord;
import org.yanoproject.x.appchain.gateway.GatewayL1;
import org.yanoproject.x.appchain.gateway.Journal;
import org.yanoproject.x.appchain.gateway.SealedPlan;
import org.yanoproject.x.appchain.gateway.StepRunner;
import org.yanoproject.x.appchain.gateway.TxBuilder;
import org.yanoproject.x.appchain.gateway.Verification;
import org.yanoproject.x.appchain.gateway.Wallets;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayDerivation;

import java.io.IOException;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * {@code gateway prepare | deploy | verify} (ADR-072 D5, D9): the asset gateway's L1 steps around the ceremony. The
 * lead prepares the seed transaction before {@code seal} and deploys after {@code anchor}; every operator verifies the
 * deploy record with its own node. Every paying step reads L1 first, persists its signed transaction before broadcast
 * and can be run again (I75); nothing is paid on a public network without the operator's confirmation (I76).
 */
final class GatewayCommand {
    static final String USAGE = "yano.sh appchain gateway prepare <app>.draft.yaml [--chain <id>] [--l1 <url>] [--yes]"
            + " | deploy [<app>] [--chain <id>] [--l1 <url>] [--output <dir>] [--yes]"
            + " | verify <app>.<chain>.gateway.json [--l1 <url>] [--timeout <seconds>]  [--node-dir <dir>]";
    static final String DEPLOYER_KEY = "gateway.key";
    static final String ANCHOR_KEY = "anchor.key";
    /** Faucet headroom for fees on DevKit, in ADA. */
    static final long FEE_HEADROOM_ADA = 20;

    private final Terminal terminal;
    private final Distribution distribution;
    private StepRunner.Listener listener;

    GatewayCommand(Terminal terminal, Distribution distribution) {
        this.terminal = terminal;
        this.distribution = distribution;
        this.listener = (step, event, hash) -> terminal.say("  " + step + ": " + event + " " + hash);
    }

    /** Tests stop a run at a step event, as a crash would. */
    GatewayCommand listener(StepRunner.Listener value) {
        StepRunner.Listener print = this.listener;
        this.listener = (step, event, hash) -> {
            print.on(step, event, hash);
            value.on(step, event, hash);
        };
        return this;
    }

    int run(String[] arguments) throws IOException {
        if (arguments.length == 0) throw CliException.usage(USAGE);
        String[] rest = java.util.Arrays.copyOfRange(arguments, 1, arguments.length);
        Args args = new Args(rest, Set.of("chain", "node-dir", "l1", "output", "timeout"), Set.of("yes"));
        NodeDir node = new NodeDir(args.path("node-dir", NodeDir.defaultDir()));
        return switch (arguments[0]) {
            case "prepare" -> prepare(node, args);
            case "deploy" -> deploy(node, args);
            case "verify" -> verify(node, args);
            default -> throw CliException.usage(USAGE);
        };
    }

    // ------------------------------------------------------------------ prepare

    private int prepare(NodeDir node, Args args) throws IOException {
        args.maxPositionals(1, USAGE);
        if (args.positional(0) == null) throw CliException.usage(USAGE);
        Path draftFile = Path.of(args.positional(0));
        Draft draft = Draft.parse(NodeDir.read(draftFile));
        Draft.Chain chain = plannedChain(draft, args.value("chain"));
        JsonNode plan = chain.gateway();
        if (plan.has("open-vault")) {
            throw CliException.failure("gateway prepare deploys dedicated vaults; this plan has an open vault, which"
                    + " a later release deploys");
        }
        int vaults = plan.path("vaults").size();
        if (vaults == 0) throw CliException.failure("Chain " + chain.id() + "'s gateway plan has no vaults");
        int seedOutputs = 2 + vaults;
        node.requireIdentity();
        if (!node.requireIdentity().name().equals(draft.lead())) {
            throw CliException.failure("The lead (" + draft.lead() + ") prepares the seed transaction, on its own node");
        }
        Network network = network(draft.network(), magic(draft.network()));
        Wallets.Wallet deployer = wallet(node, DEPLOYER_KEY, network, "gateway deployer");
        Wallets.Wallet anchor = wallet(node, ANCHOR_KEY, network, "anchor");
        BlockfrostL1 l1 = l1(draft.network(), args.value("l1"));
        Journal record = Journal.open(JoinCommand.prepareRecord(node, draft.name(), chain.id()));

        BigInteger seedCost = Deployment.seedCost(seedOutputs);
        terminal.say("Gateway deployer wallet: " + deployer.address());
        terminal.say("Anchor wallet:           " + anchor.address() + "  (receives seed output 0, the anchor thread's"
                + " seed)");
        terminal.say("The seed transaction makes " + seedOutputs + " seed outputs (" + ada(seedCost) + " ADA plus the"
                + " fee); gateway deploy later pays about " + ada(deployEstimate(vaults)) + " ADA for the reference"
                + " scripts and floor top-ups.");
        String done = record.field("seedTx").orElse(null);
        boolean onL1 = done != null && l1.transaction(done).isPresent();
        if (!onL1) {
            BigInteger needed = seedCost.add(deployEstimate(vaults));
            fund(draft.network(), l1, deployer, needed, Set.of(), args);
        }
        int depth = DevKit.is(draft.network()) || "devnet".equals(draft.network()) ? 2 : 36;
        StepRunner runner = new StepRunner(l1, record, depth, 2000, timeout(args), (step, event, hash) -> {
            if (StepRunner.PERSISTED.equals(event)) record.field("seedTx", hash);
            listener.on(step, event, hash);
        });
        TxBuilder builder = new TxBuilder(l1.backend(), Set.of(), ttlSlots(draft.network()));
        String seedTx;
        try {
            seedTx = runner.run(Deployment.seed(l1, builder, deployer, anchor.address(), seedOutputs));
        } catch (StepRunner.StepRefused | IllegalStateException | IllegalArgumentException refused) {
            throw CliException.failure("The seed transaction is not done: " + refused.getMessage());
        }
        record.field("seedTx", seedTx);
        ObjectNode updated = ((ObjectNode) plan.deepCopy()).put("seed-tx", seedTx);
        List<Draft.Chain> chains = new ArrayList<>();
        for (Draft.Chain candidate : draft.chains()) {
            chains.add(candidate.id().equals(chain.id()) ? candidate.withGateway(updated) : candidate);
        }
        NodeDir.write(draftFile, new Draft(draft.name(), draft.invite(), draft.network(), draft.operators(),
                draft.threshold(), draft.membership(), draft.sequencing(), chains).toYaml());
        terminal.ok("Seed transaction " + seedTx + " is stable; wrote seed-tx into " + draftFile.getFileName());
        terminal.next("the coordinator seals:  yano.sh appchain seal " + draftFile.getFileName());
        return 0;
    }

    // ------------------------------------------------------------------ deploy

    private int deploy(NodeDir node, Args args) throws IOException {
        args.maxPositionals(1, USAGE);
        SealedApp app = args.positional(0) == null ? node.onlyApp() : node.app(args.positional(0));
        SealedApp.Genesis genesis = app.genesis();
        SealedApp.ChainGenesis chain = plannedChain(genesis, args.value("chain"));
        if (!node.requireIdentity().name().equals(genesis.lead())) {
            throw CliException.failure("The lead (" + genesis.lead() + ") deploys the gateway with its deployer wallet");
        }
        long magic = magic(genesis.network());
        GatewayDerivation.Derived derived = derived(genesis, chain, magic);
        Network network = network(genesis.network(), magic);
        Path deployerKey = node.path("secrets", DEPLOYER_KEY);
        if (!Files.isRegularFile(deployerKey)) {
            throw CliException.failure("This node has no deployer wallet (" + deployerKey + "); the node that ran"
                    + " gateway prepare deploys");
        }
        Wallets.Wallet deployer = wallet(node, DEPLOYER_KEY, network, "gateway deployer");
        BlockfrostL1 l1 = l1(genesis.network(), args.value("l1"));
        Set<String> seeds = Deployment.seeds(derived);
        terminal.say("Deploying " + genesis.name() + "/" + chain.id() + "'s gateway from " + deployer.address()
                + ": the exit-mode thread, " + derived.vaults().size() + " shard set(s), the reference scripts and"
                + " the floor top-ups (about " + ada(Deployment.deployCost(derived)) + " ADA plus fees)");
        fund(genesis.network(), l1, deployer, Deployment.deployCost(derived), seeds, args);
        Journal journal = Journal.open(node.path("gateway", genesis.name(), chain.id() + ".journal.json"));
        int depth = Integer.parseInt(chain.settings().getOrDefault("l1.stability-depth", "2"));
        StepRunner runner = new StepRunner(l1, journal, depth, 2000, timeout(args), listener);
        TxBuilder builder = new TxBuilder(l1.backend(), seeds, ttlSlots(genesis.network()));
        Map<String, String> transactions = new LinkedHashMap<>();
        try {
            for (StepRunner.Step step : Deployment.steps(l1, l1.backend(), builder, deployer, network, derived)) {
                transactions.put(step.name(), runner.run(step));
            }
        } catch (StepRunner.StepRefused | IllegalStateException | IllegalArgumentException refused) {
            throw CliException.failure("The gateway is not deployed: " + refused.getMessage());
        }
        Map<String, String> references = Deployment.referenceOutpoints(l1, network, derived);
        Anchoring.Lead lead = Anchoring.lead(node, genesis.name(), chain.id());
        String bootstrap = lead == null ? null : lead.submittedBootstrap();
        DeploymentRecord record = new DeploymentRecord(genesis.name(), chain.id(), genesis.network(),
                java.util.HexFormat.of().formatHex(derived.plan().seedTxId()),
                java.util.Optional.ofNullable(bootstrap).filter(value -> !value.isBlank()), transactions, references);
        Path output = args.path("output", Path.of(".")).resolve(genesis.name() + "." + chain.id() + ".gateway.json");
        NodeDir.write(output, record.toJson());
        terminal.ok("Deployed; wrote the deploy record " + output);
        if (record.anchorBootstrap().isEmpty()) {
            terminal.warn("The record names no anchor bootstrap: run  yano.sh appchain anchor " + genesis.name()
                    + " --chain " + chain.id() + "  first, then deploy again to record it");
        }
        terminal.next("send " + output.getFileName() + " to every operator; each runs  yano.sh appchain gateway"
                + " verify " + output.getFileName());
        return 0;
    }

    // ------------------------------------------------------------------ verify

    private int verify(NodeDir node, Args args) throws IOException {
        args.maxPositionals(1, USAGE);
        if (args.positional(0) == null) throw CliException.usage(USAGE);
        DeploymentRecord record;
        try {
            record = DeploymentRecord.parse(NodeDir.read(Path.of(args.positional(0))));
        } catch (IllegalArgumentException invalid) {
            throw CliException.failure(args.positional(0) + ": " + invalid.getMessage());
        }
        SealedApp app = node.app(record.application());
        SealedApp.Genesis genesis = app.genesis();
        SealedApp.ChainGenesis chain = plannedChain(genesis, record.chain());
        if (!genesis.network().equals(record.network())) {
            throw CliException.failure("The record is for " + record.network() + ", the application runs on "
                    + genesis.network());
        }
        long magic = magic(genesis.network());
        GatewayDerivation.Derived derived = derived(genesis, chain, magic);
        Network network = network(genesis.network(), magic);
        if (!java.util.HexFormat.of().formatHex(derived.plan().seedTxId()).equals(record.seedTx())) {
            throw CliException.failure("The record's seed transaction " + record.seedTx() + " is not the sealed one");
        }
        // D5: verify reads L1 through the operator's own node.
        String url = args.value("l1") != null ? args.value("l1")
                : NodeClient.local(node).base() + "/api/v1/";
        GatewayL1 l1 = new BlockfrostL1(url);
        List<Verification.Finding> findings;
        try {
            findings = new Verification(l1, derived, network).verify(record);
        } catch (IllegalStateException unreachable) {
            throw CliException.failure("Cannot verify through " + url + ": " + unreachable.getMessage()
                    + "; start this node first");
        }
        findings.forEach(finding -> terminal.say("  " + (finding.ok() ? "ok    " : "FAILED") + "  " + finding.text()));
        if (!Verification.passed(findings)) {
            throw CliException.failure("The deployment does not match the sealed gateway. Do not use its vaults; the"
                    + " readiness gate keeps them closed. If a seed was spent by another transaction, the gateway"
                    + " needs a new ceremony (nothing was deleted)");
        }
        terminal.ok("The bootstrap transactions match the sealed gateway");
        waitReady(node, chain, derived, timeout(args));
        Map<String, String> refs = new java.util.TreeMap<>();
        record.references().forEach((key, value) -> {
            if (key.endsWith("script-ref")) refs.put(key, value);
        });
        GatewayNode.store(node, genesis.name(), chain.id(), refs);
        NodeConfig.write(node, node.joined());
        terminal.ok("Wrote the reference-script outpoints into this node's configuration");
        terminal.next("restart this node for its settlement executor to use them:  yano.sh appchain stop  then"
                + "  yano.sh appchain start");
        return 0;
    }

    /** D6: waits until this node's ledger lists every vault's address in payments/info (the readiness gate). */
    private void waitReady(NodeDir node, SealedApp.ChainGenesis chain, GatewayDerivation.Derived derived,
                           long timeoutMillis) {
        NodeClient client = NodeClient.local(node);
        String path = "/api/v1/plugins/org.yanoproject.x.asset-payments/chains/" + chain.id() + "/payments/info";
        long deadline = System.currentTimeMillis() + timeoutMillis;
        terminal.say("Waiting for the ledger's readiness gate (the anchor advance after the bootstrap, the shard"
                + " bootstrap and the exit-mode thread placement) …");
        while (true) {
            JsonNode info = client.get(path).orElse(null);
            if (info != null) {
                String text = info.toString();
                boolean all = derived.vaults().stream().allMatch(vault -> text.contains(vault.address()));
                if (all) {
                    terminal.ok("Every vault is ready on this node's ledger");
                    return;
                }
            }
            if (System.currentTimeMillis() > deadline) {
                throw CliException.notReady("The gateway is not ready on this node yet (payments/info lists no vault"
                        + " address); run gateway verify again later");
            }
            Devnet.sleep(5000);
        }
    }

    // ------------------------------------------------------------------ shared

    private GatewayDerivation.Derived derived(SealedApp.Genesis genesis, SealedApp.ChainGenesis chain, long magic) {
        try {
            var expansion = org.yanoproject.x.devtools.AppChainGenesisDerivations.requireSealed(distribution.plugins(),
                    chain.id(), genesis.network(), OptionalLong.of(magic), chain.settings());
            return SealedPlan.derive(chain.id(), magic, expansion.effectiveGenesisId(), chain.settings());
        } catch (IOException | IllegalArgumentException | IllegalStateException refused) {
            throw CliException.failure("Chain " + chain.id() + "'s gateway cannot be derived: " + refused.getMessage());
        }
    }

    private static Draft.Chain plannedChain(Draft draft, String id) {
        List<Draft.Chain> planned = draft.chains().stream().filter(chain -> chain.gateway() != null)
                .filter(chain -> id == null || chain.id().equals(id)).toList();
        if (planned.size() != 1) {
            throw CliException.failure(planned.isEmpty() ? "No chain " + (id == null ? "" : id + " ")
                    + "of the draft has a gateway: block" : "Name the chain with --chain");
        }
        return planned.getFirst();
    }

    private static SealedApp.ChainGenesis plannedChain(SealedApp.Genesis genesis, String id) {
        List<SealedApp.ChainGenesis> planned = genesis.chains().stream().filter(GatewayNode::planned)
                .filter(chain -> id == null || chain.id().equals(id)).toList();
        if (planned.size() != 1) {
            throw CliException.failure(planned.isEmpty() ? "No chain " + (id == null ? "" : id + " ")
                    + "of " + genesis.name() + " has a gateway" : "Name the chain with --chain");
        }
        return planned.getFirst();
    }

    private static long magic(String network) {
        return DevKit.networkMagic(network).orElseThrow(() -> CliException.failure("A gateway runs on devkit,"
                + " preview, preprod or mainnet, not " + network));
    }

    private static Network network(String network, long magic) {
        return Wallets.network("mainnet".equals(network) ? 1 : 0, magic);
    }

    private static BlockfrostL1 l1(String network, String override) {
        if (override != null) return new BlockfrostL1(override);
        if (DevKit.is(network)) return new BlockfrostL1(DevKit.info().storeUrl());
        throw CliException.failure("Name a Blockfrost-compatible L1 API for " + network + " with --l1 <url> (the lead's"
                + " own Yano node, or a provider)");
    }

    /**
     * A step's validity window. A script's evaluation needs its upper bound inside the L1's time horizon (the era's
     * safe zone past the tip): 3k/f slots on the public networks, 300 on DevKit's genesis.
     */
    private static long ttlSlots(String network) {
        return DevKit.is(network) ? 150 : 7200;
    }

    private static long timeout(Args args) {
        return 1000L * (args.integer("timeout") == null ? 900 : args.integer("timeout"));
    }

    /** Creates a wallet key in {@code secrets/} when absent; the seed is never printed. */
    private Wallets.Wallet wallet(NodeDir node, String file, Network network, String what) {
        Path key = node.path("secrets", file);
        if (!Files.isRegularFile(key)) {
            NodeDir.writeSecret(key, Ed25519.newSeed() + "\n");
            terminal.ok("Created the " + what + " wallet key in " + key);
        }
        return Wallets.wallet(NodeDir.read(key).strip(), network);
    }

    /**
     * Makes sure the deployer holds {@code needed} lovelace outside the seeds: DevKit's faucet pays it; on a public
     * network the operator confirms the cost (I76: on mainnet by typing the network's name, which {@code --yes}
     * never implies) and sends the ADA.
     */
    private void fund(String network, GatewayL1 l1, Wallets.Wallet deployer, BigInteger needed, Set<String> seeds,
                      Args args) {
        BigInteger have = l1.unspent(deployer.address()).stream().filter(output -> !seeds.contains(output.outpoint()))
                .map(GatewayL1.Output::lovelace).reduce(BigInteger.ZERO, BigInteger::add);
        BigInteger headroom = BigInteger.valueOf(FEE_HEADROOM_ADA * 1_000_000);
        if (DevKit.is(network)) {
            if (have.compareTo(needed.add(headroom)) < 0) {
                long ada = needed.add(headroom).subtract(have).divide(BigInteger.valueOf(1_000_000)).longValue() + 1;
                DevKit.fund(deployer.address(), ada);
                terminal.ok("Funded the deployer with " + ada + " test ADA from DevKit's faucet");
                awaitBalance(l1, deployer, needed, seeds);
            }
            return;
        }
        if ("mainnet".equals(network)) {
            String typed = terminal.ask("This pays about " + ada(needed) + " ADA plus fees on Cardano mainnet. Type"
                    + " mainnet to continue", "", null);
            if (!"mainnet".equals(typed == null ? "" : typed.strip())) {
                throw CliException.failure("Not confirmed; nothing was paid");
            }
        } else if (!args.flag("yes") && !terminal.confirm("This pays about " + ada(needed) + " ADA plus fees on "
                + network + ". Continue?", false)) {
            throw CliException.failure("Not confirmed; nothing was paid");
        }
        if (have.compareTo(needed) < 0) {
            terminal.say("Send at least " + ada(needed.add(headroom).subtract(have)) + " ADA to " + deployer.address()
                    + "; this command continues once it arrives.");
            awaitBalance(l1, deployer, needed, seeds);
        }
    }

    private void awaitBalance(GatewayL1 l1, Wallets.Wallet deployer, BigInteger needed, Set<String> seeds) {
        long deadline = System.currentTimeMillis() + 900_000;
        while (true) {
            BigInteger have = l1.unspent(deployer.address()).stream()
                    .filter(output -> !seeds.contains(output.outpoint()))
                    .map(GatewayL1.Output::lovelace).reduce(BigInteger.ZERO, BigInteger::add);
            if (have.compareTo(needed) >= 0) return;
            if (System.currentTimeMillis() > deadline) {
                throw CliException.notReady("The deployer wallet " + deployer.address() + " holds " + ada(have)
                        + " ADA, not the " + ada(needed) + " ADA needed; run the command again once it arrives");
            }
            Devnet.sleep(3000);
        }
    }

    private static BigInteger deployEstimate(int vaults) {
        // A vault's reference script is about 69 ADA and its shard's about 22 ADA (ADR-072 §5 D5), plus a 2-ADA floor.
        return BigInteger.valueOf(95_000_000L * vaults);
    }

    private static String ada(BigInteger lovelace) {
        return new java.math.BigDecimal(lovelace).movePointLeft(6).setScale(1, RoundingMode.UP).toPlainString();
    }
}
