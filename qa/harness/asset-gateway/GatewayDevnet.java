import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.backend.blockfrost.service.BFBackendService;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.client.crypto.SecretKey;
import com.bloxbean.cardano.client.function.helper.SignerProviders;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.quicktx.AbstractTx;
import com.bloxbean.cardano.client.quicktx.QuickTxBuilder;
import com.bloxbean.cardano.client.quicktx.ScriptTx;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.script.ScriptPubkey;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.julclang.clientlib.JulcScriptAdapter;
import org.julclang.core.PlutusData;
import org.julclang.core.Program;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsBodies;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsMessageV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.support.settlement.ForcedRequests;
import org.yanoproject.x.assets.cardano.support.settlement.GatewayPlutus;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultBackend;
import org.yanoproject.x.assets.cardano.support.settlement.DedicatedUserExits;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultPlutus;
import org.yanoproject.x.assets.cardano.support.settlement.OpenVaultTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.ShardMirror;
import org.yanoproject.x.assets.cardano.support.settlement.StateProof;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.cardano.support.settlement.VaultPins;
import org.yanoproject.x.assets.cardano.support.settlement.ShardBackend;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.AssetId;
import org.yanoproject.x.assets.contracts.ClaimLeafV1;
import org.yanoproject.x.assets.contracts.DepositDatumV1;
import org.yanoproject.x.assets.contracts.DepositRecordV1;
import org.yanoproject.x.assets.contracts.ExitLeafV1;
import org.yanoproject.x.assets.contracts.GatewayIds;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.walletauth.CardanoCredential;
import org.yanoproject.x.walletauth.IntentEnvelopeV1;
import org.yanoproject.x.walletauth.WalletAuthorizer;
import org.yanoproject.x.walletauth.internal.WalletEd25519;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ADR-059 M4 devnet drill tool (QA only, not shipped): derives the gateway's scripts and node settings from the
 * deployment's one-shot seeds, builds and submits the L1 transactions an operator or a user makes (funding,
 * reference scripts, shard and exit-mode bootstraps, floor top-ups, deposits), signs CIP-30-style wallet intents for
 * the asset-payments ledger, and reads the ledger's committed records over the node REST API.
 *
 * <p>Every key here is a public, fixed devnet key. State lives in {@code $GW_DIR/deploy.properties}. Environment:
 * {@code GW_DIR}, {@code GW_L1} (a node's {@code /api/v1/} base used for L1 queries and submission) and
 * {@code GW_APP} (a node's {@code /api/v1/app-chain/} base). Run {@code GatewayDevnet help} for the commands.
 */
public final class GatewayDevnet {
    static final HexFormat HEX = HexFormat.of();
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    static final String API_KEY = System.getenv().getOrDefault("GW_APIKEY", "regression-admin-key");
    static final long NETWORK_MAGIC = 42;
    static final int NETWORK_ID = 0;
    static final String APPLICATION = "asset-payments";
    static final String PROFILE_ID = "anchored-claim-vault-v1";
    static final String COMMITMENT_PROFILE = "mpf-blake2b256-v1";
    static final String FPRINT = "91ee14091200f1e24659112d640e877e9177779dcc81dd06117f013e9190082b";
    static final String GENID = "c2b9c92a865dfa7c218a1a6e49f1dd88163372e40466009876458c01609d0d70";
    static final long HOUR = 3_600_000L;
    static final long DAY = 24 * HOUR;
    static final long FLOOR = 2_000_000L;
    static final long EXIT_DELAY_FLOOR = 6 * HOUR;
    static final long EXIT_DELAY_CEILING = 30 * DAY;
    static final long MAX_PAUSE = 7 * DAY;
    static final long HEARTBEAT = 72 * HOUR;
    static final long FORCED_DEADLINE = 72 * HOUR;
    static final long MINT_WINDOW = 10 * 60_000L;
    static final long ANCHOR_MAX_WINDOW = 600_000L;
    /** The standalone ledger's key prefixes ({@link ProofKeyLayout#standalone()}, ADR-066 D8). */
    static final String CLAIM_PREFIX = text(ProofKeyLayout.standalone().claimKeyPrefix());
    static final String DEPOSIT_PREFIX = text(ProofKeyLayout.standalone().depositKeyPrefix());
    static final String EXIT_PREFIX = text(ProofKeyLayout.standalone().exitKeyPrefix());
    static final String FORCED_PREFIX = text(ProofKeyLayout.standalone().forcedKeyPrefix());
    static final String STATUS_KEY = text(ProofKeyLayout.standalone().domainStatusKey());

    private static String text(byte[] ascii) {
        return new String(ascii, StandardCharsets.US_ASCII);
    }
    /** A 32-byte asset name: the longest a Cardano asset name can be (production-length vault parameter). */
    static final String TOKEN_NAME = "M4-DRILL-TOKEN-USDM-32-BYTE-NAME";

    /** Fixed public devnet wallets: name -> seed byte (32 x that byte). */
    static final Map<String, Integer> WALLETS = new LinkedHashMap<>();

    static {
        WALLETS.put("hub", 0x31);
        WALLETS.put("exitseed", 0x32);
        WALLETS.put("shardseed0", 0x33);
        WALLETS.put("shardseed1", 0x34);
        WALLETS.put("issuer", 0x35);
        WALLETS.put("refs", 0x36);
        WALLETS.put("ownerfee", 0x37);
        WALLETS.put("relayfee", 0x38);
        WALLETS.put("thirdparty", 0x39);
        WALLETS.put("floor", 0x3a);
        WALLETS.put("refstore", 0x3b);
        WALLETS.put("shardseed2", 0x3c);
        WALLETS.put("ovissuer", 0x3d);
        WALLETS.put("anchor", 0x03);
        WALLETS.put("memberA", 0x01);
        WALLETS.put("memberB", 0x02);
        WALLETS.put("memberC", 0x05);
        for (int i = 1; i <= 12; i++) WALLETS.put("user" + i, 0x40 + i);
    }

    static Path dir;
    static Properties state = new Properties();

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("help")) {
            System.out.println("""
                    commands: wallets | seed <wallet> | fund-plan | distribute <hubTx#idx>
                              derive <chainId> <genesisTimeMs> <julc|aiken> | args <node:a|b|c>
                              mint-token <qty> | send-token <qty> <user>... | publish-refs
                              boot-shards <vault> | boot-exit | floor-topup <vault> <lovelace>
                              deposit <user> <vault> <qty> [lovelace] | register <user>
                              withdraw <user> <vault> <amount> <vaultLovelace> [recipientWallet] [base]
                              transfer <fromUser> <toUser> <vault> <amount>
                              receipt <intentId> | claims | claim <claimId> | balance <user> <vault>
                              deposit-record <vault> <tx> <idx> | wait-tx <tx> [timeoutS] | utxos <address>
                              address <wallet|vault:N|shard:N|exit> | vault-sizes [publish]
                              third-party-exit <vault> [submit]   (a proof Exit built from public data only)
                    open vault (ADR-065; GW_OPEN_VAULT=1 at distribute and derive, GW_KEYSET for a second deployment):
                              publish-open-refs | boot-open-shards | register-delegate
                              mint-new <name> <qty> | send-new <name|unit> <qty> <user>... | unit <name> | lane-id <name>
                              deposit-open <user> <lovelace> [<name|unit> <qty>]... | lane-topup <name|unit> <lovelace>
                              gov-register <name|unit> <ticker> <decimals> <appBase>...
                              claim-deposit <user> <depositId> | release-deposit <user> <depositId>
                              open-deposit <depositId> | lane-balance <user> <name|unit> | account-id <user>
                              withdraw-lane <user> <name|unit> <amount> <vaultLovelace> [recipientWallet]
                              transfer-lane <fromUser> <toUser> <name|unit> <amount>
                              refund-released <tx#index> [submit]
                    the user's trustless way out (any node's proofs: GW_PROOFS=<node>/api/v1/app-chain/, or a saved
                    snapshot: GW_PROOFS=file:<path>; shard sets are rebuilt from L1 history):
                              exit-mode | enter-exit-mode stale|paused|censored <tx#index> <feeWallet> [submit]
                              exit-claim <claimId> <feeWallet> [submit]
                              balance-exit <name|unit|vaultIndex> <user> [holderAccountIdHex] [submit]
                              accept-proved <name|unit|vaultIndex> <feeWallet> [submit]   (CREDITED deposits into
                                            custody)
                              consolidate <name|unit|vaultIndex> <feeWallet> [maxInputs] [submit]   (EXIT: merge)
                              (a vaultIndex, 0 or 1, names a dedicated vault; a claim or deposit finds its own)
                              refund-uncredited <tx#index> [submit] | refund-absent <tx#index> [submit]
                              frozen-snapshot <file> <user>[=<accountIdHex>][,...]
                                  <name|unit|vault:0|vault:1|request:tx#ix>...
                              shard-set <shard> [maxSteps]   (the open shard's paid ids, rebuilt from L1 alone;
                              GW_SHARD_MAX_STEPS bounds the walk of every exit command, default 100000)
                    forced requests (ADR-059 D8g R1-R4, ADR-065 D18; signed and funded by the requester):
                              forced-withdraw <holder>[=<accountIdHex>] <0|1|name|unit> <amount|ALL>
                                              [requesterWallet] [payoutWallet] [submit]
                              forced-release <deposit tx#index> [requesterWallet] [submit]
                              forced-status <requestId> | forced-burn <requestId> [feeWallet] [submit]
                    the exit app (examples/exit-app):
                              exit-manifest <file>   (the deployment's yano-x-exit-manifest/v1; no secrets;
                                              GW_CIP113_MANIFEST names CIP-113 vault entries to include)""");
            return;
        }
        dir = Path.of(Objects.requireNonNull(System.getenv("GW_DIR"), "GW_DIR"));
        Files.createDirectories(dir);
        Path file = dir.resolve("deploy.properties");
        if (Files.exists(file)) {
            try (Reader reader = Files.newBufferedReader(file)) {
                state.load(reader);
            }
        }
        String[] rest = Arrays.copyOfRange(args, 1, args.length);
        Properties before = (Properties) state.clone();
        try {
            run(args[0], rest);
        } finally {
            // Only a command that changed the deployment rewrites it, so concurrent readers never see a partial file.
            if (!state.equals(before)) {
                Path temporary = dir.resolve("deploy.properties.tmp");
                try (Writer writer = Files.newBufferedWriter(temporary)) {
                    state.store(writer, "ADR-059 M4 devnet deployment");
                }
                Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
        }
    }

    static void run(String command, String[] rest) throws Exception {
        switch (command) {
            case "wallets" -> wallets();
            case "seed" -> System.out.println(HEX.formatHex(seed(rest[0])));
            case "pub" -> System.out.println(HEX.formatHex(pub(rest[0])));
            case "address" -> System.out.println(address(rest[0]));
            case "distribute" -> distribute(rest[0]);
            case "derive" -> derive(rest[0], Long.parseLong(rest[1]), rest[2]);
            case "args" -> nodeArgs(rest[0]);
            case "mint-token" -> mintToken(Long.parseLong(rest[0]));
            case "send-token" -> sendToken(Long.parseLong(rest[0]), Arrays.copyOfRange(rest, 1, rest.length));
            case "publish-refs" -> publishRefs();
            case "boot-shards" -> bootShards(Integer.parseInt(rest[0]));
            case "boot-exit" -> bootExit();
            case "floor-topup" -> floorTopUp(Integer.parseInt(rest[0]), Long.parseLong(rest[1]));
            case "deposit" -> deposit(rest[0], Integer.parseInt(rest[1]), new BigInteger(rest[2]),
                    rest.length > 3 ? Long.parseLong(rest[3]) : 2_000_000L);
            case "register" -> System.out.println(submitIntent(rest[0], "REGISTER_ACCOUNT",
                    PaymentsBodies.REGISTER_ACCOUNT).toString());
            case "withdraw" -> withdraw(rest);
            case "withdraw-many" -> withdrawMany(rest);
            case "measure" -> measure(Long.parseLong(rest[0]), Integer.parseInt(rest[1]),
                    rest.length > 2 ? Integer.parseInt(rest[2]) : 1800);
            case "transfer" -> System.out.println(submitIntent(rest[0], AssetPaymentsContract.TRANSFER,
                    new PaymentsBodies.Transfer(asset(Integer.parseInt(rest[2])), accountId(rest[1]),
                            new BigInteger(rest[3])).encode()).toString());
            case "receipt" -> System.out.println(receipt(Hash32.ofHex(rest[0])));
            case "claims" -> System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(claims()));
            case "claim" -> System.out.println(claim(Hash32.ofHex(rest[0])));
            case "balance" -> System.out.println(balance(rest[0], Integer.parseInt(rest[1])));
            case "deposit-record" -> System.out.println(depositRecord(Integer.parseInt(rest[0]), rest[1],
                    Integer.parseInt(rest[2])));
            case "wait-tx" -> System.out.println(waitTx(rest[0], rest.length > 1 ? Integer.parseInt(rest[1]) : 60));
            case "utxos" -> System.out.println(get(l1() + "addresses/" + address(rest[0]) + "/utxos?count=100"));
            case "third-party-exit" -> thirdPartyExit(Integer.parseInt(rest[0]), rest.length > 1 && rest[1].equals("submit"));
            case "vault-sizes" -> vaultSizes(rest.length > 0 && rest[0].equals("publish"));
            case "publish-open-refs" -> publishOpenRefs();
            case "boot-open-shards" -> bootOpenShards();
            case "register-delegate" -> registerDelegate();
            case "mint-new" -> mintNew(rest[0], Long.parseLong(rest[1]));
            case "send-new" -> sendNew(rest[0], Long.parseLong(rest[1]), Arrays.copyOfRange(rest, 2, rest.length));
            case "deposit-open" -> depositOpen(rest);
            case "lane-topup" -> laneTopUp(rest[0], Long.parseLong(rest[1]));
            case "lane-id" -> System.out.println(laneId(unit(tokenUnit(rest[0]))).hex());
            case "unit" -> System.out.println(tokenUnit(rest[0]));
            case "gov-register" -> govRegister(rest);
            case "claim-deposit" -> openIntent(rest[0], AssetPaymentsContract.CLAIM_DEPOSIT, rest[1]);
            case "release-deposit" -> openIntent(rest[0], AssetPaymentsContract.RELEASE_DEPOSIT, rest[1]);
            case "open-deposit" -> System.out.println(depositRecordById(null, rest[0]));
            case "lane-balance" -> System.out.println(laneBalance(rest[0], rest[1]));
            case "withdraw-lane" -> System.out.println(submitIntent(rest[0], AssetPaymentsContract.REQUEST_WITHDRAWAL,
                    new PaymentsBodies.RequestWithdrawal(laneId(unit(tokenUnit(rest[1]))), rawAddress(
                            rest.length > 4 ? rest[4] : rest[0]), new BigInteger(rest[2]), new BigInteger(rest[3]))
                            .encode()));
            case "transfer-lane" -> System.out.println(submitIntent(rest[0], AssetPaymentsContract.TRANSFER,
                    new PaymentsBodies.Transfer(unit(tokenUnit(rest[2])), accountId(rest[1]), new BigInteger(rest[3]))
                            .encode()));
            case "account-id" -> System.out.println(HEX.formatHex(accountId(rest[0])));
            case "refund-released" -> refusing(() -> refundReleased(rest[0],
                    rest.length > 1 && rest[1].equals("submit")));
            case "exit-claim" -> exitClaim(Hash32.ofHex(rest[0]), rest[1], rest.length > 2 && rest[2].equals("submit"));
            case "balance-exit" -> balanceExit(rest[0], rest[1], Arrays.stream(rest).skip(2)
                    .filter(arg -> !arg.equals("submit")).findFirst().map(GatewayDevnet::holderAccount),
                    Arrays.asList(rest).subList(2, rest.length).contains("submit"));
            case "accept-proved" -> acceptProved(rest[0], rest[1], rest.length > 2 && rest[2].equals("submit"));
            case "consolidate" -> consolidate(rest[0], rest[1], Arrays.stream(rest).skip(2)
                    .filter(arg -> !arg.equals("submit")).findFirst().map(Integer::parseInt).orElse(8),
                    Arrays.asList(rest).subList(2, rest.length).contains("submit"));
            case "refund-uncredited" -> refundExitMode(rest[0], false, rest.length > 1 && rest[1].equals("submit"));
            case "refund-absent" -> refundExitMode(rest[0], true, rest.length > 1 && rest[1].equals("submit"));
            case "exit-mode" -> exitModeStatus();
            case "enter-exit-mode" -> enterExitMode(rest);
            case "frozen-snapshot" -> refusing(() -> frozenSnapshot(Path.of(rest[0]), rest[1].split(","),
                    Arrays.copyOfRange(rest, 2, rest.length)));
            case "shard-set" -> refusing(() -> shardSet(Integer.parseInt(rest[0]),
                    rest.length > 1 ? Integer.parseInt(rest[1]) : maxShardSteps()));
            case "forced-withdraw" -> refusing(() -> forcedWithdraw(rest));
            case "forced-release" -> refusing(() -> forcedRelease(rest));
            case "forced-status" -> System.out.println(get(plugin() + "payments/forced/"
                    + Hash32.ofHex(rest[0]).hex()));
            case "forced-burn" -> refusing(() -> forcedBurn(rest));
            case "exit-manifest" -> exitManifest(Path.of(rest[0]));
            default -> throw new IllegalArgumentException("unknown command " + command);
        }
    }

    // ------------------------------------------------------------------ wallets

    /**
     * {@code GW_KEYSET} (default 0): XORed into every wallet's seed byte, so a second deployment on the same L1 (a
     * shared Yaci DevKit) has its own wallets, anchor key and member keys and never spends another deployment's UTxOs.
     */
    static final int KEYSET = Integer.decode(System.getenv().getOrDefault("GW_KEYSET", "0")) & 0xff;

    static byte[] seed(String name) {
        Integer fill = WALLETS.get(name);
        if (fill == null) throw new IllegalArgumentException("unknown wallet " + name);
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) (fill ^ KEYSET));
        return seed;
    }

    static byte[] pub(String name) {
        return KeyGenUtil.getPublicKeyFromPrivateKey(seed(name));
    }

    static byte[] keyHash(String name) {
        return Blake2bUtil.blake2bHash224(pub(name));
    }

    static String walletAddress(String name) {
        return AddressProvider.getEntAddress(Credential.fromKey(keyHash(name)), Networks.testnet()).getAddress();
    }

    static byte[] rawAddress(String name) {
        return new Address(walletAddress(name)).getBytes();
    }

    /** A base address of {@code name}'s payment key with the {@code floor} wallet's key as stake part (57 bytes). */
    static String baseAddress(String name) {
        return AddressProvider.getBaseAddress(Credential.fromKey(keyHash(name)), Credential.fromKey(keyHash("floor")),
                Networks.testnet()).getAddress();
    }

    static String address(String name) {
        if (name.startsWith("addr")) return name;
        if (name.startsWith("vault:")) return need("vault." + name.substring(6) + ".address");
        if (name.startsWith("shard:")) return need("vault." + name.substring(6) + ".shard-address");
        if (name.equals("exit")) return need("exit.address");
        return walletAddress(name);
    }

    static SecretKey secret(String name) throws Exception {
        return SecretKey.create(seed(name));
    }

    static byte[] accountId(String user) {
        return WalletAuthorizer.accountId(CardanoCredential.fromAddress(rawAddress(user)));
    }

    static void wallets() {
        for (String name : WALLETS.keySet()) {
            System.out.println(name + " " + walletAddress(name) + " keyhash=" + HEX.formatHex(keyHash(name)));
        }
    }

    // ------------------------------------------------------------------ L1 transactions

    static String l1() {
        String base = System.getenv().getOrDefault("GW_L1", "http://localhost:7371/api/v1/");
        return base.endsWith("/") ? base : base + "/";
    }

    /**
     * The node that serves state proofs ({@code GW_PROOFS}, an {@code /api/v1/app-chain/} base; default
     * {@code GW_APP}), or {@code GW_PROOFS=file:<path>}, a {@code frozen-snapshot} file ({@link #proofEnvelope}).
     * Any node will do for the user's exits: the scripts check every proof against the anchored or frozen root.
     */
    static String proofNode() {
        String base = System.getenv().getOrDefault("GW_PROOFS", app());
        return base.endsWith("/") ? base : base + "/";
    }

    static String app() {
        String base = System.getenv().getOrDefault("GW_APP", "http://localhost:7371/api/v1/app-chain/");
        return base.endsWith("/") ? base : base + "/";
    }

    static QuickTxBuilder builder() {
        return new QuickTxBuilder(new BFBackendService(l1(), "yano-devnet"));
    }

    /** Builds, signs and submits; returns the tx hash and records the serialized size under {@code key}. */
    static String submit(String key, QuickTxBuilder.TxContext context) throws Exception {
        Transaction tx = context.buildAndSign();
        byte[] cbor = tx.serialize();
        String hash = TransactionUtil.getTxHash(cbor);
        String response = null;
        for (int attempt = 0; response == null; attempt++) {
            try {
                response = post(l1() + "tx/submit", cbor, "application/cbor");
            } catch (IllegalStateException busy) {
                // A devnet mempool briefly answers 503 CATCHING_UP after a block; retry, anything else is fatal.
                if (attempt >= 20 || !busy.getMessage().contains("CATCHING_UP")) throw busy;
                Thread.sleep(1000);
            }
        }
        if (!response.replace("\"", "").trim().equalsIgnoreCase(hash)) {
            throw new IllegalStateException("submission of " + key + " failed: " + response);
        }
        state.setProperty("tx." + key, hash);
        state.setProperty("txsize." + key, Integer.toString(cbor.length));
        System.out.println(key + " tx=" + hash + " bytes=" + cbor.length);
        List<TransactionOutput> outputs = tx.getBody().getOutputs();
        for (int i = 0; i < outputs.size(); i++) {
            state.setProperty("txout." + key + "." + i, outputs.get(i).getAddress());
        }
        if (!waitTx(hash, 90)) throw new IllegalStateException(key + " not confirmed: " + hash);
        return hash;
    }

    static boolean waitTx(String hash, int seconds) throws Exception {
        for (int i = 0; i < seconds; i++) {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(l1() + "txs/" + hash))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) return true;
            Thread.sleep(1000);
        }
        return false;
    }

    static Utxo utxo(String txHash, int index) throws Exception {
        JsonNode node = JSON.readTree(get(l1() + "utxos/" + txHash + "/" + index));
        Utxo utxo = new Utxo();
        utxo.setTxHash(txHash);
        utxo.setOutputIndex(index);
        utxo.setAddress(node.path("address").asText());
        List<Amount> amounts = new ArrayList<>();
        for (JsonNode amount : node.path("amount")) {
            amounts.add(new Amount(amount.path("unit").asText(), new BigInteger(amount.path("quantity").asText())));
        }
        utxo.setAmount(amounts);
        return utxo;
    }

    /** One real L1 transaction from the faucet-funded hub UTxO to every drill wallet, so every node sees them. */
    static void distribute(String hubOutpoint) throws Exception {
        String[] parts = hubOutpoint.split("#");
        Utxo hub = utxo(parts[0], Integer.parseInt(parts[1]));
        List<String[]> plan = new ArrayList<>();
        // The anchor's seed must be the anchor wallet's largest pure-ADA UTxO; on an L1 that an earlier deployment
        // left change on (a reused Yaci DevKit), GW_ANCHOR_ADA raises it above that change.
        plan.add(new String[] {"anchor", System.getenv().getOrDefault("GW_ANCHOR_ADA", "500")});
        plan.add(new String[] {"exitseed", "20"});
        plan.add(new String[] {"shardseed0", "60"});
        plan.add(new String[] {"shardseed1", "60"});
        plan.add(new String[] {"issuer", "100"});
        plan.add(new String[] {"refs", "250"});
        plan.add(new String[] {"refs", "250"});
        plan.add(new String[] {"floor", "50"});
        for (int i = 0; i < 12; i++) plan.add(new String[] {"ownerfee", "50"});
        for (int i = 0; i < 6; i++) plan.add(new String[] {"relayfee", "50"});
        for (int i = 0; i < 4; i++) plan.add(new String[] {"thirdparty", "50"});
        for (int u = 1; u <= 12; u++) {
            plan.add(new String[] {"user" + u, "300"});
            plan.add(new String[] {"user" + u, "100"});
        }
        if (openVaultRequested()) {
            // ADR-065: the open vault's own one-shot shard seed and the issuer of the tokens minted after genesis.
            plan.add(new String[] {"shardseed2", "60"});
            plan.add(new String[] {"ovissuer", "100"});
        }
        Tx tx = new Tx().collectFrom(List.of(hub)).from(walletAddress("hub"));
        for (String[] entry : plan) tx.payToAddress(walletAddress(entry[0]), Amount.ada(Long.parseLong(entry[1])));
        String hash = submit("distribute", builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("hub"))));
        // The one-shot seeds: the first output of each seed wallet.
        List<String> seeds = new ArrayList<>(List.of("exitseed", "shardseed0", "shardseed1", "anchor"));
        if (openVaultRequested()) seeds.add("shardseed2");
        for (String name : seeds) {
            for (int i = 0; ; i++) {
                String out = state.getProperty("txout.distribute." + i);
                if (out == null) throw new IllegalStateException("no output for " + name);
                if (out.equals(walletAddress(name))) {
                    state.setProperty("seed." + name, hash + "#" + i);
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------------ derivation (ADR-059 D4 order)

    static String need(String key) {
        String value = state.getProperty(key);
        if (value == null) throw new IllegalStateException("deploy.properties has no " + key);
        return value;
    }

    static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    static Program template(String resource) throws IOException {
        try (InputStream in = Objects.requireNonNull(GatewayDevnet.class.getResourceAsStream(resource), resource)) {
            Matcher matcher = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"")
                    .matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            if (!matcher.find()) throw new IllegalStateException("no cborHex in " + resource);
            return JulcScriptAdapter.toProgram(matcher.group(1));
        }
    }

    static Program gateway(String name, PlutusData... params) throws IOException {
        return template("/META-INF/plutus/" + name + ".plutus.json").applyParams(params);
    }

    static PlutusData seedTx(String outpoint) {
        return PlutusData.bytes(HEX.parseHex(outpoint.split("#")[0]));
    }

    static PlutusData seedIndex(String outpoint) {
        return PlutusData.integer(Long.parseLong(outpoint.split("#")[1]));
    }

    static String hash(Program program) {
        return JulcScriptAdapter.scriptHash(program);
    }

    static String scriptAddress(String scriptHash) {
        return AddressProvider.getEntAddress(Credential.fromScript(HEX.parseHex(scriptHash)), Networks.testnet())
                .getAddress();
    }

    static int scriptBytes(Program program) {
        return HEX.parseHex(JulcScriptAdapter.fromProgram(program).getCborHex()).length;
    }

    /**
     * The app ledger's effective state genesis id, which the anchor datum carries: the configured
     * {@code state.genesis-id} with the framework's application profiles mixed in (AppLedgerRuntime), as
     * {@code GET /app-chain/state/identity} reports it. The vault, exit-mode and inbox scripts pin it, and the
     * GatewayDomain uses it as the domain's genesis id.
     */
    static String chainGenesis() {
        return state.getProperty("chain-genesis-id", GENID);
    }

    static Hash32 domain() {
        return GatewayIds.domainId(NETWORK_ID, NETWORK_MAGIC, need("chain-id"), Hash32.ofHex(chainGenesis()), APPLICATION,
                PROFILE_ID, 1);
    }

    static AssetId asset(int vault) {
        return vault == 0 ? AssetId.ADA : AssetId.of(HEX.parseHex(need("token.policy")), ascii(TOKEN_NAME));
    }

    static Hash32 vaultId(int vault) {
        return GatewayIds.vaultId(domain(), asset(vault), 0);
    }

    static void derive(String chainId, long genesisTimeMs, String backend) throws Exception {
        if (chainId.getBytes(StandardCharsets.UTF_8).length > 32) throw new IllegalArgumentException("chain id > 32");
        state.setProperty("chain-id", chainId);
        state.setProperty("chain-genesis-id", System.getenv().getOrDefault("GW_CHAIN_GENESIS", GENID));
        state.setProperty("genesis-time-ms", Long.toString(genesisTimeMs));
        state.setProperty("shard-backend", backend);
        state.setProperty("stability-depth", System.getenv().getOrDefault("GW_DEPTH", "4"));
        // The L1 slot length: 200 ms on a Yano devnet, 1000 ms on Yaci DevKit.
        state.setProperty("slot-length-ms", System.getenv().getOrDefault("GW_SLOT_MS", "200"));
        String window = System.getenv("GW_VALIDITY_SLOTS");
        if (window != null && !window.isBlank()) state.setProperty("validity-window-slots", window.trim());
        byte[] anchorName = chainId.getBytes(StandardCharsets.UTF_8);
        // Anchor v2 identity from the anchor wallet's only UTxO (ScriptAnchorService picks the largest pure-ADA one).
        String anchorSeed = need("seed.anchor");
        Program anchorPolicy = template("/META-INF/plutus/AnchorThreadPolicy.plutus.json")
                .applyParams(seedTx(anchorSeed), seedIndex(anchorSeed));
        String anchorPolicyId = hash(anchorPolicy);
        Program anchorValidator = template("/META-INF/plutus/AnchorValidatorV2.plutus.json")
                .applyParams(PlutusData.bytes(HEX.parseHex(anchorPolicyId)), PlutusData.integer(ANCHOR_MAX_WINDOW));
        String anchorHash = hash(anchorValidator);
        state.setProperty("anchor.policy-id", anchorPolicyId);
        state.setProperty("anchor.script-hash", anchorHash);
        state.setProperty("anchor.asset-name", HEX.formatHex(anchorName));
        PlutusData[] anchor = {PlutusData.bytes(HEX.parseHex(anchorPolicyId)), PlutusData.bytes(anchorName),
                PlutusData.bytes(HEX.parseHex(anchorHash)), PlutusData.bytes(HEX.parseHex(chainGenesis())),
                PlutusData.bytes(ascii(APPLICATION)), PlutusData.bytes(ascii(COMMITMENT_PROFILE)),
                PlutusData.bytes(HEX.parseHex(FPRINT))};
        // Native token: a single-key native script of the issuer.
        ScriptPubkey policy = new ScriptPubkey(HEX.formatHex(keyHash("issuer")));
        state.setProperty("token.policy", policy.getPolicyId());
        state.setProperty("token.name-hex", HEX.formatHex(ascii(TOKEN_NAME)));
        Hash32 domain = domain();
        state.setProperty("domain-id", domain.hex());
        // D4 step 3: exit-mode policy, inbox, exit-mode validator.
        String exitSeed = need("seed.exitseed");
        Program exitPolicy = gateway("ExitModeThreadPolicy", seedTx(exitSeed), seedIndex(exitSeed));
        String exitPolicyId = hash(exitPolicy);
        List<PlutusData> inboxParams = new ArrayList<>(List.of(PlutusData.bytes(domain.bytes())));
        inboxParams.addAll(List.of(anchor));
        inboxParams.addAll(List.of(PlutusData.bytes(HEX.parseHex(exitPolicyId)), PlutusData.bytes(ascii(FORCED_PREFIX)),
                PlutusData.integer(MINT_WINDOW)));
        Program inbox = gateway("ForcedInboxValidator", inboxParams.toArray(PlutusData[]::new));
        String inboxPolicy = hash(inbox);
        List<PlutusData> exitParams = new ArrayList<>(List.of(PlutusData.bytes(HEX.parseHex(exitPolicyId))));
        exitParams.addAll(List.of(anchor));
        exitParams.addAll(List.of(PlutusData.bytes(HEX.parseHex(inboxPolicy)), PlutusData.integer(HEARTBEAT),
                PlutusData.integer(FORCED_DEADLINE), PlutusData.integer(MAX_PAUSE), PlutusData.bytes(ascii(FORCED_PREFIX)),
                PlutusData.bytes(ascii(STATUS_KEY))));
        Program exitValidator = gateway("ExitModeThreadValidator", exitParams.toArray(PlutusData[]::new));
        String exitHash = hash(exitValidator);
        state.setProperty("exit.policy-id", exitPolicyId);
        state.setProperty("exit.script-hash", exitHash);
        state.setProperty("exit.address", scriptAddress(exitHash));
        state.setProperty("inbox.policy-id", inboxPolicy);
        // D4 steps 4-7 per vault.
        ShardBackend shardBackend = ShardBackend.parse(backend);
        for (int v = 0; v < 2; v++) {
            AssetId asset = asset(v);
            String shardSeed = need("seed.shardseed" + v);
            Program shardPolicy = gateway("AssetShardThreadPolicy", seedTx(shardSeed), seedIndex(shardSeed));
            String shardPolicyId = hash(shardPolicy);
            Program vault = gateway("AssetVaultValidator", vaultParams(domain, asset, anchor, shardPolicyId, exitPolicyId,
                    exitHash));
            String vaultHash = hash(vault);
            Program shard = gateway(backend.equals("aiken") ? "AssetShardValidatorAiken" : "AssetShardValidator",
                    PlutusData.bytes(HEX.parseHex(shardPolicyId)), PlutusData.bytes(HEX.parseHex(vaultHash)));
            String shardHash = hash(shard);
            String derived = HEX.formatHex(shardBackend.derive(HEX.parseHex(shardPolicyId), HEX.parseHex(vaultHash),
                    NETWORK_ID).scriptHash());
            if (!derived.equals(shardHash)) throw new IllegalStateException("ShardBackend.derive disagrees with julc");
            String p = "vault." + v + ".";
            state.setProperty(p + "asset", asset.isAda() ? "lovelace" : asset.toString());
            state.setProperty(p + "vault-id", GatewayIds.vaultId(domain, asset, 0).hex());
            state.setProperty(p + "script-hash", vaultHash);
            state.setProperty(p + "address", scriptAddress(vaultHash));
            state.setProperty(p + "script-bytes", Integer.toString(scriptBytes(vault)));
            state.setProperty(p + "shard-policy-id", shardPolicyId);
            state.setProperty(p + "shard-script-hash", shardHash);
            state.setProperty(p + "shard-address", scriptAddress(shardHash));
            state.setProperty(p + "shard-script-bytes", Integer.toString(scriptBytes(shard)));
            System.out.println("vault " + v + " " + state.getProperty(p + "asset") + " hash=" + vaultHash + " bytes="
                    + scriptBytes(vault) + " shard=" + shardHash + " (" + backend + ", " + scriptBytes(shard) + " bytes)");
        }
        System.out.println("anchor policy=" + anchorPolicyId + " script=" + anchorHash);
        System.out.println("exit-mode policy=" + exitPolicyId + " script=" + exitHash + " inbox=" + inboxPolicy);
        if (openVaultRequested()) deriveOpenVault(shardBackend);
    }

    // ------------------------------------------------------------------ the ADR-065 open vault

    /** {@code GW_OPEN_VAULT=1}: the deployment adds the ADR-065 open vault (persisted by {@code derive}). */
    static boolean openVaultRequested() {
        return "1".equals(System.getenv("GW_OPEN_VAULT")) || state.getProperty("open.script-hash") != null;
    }

    static boolean openVault() {
        return state.getProperty("open.script-hash") != null;
    }

    static VaultPins.Anchor anchorPins() {
        return new VaultPins.Anchor(HEX.parseHex(need("anchor.policy-id")), HEX.parseHex(need("anchor.asset-name")),
                HEX.parseHex(need("anchor.script-hash")), HEX.parseHex(chainGenesis()), ascii(APPLICATION),
                ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT));
    }

    /** The open vault's parameters (ADR-065 D3), exactly as the settlement executor derives them at startup. */
    static OpenVaultBackend.Parameters openParameters() {
        return new OpenVaultBackend.Parameters(domain(), NETWORK_ID, anchorPins(),
                HEX.parseHex(need("open.shard-policy-id")), HEX.parseHex(need("exit.policy-id")),
                HEX.parseHex(need("exit.script-hash")), ascii(CLAIM_PREFIX), ascii(DEPOSIT_PREFIX), ascii(EXIT_PREFIX),
                ascii(STATUS_KEY), 16, 8, BigInteger.valueOf(Long.parseLong(need("open.continuation-floor"))),
                EXIT_DELAY_FLOOR, EXIT_DELAY_CEILING, MAX_PAUSE);
    }

    static OpenVaultBackend.Scripts openScripts() {
        OpenVaultBackend.Scripts scripts = OpenVaultBackend.parse(need("open.backend")).derive(openParameters());
        if (!HEX.formatHex(scripts.vaultHash()).equals(need("open.script-hash"))) {
            throw new IllegalStateException("open vault drift");
        }
        return scripts;
    }

    /** D1 steps 4-7: the open vault's shard policy, then {@code e} and the open vault, then its shard. */
    static void deriveOpenVault(ShardBackend shardBackend) throws Exception {
        String seed = need("seed.shardseed2");
        String shardPolicyId = hash(gateway("AssetShardThreadPolicy", seedTx(seed), seedIndex(seed)));
        state.setProperty("open.shard-policy-id", shardPolicyId);
        state.setProperty("open.backend", System.getenv().getOrDefault("GW_OPEN_BACKEND", "aiken"));
        state.setProperty("open.continuation-floor", System.getenv().getOrDefault("GW_OPEN_FLOOR", "2500000"));
        OpenVaultBackend.Scripts scripts = OpenVaultBackend.parse(need("open.backend")).derive(openParameters());
        OpenVaultBackend.requireWithinGuard(scripts);
        String vaultHash = HEX.formatHex(scripts.vaultHash());
        state.setProperty("open.script-hash", vaultHash);
        state.setProperty("open.address", scriptAddress(vaultHash));
        state.setProperty("open.exit-delegate-hash", HEX.formatHex(scripts.exitDelegateHash()));
        state.setProperty("open.vault-id", GatewayIds.openVaultId(domain()).hex());
        state.setProperty("open.script-bytes", Integer.toString(scripts.vaultFlat().length));
        state.setProperty("open.exit-delegate-bytes", Integer.toString(scripts.exitDelegateFlat().length));
        String shardHash = HEX.formatHex(shardBackend.derive(HEX.parseHex(shardPolicyId), scripts.vaultHash(),
                NETWORK_ID).scriptHash());
        state.setProperty("open.shard-script-hash", shardHash);
        state.setProperty("open.shard-address", scriptAddress(shardHash));
        System.out.println("open vault (" + need("open.backend") + ") hash=" + vaultHash + " bytes="
                + scripts.vaultFlat().length + " e=" + need("open.exit-delegate-hash") + " ("
                + scripts.exitDelegateFlat().length + " bytes) shard=" + shardHash + " id=" + need("open.vault-id"));
    }

    /** The exact flat program as a Plutus V3 reference script, without re-encoding it. */
    static PlutusV3Script flatScript(byte[] flat) {
        return PlutusV3Script.builder().type("PlutusScriptV3").cborHex(HEX.formatHex(cbor(cbor(flat)))).build();
    }

    static byte[] cbor(byte[] value) {
        return cat(bstrHead(value.length), value);
    }

    static AssetId unit(String unit) {
        if (unit.equals("usdm")) return asset(1);
        if (unit.contains(".")) return AssetId.ofHex(unit.substring(0, unit.indexOf('.')), unit.substring(unit.indexOf('.') + 1));
        return AssetId.ofHex(unit.substring(0, 56), unit.substring(56));
    }

    static String unitString(AssetId asset) {
        return HEX.formatHex(asset.policyId()) + HEX.formatHex(asset.assetName());
    }

    static Hash32 laneId(AssetId asset) {
        return GatewayIds.laneId(domain(), asset);
    }

    static OpenVaultPins openPins() {
        return new OpenVaultPins(new VaultPins.Open(domain(), HEX.parseHex(need("open.exit-delegate-hash")),
                OpenVaultBackend.parse(need("open.backend"))), NETWORK_ID, HEX.parseHex(need("open.script-hash")),
                new Address(need("open.address")).getBytes(), HEX.parseHex(need("open.shard-policy-id")),
                HEX.parseHex(need("open.shard-script-hash")), new Address(need("open.shard-address")).getBytes(),
                anchorPins(), HEX.parseHex(need("exit.policy-id")), HEX.parseHex(need("exit.script-hash")),
                ascii(CLAIM_PREFIX), ascii(DEPOSIT_PREFIX), ascii(EXIT_PREFIX), ascii(STATUS_KEY),
                BigInteger.valueOf(Long.parseLong(need("open.continuation-floor"))), 16, 8, MAX_PAUSE,
                ShardBackend.parse(need("shard-backend")));
    }

    /** The open vault's, its shard's and {@code e}'s reference scripts, each in its own transaction. */
    static void publishOpenRefs() throws Exception {
        OpenVaultBackend.Scripts scripts = openScripts();
        Program shard = gateway("AssetShardValidator".concat(need("shard-backend").equals("aiken") ? "Aiken" : ""),
                PlutusData.bytes(HEX.parseHex(need("open.shard-policy-id"))),
                PlutusData.bytes(HEX.parseHex(need("open.script-hash"))));
        if (!hash(shard).equals(need("open.shard-script-hash"))) throw new IllegalStateException("open shard drift");
        Map<String, PlutusV3Script> refs = new LinkedHashMap<>();
        refs.put("vault", flatScript(scripts.vaultFlat()));
        refs.put("delegate", flatScript(scripts.exitDelegateFlat()));
        refs.put("shard", JulcScriptAdapter.fromProgram(shard));
        for (Map.Entry<String, PlutusV3Script> ref : refs.entrySet()) {
            PlutusV3Script script = ref.getValue();
            int bytes = HEX.parseHex(script.getCborHex()).length;
            long lovelace = (bytes + 400L) * 4_310L + 1_000_000L;
            Tx tx = new Tx().payToAddress(walletAddress("refstore"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                    script).from(walletAddress("hub"));
            String key = "ref-open-" + ref.getKey();
            String hash = submit(key, builder().compose(tx).mergeOutputs(false)
                    .withSigner(SignerProviders.signerFrom(secret("hub"))));
            state.setProperty("ref.open." + ref.getKey(), hash + "#0");
            state.setProperty("ref.open." + ref.getKey() + ".script-bytes", Integer.toString(bytes));
            String onChain = JSON.readTree(get(l1() + "utxos/" + hash + "/0")).path("reference_script_hash").asText();
            String expected = switch (ref.getKey()) {
                case "vault" -> need("open.script-hash");
                case "delegate" -> need("open.exit-delegate-hash");
                default -> need("open.shard-script-hash");
            };
            if (!onChain.isEmpty() && !onChain.equals(expected)) {
                throw new IllegalStateException("reference script " + key + " has hash " + onChain + ", not " + expected);
            }
        }
    }

    /** The open vault's 16 shard threads at its own shard address (059-D8c, ADR-065 D1). */
    static void bootOpenShards() throws Exception {
        String seed = need("seed.shardseed2");
        String[] parts = seed.split("#");
        Program program = gateway("AssetShardThreadPolicy", seedTx(seed), seedIndex(seed));
        PlutusV3Script policy = JulcScriptAdapter.fromProgram(program);
        String policyId = hash(program);
        if (!policyId.equals(need("open.shard-policy-id"))) throw new IllegalStateException("policy drift");
        List<Asset> tokens = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            tokens.add(Asset.builder().name("0x" + HEX.formatHex(new byte[] {(byte) i})).value(BigInteger.ONE).build());
        }
        ScriptTx tx = new ScriptTx().collectFrom(utxo(parts[0], Integer.parseInt(parts[1])))
                .mintAsset(policy, tokens, BigIntPlutusData.of(0));
        for (int i = 0; i < 16; i++) {
            tx.payToContract(need("open.shard-address"), List.of(Amount.ada(2),
                    Amount.asset(policyId + HEX.formatHex(new byte[] {(byte) i}), 1)),
                    GatewayPlutus.shardDatum(i, new byte[32]));
        }
        tx.withChangeAddress(walletAddress("shardseed2"), (com.bloxbean.cardano.client.plutus.spec.PlutusData) null);
        submit("boot-open-shards", builder().compose(tx).feePayer(walletAddress("shardseed2"))
                .collateralPayer(walletAddress("shardseed2")).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("shardseed2"))));
    }

    /**
     * Registers the exit delegate's reward credential {@code Script(e)} (the bootstrap runbook step): every EXIT-only
     * action withdraws from it and fails on L1 until it is registered.
     */
    /**
     * The exit delegate's withdrawable reward balance, read from the user's L1 node ({@code accounts/<stake address>},
     * {@code withdrawable_amount}). Conway withdraws a reward account whole, so every delegated EXIT action
     * (balance-exit, consolidate, refund-uncredited, refund-absent) withdraws exactly this; a positive balance, such
     * as a returned governance deposit, would otherwise block them. Refuses when the node cannot tell.
     */
    static BigInteger delegateRewardBalance() throws Exception {
        String reward = AddressProvider.getRewardAddress(Credential.fromScript(
                HEX.parseHex(need("open.exit-delegate-hash"))), Networks.testnet()).getAddress();
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(l1() + "accounts/" + reward))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new UserExits.Refused("the L1 node cannot read the exit delegate's reward account " + reward
                    + " (HTTP " + response.statusCode() + "); a delegated exit-mode action must withdraw its whole"
                    + " balance (is it registered? see register-delegate)");
        }
        String amount = JSON.readTree(response.body()).path("withdrawable_amount").asText("");
        if (!amount.matches("\\d+")) {
            throw new UserExits.Refused("the L1 node reports no withdrawable amount for " + reward);
        }
        return new BigInteger(amount);
    }

    static void registerDelegate() throws Exception {
        String reward = AddressProvider.getRewardAddress(Credential.fromScript(HEX.parseHex(need("open.exit-delegate-hash"))),
                Networks.testnet()).getAddress();
        Tx tx = new Tx().registerStakeAddress(reward).from(walletAddress("hub"));
        submit("register-exit-delegate", builder().compose(tx)
                .withSigner(SignerProviders.signerFrom(secret("hub"))));
        System.out.println("registered " + reward);
    }

    /** A new native token after genesis: {@code ovissuer}'s single-key policy, the given ASCII asset name. */
    static void mintNew(String name, long quantity) throws Exception {
        ScriptPubkey policy = new ScriptPubkey(HEX.formatHex(keyHash("ovissuer")));
        Asset asset = Asset.builder().name("0x" + HEX.formatHex(ascii(name))).value(BigInteger.valueOf(quantity)).build();
        Tx tx = new Tx().mintAssets(policy, asset, walletAddress("ovissuer")).from(walletAddress("ovissuer"));
        submit("mint-" + name, builder().compose(tx).withSigner(SignerProviders.signerFrom(secret("ovissuer"))));
        String unit = policy.getPolicyId() + HEX.formatHex(ascii(name));
        state.setProperty("newtoken." + name, unit);
        System.out.println("{\"unit\":\"" + unit + "\",\"laneId\":\"" + laneId(unit(unit)).hex() + "\"}");
    }

    static String tokenUnit(String nameOrUnit) {
        String known = state.getProperty("newtoken." + nameOrUnit);
        if (known != null) return known;
        if (nameOrUnit.equals("usdm")) return tokenUnit();
        return nameOrUnit;
    }

    /** {@code send-new <name|unit> <qty> <user>...}: from {@code ovissuer}, 3 ADA each. */
    static void sendNew(String token, long quantity, String[] users) throws Exception {
        Tx tx = new Tx().from(walletAddress("ovissuer"));
        for (String user : users) {
            tx.payToAddress(address(user), List.of(Amount.ada(3), Amount.asset(tokenUnit(token),
                    BigInteger.valueOf(quantity))));
        }
        submit("send-" + token + "-" + users[0], builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("ovissuer"))));
    }

    /**
     * {@code deposit-open <user> <lovelace> [<token> <qty>]...}: a deposit to the open vault (D7) with the user's
     * {@code DepositDatumV1}; its id is {@code DepositId(laneOf(value), tx, 0)}.
     */
    static void depositOpen(String[] args) throws Exception {
        String user = args[0];
        DepositDatumV1 datum = new DepositDatumV1(accountId(user), rawAddress(user), keyHash(user));
        com.bloxbean.cardano.client.plutus.spec.PlutusData plutus =
                com.bloxbean.cardano.client.plutus.spec.PlutusData.deserialize(datum.encode());
        List<Amount> amounts = new ArrayList<>(List.of(Amount.lovelace(new BigInteger(args[1]))));
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        for (int i = 2; i + 1 < args.length; i += 2) {
            String unit = tokenUnit(args[i]);
            amounts.add(Amount.asset(unit, new BigInteger(args[i + 1])));
            assets.put(unit(unit), new BigInteger(args[i + 1]));
        }
        Tx tx = new Tx().payToContract(need("open.address"), amounts, plutus).from(walletAddress(user));
        String key = "deposit-open-" + user + "-" + System.currentTimeMillis();
        String hash = submit(key, builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret(user))));
        Hash32 scope = GatewayIds.laneOf(domain(), assets);
        Hash32 depositId = GatewayIds.depositId(scope, Hash32.ofHex(hash), 0);
        System.out.println("{\"tx\":\"" + hash + "\",\"index\":0,\"scope\":\"" + scope.hex()
                + "\",\"depositId\":\"" + depositId.hex() + "\"}");
    }

    /** {@code lane-topup <token> <lovelace>}: one lovelace-only {@code LaneTopUpV1(laneId)} from the floor wallet. */
    static void laneTopUp(String token, long lovelace) throws Exception {
        Hash32 lane = laneId(unit(tokenUnit(token)));
        Tx tx = new Tx().payToContract(need("open.address"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                OpenVaultPlutus.laneTopUp(lane)).from(walletAddress("floor"));
        submit("lane-topup-" + token + "-" + System.currentTimeMillis(), builder().compose(tx)
                .withSigner(SignerProviders.signerFrom(secret("floor"))));
        System.out.println("{\"laneId\":\"" + lane.hex() + "\"}");
    }

    static String plugin() {
        return app().replace("/app-chain/", "/plugins/org.yanoproject.x.asset-payments/chains/" + need("chain-id") + "/");
    }

    /**
     * {@code gov-register <token> <ticker> <decimals> <appBase>...}: the members' threshold {@code ASSET_REGISTER}
     * (ADR-065 D6). Each listed node signs the same command bytes as its member key through the privileged
     * payments-governance route; the sequence is the committed {@code ap/gov-seq}.
     */
    static void govRegister(String[] args) throws Exception {
        AssetId asset = unit(tokenUnit(args[0]));
        JsonNode status = JSON.readTree(get(plugin() + "payments-governance"));
        long sequence = status.path("sequence").asLong();
        byte[] command = new PaymentsGovernanceV1.Command(sequence,
                new PaymentsGovernanceV1.AssetRegister(asset, args[1], Long.parseLong(args[2]))).encode();
        for (int i = 3; i < args.length; i++) {
            String base = args[i].endsWith("/") ? args[i] : args[i] + "/";
            String url = base.replace("/app-chain/", "/plugins/org.yanoproject.x.asset-payments/chains/"
                    + need("chain-id") + "/") + "payments-governance/commands";
            System.out.println(post(url, command, "application/octet-stream"));
        }
    }

    static void openIntent(String user, String action, String depositId) throws Exception {
        System.out.println(submitIntent(user, action, new PaymentsBodies.DepositRef(Hash32.ofHex(depositId)).encode()));
    }

    static String depositRecordById(String scope, String depositId) throws Exception {
        Hash32 id = Hash32.ofHex(depositId);
        Optional<DepositRecordV1> record = SettlementQueries.decodeDeposit(id, query(SettlementQueries.DEPOSIT,
                id.bytes()));
        ObjectNode out = JSON.createObjectNode();
        out.put("depositId", id.hex());
        record.ifPresent(r -> {
            out.put("status", r.status().name());
            out.put("reason", r.reason().name());
            out.put("shape", r.shape().name());
            out.put("height", r.height());
            out.put("creditedAmount", r.creditedAmount().toString());
            out.put("creditedLovelace", r.creditedLovelace().toString());
        });
        return out.toString();
    }

    static String laneBalance(String user, String token) throws Exception {
        AssetAccounts keys = new AssetAccounts(AssetPaymentsContract.PREFIX, new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
            @Override public void put(byte[] key, byte[] value) { }
            @Override public void delete(byte[] key) { }
        });
        Optional<byte[]> bytes = entry(keys.exitLeafKey(laneId(unit(tokenUnit(token))), accountId(user)));
        ObjectNode out = JSON.createObjectNode();
        out.put("user", user);
        out.put("token", token);
        if (bytes.isPresent()) {
            ExitLeafV1 leaf = ExitLeafV1.decode(bytes.get());
            out.put("amount", leaf.amount().toString());
            out.put("vaultLovelace", leaf.vaultLovelace().toString());
        } else {
            out.put("amount", "0");
            out.put("vaultLovelace", "0");
        }
        return out.toString();
    }

    /**
     * {@code refund-released <tx#index> [submit]}: the depositor's {@code RefundReleased} (V22) of an
     * {@code UNCREDITED(RELEASED)} open-vault deposit, proved under the live anchor's root, signed by the deposit's
     * refund key (a drill wallet) which also pays the fee.
     */
    static void refundReleased(String outpoint, boolean submit) throws Exception {
        OpenVaultPins pins = openPins();
        ResolvedOutput deposit = output(outpoint);
        OpenVaultTxBuilder.RefundPins refund = OpenVaultTxBuilder.refundPins(deposit.inlineDatum().orElseThrow());
        String wallet = WALLETS.keySet().stream().filter(name -> Arrays.equals(keyHash(name), refund.refundKeyHash()))
                .findFirst().orElseThrow(() -> new IllegalStateException("the refund key is no drill wallet"));
        byte[] genesis = HEX.parseHex(chainGenesis());
        ResolvedOutput anchorOut = null;
        org.yanoproject.x.assets.contracts.AnchorObservationV1.Anchored anchored = null;
        for (var out : outputs(scriptAddress(need("anchor.script-hash")))) {
            AssetId thread = AssetId.of(HEX.parseHex(need("anchor.policy-id")), HEX.parseHex(need("anchor.asset-name")));
            if (!out.quantityOf(thread).equals(BigInteger.ONE) || out.inlineDatum().isEmpty()) continue;
            var datum = org.yanoproject.x.assets.contracts.GatewayDatums.acceptedAnchorV2(out.inlineDatum().get(),
                    genesis, ascii(APPLICATION), ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT));
            if (datum.isPresent()) {
                anchorOut = out;
                anchored = datum.get();
            }
        }
        if (anchored == null) throw new IllegalStateException("no live anchor");
        var proofs = org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(anchored.height(),
                anchored.stateRoot().bytes(), GatewayDevnet::restProof);
        var exitMode = outputs(need("exit.address")).stream()
                .filter(out -> out.quantityOf(AssetId.of(HEX.parseHex(need("exit.policy-id")), new byte[0]))
                        .equals(BigInteger.ONE)).findFirst().orElseThrow();
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        com.bloxbean.cardano.client.api.TransactionEvaluator evaluator = (cbor, utxos) ->
                backend.getTransactionService().evaluateTx(cbor);
        var funding = outputs(walletAddress(wallet)).stream().filter(out -> out.assets().isEmpty()
                && out.referenceScript().isEmpty()).sorted((a, b) -> b.lovelace().compareTo(a.lovelace())).limit(2)
                .toList();
        long now = System.currentTimeMillis();
        long t0 = Long.parseLong(need("genesis-time-ms"));
        long slot = (now - t0) / slotLengthMs();
        var context = new OpenVaultTxBuilder.Context(pins, exitMode, Optional.of(anchorOut),
                List.of(output(need("ref.open.vault"))), new PayoutTxBuilder.Funding(funding, rawAddress(wallet)),
                slot - 30, slot + Math.min(600, 120_000 / slotLengthMs()), pp, BigInteger.ZERO);
        var built = OpenVaultTxBuilder.refundReleased(context, deposit, proofs, evaluator);
        Transaction tx = Transaction.deserialize(built.cbor());
        byte[] signature = com.bloxbean.cardano.client.crypto.config.CryptoConfiguration.INSTANCE.getSigningProvider()
                .sign(built.txId().bytes(), seed(wallet));
        tx.getWitnessSet().setVkeyWitnesses(List.of(
                new com.bloxbean.cardano.client.transaction.spec.VkeyWitness(pub(wallet), signature)));
        byte[] signed = tx.serialize();
        System.out.println("{\"txId\":\"" + built.txId().hex() + "\",\"anchorHeight\":" + anchored.height()
                + ",\"refundTo\":\"" + walletAddress(wallet) + "\",\"fee\":" + built.fee() + ",\"bytes\":"
                + signed.length + "}");
        if (!submit) return;
        String response = post(l1() + "tx/submit", signed, "application/cbor");
        state.setProperty("tx.refund-released-" + now, built.txId().hex());
        System.out.println("{\"submitted\":" + response + "}");
        if (!waitTx(built.txId().hex(), 90)) throw new IllegalStateException("refund not confirmed");
        System.out.println("{\"confirmed\":\"" + built.txId().hex() + "\"}");
    }

    static PlutusData[] vaultParams(Hash32 domain, AssetId asset, PlutusData[] anchor, String shardPolicyId,
                                    String exitPolicyId, String exitHash) {
        List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(domain.bytes()),
                PlutusData.bytes(asset.policyId()), PlutusData.bytes(asset.assetName()), PlutusData.integer(0),
                PlutusData.integer(NETWORK_ID)));
        params.addAll(List.of(anchor));
        params.addAll(List.of(PlutusData.bytes(HEX.parseHex(shardPolicyId)), PlutusData.bytes(HEX.parseHex(exitPolicyId)),
                PlutusData.bytes(HEX.parseHex(exitHash)), PlutusData.bytes(ascii(CLAIM_PREFIX)),
                PlutusData.bytes(ascii(DEPOSIT_PREFIX)), PlutusData.bytes(ascii(EXIT_PREFIX)),
                PlutusData.bytes(ascii(STATUS_KEY)), PlutusData.integer(16), PlutusData.integer(8),
                PlutusData.integer(FLOOR), PlutusData.integer(EXIT_DELAY_FLOOR), PlutusData.integer(EXIT_DELAY_CEILING),
                PlutusData.integer(MAX_PAUSE)));
        return params.toArray(PlutusData[]::new);
    }

    static Program vaultProgram(int v) throws IOException {
        byte[] anchorName = HEX.parseHex(need("anchor.asset-name"));
        PlutusData[] anchor = {PlutusData.bytes(HEX.parseHex(need("anchor.policy-id"))), PlutusData.bytes(anchorName),
                PlutusData.bytes(HEX.parseHex(need("anchor.script-hash"))),
                PlutusData.bytes(HEX.parseHex(chainGenesis())),
                PlutusData.bytes(ascii(APPLICATION)), PlutusData.bytes(ascii(COMMITMENT_PROFILE)),
                PlutusData.bytes(HEX.parseHex(FPRINT))};
        Program vault = gateway("AssetVaultValidator", vaultParams(domain(), asset(v), anchor,
                need("vault." + v + ".shard-policy-id"), need("exit.policy-id"), need("exit.script-hash")));
        if (!hash(vault).equals(need("vault." + v + ".script-hash"))) throw new IllegalStateException("vault drift");
        return vault;
    }

    static Program shardProgram(int v) throws IOException {
        Program shard = gateway(need("shard-backend").equals("aiken") ? "AssetShardValidatorAiken"
                : "AssetShardValidator", PlutusData.bytes(HEX.parseHex(need("vault." + v + ".shard-policy-id"))),
                PlutusData.bytes(HEX.parseHex(need("vault." + v + ".script-hash"))));
        if (!hash(shard).equals(need("vault." + v + ".shard-script-hash"))) throw new IllegalStateException("drift");
        return shard;
    }

    /**
     * The applied vault's size with production-length parameters: a 32-byte asset name, a 32-byte chain id as the
     * anchor's thread name, and the longest claim, deposit, exit and status keys a composite component can have.
     */
    static void vaultSizes(boolean publish) throws Exception {
        PlutusData[] anchor = {PlutusData.bytes(new byte[28]), PlutusData.bytes(new byte[32]),
                PlutusData.bytes(new byte[28]), PlutusData.bytes(new byte[32]), PlutusData.bytes(new byte[64]),
                PlutusData.bytes(ascii(COMMITMENT_PROFILE)), PlutusData.bytes(new byte[32])};
        AssetId token = AssetId.of(new byte[28], new byte[32]);
        for (int prefix : new int[] {9, 32, 64}) {
            byte[] p = new byte[prefix];
            Arrays.fill(p, (byte) 'k');
            List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(new byte[32]),
                    PlutusData.bytes(token.policyId()), PlutusData.bytes(token.assetName()), PlutusData.integer(0),
                    PlutusData.integer(1)));
            params.addAll(List.of(anchor));
            params.addAll(List.of(PlutusData.bytes(new byte[28]), PlutusData.bytes(new byte[28]),
                    PlutusData.bytes(new byte[28]), PlutusData.bytes(p), PlutusData.bytes(p), PlutusData.bytes(p),
                    PlutusData.bytes(p), PlutusData.integer(16), PlutusData.integer(8), PlutusData.integer(FLOOR),
                    PlutusData.integer(EXIT_DELAY_FLOOR), PlutusData.integer(EXIT_DELAY_CEILING),
                    PlutusData.integer(MAX_PAUSE)));
            Program vault = gateway("AssetVaultValidator", params.toArray(PlutusData[]::new));
            System.out.println("vault, 32-byte asset name, 32-byte anchor name, 64-byte application id, key prefixes of "
                    + prefix + " bytes: " + scriptBytes(vault) + " bytes");
            if (publish && prefix == 64) {
                PlutusV3Script script = JulcScriptAdapter.fromProgram(vault);
                long lovelace = (scriptBytes(vault) + 400L) * 4_310L + 1_000_000L;
                Tx tx = new Tx().payToAddress(walletAddress("refstore"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                        script).from(walletAddress("hub"));
                submit("ref-vault-longest-params", builder().compose(tx).mergeOutputs(false)
                        .withSigner(SignerProviders.signerFrom(secret("hub"))));
            }
        }
    }

    // ------------------------------------------------------------------ node settings

    static void nodeArgs(String node) {
        List<String> args = new ArrayList<>();
        String m = "-Dyano.app-chain.machines.asset-payments.";
        args.add("-Dyano.app-chain.state-machine=asset-payments");
        args.add(m + "domain.address-network-id=" + NETWORK_ID);
        args.add(m + "domain.network-magic=" + NETWORK_MAGIC);
        args.add(m + "domain.genesis-id=" + chainGenesis());
        args.add(m + "deposit-observer-id=deposits");
        args.add(m + "payout-observer-id=payouts");
        args.add(m + "exit-delay-ms=" + EXIT_DELAY_FLOOR);
        args.add(m + "min-stability-depth=" + need("stability-depth"));
        args.add(m + "settlement.min-queued-vault-lovelace=1000000");
        String chain = need("chain-id");
        for (String observer : List.of("deposits", "payouts", "shardboot")) {
            String o = "-Dyano.app-chain.observers." + observer + ".";
            args.add(o + "type=" + switch (observer) {
                case "deposits" -> "asset-vault-deposit-v1";
                case "payouts" -> "asset-vault-payout-v1";
                default -> "asset-shard-bootstrap-v1";
            });
            args.add(o + "domain.address-network-id=" + NETWORK_ID);
            args.add(o + "domain.network-magic=" + NETWORK_MAGIC);
            args.add(o + "domain.chain-id=" + chain);
            args.add(o + "domain.genesis-id=" + chainGenesis());
            args.add(o + "min-stability-depth=" + need("stability-depth"));
            if (!observer.equals("deposits")) args.add(o + "shard-backend=" + need("shard-backend"));
        }
        String x = "-Dyano.app-chain.effects.executors.asset-settlement.";
        for (int v = 0; v < 2; v++) {
            String p = "vault." + v + ".";
            String key = "vaults." + v + ".";
            args.add(m + key + "asset=" + need(p + "asset"));
            args.add(m + key + "script-hash=" + need(p + "script-hash"));
            args.add(m + key + "address=" + need(p + "address"));
            args.add(m + key + "ticker=" + (v == 0 ? "ADA" : "USDM"));
            args.add(m + key + "decimals=6");
            for (String observer : List.of("deposits", "payouts", "shardboot")) {
                String o = "-Dyano.app-chain.observers." + observer + "." + key;
                args.add(o + "asset=" + need(p + "asset"));
                args.add(o + "script-hash=" + need(p + "script-hash"));
                args.add(o + "address=" + need(p + "address"));
                if (!observer.equals("deposits")) {
                    args.add(o + "shard-policy-id=" + need(p + "shard-policy-id"));
                    args.add(o + "shard-script-hash=" + need(p + "shard-script-hash"));
                    args.add(o + "shard-address=" + need(p + "shard-address"));
                }
            }
            args.add(x + key + "asset=" + need(p + "asset"));
            args.add(x + key + "script-hash=" + need(p + "script-hash"));
            args.add(x + key + "address=" + need(p + "address"));
            args.add(x + key + "shard-policy-id=" + need(p + "shard-policy-id"));
            args.add(x + key + "shard-script-hash=" + need(p + "shard-script-hash"));
            args.add(x + key + "shard-address=" + need(p + "shard-address"));
            args.add(x + key + "script-ref=" + need("ref.vault." + v));
            args.add(x + key + "shard-script-ref=" + need("ref.shard." + v));
        }
        args.add(x + "domain.address-network-id=" + NETWORK_ID);
        args.add(x + "domain.network-magic=" + NETWORK_MAGIC);
        args.add(x + "domain.chain-id=" + chain);
        args.add(x + "domain.genesis-id=" + chainGenesis());
        args.add(x + "shard-backend=" + need("shard-backend"));
        args.add(x + "anchor.thread-policy-id=" + need("anchor.policy-id"));
        args.add(x + "anchor.thread-asset-name=" + need("anchor.asset-name"));
        args.add(x + "anchor.script-hash=" + need("anchor.script-hash"));
        args.add(x + "anchor.genesis-id=" + chainGenesis());
        args.add(x + "anchor.application-id=" + APPLICATION);
        args.add(x + "anchor.commitment-profile=" + COMMITMENT_PROFILE);
        args.add(x + "anchor.format-fingerprint=" + FPRINT);
        args.add(x + "exit-mode.policy-id=" + need("exit.policy-id"));
        args.add(x + "exit-mode.script-hash=" + need("exit.script-hash"));
        args.add(x + "continuation-floor=" + FLOOR);
        args.add(x + "slot.zero-time-ms=" + need("genesis-time-ms"));
        args.add(x + "slot.zero-slot=0");
        args.add(x + "slot.length-ms=" + slotLengthMs());
        if (state.getProperty("validity-window-slots") != null) {
            args.add(x + "validity-window-slots=" + state.getProperty("validity-window-slots"));
        }
        args.add(x + "stability-window-ms=60000");
        args.add(x + "inclusion-timeout-ms=180000");
        args.add(x + "round-timeout-ms=20000");
        args.add(x + "pending-ttl-file=" + dir.resolve("node-" + node + "-pending-ttl"));
        // ADR-059 D8g (FW1): the executor derives the inbox and the exit-mode thread from these at startup.
        args.add(x + "forced-inbox.policy-id=" + need("inbox.policy-id"));
        args.add(x + "heartbeat-timeout-ms=" + HEARTBEAT);
        args.add(x + "forced-deadline-ms=" + FORCED_DEADLINE);
        args.add(x + "max-mint-window-ms=" + MINT_WINDOW);
        args.add(x + "max-pause-ms=" + MAX_PAUSE);
        escapeHatchArgs(args, m);
        if (openVault()) openVaultArgs(args, m, x);
        switch (node) {
            case "c" -> {
                args.add(x + "owner=true");
                args.add(x + "fee-wallet.key-file=" + keyFile("ownerfee"));
                args.add(x + "accept.interval-ms=15000");
                args.add(x + "max-supplement-per-payout=1000000");
                args.add(x + "exit-relayer.enabled=" + System.getenv().getOrDefault("GW_OWNER_RELAYS", "false"));
            }
            case "b" -> {
                args.add(x + "owner=false");
                args.add(x + "exit-relayer.enabled=" + System.getenv().getOrDefault("GW_B_RELAYS", "true"));
                args.add(x + "exit-relayer.interval-ms=" + System.getenv().getOrDefault("GW_RELAY_INTERVAL_MS", "20000"));
                args.add(x + "exit-relayer.fee-wallet.key-file=" + keyFile("relayfee"));
                args.add(x + "accept.interval-ms=15000");
            }
            default -> args.add(x + "owner=false");
        }
        args.forEach(System.out::println);
    }

    /**
     * ADR-059 D8g (R1): every deployment boots the exit-mode thread and the forced inbox (boot-exit), so every chain
     * reads them: the exit-mode observer that freezes the ledger, and the forced-withdrawal observer whose requests the
     * ledger records (FW2 requires forced.* with an exit-mode observer).
     */
    static void escapeHatchArgs(List<String> args, String m) {
        String depth = need("stability-depth");
        args.add(m + "exit-mode-observer-id=exitmode");
        String e = "-Dyano.app-chain.observers.exitmode.";
        args.add(e + "type=asset-exit-mode-v1");
        args.add(e + "exit-mode.policy-id=" + need("exit.policy-id"));
        args.add(e + "exit-mode.script-hash=" + need("exit.script-hash"));
        args.add(e + "min-stability-depth=" + depth);
        args.add(m + "forced.observer-id=forced");
        args.add(m + "forced.deadline-ms=" + FORCED_DEADLINE);
        args.add(m + "forced.heartbeat-timeout-ms=" + HEARTBEAT);
        String f = "-Dyano.app-chain.observers.forced.";
        args.add(f + "type=asset-forced-withdrawal-v1");
        args.add(f + "domain.address-network-id=" + NETWORK_ID);
        args.add(f + "domain.network-magic=" + NETWORK_MAGIC);
        args.add(f + "domain.chain-id=" + need("chain-id"));
        args.add(f + "domain.genesis-id=" + chainGenesis());
        args.add(f + "forced-inbox.policy-id=" + need("inbox.policy-id"));
        args.add(f + "min-stability-depth=" + depth);
    }

    /**
     * ADR-065: the open vault's genesis block, its pins in the deposit, payout and shard-bootstrap observers (D5), the
     * anchor and exit-mode observers the credit gate and the freeze read, the chain's pinned anchor identity (C2), and
     * the executor's open vault (C3).
     */
    static void openVaultArgs(List<String> args, String m, String x) {
        String depth = need("stability-depth");
        Map<String, String> open = new LinkedHashMap<>();
        open.put("script-hash", need("open.script-hash"));
        open.put("address", need("open.address"));
        open.put("shard-policy", need("open.shard-policy-id"));
        open.put("shard-address", need("open.shard-address"));
        open.put("backend", need("open.backend"));
        for (String observer : List.of("deposits", "payouts", "shardboot")) {
            open.forEach((key, value) -> args.add("-Dyano.app-chain.observers." + observer + ".open-vault." + key + "="
                    + value));
        }
        open.forEach((key, value) -> args.add(m + "open-vault." + key + "=" + value));
        args.add(m + "open-vault.continuation-floor=" + need("open.continuation-floor"));
        args.add(m + "open-vault.shard-bootstrap-observer-id=shardboot");
        args.add(m + "open-vault.anchor-observer-id=anchor");
        Map<String, String> anchor = new LinkedHashMap<>();
        anchor.put("thread-policy-id", need("anchor.policy-id"));
        anchor.put("thread-asset-name", need("anchor.asset-name"));
        anchor.put("script-hash", need("anchor.script-hash"));
        anchor.put("genesis-id", chainGenesis());
        anchor.put("application-id", APPLICATION);
        anchor.put("commitment-profile", COMMITMENT_PROFILE);
        anchor.put("format-fingerprint", FPRINT);
        String a = "-Dyano.app-chain.observers.anchor.";
        args.add(a + "type=asset-anchor-v1");
        anchor.forEach((key, value) -> args.add(a + "anchor." + key + "=" + value));
        args.add(a + "min-stability-depth=" + depth);
        anchor.forEach((key, value) -> args.add("-Dyano.app-chain.anchor-profile.pinned." + key + "=" + value));
        open.forEach((key, value) -> args.add(x + "open-vault." + key + "=" + value));
        args.add(x + "open-vault.exit-delegate-hash=" + need("open.exit-delegate-hash"));
        args.add(x + "open-vault.continuation-floor=" + need("open.continuation-floor"));
        args.add(x + "open-vault.script-ref=" + need("ref.open.vault"));
        args.add(x + "open-vault.shard-script-ref=" + need("ref.open.shard"));
        args.add(x + "open-vault.exit-delegate-script-ref=" + need("ref.open.delegate"));
    }

    static long slotLengthMs() {
        return Long.parseLong(state.getProperty("slot-length-ms", "200"));
    }

    static String keyFile(String wallet) {
        try {
            Path file = dir.resolve(wallet + ".seed");
            Files.writeString(file, HEX.formatHex(seed(wallet)));
            return file.toString();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }

    // ------------------------------------------------------------------ token, reference scripts, bootstraps

    static void mintToken(long quantity) throws Exception {
        ScriptPubkey policy = new ScriptPubkey(HEX.formatHex(keyHash("issuer")));
        Asset asset = Asset.builder().name("0x" + HEX.formatHex(ascii(TOKEN_NAME))).value(BigInteger.valueOf(quantity))
                .build();
        Tx tx = new Tx().mintAssets(policy, asset, walletAddress("issuer")).from(walletAddress("issuer"));
        submit("mint-token", builder().compose(tx).withSigner(SignerProviders.signerFrom(secret("issuer"))));
    }

    static String tokenUnit() {
        return need("token.policy") + HEX.formatHex(ascii(TOKEN_NAME));
    }

    static void sendToken(long quantity, String[] users) throws Exception {
        Tx tx = new Tx().from(walletAddress("issuer"));
        for (String user : users) {
            tx.payToAddress(address(user), List.of(Amount.ada(3), Amount.asset(tokenUnit(),
                    BigInteger.valueOf(quantity))));
        }
        submit("send-token-" + (users[0].startsWith("addr") ? "address" : users[0]), builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("issuer"))));
    }

    /** Each vault's and shard's reference script in its own transaction; records its size (16,384-byte limit). */
    static void publishRefs() throws Exception {
        for (int v = 0; v < 2; v++) {
            for (String kind : List.of("vault", "shard")) {
                Program program = kind.equals("vault") ? vaultProgram(v) : shardProgram(v);
                PlutusV3Script script = JulcScriptAdapter.fromProgram(program);
                int bytes = HEX.parseHex(script.getCborHex()).length;
                long lovelace = (bytes + 400L) * 4_310L + 1_000_000L;
                // Paid by the hub to a wallet that never spends, so no later coin selection consumes a reference
                // script (and pays the Conway reference-script fee for it).
                Tx tx = new Tx().payToAddress(walletAddress("refstore"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                        script).from(walletAddress("hub"));
                String key = "ref-" + kind + "-" + v;
                String hash = submit(key, builder().compose(tx).mergeOutputs(false)
                        .withSigner(SignerProviders.signerFrom(secret("hub"))));
                state.setProperty("ref." + kind + "." + v, hash + "#0");
                state.setProperty("ref." + kind + "." + v + ".script-bytes", Integer.toString(bytes));
            }
        }
    }

    static void bootShards(int v) throws Exception {
        String seed = need("seed.shardseed" + v);
        String[] parts = seed.split("#");
        Program program = gateway("AssetShardThreadPolicy", seedTx(seed), seedIndex(seed));
        PlutusV3Script policy = JulcScriptAdapter.fromProgram(program);
        String policyId = hash(program);
        if (!policyId.equals(need("vault." + v + ".shard-policy-id"))) throw new IllegalStateException("policy drift");
        List<Asset> tokens = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            tokens.add(Asset.builder().name("0x" + HEX.formatHex(new byte[] {(byte) i})).value(BigInteger.ONE).build());
        }
        String wallet = "shardseed" + v;
        ScriptTx tx = new ScriptTx().collectFrom(utxo(parts[0], Integer.parseInt(parts[1])))
                .mintAsset(policy, tokens, BigIntPlutusData.of(0));
        for (int i = 0; i < 16; i++) {
            tx.payToContract(need("vault." + v + ".shard-address"), List.of(Amount.ada(2),
                    Amount.asset(policyId + HEX.formatHex(new byte[] {(byte) i}), 1)),
                    GatewayPlutus.shardDatum(i, new byte[32]));
        }
        tx.withChangeAddress(walletAddress(wallet), (com.bloxbean.cardano.client.plutus.spec.PlutusData) null);
        submit("boot-shards-" + v, builder().compose(tx).feePayer(walletAddress(wallet))
                .collateralPayer(walletAddress(wallet)).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret(wallet))));
    }

    static void bootExit() throws Exception {
        String seed = need("seed.exitseed");
        String[] parts = seed.split("#");
        Program program = gateway("ExitModeThreadPolicy", seedTx(seed), seedIndex(seed));
        PlutusV3Script policy = JulcScriptAdapter.fromProgram(program);
        String policyId = hash(program);
        if (!policyId.equals(need("exit.policy-id"))) throw new IllegalStateException("policy drift");
        ScriptTx tx = new ScriptTx().collectFrom(utxo(parts[0], Integer.parseInt(parts[1])))
                .mintAsset(policy, List.of(Asset.builder().name("").value(BigInteger.ONE).build()),
                        ConstrPlutusData.of(0))
                .payToContract(need("exit.address"), List.of(Amount.ada(2), Amount.asset(policyId, 1)),
                        GatewayPlutus.normalMode());
        tx.withChangeAddress(walletAddress("exitseed"), (com.bloxbean.cardano.client.plutus.spec.PlutusData) null);
        submit("boot-exit", builder().compose(tx).feePayer(walletAddress("exitseed"))
                .collateralPayer(walletAddress("exitseed")).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret("exitseed"))));
    }

    static void floorTopUp(int v, long lovelace) throws Exception {
        Tx tx = new Tx().payToContract(need("vault." + v + ".address"), Amount.lovelace(BigInteger.valueOf(lovelace)),
                ConstrPlutusData.of(2)).from(walletAddress("floor"));
        submit("floor-" + v + "-" + System.currentTimeMillis(), builder().compose(tx)
                .withSigner(SignerProviders.signerFrom(secret("floor"))));
    }

    static void deposit(String user, int v, BigInteger quantity, long lovelace) throws Exception {
        DepositDatumV1 datum = new DepositDatumV1(accountId(user), rawAddress(user), keyHash(user));
        com.bloxbean.cardano.client.plutus.spec.PlutusData plutus =
                com.bloxbean.cardano.client.plutus.spec.PlutusData.deserialize(datum.encode());
        List<Amount> amounts = v == 0 ? List.of(Amount.lovelace(quantity))
                : List.of(Amount.lovelace(BigInteger.valueOf(lovelace)), Amount.asset(tokenUnit(), quantity));
        Tx tx = new Tx().payToContract(need("vault." + v + ".address"), amounts, plutus).from(walletAddress(user));
        String key = "deposit-" + user + "-" + v + "-" + System.currentTimeMillis();
        String hash = submit(key, builder().compose(tx).mergeOutputs(false)
                .withSigner(SignerProviders.signerFrom(secret(user))));
        Hash32 depositId = GatewayIds.depositId(vaultId(v), Hash32.ofHex(hash), 0);
        System.out.println("{\"tx\":\"" + hash + "\",\"index\":0,\"depositId\":\"" + depositId.hex() + "\"}");
    }

    // ------------------------------------------------------------------ wallet intents (D13)

    static IntentEnvelopeV1.Domain intentDomain() {
        return new IntentEnvelopeV1.Domain(NETWORK_MAGIC, NETWORK_ID, need("chain-id"), Hash32.ofHex(chainGenesis()),
                APPLICATION);
    }

    /** CIP-30 {@code signData} with the user's enterprise address in the protected header. */
    static byte[][] signData(String user, byte[] payload) {
        byte[] address = rawAddress(user);
        byte[] protectedHeader = cat(new byte[] {(byte) 0xa2, 0x01, 0x27, 0x67}, ascii("address"),
                bstrHead(address.length), address);
        byte[] sigStructure = cat(new byte[] {(byte) 0x84, 0x6a}, ascii("Signature1"), bstrHead(protectedHeader.length),
                protectedHeader, new byte[] {0x40}, bstrHead(payload.length), payload);
        byte[] signature = WalletEd25519.sign(sigStructure, seed(user));
        byte[] sign1 = cat(new byte[] {(byte) 0x84}, bstrHead(protectedHeader.length), protectedHeader,
                new byte[] {(byte) 0xa0}, bstrHead(payload.length), payload, bstrHead(64), signature);
        byte[] key = cat(new byte[] {(byte) 0xa4, 0x01, 0x01, 0x03, 0x27, 0x20, 0x06, 0x21, 0x58, 0x20}, pub(user));
        return new byte[][] {sign1, key};
    }

    static ObjectNode submitIntent(String user, String action, byte[] body) throws Exception {
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        IntentEnvelopeV1 envelope = new IntentEnvelopeV1(intentDomain(), action, accountId(user),
                new IntentEnvelopeV1.Owner(), nonce, System.currentTimeMillis() + 300_000, body);
        byte[][] cose = signData(user, envelope.encode());
        byte[] message = new PaymentsMessageV1.Owner(cose[0], cose[1]).encode();
        Hash32 intentId = GatewayIds.intentId(envelope.encode());
        ObjectNode request = JSON.createObjectNode();
        request.put("topic", AssetPaymentsContract.INTENT_TOPIC);
        request.put("bodyHex", HEX.formatHex(message));
        String response = post(app() + "messages", JSON.writeValueAsBytes(request), "application/json");
        ObjectNode out = JSON.createObjectNode();
        out.put("intentId", intentId.hex());
        out.put("submittedAtMs", System.currentTimeMillis());
        out.set("response", JSON.readTree(response));
        return out;
    }

    static void withdraw(String[] args) throws Exception {
        String user = args[0];
        int v = Integer.parseInt(args[1]);
        String recipientWallet = args.length > 4 ? args[4] : user;
        boolean base = args.length > 5 && args[5].equals("base");
        byte[] recipient = base ? new Address(baseAddress(recipientWallet)).getBytes() : rawAddress(recipientWallet);
        byte[] body = new PaymentsBodies.RequestWithdrawal(vaultId(v), recipient, new BigInteger(args[2]),
                new BigInteger(args[3])).encode();
        System.out.println(submitIntent(user, AssetPaymentsContract.REQUEST_WITHDRAWAL, body).toString());
    }

    /** {@code withdraw-many <vault> <amount> <vaultLovelace> <count> <user>...}: round-robin over the users. */
    static void withdrawMany(String[] args) throws Exception {
        int v = Integer.parseInt(args[0]);
        int count = Integer.parseInt(args[3]);
        String[] users = Arrays.copyOfRange(args, 4, args.length);
        long start = System.currentTimeMillis();
        for (int i = 0; i < count; i++) {
            String user = users[i % users.length];
            byte[] body = new PaymentsBodies.RequestWithdrawal(vaultId(v), rawAddress(user), new BigInteger(args[1]),
                    new BigInteger(args[2])).encode();
            System.out.println(submitIntent(user, AssetPaymentsContract.REQUEST_WITHDRAWAL, body).toString());
        }
        System.out.println("{\"submitted\":" + count + ",\"ms\":" + (System.currentTimeMillis() - start) + "}");
    }

    /**
     * {@code measure <firstSequence> <count> [timeoutS]}: polls the committed claims {@code firstSequence ..} once a
     * second until {@code count} of them are resolved, and reports each claim's latency from its reservation (the
     * reserving block's timestamp) to the first poll that saw it PAID, with p50, p95, max and the throughput.
     */
    static void measure(long first, int count, int timeoutS) throws Exception {
        Map<String, Long> paidSeen = new TreeMap<>();
        Map<String, ObjectNode> last = new TreeMap<>();
        long deadline = System.currentTimeMillis() + timeoutS * 1000L;
        while (System.currentTimeMillis() < deadline) {
            long total = SettlementQueries.decodeCount(query(SettlementQueries.CLAIM_COUNT, new byte[0]));
            for (long i = first; i < Math.min(total, first + count); i++) {
                byte[] id = query(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(i));
                String key = Hash32.of(id).hex();
                if (paidSeen.containsKey(key)) continue;
                ObjectNode claim = claimJson(Hash32.of(id));
                claim.put("sequence", i);
                last.put(key, claim);
                if (!claim.path("status").asText().equals("RESERVED")) paidSeen.put(key, System.currentTimeMillis());
            }
            if (paidSeen.size() >= count) break;
            Thread.sleep(1000);
        }
        List<Long> latencies = new ArrayList<>();
        long firstReserved = Long.MAX_VALUE;
        long lastPaid = 0;
        Map<String, Integer> statuses = new TreeMap<>();
        Map<String, Integer> txs = new TreeMap<>();
        for (Map.Entry<String, Long> entry : paidSeen.entrySet()) {
            ObjectNode claim = last.get(entry.getKey());
            long reserved = claim.path("reservedAtMs").asLong();
            latencies.add(entry.getValue() - reserved);
            firstReserved = Math.min(firstReserved, reserved);
            lastPaid = Math.max(lastPaid, entry.getValue());
            statuses.merge(claim.path("status").asText(), 1, Integer::sum);
            txs.merge(claim.path("resolvedTx").asText("-"), 1, Integer::sum);
        }
        latencies.sort(null);
        ObjectNode out = JSON.createObjectNode();
        out.put("requested", count);
        out.put("resolved", latencies.size());
        out.set("statuses", JSON.valueToTree(statuses));
        out.put("payoutTransactions", txs.size());
        out.set("claimsPerTransaction", JSON.valueToTree(txs.values()));
        if (!latencies.isEmpty()) {
            out.put("p50Ms", latencies.get((int) Math.ceil(0.50 * latencies.size()) - 1));
            out.put("p95Ms", latencies.get((int) Math.ceil(0.95 * latencies.size()) - 1));
            out.put("maxMs", latencies.get(latencies.size() - 1));
            out.put("minMs", latencies.get(0));
            long span = lastPaid - firstReserved;
            out.put("spanMs", span);
            out.put("claimsPerMinute", span <= 0 ? 0 : 60_000.0 * latencies.size() / span);
        }
        System.out.println(out);
    }

    // ------------------------------------------------------------------ a third-party relayer (D9)

    /**
     * A permissionless relayer with no node and no member key: it builds proof {@code Exit}s of the vault's
     * {@code EXIT_ELIGIBLE} claims from public data only (L1 outputs, committed claims and state proofs over the node
     * REST API, the live anchor's datum) with the gateway's public builder, and pays fees from its own wallet
     * ({@code thirdparty}). Without {@code submit} it only reports what it would relay.
     */
    static void thirdPartyExit(int v, boolean submit) throws Exception {
        org.yanoproject.x.assets.cardano.support.settlement.VaultPins pins = vaultPins(v);
        byte[] genesis = HEX.parseHex(chainGenesis());
        org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput anchorOut = null;
        org.yanoproject.x.assets.contracts.AnchorObservationV1.Anchored anchored = null;
        for (var out : outputs(scriptAddress(need("anchor.script-hash")))) {
            if (!out.quantityOf(pins.anchorToken()).equals(BigInteger.ONE) || out.inlineDatum().isEmpty()) continue;
            var datum = org.yanoproject.x.assets.contracts.GatewayDatums.acceptedAnchorV2(out.inlineDatum().get(),
                    genesis, ascii(APPLICATION), ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT));
            if (datum.isPresent()) {
                anchorOut = out;
                anchored = datum.get();
            }
        }
        if (anchored == null) throw new IllegalStateException("no live anchor");
        long height = anchored.height();
        byte[] root = anchored.stateRoot().bytes();
        var proofs = org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(height, root,
                (h, key) -> restProof(h, key));
        var statusProof = proofs.inclusion(ascii(STATUS_KEY)).orElseThrow(() -> new IllegalStateException("no status"));
        var status = org.yanoproject.x.assets.contracts.DomainStatusV1.decode(statusProof.value());
        var exitMode = outputs(need("exit.address")).stream()
                .filter(out -> out.quantityOf(pins.exitModeToken()).equals(BigInteger.ONE)).findFirst().orElseThrow();
        List<org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer.Candidate> candidates = new ArrayList<>();
        Map<Integer, List<Hash32>> paid = new TreeMap<>();
        long total = SettlementQueries.decodeCount(query(SettlementQueries.CLAIM_COUNT, new byte[0]));
        for (long i = 0; i < total; i++) {
            Hash32 id = Hash32.of(query(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(i)));
            var view = SettlementQueries.decodeClaim(id, query(SettlementQueries.CLAIM, id.bytes())).orElseThrow();
            if (!view.leaf().vaultId().equals(pins.vaultId())) continue;
            var claimStatus = view.status().status();
            if (claimStatus == org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus.RESERVED) {
                candidates.add(new org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer.Candidate(
                        view.leaf(), claimStatus));
            } else {
                paid.computeIfAbsent(id.bytes()[31] & 0x0f, ignored -> new ArrayList<>()).add(id);
            }
        }
        Map<Integer, org.yanoproject.x.assets.cardano.support.settlement.ShardMirror> mirrors = new TreeMap<>();
        Map<Integer, org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput> shardInputs = new TreeMap<>();
        for (var out : outputs(need("vault." + v + ".shard-address"))) {
            for (int shard = 0; shard < 16; shard++) {
                if (!out.quantityOf(pins.shardToken(shard)).equals(BigInteger.ONE)) continue;
                var mirror = org.yanoproject.x.assets.cardano.support.settlement.ShardMirror.of(shard,
                        paid.getOrDefault(shard, List.of()));
                var live = out.inlineDatum().flatMap(org.yanoproject.x.assets.contracts.GatewayDatums::shardDatum);
                if (live.isPresent() && mirror.matches(live.get().nullifierRoot())) {
                    mirrors.put(shard, mirror);
                    shardInputs.put(shard, out);
                }
            }
        }
        long now = System.currentTimeMillis();
        long t0 = Long.parseLong(need("genesis-time-ms"));
        long slotMs = slotLengthMs();
        long slot = (now - t0) / slotMs;
        long validFrom = slot - 60;
        var batches = org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer.plan(candidates, pins, exitMode,
                height, status, t0 + validFrom * slotMs, shard -> mirrors.getOrDefault(shard,
                        org.yanoproject.x.assets.cardano.support.settlement.ShardMirror.of(shard, List.of())));
        System.out.println("{\"anchorHeight\":" + height + ",\"reserved\":" + candidates.size() + ",\"eligibleBatches\":"
                + batches.size() + ",\"exitDelayMs\":" + status.exitDelayMs() + "}");
        if (!submit || batches.isEmpty()) return;
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        com.bloxbean.cardano.client.api.TransactionEvaluator evaluator = (cbor, utxos) ->
                backend.getTransactionService().evaluateTx(cbor);
        var refs = List.of(output(need("ref.vault." + v)), output(need("ref.shard." + v)));
        byte[] wallet = rawAddress("thirdparty");
        var funding = outputs(walletAddress("thirdparty")).stream().filter(out -> out.assets().isEmpty()
                && out.referenceScript().isEmpty()).sorted((a, b) -> b.lovelace().compareTo(a.lovelace())).limit(3)
                .toList();
        var custody = outputs(need("vault." + v + ".address")).stream()
                .filter(out -> org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder.accepted(out, pins))
                .toList();
        var batch = batches.getFirst();
        var context = new org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder.Context(pins, custody,
                shardInputs.get(batch.shardIndex()), anchorOut, exitMode, refs,
                new org.yanoproject.x.assets.cardano.support.settlement.PayoutTxBuilder.Funding(funding, wallet),
                validFrom, slot + Math.min(600, 120_000 / slotMs), pp, 8);
        var built = org.yanoproject.x.assets.cardano.support.settlement.ExitRelayer.build(context, batch, proofs,
                mirrors.get(batch.shardIndex()), evaluator);
        Transaction tx = Transaction.deserialize(built.cbor());
        byte[] signature = com.bloxbean.cardano.client.crypto.config.CryptoConfiguration.INSTANCE.getSigningProvider()
                .sign(built.txId().bytes(), seed("thirdparty"));
        tx.getWitnessSet().setVkeyWitnesses(List.of(
                new com.bloxbean.cardano.client.transaction.spec.VkeyWitness(pub("thirdparty"), signature)));
        byte[] signed = tx.serialize();
        String response = post(l1() + "tx/submit", signed, "application/cbor");
        state.setProperty("tx.third-party-exit-" + v + "-" + now, built.txId().hex());
        System.out.println("{\"submitted\":\"" + built.txId().hex() + "\",\"response\":" + response + ",\"claims\":\""
                + built.claimIds() + "\",\"shard\":" + batch.shardIndex() + ",\"fee\":" + built.fee()
                + ",\"bytes\":" + signed.length + "}");
    }

    // ------------------------------------------------------------------ the user's trustless way out (ADR-065 D16)

    record LiveAnchor(ResolvedOutput output, org.yanoproject.x.assets.contracts.AnchorObservationV1.Anchored anchored) {
    }

    static LiveAnchor liveAnchor() throws Exception {
        byte[] genesis = HEX.parseHex(chainGenesis());
        AssetId thread = AssetId.of(HEX.parseHex(need("anchor.policy-id")), HEX.parseHex(need("anchor.asset-name")));
        LiveAnchor live = null;
        for (var out : outputs(scriptAddress(need("anchor.script-hash")))) {
            if (!out.quantityOf(thread).equals(BigInteger.ONE) || out.inlineDatum().isEmpty()) continue;
            var datum = org.yanoproject.x.assets.contracts.GatewayDatums.acceptedAnchorV2(out.inlineDatum().get(),
                    genesis, ascii(APPLICATION), ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT));
            if (datum.isPresent()) live = new LiveAnchor(out, datum.get());
        }
        if (live == null) throw new UserExits.Refused("no live anchor of this chain on L1");
        return live;
    }

    static ResolvedOutput exitModeThread() throws Exception {
        return outputs(need("exit.address")).stream()
                .filter(out -> out.quantityOf(AssetId.of(HEX.parseHex(need("exit.policy-id")), new byte[0]))
                        .equals(BigInteger.ONE)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("no exit-mode thread on L1"));
    }

    static void exitModeStatus() throws Exception {
        UserExits.Mode mode = UserExits.mode(exitModeThread());
        System.out.println(mode.exit() ? "{\"mode\":\"EXIT\",\"frozenHeight\":" + mode.frozenHeight()
                + ",\"frozenRoot\":\"" + HEX.formatHex(mode.frozenRoot()) + "\",\"frozenAtMs\":" + mode.frozenAtMs()
                + "}"
                : "{\"mode\":\"NORMAL\"}");
    }

    /** The user's pure-ADA, key-locked outputs: the fee and collateral of a user's transaction. */
    static PayoutTxBuilder.Funding userFunding(String wallet) throws Exception {
        List<ResolvedOutput> funding = outputs(walletAddress(wallet)).stream().filter(out -> out.assets().isEmpty()
                && out.referenceScript().isEmpty()).sorted((a, b) -> b.lovelace().compareTo(a.lovelace())).limit(2)
                .toList();
        if (funding.isEmpty()) {
            throw new UserExits.Refused("wallet " + wallet + " holds no pure-ADA output for the fee");
        }
        return new PayoutTxBuilder.Funding(funding, rawAddress(wallet));
    }

    /**
     * The union mirror of one open-vault shard (ADR-065 D12), rebuilt from L1 history alone (ADR-059 D8g §7): every
     * id inserted since the shard's bootstrap, balance-exit escape nullifiers included, replayed to the live root.
     * When this L1 source cannot show the history, the committed claims of a node are the fallback (they do not show
     * escape nullifiers); either way the set must match the live shard root, or the command refuses.
     */
    static ShardMirror openShardMirror(int shard, ResolvedOutput shardInput) throws Exception {
        try {
            return l1ShardMirror(shard, shardInput);
        } catch (UserExits.Refused fromL1) {
            try {
                return nodeShardMirror(shard, shardInput);
            } catch (UserExits.Refused fromNode) {
                throw new UserExits.Refused(fromL1.getMessage() + "; and from the node's committed claims: "
                        + fromNode.getMessage());
            } catch (Exception nodeUnavailable) {
                throw fromL1;
            }
        }
    }

    /**
     * {@code shard-set <shard> [maxSteps]}: the open shard's paid ids, rebuilt from L1 history and checked against
     * its root, following at most {@code maxSteps} spends back (from the last verified set, when it is still on the
     * thread).
     */
    static void shardSet(int shard, int maxSteps) throws Exception {
        ShardMirror mirror = l1ShardMirror(shard, openShard(shard), maxSteps);
        System.out.println("{\"shard\":" + shard + ",\"root\":\"" + HEX.formatHex(mirror.root()) + "\",\"ids\":"
                + JSON.writeValueAsString(mirror.ids().stream().map(Hash32::hex).sorted().toList()) + "}");
    }

    static int maxShardSteps() {
        return Integer.parseInt(System.getenv().getOrDefault("GW_SHARD_MAX_STEPS", Integer.toString(
                org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.DEFAULT_MAX_STEPS)));
    }

    static ShardMirror l1ShardMirror(int shard, ResolvedOutput shardInput) {
        return l1ShardMirror(shard, shardInput, maxShardSteps());
    }

    /**
     * The rebuild, starting from the last set this tool verified for the shard ({@code $GW_DIR/shard-sets/}) when
     * that output is still on the thread and its ids fold to its root; otherwise from the bootstrap. The verified
     * result is saved for the next run.
     */
    static ShardMirror l1ShardMirror(int shard, ResolvedOutput shardInput, int maxSteps) {
        Path cache = dir.resolve("shard-sets").resolve(need("open.shard-policy-id") + "-" + shard + ".json");
        ShardMirror mirror = org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.rebuild(shard,
                HEX.parseHex(need("open.shard-policy-id")), new Address(need("open.shard-address")).getBytes(),
                shardInput, l1History(new Address(need("open.address")).getBytes(), shard), maxSteps,
                readCheckpoint(cache));
        try {
            ObjectNode saved = JSON.createObjectNode();
            saved.put("outpoint", shardInput.outpoint().txIdHex() + "#" + shardInput.outpoint().index());
            var ids = saved.putArray("ids");
            mirror.ids().stream().map(Hash32::hex).sorted().forEach(ids::add);
            Files.createDirectories(cache.getParent());
            Files.writeString(cache, JSON.writeValueAsString(saved));
        } catch (IOException unwritable) {
            // The cache only saves time; the next run walks from the bootstrap.
        }
        return mirror;
    }

    static Optional<org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.Checkpoint> readCheckpoint(
            Path cache) {
        try {
            JsonNode saved = JSON.readTree(Files.readString(cache));
            String[] outpoint = saved.path("outpoint").asText().split("#");
            java.util.Set<Hash32> ids = new java.util.HashSet<>();
            for (JsonNode id : saved.path("ids")) ids.add(Hash32.ofHex(id.asText()));
            return Optional.of(new org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.Checkpoint(
                    new ResolvedOutput.Outpoint(Hash32.ofHex(outpoint[0]), Integer.parseInt(outpoint[1])), ids));
        } catch (Exception absent) {
            return Optional.empty();
        }
    }

    /**
     * L1 history through the L1 node's {@code txs/{hash}/utxos} (inputs resolved, with their inline datums): the
     * shard thread input a transaction spent, and the ids it inserted, from its shard redeemer when the indexer
     * serves the transaction's CBOR ({@code GW_INDEXER}, a Blockfrost-compatible base with {@code txs/{hash}/cbor};
     * default {@code GW_L1}), otherwise from its vault continuations, which list the same ids.
     */
    static org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.L1 l1History(byte[] vaultAddress,
                                                                                      int shard) {
        return l1History(vaultAddress, shard, HEX.parseHex(need("open.shard-policy-id")));
    }

    /** {@link #l1History(byte[], int)} for the shard thread of {@code shardPolicy} (a dedicated vault's own). */
    static org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.L1 l1History(byte[] vaultAddress,
                                                                                      int shard,
                                                                                      byte[] shardPolicy) {
        AssetId token = AssetId.of(shardPolicy, new byte[] {(byte) shard});
        return out -> {
            try {
                JsonNode tx = JSON.readTree(get(l1() + "txs/" + out.outpoint().txIdHex() + "/utxos"));
                List<ResolvedOutput> inputs = new ArrayList<>();
                for (JsonNode input : tx.path("inputs")) inputs.add(resolved(input));
                if (inputs.isEmpty()) return Optional.empty();
                Optional<ResolvedOutput> previous = inputs.stream()
                        .filter(in -> in.quantityOf(token).equals(BigInteger.ONE)).findFirst();
                if (previous.isEmpty()) {
                    return Optional.of(new org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.Creation(
                            Optional.empty(), List.of()));
                }
                List<ResolvedOutput> outputs = new ArrayList<>();
                for (JsonNode output : tx.path("outputs")) outputs.add(resolved(output));
                List<Hash32> ids = txCbor(out.outpoint().txIdHex()).flatMap(cbor ->
                        org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.fromRedeemer(cbor,
                                previous.get().outpoint())).orElseGet(() ->
                        org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.fromContinuations(outputs,
                                vaultAddress, shard));
                return Optional.of(new org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.Creation(
                        previous, ids));
            } catch (Exception unavailable) {
                return Optional.empty();
            }
        };
    }

    /** Whether the indexer answered {@code txs/{hash}/cbor} at all; a 404 route is not asked again. */
    static boolean txCborServed = true;

    static Optional<byte[]> txCbor(String txHash) {
        if (!txCborServed) return Optional.empty();
        String base = System.getenv().getOrDefault("GW_INDEXER", l1());
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create((base.endsWith("/") ? base
                    : base + "/") + "txs/" + txHash + "/cbor")).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                txCborServed = false;
                return Optional.empty();
            }
            return Optional.of(HEX.parseHex(JSON.readTree(response.body()).path("cbor").asText()));
        } catch (Exception unavailable) {
            txCborServed = false;
            return Optional.empty();
        }
    }

    /** The fallback: the committed claims of every lane that are no longer RESERVED (no escape nullifiers). */
    static ShardMirror nodeShardMirror(int shard, ResolvedOutput shardInput) throws Exception {
        Hash32 openId = Hash32.ofHex(need("open.vault-id"));
        List<Hash32> paid = new ArrayList<>();
        long total = SettlementQueries.decodeCount(query(SettlementQueries.CLAIM_COUNT, new byte[0]));
        for (long i = 0; i < total; i++) {
            Hash32 id = Hash32.of(query(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(i)));
            if ((id.bytes()[31] & 0x0f) != shard) continue;
            var view = SettlementQueries.decodeClaim(id, query(SettlementQueries.CLAIM, id.bytes())).orElseThrow();
            boolean open = !view.leaf().vaultId().equals(vaultId(0)) && !view.leaf().vaultId().equals(vaultId(1));
            if (open && view.status().status() != org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus
                    .RESERVED) {
                paid.add(id);
            }
        }
        ShardMirror mirror = ShardMirror.of(shard, paid);
        var live = shardInput.inlineDatum().flatMap(org.yanoproject.x.assets.contracts.GatewayDatums::shardDatum)
                .orElseThrow(() -> new UserExits.Refused("open shard " + shard + " has no shard datum"));
        if (!mirror.matches(live.nullifierRoot())) {
            throw new UserExits.Refused("open shard " + shard + "'s live root is not explained by the "
                    + paid.size() + " committed paid ids of " + openId.hex() + " (a balance exit's escape nullifier"
                    + " is in no claim record)");
        }
        return mirror;
    }

    /** The lane asset of an open-vault lane id, from its committed registry entry (ADR-065 D2, D12). */
    static AssetId laneOfVault(Hash32 vaultId) throws Exception {
        byte[] answer = query(SettlementQueries.REGISTRY, vaultId.bytes());
        if (answer.length == 0) throw new UserExits.Refused("vault " + vaultId.hex() + " has no registry entry");
        org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1 entry;
        try {
            entry = org.yanoproject.x.assetpayments.contracts.PaymentsRecords.RegistryEntryV1.decode(answer);
        } catch (RuntimeException malformed) {
            throw new UserExits.Refused("the registry entry of " + vaultId.hex() + " does not decode");
        }
        if (!entry.vaultId().equals(vaultId) || entry.asset().isAda() || !laneId(entry.asset()).equals(vaultId)
                || !HEX.formatHex(entry.scriptHash()).equals(need("open.script-hash"))) {
            throw new UserExits.Refused("vault " + vaultId.hex() + " is not a lane of this open vault");
        }
        return entry.asset();
    }

    static ResolvedOutput openShard(int shard) throws Exception {
        AssetId token = AssetId.of(HEX.parseHex(need("open.shard-policy-id")), new byte[] {(byte) shard});
        return outputs(need("open.shard-address")).stream().filter(out -> out.quantityOf(token).equals(BigInteger.ONE))
                .findFirst().orElseThrow(() -> new UserExits.Refused("open shard " + shard + " is not on L1"));
    }

    record Window(long validFrom, long ttl, long validFromMs) {
    }

    static Window window() {
        long t0 = Long.parseLong(need("genesis-time-ms"));
        long slot = (System.currentTimeMillis() - t0) / slotLengthMs();
        long from = slot - 30;
        return new Window(from, slot + Math.min(600, 120_000 / slotLengthMs()), t0 + from * slotLengthMs());
    }

    static com.bloxbean.cardano.client.api.TransactionEvaluator evaluator(BFBackendService backend) {
        return (cbor, utxos) -> backend.getTransactionService().evaluateTx(cbor);
    }

    /** Signs with {@code wallet}'s key (the fee payer and, where needed, the refund or holder key) and submits. */
    static void signAndSubmit(String key, byte[] cbor, Hash32 txId, String wallet, boolean submit) throws Exception {
        Transaction tx = Transaction.deserialize(cbor);
        byte[] signature = com.bloxbean.cardano.client.crypto.config.CryptoConfiguration.INSTANCE.getSigningProvider()
                .sign(txId.bytes(), seed(wallet));
        tx.getWitnessSet().setVkeyWitnesses(List.of(
                new com.bloxbean.cardano.client.transaction.spec.VkeyWitness(pub(wallet), signature)));
        byte[] signed = tx.serialize();
        System.out.println("{\"" + key + "\":\"" + txId.hex() + "\",\"signer\":\"" + wallet + "\",\"bytes\":"
                + signed.length + ",\"submit\":" + submit + "}");
        if (!submit) return;
        String response = post(l1() + "tx/submit", signed, "application/cbor");
        state.setProperty("tx." + key + "-" + System.currentTimeMillis(), txId.hex());
        System.out.println("{\"submitted\":" + response + "}");
        if (!waitTx(txId.hex(), 90)) throw new IllegalStateException(key + " not confirmed: " + txId.hex());
        System.out.println("{\"confirmed\":\"" + txId.hex() + "\"}");
    }

    /** Runs a user exit; a refusal prints its reason and exits 3, and nothing is submitted. */
    static void refusing(UserExitAction action) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                action.run();
                return;
            } catch (PayoutTxBuilder.BuildException refused) {
                // A referenced output (above all the live anchor, which its leader may advance every block) can be
                // spent by a pending transaction between this tool's L1 read and the node's evaluation. Nothing was
                // submitted, so rebuild from a fresh read, a bounded number of times.
                String reason = String.valueOf(refused.getMessage());
                if (attempt < STALE_READ_ATTEMPTS && reason.contains("UTXO not found")) {
                    System.err.println("an input or reference was spent since it was read (" + reason
                            + "); rebuilding, attempt " + (attempt + 1) + " of " + STALE_READ_ATTEMPTS);
                    Thread.sleep(STALE_READ_BACKOFF_MS);
                    continue;
                }
                System.out.println("{\"refused\":" + JSON.writeValueAsString(reason) + "}");
                System.exit(3);
            }
        }
    }

    /** How often a user action is rebuilt when an output it read was spent before evaluation, and the pause. */
    static final int STALE_READ_ATTEMPTS = 4;
    static final long STALE_READ_BACKOFF_MS = 5_000;

    @FunctionalInterface
    interface UserExitAction {
        void run() throws Exception;
    }

    /** {@code exit-claim <claimId> <feeWallet> [submit]}: the permissionless lane Exit of one reserved claim. */
    static void exitClaim(Hash32 claimId, String feeWallet, boolean submit) throws Exception {
        refusing(() -> {
            ClaimView view = claimView(claimId);
            ClaimLeafV1 leaf = view.leaf();
            AssetId lane = view.lane();
            OptionalInt dedicated = dedicatedVault(leaf.vaultId());
            org.yanoproject.x.assets.cardano.support.settlement.VaultPins pins = dedicated.isPresent()
                    ? vaultPins(dedicated.getAsInt()) : openPins().lane(lane);
            ResolvedOutput exitMode = exitModeThread();
            UserExits.Mode mode = UserExits.mode(exitMode);
            ResolvedOutput reference;
            long anchorHeight;
            StateProof.Source proofs;
            if (mode.exit()) {
                reference = exitMode;
                anchorHeight = mode.frozenHeight();
                proofs = UserExits.frozenProofs(mode, GatewayDevnet::restProof);
            } else {
                LiveAnchor live = liveAnchor();
                reference = live.output();
                anchorHeight = live.anchored().height();
                proofs = org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(anchorHeight,
                        live.anchored().stateRoot().bytes(), GatewayDevnet::restProof);
            }
            int shard = claimId.bytes()[31] & 0x0f;
            ResolvedOutput shardInput = dedicated.isPresent() ? dedicatedShard(dedicated.getAsInt(), shard)
                    : openShard(shard);
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            List<ResolvedOutput> custody = outputs(dedicated.isPresent() ? need("vault." + dedicated.getAsInt()
                    + ".address") : need("open.address")).stream()
                    .filter(out -> PayoutTxBuilder.accepted(out, pins)).toList();
            Window w = window();
            // No fixed input cap: the smallest covering set (largest first) of all the custody, and the evaluated
            // budget and size decide; a claim that cannot fit is refused with the reason.
            var context = new PayoutTxBuilder.Context(pins, custody, shardInput, reference, exitMode,
                    dedicated.isPresent() ? dedicatedRefs(dedicated.getAsInt()) : List.of(output(need(
                    "ref.open.vault")), output(need("ref.open.shard"))), userFunding(feeWallet), w.validFrom(),
                    w.ttl(), pp, Math.max(1, custody.size()));
            // The mirror is checked only once the cheap preconditions passed, so a refusal names the real reason.
            boolean reserved = view.status() == org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus
                    .RESERVED;
            ShardMirror mirror = !reserved ? ShardMirror.of(shard, List.of()) : dedicated.isPresent()
                    ? dedicatedShardMirror(dedicated.getAsInt(), shard, shardInput)
                    : openShardMirror(shard, shardInput);
            System.out.println("{\"claim\":\"" + claimId.hex() + "\",\"lane\":\"" + lane + "\",\"recipient\":\""
                    + HEX.formatHex(leaf.recipient()) + "\",\"value\":\"" + leaf.value() + "\",\"vaultLovelace\":"
                    + leaf.vaultLovelace() + ",\"mode\":\"" + (mode.exit() ? "EXIT" : "NORMAL") + "\"}");
            var built = dedicated.isPresent() ? DedicatedUserExits.exitClaim(context, leaf, view.status(),
                    anchorHeight, proofs, mirror, w.validFromMs(), evaluator(backend))
                    : UserExits.exitClaim(context, leaf, view.status(), anchorHeight, proofs, mirror,
                    w.validFromMs(), evaluator(backend));
            signAndSubmit("exit-claim", built.cbor(), built.txId(), feeWallet, submit);
        });
    }

    /** A claim to exit: its leaf, its lane and its committed status. */
    record ClaimView(ClaimLeafV1 leaf, AssetId lane,
                     org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus status) {
    }

    /**
     * The claim from the saved snapshot ({@code GW_PROOFS=file:}), with no node: its leaf is the value of its saved
     * proof, its lane the saved unit checked by formula ({@code laneId(asset) == vaultId}), and it reads as RESERVED;
     * a claim already paid on L1 is refused by the shard set rebuilt from L1 history, and the scripts check the
     * proof. Otherwise the node's committed claim, its lane through the committed registry (never from its value, so
     * a credit-only lane withdrawal exits too).
     */
    static ClaimView claimView(Hash32 claimId) throws Exception {
        Optional<Snapshot> snapshot = snapshotSource();
        if (snapshot.isPresent()) {
            String unit = snapshot.get().claims().get(claimId.hex());
            JsonNode proof = snapshot.get().proofs().get(HEX.formatHex(concat(ascii(CLAIM_PREFIX), claimId.bytes())));
            if (unit == null || proof == null) {
                throw new UserExits.Refused("the snapshot holds no reserved claim " + claimId.hex());
            }
            ClaimLeafV1 leaf;
            try {
                leaf = ClaimLeafV1.decode(HEX.parseHex(proof.path("valueHex").asText()));
            } catch (RuntimeException malformed) {
                throw new UserExits.Refused("the snapshot's claim leaf of " + claimId.hex() + " does not decode");
            }
            OptionalInt saved = unit.startsWith("vault:") ? dedicatedIndex(unit.substring("vault:".length()))
                    : OptionalInt.empty();
            AssetId lane = saved.isPresent() ? asset(saved.getAsInt()) : unit(unit);
            boolean ownVault = saved.isPresent() ? vaultId(saved.getAsInt()).equals(leaf.vaultId())
                    : laneId(lane).equals(leaf.vaultId());
            if (!leaf.claimId().equals(claimId) || !ownVault) {
                throw new UserExits.Refused("the snapshot's lane of claim " + claimId.hex() + " is not its lane");
            }
            return new ClaimView(leaf, lane, org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus.RESERVED);
        }
        var view = SettlementQueries.decodeClaim(claimId, query(SettlementQueries.CLAIM, claimId.bytes()))
                .orElseThrow(() -> new UserExits.Refused("the node has no committed claim " + claimId.hex()));
        OptionalInt dedicated = dedicatedVault(view.leaf().vaultId());
        return new ClaimView(view.leaf(), dedicated.isPresent() ? asset(dedicated.getAsInt())
                : laneOfVault(view.leaf().vaultId()), view.status().status());
    }

    // ------------------------------------------------------------------ forced requests (ADR-059 D8g, ADR-065 D18)

    static ForcedRequests.Pins forcedPins() {
        return new ForcedRequests.Pins(HEX.parseHex(need("inbox.policy-id")), NETWORK_ID, MINT_WINDOW,
                ascii(FORCED_PREFIX), anchorPins(), HEX.parseHex(need("exit.policy-id")));
    }

    /** The applied forced inbox, derived as {@code derive} does and checked against the pinned policy. */
    static PlutusV3Script forcedInboxScript() throws IOException {
        List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(domain().bytes())));
        params.addAll(List.of(anchorParams()));
        params.addAll(List.of(PlutusData.bytes(HEX.parseHex(need("exit.policy-id"))),
                PlutusData.bytes(ascii(FORCED_PREFIX)), PlutusData.integer(MINT_WINDOW)));
        Program program = gateway("ForcedInboxValidator", params.toArray(PlutusData[]::new));
        if (!hash(program).equals(need("inbox.policy-id"))) throw new IllegalStateException("forced inbox drift");
        return JulcScriptAdapter.fromProgram(program);
    }

    static ForcedRequests.Context forcedContext(PayoutTxBuilder.Funding funding,
                                                com.bloxbean.cardano.client.api.model.ProtocolParams pp)
            throws IOException {
        Window w = window();
        return new ForcedRequests.Context(forcedPins(), Optional.of(forcedInboxScript()), List.of(), funding,
                w.validFrom(), w.ttl(), w.validFromMs(), Long.parseLong(need("genesis-time-ms"))
                + w.ttl() * slotLengthMs(), pp);
    }

    /** The drill wallet whose key is {@code keyHash}. */
    static String walletOf(byte[] keyHash) {
        return WALLETS.keySet().stream().filter(name -> Arrays.equals(keyHash(name), keyHash)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("key " + HEX.formatHex(keyHash) + " is no drill wallet's"));
    }

    /**
     * {@code forced-withdraw <holder>[=<accountIdHex>] <vaultIndex|name|unit> <amount|ALL> [requesterWallet]
     * [payoutWallet] [submit]}: the R1 request of a withdrawal from the holder's account, minted and signed by the
     * requester (default: the holder's wallet; another key's request is recorded {@code REJECTED(NOT_OWNER)}). After
     * an owner rotation the account keeps its id and the requester is the new key's wallet: name the account with
     * {@code =<accountIdHex>}. The claim pays the payout wallet's address (default: the requester's), printed before
     * anything is submitted.
     */
    static void forcedWithdraw(String[] rest) throws Exception {
        String holder = rest[0].contains("=") ? rest[0].substring(0, rest[0].indexOf('=')) : rest[0];
        byte[] account = rest[0].contains("=") ? holderAccount(rest[0].substring(rest[0].indexOf('=') + 1))
                : accountId(holder);
        // Only the deployment's dedicated vault indexes are indexes; anything else (a lane named "42" included) is a
        // lane token name or unit.
        Hash32 vault = rest[1].equals("0") || rest[1].equals("1") ? vaultId(Integer.parseInt(rest[1]))
                : laneId(unit(tokenUnit(rest[1])));
        Optional<BigInteger> amount = rest[2].equalsIgnoreCase("ALL") ? Optional.empty()
                : Optional.of(new BigInteger(rest[2]));
        boolean submit = rest[rest.length - 1].equals("submit");
        int named = submit ? rest.length - 1 : rest.length;
        String requester = named > 3 ? rest[3] : holder;
        String payout = named > 4 ? rest[4] : requester;
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        var minted = ForcedRequests.mint(forcedContext(userFunding(requester), pp),
                ForcedRequests.Request.withdrawal(account, vault, amount, rawAddress(payout), keyHash(requester)),
                evaluator(backend));
        System.out.println("{\"requestId\":\"" + minted.requestId().hex() + "\",\"request\":\""
                + minted.request().outpoint() + "\",\"accountId\":\"" + HEX.formatHex(account) + "\",\"vaultId\":\""
                + vault.hex() + "\",\"requester\":\"" + requester + "\",\"payTo\":\"" + walletAddress(payout)
                + "\",\"payToWallet\":\"" + payout + "\"}");
        signAndSubmit("forced-withdraw", minted.cbor(), minted.txId(), requester, submit);
    }

    /**
     * {@code forced-release <deposit tx#index> [requesterWallet] [submit]} (ADR-065 D18): the R1 request whose
     * {@code VaultId} field is the held open-vault deposit's {@code DepositId}, {@code ALL}, from its beneficiary's
     * account, minted and signed by the requester (default: the beneficiary's own wallet).
     */
    static void forcedRelease(String[] rest) throws Exception {
        ResolvedOutput deposit = output(rest[0]);
        Hash32 depositId = OpenVaultTxBuilder.depositId(openPins(), deposit);
        byte[] beneficiary = DepositDatumV1.decode(deposit.inlineDatum().orElseThrow(() ->
                new UserExits.Refused("the deposit has no inline datum"))).beneficiaryAccount();
        String requester = rest.length > 1 && !rest[1].equals("submit") ? rest[1]
                : WALLETS.keySet().stream().filter(name -> Arrays.equals(accountId(name), beneficiary)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("the beneficiary is no drill wallet's account"));
        boolean submit = rest[rest.length - 1].equals("submit");
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        var minted = ForcedRequests.mint(forcedContext(userFunding(requester), pp),
                ForcedRequests.Request.release(forcedPins(), beneficiary, depositId, keyHash(requester)),
                evaluator(backend));
        System.out.println("{\"requestId\":\"" + minted.requestId().hex() + "\",\"request\":\""
                + minted.request().outpoint() + "\",\"depositId\":\"" + depositId.hex() + "\",\"requester\":\""
                + requester + "\"}");
        signAndSubmit("forced-release", minted.cbor(), minted.txId(), requester, submit);
    }

    /**
     * {@code forced-burn <requestId> [feeWallet] [submit]} (R2): burns the request's token and refunds its lovelace to
     * the requester's key: with the record's inclusion proof under the live anchor's root (any node's, or a saved
     * snapshot), or, in exit mode, with the thread in {@code EXIT}. The fee payer defaults to the requester.
     */
    static void forcedBurn(String[] rest) throws Exception {
        Hash32 requestId = Hash32.ofHex(rest[0]);
        ForcedRequests.Pins pins = forcedPins();
        AssetId token = AssetId.of(pins.inboxPolicyId(), requestId.bytes());
        ResolvedOutput request = outputs(scriptAddress(need("inbox.policy-id"))).stream()
                .filter(out -> out.quantityOf(token).equals(BigInteger.ONE)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("request " + requestId.hex() + " is not at the inbox: it"
                        + " was burned, or never minted"));
        byte[] requester = org.yanoproject.x.assets.contracts.ForcedWithdrawalDatumV1.decode(request.inlineDatum()
                .orElseThrow()).orElseThrow(() -> new UserExits.Refused("the request's datum is malformed"))
                .requesterKeyHash();
        String feeWallet = rest.length > 1 && !rest[1].equals("submit") ? rest[1] : walletOf(requester);
        boolean submit = rest[rest.length - 1].equals("submit");
        ResolvedOutput thread = exitModeThread();
        ForcedRequests.BurnPath path;
        if (UserExits.mode(thread).exit()) {
            path = new ForcedRequests.InExitMode(thread);
        } else {
            LiveAnchor live = liveAnchor();
            path = new ForcedRequests.Recorded(live.output(),
                    org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(live.anchored().height(),
                            live.anchored().stateRoot().bytes(), GatewayDevnet::restProof));
        }
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        var burned = ForcedRequests.burn(forcedContext(userFunding(feeWallet), pp), List.of(request), path,
                evaluator(backend));
        System.out.println("{\"burned\":\"" + requestId.hex() + "\",\"refund\":" + burned.refund() + ",\"path\":\""
                + (path instanceof ForcedRequests.InExitMode ? "exit-mode" : "recorded") + "\"}");
        signAndSubmit("forced-burn", burned.cbor(), burned.txId(), feeWallet, submit);
    }

    // ------------------------------------------------------------------ EnterExitMode (ADR-059 D8g §3)

    static PlutusData[] anchorParams() {
        return new PlutusData[] {PlutusData.bytes(HEX.parseHex(need("anchor.policy-id"))),
                PlutusData.bytes(HEX.parseHex(need("anchor.asset-name"))),
                PlutusData.bytes(HEX.parseHex(need("anchor.script-hash"))),
                PlutusData.bytes(HEX.parseHex(chainGenesis())),
                PlutusData.bytes(ascii(APPLICATION)), PlutusData.bytes(ascii(COMMITMENT_PROFILE)),
                PlutusData.bytes(HEX.parseHex(FPRINT))};
    }

    static org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.Pins exitPins() {
        return new org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.Pins(
                HEX.parseHex(need("exit.policy-id")), HEX.parseHex(need("exit.script-hash")), anchorPins(),
                HEX.parseHex(need("inbox.policy-id")), HEARTBEAT, FORCED_DEADLINE, MAX_PAUSE, ascii(FORCED_PREFIX),
                ascii(STATUS_KEY), NETWORK_ID);
    }

    /** The applied exit-mode thread validator, derived as {@code derive} does and checked against the pinned hash. */
    static PlutusV3Script exitModeScript() throws IOException {
        List<PlutusData> params = new ArrayList<>(List.of(PlutusData.bytes(HEX.parseHex(need("exit.policy-id")))));
        params.addAll(List.of(anchorParams()));
        params.addAll(List.of(PlutusData.bytes(HEX.parseHex(need("inbox.policy-id"))), PlutusData.integer(HEARTBEAT),
                PlutusData.integer(FORCED_DEADLINE), PlutusData.integer(MAX_PAUSE),
                PlutusData.bytes(ascii(FORCED_PREFIX)), PlutusData.bytes(ascii(STATUS_KEY))));
        Program program = gateway("ExitModeThreadValidator", params.toArray(PlutusData[]::new));
        if (!hash(program).equals(need("exit.script-hash"))) throw new IllegalStateException("exit-mode script drift");
        return JulcScriptAdapter.fromProgram(program);
    }

    /**
     * {@code enter-exit-mode stale|paused|censored <tx#index> <feeWallet> [submit]} (ADR-059 D8g §3): the
     * permissionless EnterExitMode, signed by the fee wallet only. {@code paused} proves the anchored status leaf and
     * {@code censored} the absence of the request's record under the live anchor's root, from any node or a
     * snapshot saved at that anchor; a trigger that does not hold is refused with the time it would.
     */
    static void enterExitMode(String[] rest) throws Exception {
        refusing(() -> {
            String trigger = rest[0];
            int next = trigger.equals("censored") ? 2 : 1;
            String feeWallet = rest[next];
            boolean submit = rest.length > next + 1 && rest[next + 1].equals("submit");
            var pins = exitPins();
            ResolvedOutput thread = exitModeThread();
            LiveAnchor live = liveAnchor();
            long height = live.anchored().height();
            byte[] root = live.anchored().stateRoot().bytes();
            org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.Trigger chosen = switch (trigger) {
                case "stale" -> new org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.StaleAnchor();
                case "paused" -> new org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.ProlongedPause(
                        org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(height, root,
                                GatewayDevnet::restProof).inclusion(ascii(STATUS_KEY)));
                case "censored" -> {
                    ResolvedOutput request = output(rest[1]);
                    Hash32 requestId = org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.requestId(
                            pins, request);
                    yield new org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.CensoredRequest(
                            request, absence(height, root, pins.forcedKey(requestId)));
                }
                default -> throw new IllegalArgumentException("the trigger is stale, paused or censored <tx#index>");
            };
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.Context(pins, thread,
                    live.output(), Optional.of(exitModeScript()), List.of(), userFunding(feeWallet), w.validFrom(),
                    w.ttl(), w.validFromMs(), pp);
            var built = org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.build(context, chosen,
                    evaluator(backend));
            System.out.println("{\"trigger\":\"" + trigger + "\",\"frozenHeight\":" + built.frozen().frozenHeight()
                    + ",\"frozenRoot\":\"" + built.frozen().frozenRoot().hex() + "\",\"frozenAtMs\":"
                    + built.frozen().frozenAtMs() + ",\"fee\":" + built.fee() + "}");
            signAndSubmit("enter-exit-mode", built.cbor(), built.txId(), feeWallet, submit);
        });
    }

    // ------------------------------------------------------------------ the exit app's manifest

    /**
     * {@code exit-manifest <file>}: writes this deployment's {@code yano-x-exit-manifest/v1} for the exit app's
     * builder (examples/exit-app): the network, the chain identity, the anchor, exit-mode and inbox pins, the key
     * prefixes and profile, each dedicated vault, the open vault with the lanes this tool minted, and the CIP-113
     * vaults of the file {@code GW_CIP113_MANIFEST} names (see {@link #cip113Vaults}). It holds no seed, key or
     * credential; the builder re-derives every pinned script from these parameters at startup.
     */
    static void exitManifest(Path file) throws Exception {
        ObjectNode m = JSON.createObjectNode();
        m.put("format", "yano-x-exit-manifest/v1");
        m.put("networkId", NETWORK_ID);
        m.put("networkMagic", NETWORK_MAGIC);
        m.put("chainId", need("chain-id"));
        ObjectNode slots = m.putObject("slotConfig");
        slots.put("zeroTimeMs", Long.parseLong(need("genesis-time-ms")));
        slots.put("zeroSlot", 0);
        slots.put("slotLengthMs", slotLengthMs());
        ObjectNode chain = m.putObject("chain");
        chain.put("genesisId", chainGenesis());
        chain.put("applicationId", APPLICATION);
        chain.put("domainProfile", PROFILE_ID);
        chain.put("domainVersion", 1);
        chain.put("commitmentProfile", COMMITMENT_PROFILE);
        chain.put("formatFingerprint", FPRINT);
        chain.put("domainId", domain().hex());
        ObjectNode anchor = m.putObject("anchor");
        anchor.put("policyId", need("anchor.policy-id"));
        anchor.put("assetName", need("anchor.asset-name"));
        anchor.put("scriptHash", need("anchor.script-hash"));
        ObjectNode exit = m.putObject("exitMode");
        exit.put("policyId", need("exit.policy-id"));
        exit.put("scriptHash", need("exit.script-hash"));
        exit.put("address", need("exit.address"));
        exit.put("heartbeatTimeoutMs", HEARTBEAT);
        exit.put("forcedDeadlineMs", FORCED_DEADLINE);
        exit.put("maxPauseMs", MAX_PAUSE);
        ObjectNode inbox = m.putObject("forcedInbox");
        inbox.put("policyId", need("inbox.policy-id"));
        inbox.put("address", scriptAddress(need("inbox.policy-id")));
        inbox.put("maxMintWindowMs", MINT_WINDOW);
        // ADR-066 D8: the ledger's one key layout; this tool deploys a standalone ledger (no componentId).
        ProofKeyLayout layout = ProofKeyLayout.standalone();
        ObjectNode keys = m.putObject("keys");
        keys.put("claimPrefix", HEX.formatHex(layout.claimKeyPrefix()));
        keys.put("depositPrefix", HEX.formatHex(layout.depositKeyPrefix()));
        keys.put("exitPrefix", HEX.formatHex(layout.exitKeyPrefix()));
        keys.put("domainStatusKey", HEX.formatHex(layout.domainStatusKey()));
        keys.put("forcedPrefix", HEX.formatHex(layout.forcedKeyPrefix()));
        layout.componentId().ifPresent(id -> keys.put("componentId", id));
        ObjectNode profile = m.putObject("profile");
        profile.put("maxSettleBatch", 16);
        profile.put("maxExitBatch", 8);
        profile.put("exitDelayFloorMs", EXIT_DELAY_FLOOR);
        profile.put("exitDelayCeilingMs", EXIT_DELAY_CEILING);
        profile.put("shardBackend", need("shard-backend"));
        var dedicated = m.putArray("dedicatedVaults");
        Set<Integer> indexes = new HashSet<>();
        for (int v = 0; v < 2; v++) {
            if (!state.containsKey("vault." + v + ".script-hash")) continue;
            indexes.add(v);
            String p = "vault." + v + ".";
            ObjectNode vault = dedicated.addObject();
            vault.put("index", v);
            vault.put("unit", v == 0 ? "lovelace" : unitString(asset(v)));
            vault.put("vaultId", vaultId(v).hex());
            vault.put("scriptHash", need(p + "script-hash"));
            vault.put("address", need(p + "address"));
            vault.put("continuationFloor", Long.toString(FLOOR));
            ObjectNode shard = vault.putObject("shard");
            shard.put("policyId", need(p + "shard-policy-id"));
            shard.put("scriptHash", need(p + "shard-script-hash"));
            shard.put("address", need(p + "shard-address"));
            ObjectNode refs = vault.putObject("referenceScripts");
            refs.put("vault", need("ref.vault." + v));
            refs.put("shard", need("ref.shard." + v));
        }
        if (openVault()) {
            ObjectNode open = m.putObject("openVault");
            open.put("vaultId", need("open.vault-id"));
            open.put("backend", need("open.backend"));
            open.put("scriptHash", need("open.script-hash"));
            open.put("address", need("open.address"));
            open.put("exitDelegateHash", need("open.exit-delegate-hash"));
            open.put("continuationFloor", need("open.continuation-floor"));
            ObjectNode shard = open.putObject("shard");
            shard.put("policyId", need("open.shard-policy-id"));
            shard.put("scriptHash", need("open.shard-script-hash"));
            shard.put("address", need("open.shard-address"));
            ObjectNode refs = open.putObject("referenceScripts");
            refs.put("vault", need("ref.open.vault"));
            refs.put("shard", need("ref.open.shard"));
            refs.put("delegate", need("ref.open.delegate"));
            var lanes = open.putArray("lanes");
            for (String key : new TreeMap<>(state).keySet().stream().map(Object::toString)
                    .filter(k -> k.startsWith("newtoken.")).toList()) {
                String unit = state.getProperty(key);
                lanes.addObject().put("unit", unit).put("laneId", laneId(unit(unit)).hex());
            }
        }
        m.set("cip113Vaults", cip113Vaults(indexes));
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(m) + "\n");
        Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        System.out.println("{\"file\":" + JSON.writeValueAsString(file.toString()) + "}");
    }

    /**
     * The CIP-113 vault entries of the file {@code GW_CIP113_MANIFEST} names, as {@code Cip113Devnet
     * exit-manifest-vault} writes them: one entry or a list. Without the variable there are none. Each entry must be
     * a vault of this deployment's domain (its vault id is {@code vaultId(domain, unit, ordinal)}: a vault deployed
     * for another domain is refused here, as the builder would refuse it) and its index must be unused.
     */
    static ArrayNode cip113Vaults(Set<Integer> indexes) throws Exception {
        ArrayNode out = JSON.createArrayNode();
        String from = System.getenv("GW_CIP113_MANIFEST");
        if (from == null || from.isBlank()) return out;
        JsonNode read = JSON.readTree(Files.readString(Path.of(from)));
        List<JsonNode> entries = new ArrayList<>();
        if (read.isArray()) read.forEach(entries::add);
        else entries.add(read);
        for (JsonNode entry : entries) {
            if (!entry.isObject() || !entry.path("index").canConvertToInt()) {
                throw new IllegalArgumentException(from + ": a CIP-113 vault entry is an object with an index");
            }
            int index = entry.path("index").asInt();
            if (!indexes.add(index)) {
                throw new IllegalArgumentException(from + ": CIP-113 vault index " + index + " is already used");
            }
            Hash32 expected = GatewayIds.vaultId(domain(), unit(entry.path("unit").asText()),
                    entry.path("ordinal").asLong());
            if (!expected.hex().equals(entry.path("vaultId").asText())) {
                throw new IllegalStateException(from + ": CIP-113 vault " + index + " is not a vault of this"
                        + " deployment's domain " + domain().hex() + " (its vault id is not vaultId(domain, unit,"
                        + " ordinal) = " + expected.hex() + "): export the entry of a CIP-113 vault deployed for"
                        + " this domain");
            }
            out.add(entry);
        }
        return out;
    }

    // ------------------------------------------------------------------ frozen-root proof availability (D8g §7)

    /** A saved proof snapshot: the node's proof envelopes at one {@code (height, root)}, by key hex. */
    record Snapshot(long height, String stateRoot, Map<String, JsonNode> proofs, Map<String, String> claims) {
    }

    static Optional<Snapshot> snapshot;

    /** The snapshot named by {@code GW_PROOFS=file:<path>}, read once; empty when the proofs come from a node. */
    static Optional<Snapshot> snapshotSource() throws IOException {
        String source = System.getenv().getOrDefault("GW_PROOFS", "");
        if (!source.startsWith("file:")) return Optional.empty();
        if (snapshot == null) {
            JsonNode file = JSON.readTree(Files.readString(Path.of(source.substring("file:".length()))));
            if (file.path("version").asInt() != 1) throw new IllegalStateException("not a frozen-snapshot file");
            Map<String, JsonNode> proofs = new TreeMap<>();
            file.path("proofs").fields().forEachRemaining(entry -> proofs.put(entry.getKey(), entry.getValue()));
            Map<String, String> claims = new TreeMap<>();
            file.path("claims").fields().forEachRemaining(entry -> claims.put(entry.getKey(),
                    entry.getValue().asText()));
            snapshot = Optional.of(new Snapshot(file.path("height").asLong(), file.path("stateRoot").asText(), proofs,
                    claims));
        }
        return snapshot;
    }

    /**
     * {@code frozen-snapshot <file> <user>[=<accountIdHex>][,...] <name|unit|vault:N|request:tx#ix>...} (ADR-059 D8g
     * §7):
     * saves, while a node still serves them, every proof the users' exits need at the frozen root (in exit mode) or at
     * the live anchor (before; it serves exit mode only if that anchor is the one frozen, so take it again after each
     * anchor):
     * <ul>
     *   <li>the domain status leaf;</li>
     *   <li>always, in every vault of the deployment (the open vault and each dedicated vault): the claims reserved
     *       to a user's key (network and payment credential) and the record, or its absence, of each deposit
     *       refundable to a user's key;</li>
     *   <li>for each named dedicated vault ({@code vault:0}, {@code vault:1}): each holder's exit leaf and the record
     *       of every deposit at the vault address, for {@code accept-proved};</li>
     *   <li>for each named open-vault lane: each holder's exit leaf and the record of every outstanding deposit of
     *       the lane ({@code FrozenSnapshotPlan} names every key);</li>
     *   <li>the holder is the user's own account unless {@code =<accountIdHex>} names it (an owner rotation keeps
     *       the account id and changes the key);</li>
     *   <li>for each {@code request:tx#ix}, the record of that pending forced request ({@code ap/forced/<id>}, the id
     *       read from its inbox token), whose absence {@code enter-exit-mode censored} proves.</li>
     * </ul>
     * Each proof is fetched once and that exact envelope is verified (key, height, root, and its inclusion or absence)
     * before it is kept. If any requested proof cannot be fetched or verified, nothing is written and an existing file
     * is left as it was.
     */
    static void frozenSnapshot(Path file, String[] users, String[] targets) throws Exception {
        if (snapshotSource().isPresent()) {
            throw new UserExits.Refused("frozen-snapshot reads a node's proofs: unset GW_PROOFS=file:");
        }
        UserExits.Mode mode = UserExits.mode(exitModeThread());
        long height;
        byte[] root;
        if (mode.exit()) {
            height = mode.frozenHeight();
            root = mode.frozenRoot();
        } else {
            LiveAnchor live = liveAnchor();
            height = live.anchored().height();
            root = live.anchored().stateRoot().bytes();
        }
        ObjectNode proofs = JSON.createObjectNode();
        ObjectNode claims = JSON.createObjectNode();
        ObjectNode requests = JSON.createObjectNode();
        int[] counts = new int[2];
        SnapshotSaver save = (key, what) -> {
            if (proofs.has(HEX.formatHex(key))) {
                return "PRESENT".equals(proofs.get(HEX.formatHex(key)).path("presence").asText());
            }
            Optional<JsonNode> envelope;
            try {
                envelope = proofEnvelope(height, key);
            } catch (Exception unavailable) {
                envelope = Optional.empty();
            }
            if (envelope.isEmpty()) {
                throw new UserExits.Refused("the proof node did not serve the proof of " + what + " at height "
                        + height + "; nothing was written (" + file + " is unchanged): retry, or ask another node");
            }
            boolean present = verifiedPresence(envelope.get(), height, root, key).orElseThrow(() ->
                    new UserExits.Refused("the proof of " + what + " served at height " + height + " is not of its key"
                            + " under root " + HEX.formatHex(root) + "; nothing was written (" + file + " is"
                            + " unchanged)"));
            proofs.set(HEX.formatHex(key), envelope.get());
            counts[present ? 0 : 1]++;
            return present;
        };
        if (!save.save(ascii(STATUS_KEY), "the domain status leaf")) {
            throw new UserExits.Refused("the domain status leaf is absent at height " + height + ": not this chain");
        }
        List<String> lanes = new ArrayList<>();
        List<Integer> vaults = new ArrayList<>();
        List<String> pending = new ArrayList<>();
        for (String target : targets) {
            if (target.startsWith("request:")) {
                pending.add(target.substring("request:".length()));
            } else if (target.startsWith("vault:")) {
                OptionalInt index = dedicatedIndex(target.substring("vault:".length()));
                if (index.isEmpty() || !state.containsKey("vault." + index.getAsInt() + ".script-hash")) {
                    throw new UserExits.Refused(target + " names no dedicated vault of this deployment; nothing was"
                            + " written");
                }
                vaults.add(index.getAsInt());
            } else {
                lanes.add(target);
            }
        }
        if (!lanes.isEmpty() && !openVault()) {
            throw new UserExits.Refused("lanes " + lanes + " are open-vault lanes, and this deployment has no open"
                    + " vault; nothing was written");
        }
        // Pending forced requests: the domain's exit pins, with or without an open vault.
        var exitPins = exitPins();
        for (String outpoint : pending) {
            Hash32 requestId = org.yanoproject.x.assets.cardano.support.settlement.EnterExitMode.requestId(exitPins,
                    output(outpoint));
            boolean recorded = save.save(exitPins.forcedKey(requestId), "forced request " + requestId);
            requests.put(requestId.hex(), recorded ? "RECORDED" : "ABSENT");
        }
        List<org.yanoproject.x.assets.cardano.support.settlement.FrozenSnapshotPlan.Holder> holders =
                new ArrayList<>();
        for (String entry : users) {
            String user = entry.contains("=") ? entry.substring(0, entry.indexOf('=')) : entry;
            byte[] holder = entry.contains("=") ? holderAccount(entry.substring(entry.indexOf('=') + 1))
                    : accountId(user);
            holders.add(new org.yanoproject.x.assets.cardano.support.settlement.FrozenSnapshotPlan.Holder(
                    keyHash(user), holder));
        }
        // Holder claims and refundable deposits are found in every vault of the deployment, named or not; only the
        // exit leaves and the other depositors' backing deposits need a lane or vault target.
        List<Integer> deployed = new ArrayList<>();
        for (int v = 0; v < 2; v++) if (state.containsKey("vault." + v + ".script-hash")) deployed.add(v);
        List<ClaimLeafV1> reserved = new ArrayList<>();
        if (!holders.isEmpty() || !vaults.isEmpty() || !lanes.isEmpty()) {
            long total = SettlementQueries.decodeCount(query(SettlementQueries.CLAIM_COUNT, new byte[0]));
            for (long i = 0; i < total; i++) {
                Hash32 id = Hash32.of(query(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(i)));
                var view = SettlementQueries.decodeClaim(id, query(SettlementQueries.CLAIM, id.bytes())).orElseThrow();
                if (view.status().status() == org.yanoproject.x.assets.contracts.SettlementRecords.ClaimStatus
                        .RESERVED) {
                    reserved.add(view.leaf());
                }
            }
        }
        // ADR-059 D8f-D9: every dedicated vault's holder claims (remembered as vault:<v>) and refundable deposits;
        // a named vault's exit leaves and the record of every deposit at its address.
        for (int v : deployed) {
            for (var planned : org.yanoproject.x.assets.cardano.support.settlement.FrozenSnapshotPlan.dedicated(
                    vaultPins(v), ascii(EXIT_PREFIX), holders, reserved, outputs(need("vault." + v + ".address")),
                    vaults.contains(v))) {
                if (save.save(planned.key(), planned.what()) && planned.claim().isPresent()) {
                    claims.put(planned.claim().get().claimId().hex(), "vault:" + v);
                }
            }
        }
        // ADR-065 D16: the holders' open-vault claims (with their lanes) and refundable deposits whenever there is an
        // open vault; the named lanes' exit leaves and every outstanding deposit of a named lane.
        if (openVault()) {
            List<ClaimLeafV1> openClaims = reserved.stream().filter(leaf -> dedicatedVault(leaf.vaultId()).isEmpty())
                    .toList();
            for (var planned : org.yanoproject.x.assets.cardano.support.settlement.FrozenSnapshotPlan.openVault(
                    openPins(), holders, lanes.stream().map(lane -> unit(tokenUnit(lane))).toList(), openClaims,
                    outputs(need("open.address")))) {
                if (save.save(planned.key(), planned.what()) && planned.claim().isPresent()) {
                    ClaimLeafV1 leaf = planned.claim().get();
                    claims.put(leaf.claimId().hex(), unitString(laneOfVault(leaf.vaultId())));
                }
            }
        }
        ObjectNode out = JSON.createObjectNode();
        out.put("version", 1);
        out.put("mode", mode.exit() ? "EXIT" : "ANCHORED");
        out.put("height", height);
        out.put("stateRoot", HEX.formatHex(root));
        out.set("proofs", proofs);
        out.set("claims", claims);
        out.set("requests", requests);
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temporary, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(out));
        Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        System.out.println("{\"file\":" + JSON.writeValueAsString(file.toString()) + ",\"mode\":\""
                + (mode.exit() ? "EXIT" : "ANCHORED") + "\",\"height\":" + height + ",\"present\":" + counts[0]
                + ",\"absent\":" + counts[1] + ",\"claims\":" + claims.size() + ",\"requests\":"
                + JSON.writeValueAsString(requests) + "}");
    }

    /**
     * Verifies one fetched proof envelope exactly as served: PRESENT is true when it is the inclusion proof of
     * {@code key} at {@code height} reconstructing {@code root}; ABSENT is false when it proves {@code key} absent
     * under {@code root}; anything else is empty.
     */
    static Optional<Boolean> verifiedPresence(JsonNode envelope, long height, byte[] root, byte[] key) {
        try {
            String presence = envelope.path("presence").asText();
            if ("PRESENT".equals(presence)) {
                return nativeProof(envelope, height).filter(proof -> org.yanoproject.x.assets.cardano.support
                        .settlement.NodeStateProofs.proves(proof, height, root, key)).map(proof -> true);
            }
            if ("ABSENT".equals(presence)) {
                if (envelope.has("committedHeight") && envelope.path("committedHeight").asLong() != height) {
                    return Optional.empty();
                }
                var proof = org.yanoproject.x.client.AppChainClient.decodeProofEnvelope(
                        JSON.writeValueAsString(envelope));
                var absence = org.yanoproject.x.client.MpfProofConverter.convertAbsence(proof);
                return UserExits.provesAbsent(absence, key, root) ? Optional.of(false) : Optional.empty();
            }
            return Optional.empty();
        } catch (Exception malformed) {
            return Optional.empty();
        }
    }

    /** A 28-byte account id in hex, as {@code account-id <user>} prints it. */
    static byte[] holderAccount(String hex) {
        byte[] id = HEX.parseHex(hex);
        if (id.length != 28) throw new IllegalArgumentException("an account id is 28 bytes of hex");
        return id;
    }

    @FunctionalInterface
    interface SnapshotSaver {
        /** Fetches once, verifies and keeps the proof of {@code key}, or throws; true when it proves it present. */
        boolean save(byte[] key, String what) throws Exception;
    }

    /**
     * {@code balance-exit <name|unit> <user> [holderAccountIdHex] [submit]} (EXIT): the whole balance of one lane of
     * the account {@code holderAccountIdHex} (default: the user's own account), signed by the user's key, which must be
     * the proved leaf's holder key. After an owner rotation the account id stays and the key changes, so name the
     * account.
     */
    static void balanceExit(String token, String user, Optional<byte[]> holderAccount, boolean submit)
            throws Exception {
        if (dedicatedIndex(token).isPresent()) {
            dedicatedBalanceExit(dedicatedIndex(token).getAsInt(), user, holderAccount, submit);
            return;
        }
        refusing(() -> {
            AssetId lane = unit(tokenUnit(token));
            ResolvedOutput exitMode = exitModeThread();
            UserExits.Mode mode = UserExits.mode(exitMode);
            if (!mode.exit()) {
                throw new UserExits.Refused("balance-exit runs only after the domain entered exit mode, and the"
                        + " exit-mode thread is NORMAL: withdraw, or exit-claim a matured reserved claim, instead");
            }
            OpenVaultPins pins = openPins();
            byte[] holder = holderAccount.orElseGet(() -> accountId(user));
            int shard = UserExits.balanceExitShard(pins, lane, holder);
            ResolvedOutput shardInput = openShard(shard);
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new OpenVaultTxBuilder.Context(pins, exitMode, Optional.empty(),
                    List.of(output(need("ref.open.vault")), output(need("ref.open.delegate")),
                            output(need("ref.open.shard"))), userFunding(user), w.validFrom(), w.ttl(), pp,
                    delegateRewardBalance());
            List<ResolvedOutput> custody = outputs(need("open.address"));
            var built = UserExits.balanceExit(context, lane, holder, keyHash(user), rawAddress(user), custody,
                    shardInput, openShardMirror(shard, shardInput), UserExits.frozenProofs(mode,
                            GatewayDevnet::restProof), Math.max(1, custody.size()), evaluator(backend));
            signAndSubmit("balance-exit", built.cbor(), built.txId(), user, submit);
        });
    }

    /**
     * {@code accept-proved <name|unit> <feeWallet> [submit]} (ADR-059 D8f): the permissionless proved Accept of up to
     * twelve outstanding deposits of the lane whose records the proof source shows {@code CREDITED}: under the frozen
     * root in exit mode (no anchor referenced), else under the live anchor's root. It turns them into lane custody, so
     * a balance exit is not short of custody with the operators offline. Only the fee wallet signs.
     */
    static void acceptProved(String token, String feeWallet, boolean submit) throws Exception {
        refusing(() -> {
            OptionalInt dedicated = dedicatedIndex(token);
            AssetId lane = dedicated.isPresent() ? asset(dedicated.getAsInt()) : unit(tokenUnit(token));
            VaultPins pins = dedicated.isPresent() ? vaultPins(dedicated.getAsInt()) : openPins().lane(lane);
            String address = dedicated.isPresent() ? need("vault." + dedicated.getAsInt() + ".address")
                    : need("open.address");
            ResolvedOutput exitMode = exitModeThread();
            UserExits.Mode mode = UserExits.mode(exitMode);
            ResolvedOutput anchor = null;
            StateProof.Source proofs;
            if (mode.exit()) {
                proofs = UserExits.frozenProofs(mode, GatewayDevnet::restProof);
            } else {
                LiveAnchor live = liveAnchor();
                anchor = live.output();
                proofs = org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.at(
                        live.anchored().height(), live.anchored().stateRoot().bytes(), GatewayDevnet::restProof);
            }
            List<ResolvedOutput> credited = new ArrayList<>();
            for (ResolvedOutput out : outputs(address)) {
                if (credited.size() == org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.MAX_PROVED
                        || !org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.depositShaped(out,
                        pins)) {
                    continue;
                }
                byte[] key = org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.depositKey(pins,
                        org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.depositId(pins,
                                out.outpoint()));
                boolean isCredited = proofs.inclusion(key).map(proof -> {
                    try {
                        return DepositRecordV1.decode(proof.value()).status() == DepositRecordV1.Status.CREDITED;
                    } catch (RuntimeException malformed) {
                        return false;
                    }
                }).orElse(false);
                if (isCredited) credited.add(out);
            }
            if (credited.isEmpty()) {
                throw new UserExits.Refused("no outstanding deposit of lane " + lane + " has a CREDITED record this"
                        + " proof source can prove");
            }
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.Context(pins,
                    anchor, exitMode, dedicated.isPresent() ? dedicatedRefs(dedicated.getAsInt()).subList(0, 1)
                    : List.of(output(need("ref.open.vault"))), userFunding(feeWallet), w.validFrom(), w.ttl(), pp);
            // Like the deposit acceptor: halve the batch on a per-transaction limit or short funding.
            var evaluator = evaluator(backend);
            org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.Built built = null;
            int size = credited.size();
            while (built == null) {
                try {
                    built = dedicated.isPresent() ? DedicatedUserExits.acceptProved(context, credited.subList(0, size),
                            proofs, evaluator) : UserExits.acceptProved(context, credited.subList(0, size), proofs,
                            evaluator);
                } catch (PayoutTxBuilder.LimitExceeded | PayoutTxBuilder.FundingShort tooLarge) {
                    if (size == 1) throw tooLarge;
                    size = size / 2;
                }
            }
            System.out.println("{\"lane\":\"" + lane + "\",\"deposits\":" + size + ",\"credited\":"
                    + credited.size() + ",\"mode\":\"" + (mode.exit() ? "EXIT" : "NORMAL") + "\"}");
            signAndSubmit("accept-proved", built.cbor(), built.txId(), feeWallet, submit);
        });
    }

    /**
     * {@code consolidate <name|unit> <feeWallet> [maxInputs] [submit]} (EXIT): merges up to {@code maxInputs}
     * (default 8) of the lane's smallest accepted custody outputs into one, so a balance exit refused for fragmented
     * custody fits. Permissionless: only the fee wallet signs.
     */
    static void consolidate(String token, String feeWallet, int maxInputs, boolean submit) throws Exception {
        if (dedicatedIndex(token).isPresent()) {
            dedicatedConsolidate(dedicatedIndex(token).getAsInt(), feeWallet, maxInputs, submit);
            return;
        }
        refusing(() -> {
            AssetId lane = unit(tokenUnit(token));
            ResolvedOutput exitMode = exitModeThread();
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new OpenVaultTxBuilder.Context(openPins(), exitMode, Optional.empty(),
                    List.of(output(need("ref.open.vault")), output(need("ref.open.delegate"))), userFunding(feeWallet),
                    w.validFrom(), w.ttl(), pp, delegateRewardBalance());
            var built = UserExits.consolidate(context, lane, outputs(need("open.address")), maxInputs,
                    evaluator(backend));
            System.out.println("{\"lane\":\"" + lane + "\",\"merged\":" + built.resolvedInputs().stream()
                    .filter(in -> in.sameAddress(context.pins().address())).count() + "}");
            signAndSubmit("consolidate", built.cbor(), built.txId(), feeWallet, submit);
        });
    }

    /** {@code refund-uncredited|refund-absent <tx#index> [submit]} (EXIT), signed by the deposit's refund key. */
    static void refundExitMode(String outpoint, boolean absent, boolean submit) throws Exception {
        refusing(() -> {
            ResolvedOutput exitMode = exitModeThread();
            UserExits.Mode mode = UserExits.mode(exitMode);
            String action = absent ? "refund-absent" : "refund-uncredited";
            if (!mode.exit()) {
                throw new UserExits.Refused(action + " runs only after the domain entered exit mode, and the"
                        + " exit-mode thread is NORMAL: a released deposit leaves through refund-released instead");
            }
            ResolvedOutput deposit = output(outpoint);
            OpenVaultTxBuilder.RefundPins refund = OpenVaultTxBuilder.refundPins(deposit.inlineDatum().orElseThrow(() ->
                    new UserExits.Refused("the output has no inline datum")));
            OptionalInt dedicated = dedicatedVaultAt(deposit);
            if (dedicated.isPresent()) {
                dedicatedRefund(dedicated.getAsInt(), deposit, refund, mode, absent, submit);
                return;
            }
            OpenVaultPins pins = openPins();
            String wallet = WALLETS.keySet().stream().filter(name -> Arrays.equals(keyHash(name),
                    refund.refundKeyHash())).findFirst().orElseThrow(() ->
                    new UserExits.Refused("the deposit's refund key is no drill wallet's key"));
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new OpenVaultTxBuilder.Context(pins, exitMode, Optional.empty(),
                    List.of(output(need("ref.open.vault")), output(need("ref.open.delegate"))), userFunding(wallet),
                    w.validFrom(), w.ttl(), pp, delegateRewardBalance());
            OpenVaultTxBuilder.Built built = absent
                    ? UserExits.refundAbsent(context, deposit, frozenAbsence(mode,
                            OpenVaultTxBuilder.depositKey(pins, deposit)), evaluator(backend))
                    : UserExits.refundUncredited(context, deposit, UserExits.frozenProofs(mode,
                            GatewayDevnet::restProof), evaluator(backend));
            signAndSubmit(action, built.cbor(), built.txId(), wallet, submit);
        });
    }

    /** The node's non-membership proof of {@code key} at the frozen height, if it serves one of the frozen root. */
    static Optional<org.yanoproject.x.proofs.MpfNormalizedNonMembershipProof> frozenAbsence(UserExits.Mode mode,
                                                                                          byte[] key) {
        return absence(mode.frozenHeight(), mode.frozenRoot(), key);
    }

    /** The source's non-membership proof of {@code key} at {@code height}, if it is one of {@code root}. */
    static Optional<org.yanoproject.x.proofs.MpfNormalizedNonMembershipProof> absence(long height, byte[] root,
                                                                                    byte[] key) {
        try {
            Optional<JsonNode> envelope = proofEnvelope(height, key);
            if (envelope.isEmpty()) return Optional.empty();
            var proof = org.yanoproject.x.client.AppChainClient.decodeProofEnvelope(JSON.writeValueAsString(
                    envelope.get()));
            if (proof.presence() != org.yanoproject.x.client.AppChainClient.ProofPresence.ABSENT
                    || !proof.stateRootHex().equals(HEX.formatHex(root))) {
                return Optional.empty();
            }
            return Optional.of(org.yanoproject.x.client.MpfProofConverter.convertAbsence(proof));
        } catch (Exception unavailable) {
            return Optional.empty();
        }
    }

    /**
     * The proof envelope of {@code key} at {@code height}, exactly as a node's {@code chains/{chainId}/state/proof}
     * answers it (a node hosting several chains serves no unscoped route): from the proof node, or from the
     * {@code frozen-snapshot} file named by {@code GW_PROOFS=file:<path>} (only for the height it was saved at).
     * Nothing here is trusted: every caller checks the root, and the scripts check again.
     */
    static Optional<JsonNode> proofEnvelope(long height, byte[] key) throws Exception {
        Optional<Snapshot> snapshot = snapshotSource();
        if (snapshot.isPresent()) {
            if (snapshot.get().height() != height) return Optional.empty();
            return Optional.ofNullable(snapshot.get().proofs().get(HEX.formatHex(key)));
        }
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(proofNode() + "chains/"
                + need("chain-id") + "/state/proof/" + HEX.formatHex(key) + "?height=" + height)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200 ? Optional.of(JSON.readTree(response.body())) : Optional.empty();
    }

    // ------------------------------------------------------------------ dedicated vaults' ways out (ADR-059 D8f-D9)

    /** The dedicated vault (0 or 1) of this deployment whose vault id is {@code vaultId}, if any. */
    static OptionalInt dedicatedVault(Hash32 vaultId) {
        for (int v = 0; v < 2; v++) {
            if (state.containsKey("vault." + v + ".script-hash") && vaultId(v).equals(vaultId)) {
                return OptionalInt.of(v);
            }
        }
        return OptionalInt.empty();
    }

    /** A command's vault argument that names a dedicated vault by its index, {@code 0} or {@code 1}. */
    static OptionalInt dedicatedIndex(String arg) {
        return arg.matches("[01]") ? OptionalInt.of(Integer.parseInt(arg)) : OptionalInt.empty();
    }

    /** The dedicated vault whose exact address holds {@code out}, if any. */
    static OptionalInt dedicatedVaultAt(ResolvedOutput out) {
        for (int v = 0; v < 2; v++) {
            if (state.containsKey("vault." + v + ".address")
                    && out.sameAddress(new Address(need("vault." + v + ".address")).getBytes())) {
                return OptionalInt.of(v);
            }
        }
        return OptionalInt.empty();
    }

    static List<ResolvedOutput> dedicatedRefs(int v) throws Exception {
        return List.of(output(need("ref.vault." + v)), output(need("ref.shard." + v)));
    }

    static ResolvedOutput dedicatedShard(int v, int shard) throws Exception {
        AssetId token = vaultPins(v).shardToken(shard);
        return outputs(need("vault." + v + ".shard-address")).stream()
                .filter(out -> out.quantityOf(token).equals(BigInteger.ONE)).findFirst()
                .orElseThrow(() -> new UserExits.Refused("shard " + shard + " of vault " + v + " is not on L1"));
    }

    /** The dedicated shard's paid-id set (claims and escape ids), rebuilt from L1 history and checked. */
    static ShardMirror dedicatedShardMirror(int v, int shard, ResolvedOutput shardInput) {
        byte[] policy = HEX.parseHex(need("vault." + v + ".shard-policy-id"));
        return org.yanoproject.x.assets.cardano.support.settlement.ShardHistory.rebuild(shard, policy,
                new Address(need("vault." + v + ".shard-address")).getBytes(), shardInput,
                l1History(new Address(need("vault." + v + ".address")).getBytes(), shard, policy), maxShardSteps());
    }

    /** {@code balance-exit <vaultIndex> <user> [holderAccountIdHex] [submit]} (EXIT), signed by the holder key. */
    static void dedicatedBalanceExit(int v, String user, Optional<byte[]> holderAccount, boolean submit)
            throws Exception {
        refusing(() -> {
            ResolvedOutput exitMode = exitModeThread();
            UserExits.Mode mode = UserExits.mode(exitMode);
            if (!mode.exit()) {
                throw new UserExits.Refused("balance-exit runs only after the domain entered exit mode, and the"
                        + " exit-mode thread is NORMAL: withdraw, or exit-claim a matured reserved claim, instead");
            }
            VaultPins pins = vaultPins(v);
            byte[] holder = holderAccount.orElseGet(() -> accountId(user));
            int shard = DedicatedUserExits.balanceExitShard(pins, holder);
            ResolvedOutput shardInput = dedicatedShard(v, shard);
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            List<ResolvedOutput> custody = outputs(need("vault." + v + ".address")).stream()
                    .filter(out -> PayoutTxBuilder.accepted(out, pins)).toList();
            var context = new PayoutTxBuilder.Context(pins, custody, shardInput, exitMode, exitMode, dedicatedRefs(v),
                    userFunding(user), w.validFrom(), w.ttl(), pp, Math.max(1, custody.size()));
            var built = DedicatedUserExits.balanceExit(context, ascii(EXIT_PREFIX), holder, keyHash(user),
                    rawAddress(user), dedicatedShardMirror(v, shard, shardInput), UserExits.frozenProofs(mode,
                            GatewayDevnet::restProof), evaluator(backend));
            signAndSubmit("balance-exit", built.cbor(), built.txId(), user, submit);
        });
    }

    /** {@code consolidate <vaultIndex> <feeWallet> [maxInputs] [submit]} (EXIT): only the fee wallet signs. */
    static void dedicatedConsolidate(int v, String feeWallet, int maxInputs, boolean submit) throws Exception {
        refusing(() -> {
            ResolvedOutput exitMode = exitModeThread();
            var backend = new BFBackendService(l1(), "yano-devnet");
            var pp = backend.getEpochService().getProtocolParameters().getValue();
            Window w = window();
            var context = new org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.Context(
                    vaultPins(v), null, exitMode, dedicatedRefs(v).subList(0, 1), userFunding(feeWallet),
                    w.validFrom(), w.ttl(), pp);
            var built = DedicatedUserExits.consolidate(context, outputs(need("vault." + v + ".address")), maxInputs,
                    evaluator(backend));
            System.out.println("{\"vault\":" + v + ",\"merged\":" + built.deposits().size() + "}");
            signAndSubmit("consolidate", built.cbor(), built.txId(), feeWallet, submit);
        });
    }

    /** {@code refund-uncredited|refund-absent} of a dedicated vault's deposit (EXIT), signed by its refund key. */
    static void dedicatedRefund(int v, ResolvedOutput deposit, OpenVaultTxBuilder.RefundPins refund,
                                UserExits.Mode mode, boolean absent, boolean submit) throws Exception {
        String wallet = WALLETS.keySet().stream().filter(name -> Arrays.equals(keyHash(name),
                refund.refundKeyHash())).findFirst().orElseThrow(() ->
                new UserExits.Refused("the deposit's refund key is no drill wallet's key"));
        VaultPins pins = vaultPins(v);
        var backend = new BFBackendService(l1(), "yano-devnet");
        var pp = backend.getEpochService().getProtocolParameters().getValue();
        Window w = window();
        var context = new org.yanoproject.x.assets.cardano.support.settlement.AcceptTxBuilder.Context(pins, null,
                exitModeThread(), dedicatedRefs(v).subList(0, 1), userFunding(wallet), w.validFrom(), w.ttl(), pp);
        var built = absent
                ? DedicatedUserExits.refundAbsent(context, deposit, frozenAbsence(mode,
                        DedicatedUserExits.depositKey(pins, deposit)), evaluator(backend))
                : DedicatedUserExits.refundUncredited(context, deposit, UserExits.frozenProofs(mode,
                        GatewayDevnet::restProof), evaluator(backend));
        signAndSubmit(absent ? "refund-absent" : "refund-uncredited", built.cbor(), built.txId(), wallet, submit);
    }

    static org.yanoproject.x.assets.cardano.support.settlement.VaultPins vaultPins(int v) {
        String p = "vault." + v + ".";
        var anchor = new org.yanoproject.x.assets.cardano.support.settlement.VaultPins.Anchor(
                HEX.parseHex(need("anchor.policy-id")), HEX.parseHex(need("anchor.asset-name")),
                HEX.parseHex(need("anchor.script-hash")), HEX.parseHex(chainGenesis()), ascii(APPLICATION),
                ascii(COMMITMENT_PROFILE), HEX.parseHex(FPRINT));
        return new org.yanoproject.x.assets.cardano.support.settlement.VaultPins(vaultId(v), asset(v), NETWORK_ID,
                HEX.parseHex(need(p + "script-hash")), new Address(need(p + "address")).getBytes(),
                HEX.parseHex(need(p + "shard-policy-id")), HEX.parseHex(need(p + "shard-script-hash")),
                new Address(need(p + "shard-address")).getBytes(), anchor, HEX.parseHex(need("exit.policy-id")),
                HEX.parseHex(need("exit.script-hash")), ascii(CLAIM_PREFIX), ascii(DEPOSIT_PREFIX), ascii(STATUS_KEY),
                BigInteger.valueOf(FLOOR), 16, 8, MAX_PAUSE, ShardBackend.parse(need("shard-backend")));
    }

    static Optional<org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.NativeProof> restProof(
            long height, byte[] key) {
        try {
            Optional<JsonNode> envelope = proofEnvelope(height, key);
            return envelope.isEmpty() ? Optional.empty() : nativeProof(envelope.get(), height);
        } catch (Exception failure) {
            return Optional.empty();
        }
    }

    /** The native inclusion proof of a PRESENT envelope at exactly {@code height}. */
    static Optional<org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.NativeProof> nativeProof(
            JsonNode node, long height) {
        if (!"PRESENT".equals(node.path("presence").asText()) || node.path("committedHeight").asLong() != height) {
            return Optional.empty();
        }
        return Optional.of(new org.yanoproject.x.assets.cardano.support.settlement.NodeStateProofs.NativeProof(
                height, HEX.parseHex(node.path("stateRoot").asText()), HEX.parseHex(node.path("key").asText()),
                HEX.parseHex(node.path("valueHex").asText()), HEX.parseHex(node.path("proofWireHex").asText())));
    }

    /**
     * Every output at {@code address}, read at one L1 point: the node's latest block hash is read before and after the
     * paged scan, and the scan is taken again if a block landed meanwhile (an output could move between pages). A
     * listing that never stabilizes within {@link #LISTING_ATTEMPTS} fails the command.
     */
    static List<org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput> outputs(String address)
            throws Exception {
        for (int attempt = 0; attempt < LISTING_ATTEMPTS; attempt++) {
            String before = l1TipHash();
            List<org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput> listed = scan(address);
            if (before.equals(l1TipHash())) return listed;
        }
        throw new IllegalStateException("the L1 listing of " + address + " did not stabilize: a block landed during"
                + " each of " + LISTING_ATTEMPTS + " scans; retry");
    }

    static final int LISTING_ATTEMPTS = 5;

    /** The L1 node's latest block hash ({@code blocks/latest}); a read that fails fails the command. */
    static String l1TipHash() throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(l1() + "blocks/latest")).GET()
                .build(), HttpResponse.BodyHandlers.ofString());
        String hash = response.statusCode() == 200 ? JSON.readTree(response.body()).path("hash").asText("") : "";
        if (hash.isEmpty()) {
            throw new IllegalStateException("the L1 node does not report its latest block (HTTP "
                    + response.statusCode() + ")");
        }
        return hash;
    }

    static List<org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput> scan(String address)
            throws Exception {
        List<org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput> out = new ArrayList<>();
        // Every page until a short one: a partial listing would hide custody, deposits or the thread, so a page that
        // cannot be read, or an address past the bound, fails the command instead.
        for (int page = 1; ; page++) {
            if (page > MAX_OUTPUT_PAGES) {
                throw new IllegalStateException("address " + address + " holds more than " + MAX_OUTPUT_PAGES * 100
                        + " outputs; this tool does not list it");
            }
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(l1() + "addresses/" + address
                    + "/utxos?count=100&page=" + page)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404 && page == 1) return out; // an address with no outputs
            if (response.statusCode() != 200) {
                throw new IllegalStateException("the L1 listing of " + address + " failed at page " + page + ": HTTP "
                        + response.statusCode());
            }
            JsonNode list = JSON.readTree(response.body());
            if (!list.isArray()) {
                throw new IllegalStateException("the L1 listing of " + address + " at page " + page + " is not a list");
            }
            for (JsonNode node : list) out.add(resolved(node));
            if (list.size() < 100) return out;
        }
    }

    /** The bound on one address listing: 1,000 pages of 100 outputs. */
    static final int MAX_OUTPUT_PAGES = 1_000;

    static org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput output(String outpoint) throws Exception {
        String[] parts = outpoint.split("#");
        return resolved(JSON.readTree(get(l1() + "utxos/" + parts[0] + "/" + parts[1])));
    }

    static org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput resolved(JsonNode node) {
        TreeMap<AssetId, BigInteger> assets = new TreeMap<>();
        BigInteger lovelace = BigInteger.ZERO;
        for (JsonNode amount : node.path("amount")) {
            String unit = amount.path("unit").asText();
            BigInteger quantity = new BigInteger(amount.path("quantity").asText());
            if (unit.equals("lovelace")) lovelace = quantity;
            else assets.merge(AssetId.ofHex(unit.substring(0, 56), unit.substring(56)), quantity, BigInteger::add);
        }
        Optional<byte[]> datum = node.hasNonNull("inline_datum")
                ? Optional.of(HEX.parseHex(node.get("inline_datum").asText())) : Optional.empty();
        Optional<org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput.ReferenceScript> script =
                Optional.empty();
        if (node.hasNonNull("reference_script_hash")) {
            String ref = node.path("script_ref").asText("");
            script = Optional.of(new org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput.ReferenceScript(
                    HEX.parseHex(node.get("reference_script_hash").asText()), ref.length() / 2, Optional.empty()));
        }
        return new org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput(
                new org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput.Outpoint(
                        Hash32.ofHex(node.path("tx_hash").asText()), node.path("output_index").asInt()),
                new Address(node.path("address").asText()).getBytes(), lovelace, assets, datum, script);
    }

    // ------------------------------------------------------------------ committed records

    static Optional<byte[]> entry(byte[] key) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(app() + "state/entry/"
                + HEX.formatHex(key))).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 404) return Optional.empty();
        JsonNode node = JSON.readTree(response.body());
        for (String field : List.of("valueHex", "value")) {
            if (node.hasNonNull(field) && !node.get(field).asText().isEmpty()) {
                return Optional.of(HEX.parseHex(node.get(field).asText()));
            }
        }
        if ("ABSENT".equals(node.path("presence").asText())) return Optional.empty();
        throw new IllegalStateException("unexpected state entry response: " + response.body());
    }

    static byte[] query(String path, byte[] params) throws Exception {
        ObjectNode request = JSON.createObjectNode();
        request.put("paramsHex", HEX.formatHex(params));
        JsonNode node = JSON.readTree(post(app() + "chains/" + need("chain-id") + "/query/" + path,
                JSON.writeValueAsBytes(request),
                "application/json"));
        for (String field : List.of("payloadHex", "resultHex", "valueHex")) {
            if (node.has(field)) return HEX.parseHex(node.get(field).asText());
        }
        throw new IllegalStateException("unexpected query response: " + node);
    }

    static String receipt(Hash32 intentId) throws Exception {
        Optional<byte[]> bytes = entry(AssetPaymentsContract.receiptKey(intentId));
        if (bytes.isEmpty()) return "{\"intentId\":\"" + intentId.hex() + "\",\"receipt\":null}";
        PaymentsRecords.ReceiptV1 receipt = PaymentsRecords.ReceiptV1.decode(bytes.get());
        ObjectNode out = JSON.createObjectNode();
        out.put("intentId", intentId.hex());
        out.put("action", receipt.action());
        out.put("outcome", receipt.outcome().name());
        out.put("reason", receipt.reason());
        out.put("amount", receipt.amount().toString());
        out.put("height", receipt.height());
        return out.toString();
    }

    static ObjectNode claimJson(Hash32 claimId) throws Exception {
        Optional<SettlementQueries.ClaimView> view = SettlementQueries.decodeClaim(claimId,
                query(SettlementQueries.CLAIM, claimId.bytes()));
        ObjectNode out = JSON.createObjectNode();
        out.put("claimId", claimId.hex());
        if (view.isEmpty()) return out;
        ClaimLeafV1 leaf = view.get().leaf();
        out.put("vault", leaf.vaultId().equals(vaultId(0)) ? 0 : leaf.vaultId().equals(vaultId(1)) ? 1 : -1);
        out.put("vaultId", leaf.vaultId().hex());
        out.put("shard", claimId.bytes()[31] & 0x0f);
        out.put("kind", leaf.kind().name());
        out.put("value", leaf.value().toString());
        out.put("vaultLovelace", leaf.vaultLovelace().toString());
        out.put("recipient", HEX.formatHex(leaf.recipient()));
        out.put("reservedHeight", leaf.reservedHeight());
        out.put("reservedAtMs", leaf.reservedAtMs());
        out.put("status", view.get().status().status().name());
        view.get().status().resolvedTxId().ifPresent(tx -> out.put("resolvedTx", tx.hex()));
        out.put("resolvedHeight", view.get().status().resolvedHeight());
        return out;
    }

    static String claim(Hash32 claimId) throws Exception {
        return claimJson(claimId).toString();
    }

    static List<ObjectNode> claims() throws Exception {
        long count = SettlementQueries.decodeCount(query(SettlementQueries.CLAIM_COUNT, new byte[0]));
        List<ObjectNode> out = new ArrayList<>();
        for (long i = 0; i < count; i++) {
            byte[] id = query(SettlementQueries.CLAIM_BY_SEQUENCE, SettlementQueries.encodeSequence(i));
            ObjectNode claim = claimJson(Hash32.of(id));
            claim.put("sequence", i);
            out.add(claim);
        }
        return out;
    }

    static String balance(String user, int v) throws Exception {
        AssetAccounts keys = new AssetAccounts(AssetPaymentsContract.PREFIX, new AssetAccounts.Store() {
            @Override public Optional<byte[]> get(byte[] key) { return Optional.empty(); }
            @Override public void put(byte[] key, byte[] value) { }
            @Override public void delete(byte[] key) { }
        });
        Optional<byte[]> bytes = entry(keys.exitLeafKey(vaultId(v), accountId(user)));
        ObjectNode out = JSON.createObjectNode();
        out.put("user", user);
        out.put("vault", v);
        if (bytes.isPresent()) {
            ExitLeafV1 leaf = ExitLeafV1.decode(bytes.get());
            out.put("amount", leaf.amount().toString());
            out.put("vaultLovelace", leaf.vaultLovelace().toString());
        } else {
            out.put("amount", "0");
            out.put("vaultLovelace", "0");
        }
        return out.toString();
    }

    static String depositRecord(int v, String tx, int index) throws Exception {
        Hash32 depositId = GatewayIds.depositId(vaultId(v), Hash32.ofHex(tx), index);
        byte[] response = query(SettlementQueries.DEPOSIT, depositId.bytes());
        Optional<DepositRecordV1> record = SettlementQueries.decodeDeposit(depositId, response);
        ObjectNode out = JSON.createObjectNode();
        out.put("depositId", depositId.hex());
        record.ifPresent(r -> {
            out.put("status", r.status().name());
            out.put("reason", r.reason().name());
            out.put("shape", r.shape().name());
            out.put("slot", r.slot());
            out.put("height", r.height());
            out.put("creditedAmount", r.creditedAmount().toString());
            out.put("creditedLovelace", r.creditedLovelace().toString());
        });
        return out.toString();
    }

    // ------------------------------------------------------------------ helpers

    static byte[] concat(byte[] left, byte[] right) {
        byte[] out = Arrays.copyOf(left, left.length + right.length);
        System.arraycopy(right, 0, out, left.length, right.length);
        return out;
    }

    static String get(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString())
                .body();
    }

    static String post(String url, byte[] body, String contentType) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", contentType).header("X-API-Key", API_KEY)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 300) {
            throw new IllegalStateException("POST " + url + " -> " + response.statusCode() + " " + response.body());
        }
        return response.body();
    }

    static byte[] bstrHead(int length) {
        if (length < 24) return new byte[] {(byte) (0x40 | length)};
        if (length < 256) return new byte[] {0x58, (byte) length};
        return new byte[] {0x59, (byte) (length >>> 8), (byte) length};
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }

    private GatewayDevnet() {
    }
}
