package org.yanoproject.x.stdlib.contracts;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.Admission;
import org.yanoproject.x.framework.api.appchain.replay.ReplayWindow.ExpiryDomain;
import org.yanoproject.x.stdlib.contracts.AuthenticatedMapAuthorizationContract.MapActorAuthorizationV1;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-071 T9: the window id is the digest of the complete signed statement, never the caller's identifiers. Two
 * direct authorizations with the same actor and authorization id but different content are distinct ids in a
 * {@code HEIGHT} window whose expiry is the statement's {@code deadlineHeight}.
 */
class ReplayWindowStatementIdTest {
    private static final byte[] AUTHORIZATION_ID = new byte[32];

    @Test
    void statementsWithTheSameCallerIdentifiersAreDistinctIds() {
        MapActorAuthorizationV1 first = authorization(new byte[32], 100);
        byte[] otherAction = new byte[32];
        otherAction[0] = 1;
        MapActorAuthorizationV1 otherContent = authorization(otherAction, 100);
        MapActorAuthorizationV1 laterDeadline = authorization(new byte[32], 101);
        assertThat(otherContent.actorId()).isEqualTo(first.actorId());
        assertThat(otherContent.authorizationId()).isEqualTo(first.authorizationId());

        ReplayWindow window = ReplayWindow.of("map/".getBytes(StandardCharsets.US_ASCII), "direct",
                ExpiryDomain.HEIGHT, 1_000);
        Map<String, byte[]> entries = new HashMap<>();
        ReplayWindow.Store state = new ReplayWindow.Store() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                return Optional.ofNullable(entries.get(HexFormat.of().formatHex(key)));
            }

            @Override
            public void put(byte[] key, byte[] value) {
                entries.put(HexFormat.of().formatHex(key), value);
            }

            @Override
            public void delete(byte[] key) {
                entries.remove(HexFormat.of().formatHex(key));
            }
        };

        ReplayWindow.BlockWork block = window.open(state, 50);
        for (MapActorAuthorizationV1 statement : List.of(first, otherContent, laterDeadline)) {
            assertThat(block.insert(statement.statementDigest(), statement.deadlineHeight()))
                    .isEqualTo(Admission.ADMITTED);
        }
        for (MapActorAuthorizationV1 statement : List.of(first, otherContent, laterDeadline)) {
            assertThat(block.insert(statement.statementDigest(), statement.deadlineHeight()))
                    .isEqualTo(Admission.REPLAYED);
        }
        block.close();
        assertThat(window.check(state, first.statementDigest(), first.deadlineHeight(), 100))
                .isEqualTo(Admission.REPLAYED);
        assertThat(window.check(state, first.statementDigest(), first.deadlineHeight(), 101))
                .isEqualTo(Admission.EXPIRED);
    }

    private static MapActorAuthorizationV1 authorization(byte[] actionCommitment, long deadlineHeight) {
        return new MapActorAuthorizationV1(AUTHORIZATION_ID, "orders", new byte[32], actionCommitment, List.of(0),
                "review", 1, "actor", 1, "actor-key", new byte[32], 1, deadlineHeight,
                AuthenticatedMapAuthorizationContract.SIGNATURE_ED25519, new byte[64]);
    }
}
