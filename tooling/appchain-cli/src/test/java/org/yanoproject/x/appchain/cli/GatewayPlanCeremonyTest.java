package org.yanoproject.x.appchain.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yanoproject.x.appchain.formats.Draft;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-072 D2/D4 at the CLI: the plan is written in the chain's gateway block only, a gateway needs a public network
 * and a distribution that derives it, and the lead's join holds the sealed seed transaction to its prepare record.
 * Sealing and joining a planned chain with the published bundles is GatewayPlanSealIT in devtools.
 */
class GatewayPlanCeremonyTest {
    private static final List<String> OPERATORS = List.of("alice", "bob");
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path temporary;

    @Test
    void thePlanIsWrittenInTheGatewayBlockNotUnderSettings() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        fixture.draftAndCards("supply", "preview", OPERATORS, "orders=audit-log");
        Draft draft = Draft.parse(Files.readString(fixture.draft("supply")));
        Files.writeString(fixture.draft("supply"), with(draft, Map.of("gateway.seed-tx", "a1".repeat(32)), null)
                .toYaml());
        var refused = fixture.run("seal", fixture.draft("supply").toString());
        assertThat(refused.exit()).isEqualTo(CliException.FAILURE);
        assertThat(refused.err()).contains("write the gateway plan in the chain's gateway: block");
    }

    @Test
    void aPlannedChainNeedsADistributionThatDerivesItsGateway() throws Exception {
        CeremonyFixture fixture = new CeremonyFixture(temporary);
        fixture.draftAndCards("supply", "preview", OPERATORS, "orders=audit-log");
        Draft draft = Draft.parse(Files.readString(fixture.draft("supply")));
        Files.writeString(fixture.draft("supply"), with(draft, Map.of(), JSON.readTree(
                "{\"seed-tx\":\"" + "a1".repeat(32) + "\",\"vaults\":[{\"asset\":\"lovelace\",\"ticker\":\"ADA\","
                        + "\"decimals\":6}]}")).toYaml());
        var refused = fixture.run("seal", fixture.draft("supply").toString());
        assertThat(refused.exit()).isEqualTo(CliException.FAILURE);
        assertThat(refused.err()).contains("a plan is derived by the distribution's plugins");
    }

    @Test
    void theLeadsJoinHoldsTheSealedSeedTransactionToItsPrepareRecord() throws Exception {
        NodeDir node = new NodeDir(Files.createDirectories(temporary.resolve("alice")));
        String sealed = "a1".repeat(32);
        assertThatThrownBy(() -> JoinCommand.requirePrepared(node, "supply", "pay", sealed))
                .hasMessageContaining("has no prepare record");
        Path record = JoinCommand.prepareRecord(node, "supply", "pay");
        Files.createDirectories(record.getParent());
        Files.writeString(record, "{\"seedTx\":\"" + "b2".repeat(32) + "\"}");
        assertThatThrownBy(() -> JoinCommand.requirePrepared(node, "supply", "pay", sealed))
                .hasMessageContaining("was sealed with seed transaction " + sealed)
                .hasMessageContaining("this lead prepared " + "b2".repeat(32));
        Files.writeString(record, "{\"seedTx\":\"" + sealed + "\"}");
        JoinCommand.requirePrepared(node, "supply", "pay", sealed);
        assertThat(record).isEqualTo(temporary.resolve("alice/gateway/supply/pay.prepare.json"));
    }

    private static Draft with(Draft draft, Map<String, String> settings, com.fasterxml.jackson.databind.JsonNode plan) {
        Draft.Chain chain = draft.chains().getFirst();
        Draft.Chain planned = new Draft.Chain(chain.id(), chain.recipe(), chain.capabilities(), chain.answers(),
                chain.bindings(), chain.composite(), chain.authenticatedMap(), chain.anchor(), settings)
                .withGateway(plan);
        return new Draft(draft.name(), draft.invite(), draft.network(), draft.operators(), draft.threshold(),
                draft.membership(), draft.sequencing(), List.of(planned));
    }
}
