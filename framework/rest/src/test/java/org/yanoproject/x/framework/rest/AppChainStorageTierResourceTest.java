package org.yanoproject.x.framework.rest;

import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppChainGateway;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ADR-071 T13 (D9): the history routes' typed answers outside a node's windows, and the replay route. */
class AppChainStorageTierResourceTest {
    private static final String ID = "ab".repeat(32);

    @Test
    void anOutcomeOlderThanThePrunedWindowIsGoneWithItsFirstRetainedHeight() {
        AppChainGateway gateway = gateway(7);
        var resource = new AppChainResource.ChainScopedResource(gateway);
        when(gateway.outcomeProof(eq("payments"), any(), any(), any(), anyLong()))
                .thenReturn(OutcomeProofLookup.of(OutcomeProofLookup.Status.PRUNED));

        Response response = resource.outcomeProof("payments", "01", null, false, 3L, 0);

        assertThat(response.getStatus()).isEqualTo(410);
        Map<?, ?> body = (Map<?, ?>) response.getEntity();
        assertThat(body.get("code")).isEqualTo("PRUNED");
        assertThat(body.get("historyRetainedFrom")).isEqualTo(7L);
    }

    @Test
    void aMessageMissOnANodeThatDroppedIdsIsPrunedNotNotFound() {
        AppChainGateway pruned = gateway(7);
        Response gone = new AppChainResource.ChainScopedResource(pruned).messageById(ID);
        assertThat(gone.getStatus()).isEqualTo(410);
        assertThat(((Map<?, ?>) gone.getEntity()).get("code")).isEqualTo("PRUNED");
        assertThat(((Map<?, ?>) gone.getEntity()).get("historyRetainedFrom")).isEqualTo(7L);

        // A full or archive node keeps every id: a miss is a plain 404.
        AppChainGateway full = gateway(1);
        assertThat(new AppChainResource.ChainScopedResource(full).messageById(ID).getStatus()).isEqualTo(404);
    }

    @Test
    void stateAtAPrunedHeightIsStatePrunedAndAboveTheTipIsUnavailable() {
        AppChainGateway gateway = gateway(1);
        when(gateway.stateRetained(4)).thenReturn(false);
        when(gateway.stateRetained(9)).thenReturn(true);
        var resource = new AppChainResource.ChainScopedResource(gateway);

        Response pruned = resource.stateProof("01", "4");
        assertThat(pruned.getStatus()).isEqualTo(410);
        assertThat(((Map<?, ?>) pruned.getEntity()).get("code")).isEqualTo("STATE_PRUNED");
        assertThat(((Map<?, ?>) pruned.getEntity()).get("height")).isEqualTo(4L);
        assertThat(resource.stateEntry("01", "4").getStatus()).isEqualTo(410);

        assertThat(resource.stateProof("01", "9").getStatus()).as("a retained version without the key")
                .isEqualTo(404);
        assertThat(resource.stateProof("01", "11").getStatus()).as("past the tip").isEqualTo(404);
    }

    @Test
    void theReplayRouteReportsWhatWasReplayedAndTypesItsFailures() {
        AppChainGateway gateway = gateway(1);
        var resource = new AppChainResource.ChainScopedResource(gateway);
        when(gateway.replayFromArchive("/archive", 0))
                .thenReturn(new AppChainGateway.ArchiveReplay(5, 200, 196, 1_500));
        Response ok = resource.replay(new AppChainResource.ChainScopedResource.ReplayRequest("/archive", null));
        assertThat(ok.getStatus()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) ok.getEntity();
        assertThat(body).containsEntry("fromHeight", 5L).containsEntry("toHeight", 200L)
                .containsEntry("blocks", 196L).containsEntry("elapsedMillis", 1_500L);

        when(gateway.replayFromArchive("/pruned", 0))
                .thenThrow(new IllegalStateException("The archive ledger has no replayable block at height 5"));
        assertThat(resource.replay(new AppChainResource.ChainScopedResource.ReplayRequest("/pruned", 0L))
                .getStatus()).isEqualTo(409);
        assertThat(resource.replay(new AppChainResource.ChainScopedResource.ReplayRequest(" ", null)).getStatus())
                .isEqualTo(400);
        assertThat(resource.replay(new AppChainResource.ChainScopedResource.ReplayRequest("/archive", -1L))
                .getStatus()).isEqualTo(400);
    }

    private static AppChainGateway gateway(long historyRetainedFrom) {
        AppChainGateway gateway = mock(AppChainGateway.class);
        when(gateway.chainId()).thenReturn("chain");
        when(gateway.tipHeight()).thenReturn(10L);
        when(gateway.oldestProvableHeight()).thenReturn(8L);
        when(gateway.historyRetainedFrom()).thenReturn(historyRetainedFrom);
        when(gateway.latestAnchorCommitment()).thenReturn(Optional.empty());
        when(gateway.stateCommitmentIdentity()).thenReturn(Optional.empty());
        when(gateway.messageHeight(any())).thenReturn(Optional.empty());
        when(gateway.pendingMessageStatus(any())).thenReturn(Optional.empty());
        when(gateway.stateProofEnvelopeAtHeight(anyLong(), any())).thenReturn(Optional.empty());
        when(gateway.outcomeProof(eq("unused"), any(), eq(OptionalLong.empty()), eq(OptionalInt.empty()),
                anyLong())).thenReturn(OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_INDEXED));
        return gateway;
    }
}
