package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.framework.api.appchain.AppQueryException;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.plugin.domain.DomainApi;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiAccess;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiContext;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiException;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiMediaType;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRequest;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiResponse;
import org.yanoproject.x.framework.api.plugin.domain.DomainApiRoute;
import org.yanoproject.x.framework.api.plugin.domain.DomainHttpMethod;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The members' operator route for the ledger's governed commands (ADR-059 D14 {@code ASSET_*}, D8a and D15
 * {@code PAUSE} / {@code RESUME}), the pattern of the composite profile governance API: commands on
 * {@link PaymentsGovernanceV1#TOPIC} are reserved, so the ordinary messages endpoint refuses them, and this
 * {@link DomainApiAccess#PRIVILEGED} route is how a member submits one. The host authenticates the route with its
 * admin/API-key auth and signs the message as this node's member key; the ledger decides the command in
 * {@code apply()} once the membership epoch's threshold of members submitted the exact same bytes.
 *
 * <ul>
 *   <li>{@code GET chains/{chain_id}/payments-governance} ({@code READ}): the committed governance sequence, the open
 *       proposals with their exact command bytes (so another member can approve one by posting the same bytes) and
 *       the {@code PAUSE} / {@code RESUME} commands for the current sequence, as JSON; and the ledger's features
 *       (ADR-078 D7): the ids this node's build knows, the recorded heights and the least activation lag.</li>
 *   <li>{@code POST chains/{chain_id}/payments-governance/commands[?dry-run=true][&accept-unknown-feature=true]}
 *       ({@code PRIVILEGED}): the body is
 *       one {@link PaymentsGovernanceV1.Command} in its CBOR encoding. It is decoded here, checked by the ledger's
 *       privileged admission ({@code validatePrivilegedSystemSubmission}), and submitted, or with {@code dry-run} only
 *       checked. A {@code FEATURE_ACTIVATE} of a feature this node's build does not know is refused
 *       {@code UNKNOWN_FEATURE} unless the operator confirms it with {@code accept-unknown-feature}: this node would
 *       stop at the feature's height.</li>
 * </ul>
 *
 * <p>The routes live under their own {@code payments-governance} path and route ids, so they combine with the
 * bundle's other domain routes through {@link DomainApiGroups}.
 */
final class PaymentsGovernanceDomainApi implements DomainApi {
    static final String STATUS = "payments-governance.status";
    static final String COMMAND = "payments-governance.command";
    static final String BASE = "chains/{chain_id}/payments-governance";
    static final List<DomainApiRoute> ROUTES = List.of(
            new DomainApiRoute(STATUS, DomainHttpMethod.GET, BASE, DomainApiAccess.READ),
            new DomainApiRoute(COMMAND, DomainHttpMethod.POST, BASE + "/commands", DomainApiAccess.PRIVILEGED));

    /** ADR-078 D7: the operator's confirmation of a feature this node's build does not know. */
    static final String ACCEPT_UNKNOWN_FEATURE = "accept-unknown-feature";

    private static final int MAX_RETRIES = 3;

    private final DomainApiContext context;

    PaymentsGovernanceDomainApi(DomainApiContext context) {
        this.context = Objects.requireNonNull(context, "context");
    }

    @Override
    public List<DomainApiRoute> routes() {
        return ROUTES;
    }

    @Override
    public DomainApiResponse handle(DomainApiRequest request) {
        Objects.requireNonNull(request, "request");
        if (!request.pathParameters().keySet().equals(Set.of("chain_id"))) throw invalid();
        String chainId = request.pathParameters().get("chain_id");
        if (!context.queryService().chainIds().contains(chainId)) {
            return json(404, "{\"error\":\"chain-not-found\"}");
        }
        return switch (request.routeId()) {
            case STATUS -> status(request, chainId);
            case COMMAND -> command(request, chainId);
            default -> throw invalid();
        };
    }

    private DomainApiResponse status(DomainApiRequest request, String chainId) {
        if (request.method() != DomainHttpMethod.GET || !request.queryParameters().isEmpty()) throw invalid();
        PaymentsGovernanceV1.Status status;
        AppQueryResult featuresResult;
        LedgerFeatures.View features;
        try {
            AppQueryResult statusResult = query(chainId, PaymentsGovernanceV1.STATUS_QUERY);
            featuresResult = query(chainId, LedgerFeatures.QUERY);
            // Both answers come from one committed point: read again when a block was committed in between.
            for (int retries = 0; !samePoint(statusResult, featuresResult); retries++) {
                if (retries == MAX_RETRIES) {
                    throw new DomainApiException(DomainApiException.Code.BUSY,
                            "The chain moved during every read; try again");
                }
                statusResult = query(chainId, PaymentsGovernanceV1.STATUS_QUERY);
                featuresResult = query(chainId, LedgerFeatures.QUERY);
            }
            status = PaymentsGovernanceV1.Status.decode(statusResult.payload());
            features = LedgerFeatures.View.decode(featuresResult.payload());
        } catch (AppQueryException unavailable) {
            if (unavailable.code() == AppQueryException.Code.UNSUPPORTED) {
                return json(404, "{\"error\":\"capability-unavailable\"}");
            }
            throw new DomainApiException(DomainApiException.Code.FAILED, "Payments governance query failed",
                    unavailable);
        } catch (IllegalArgumentException malformed) {
            throw new DomainApiException(DomainApiException.Code.FAILED, "Payments governance query failed",
                    malformed);
        }
        HexFormat hex = HexFormat.of();
        StringBuilder out = new StringBuilder("{\"topic\":\"").append(PaymentsGovernanceV1.TOPIC)
                .append("\",\"sequence\":").append(status.sequence()).append(",\"openProposals\":[");
        for (int i = 0; i < status.open().size(); i++) {
            PaymentsGovernanceV1.Proposal proposal = status.open().get(i);
            if (i > 0) out.append(',');
            out.append("{\"commandHex\":\"").append(hex.formatHex(proposal.command()))
                    .append("\",\"proposer\":\"").append(hex.formatHex(proposal.proposer()))
                    .append("\",\"firstHeight\":").append(proposal.firstHeight())
                    .append(",\"approvers\":[");
            for (int j = 0; j < proposal.approvers().size(); j++) {
                if (j > 0) out.append(',');
                out.append('"').append(hex.formatHex(proposal.approvers().get(j))).append('"');
            }
            out.append("]}");
        }
        out.append("],\"pauseCommandHex\":\"")
                .append(hex.formatHex(new PaymentsGovernanceV1.Command(status.sequence(),
                        new PaymentsGovernanceV1.Pause()).encode()))
                .append("\",\"resumeCommandHex\":\"")
                .append(hex.formatHex(new PaymentsGovernanceV1.Command(status.sequence(),
                        new PaymentsGovernanceV1.Resume()).encode()))
                .append("\",\"height\":").append(featuresResult.committedHeight())
                .append(",\"features\":{\"minActivationLag\":").append(features.minActivationLag())
                .append(",\"known\":").append(features.known().stream().map(String::valueOf)
                        .collect(Collectors.joining(",", "[", "]")))
                .append(",\"recorded\":").append(features.recorded().stream().map(feature -> "{\"id\":" + feature.id()
                        + ",\"height\":" + feature.height() + ",\"known\":" + features.knows(feature.id()) + "}")
                        .collect(Collectors.joining(",", "[", "]")))
                .append("}}");
        return json(200, out.toString());
    }

    private static boolean samePoint(AppQueryResult one, AppQueryResult other) {
        return one.committedHeight() == other.committedHeight() && Arrays.equals(one.stateRoot(), other.stateRoot());
    }

    /**
     * A query of the ledger: the chain's own when {@code asset-payments} is its state machine, else its
     * payments component's scoped query (ADR-066 D8 item 4).
     */
    private AppQueryResult query(String chainId, String path) {
        try {
            return context.queryService().query(chainId, path, new byte[0]);
        } catch (AppQueryException unsupported) {
            if (unsupported.code() != AppQueryException.Code.UNSUPPORTED) throw unsupported;
            ProofKeyLayout layout = PaymentsComponent.layout(context.queryService(), chainId)
                    .orElseThrow(() -> unsupported);
            return context.queryService().query(chainId, layout.queryPath(path), new byte[0]);
        }
    }

    private DomainApiResponse command(DomainApiRequest request, String chainId) {
        if (request.method() != DomainHttpMethod.POST
                || !Set.of("dry-run", ACCEPT_UNKNOWN_FEATURE).containsAll(request.queryParameters().keySet())) {
            throw invalid();
        }
        byte[] command = request.body();
        if (command.length == 0 || command.length > PaymentsGovernanceV1.MAX_COMMAND_BYTES) throw invalid();
        PaymentsGovernanceV1.Command decoded;
        try {
            decoded = PaymentsGovernanceV1.Command.decode(command);
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        boolean confirmed = booleanParameter(request.queryParameters(), ACCEPT_UNKNOWN_FEATURE);
        if (decoded.action() instanceof PaymentsGovernanceV1.FeatureActivate change && !confirmed
                && !LedgerFeatures.View.decode(query(chainId, LedgerFeatures.QUERY).payload())
                .knows(change.featureId())) {
            return json(409, "{\"error\":\"UNKNOWN_FEATURE\",\"featureId\":" + change.featureId() + ",\"message\":\""
                    + "this node's build does not know the feature and would stop at its height; upgrade it first, or"
                    + " confirm with " + ACCEPT_UNKNOWN_FEATURE + "=true\"}");
        }
        String commandHex = HexFormat.of().formatHex(command);
        if (booleanParameter(request.queryParameters(), "dry-run")) {
            context.privilegedSystemMessages().validate(chainId, PaymentsGovernanceV1.TOPIC, command);
            return json(200, "{\"validated\":true,\"commandHex\":\"" + commandHex + "\"}");
        }
        String messageId = context.privilegedSystemMessages().submit(chainId, PaymentsGovernanceV1.TOPIC, command);
        return json(200, "{\"messageId\":\"" + messageId + "\",\"commandHex\":\"" + commandHex + "\"}");
    }

    private static boolean booleanParameter(Map<String, List<String>> parameters, String name) {
        List<String> values = parameters.get(name);
        if (values == null) return false;
        if (values.size() != 1 || !(values.getFirst().equals("true") || values.getFirst().equals("false"))) {
            throw invalid();
        }
        return Boolean.parseBoolean(values.getFirst());
    }

    private static DomainApiException invalid() {
        return new DomainApiException(DomainApiException.Code.INVALID_REQUEST, "Invalid payments governance request");
    }

    private static DomainApiResponse json(int status, String value) {
        return new DomainApiResponse(status, DomainApiMediaType.JSON, value.getBytes(StandardCharsets.UTF_8));
    }
}
