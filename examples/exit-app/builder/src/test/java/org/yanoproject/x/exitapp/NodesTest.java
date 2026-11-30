package org.yanoproject.x.exitapp;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** The configured nodes are read through chain-scoped routes: a node hosting several chains serves no other. */
class NodesTest {
    @Test
    void aProofIsReadFromTheChainScopedRouteAtTheHeightAsked() throws Exception {
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            asked.add(exchange.getRequestURI().toString());
            boolean scoped = exchange.getRequestURI().getPath().startsWith("/api/v1/app-chain/chains/payments-1/");
            byte[] body = (scoped ? "{\"presence\":\"ABSENT\",\"key\":\"0a0b\"}" : "{\"error\":\"multiple chains\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(scoped ? 200 : 400, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            Nodes nodes = new Nodes.Http(List.of("http://127.0.0.1:" + server.getAddress().getPort()
                    + "/api/v1/app-chain/"), "payments-1");

            assertThat(nodes.proof(1_001, new byte[] {0x0a, 0x0b})).hasValueSatisfying(envelope ->
                    assertThat(envelope.path("presence").asText()).isEqualTo("ABSENT"));
            assertThat(asked).containsExactly("/api/v1/app-chain/chains/payments-1/state/proof/0a0b?height=1001");
        } finally {
            server.stop(0);
        }
    }
}
