// SPDX-License-Identifier: Apache-2.0
package com.guicedee.consul.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.consul.ConsulOptions;
import com.guicedee.consul.ConsulPreStartup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Registration, deregistration and credential rotation against a loopback stand-in for the Consul agent HTTP API
 * (register, deregister). It needs no container, so it covers what the Docker-based {@link ConsulResetTest}
 * cannot assert on a machine without Docker: the ACL token and datacenter each generation presents, rotation of
 * the advertised address, port and health check from A to B, and the behaviour when the agent refuses register or
 * deregister. It does not prove real agent semantics (catalog, checks, anti-entropy); that stays with the
 * container test.
 */
public class ConsulStubResetTest {
    @Test
    void rotatesTokenEndpointAndAdvertisementAndToleratesAgentFailures() throws Exception {
        var externalVertx = Vertx.vertx();
        var agentA = new Agent(externalVertx, 200, 200);
        var agentB = new Agent(externalVertx, 200, 200);
        var agentC = new Agent(externalVertx, 500, 200);
        var agentD = new Agent(externalVertx, 200, 500);
        var previous = new HashMap<String, String>();
        var context = IGuiceContext.instance();
        try {
            set(previous, "GUICEDEE_DISCOVERY_MODE", "spi");
            set(previous, "GUICEDEE_CONSUL_STUB_TEST", "true");
            set(previous, "CONSUL_STUB_HOST", "127.0.0.1");
            set(previous, "CONSUL_STUB_HEALTH_PATH", "/health/ready");

            generation(previous, agentA, "fake-acl-token-a", "dc-a", "stub-a", "stub-a-1", "10.0.0.1", 8081);
            start(context);
            awaitTrue("A register", () -> agentA.requests("register").size() == 1);
            var registerA = agentA.requests("register").getFirst();
            assertEquals("fake-acl-token-a", registerA.token());
            assertEquals("dc-a", registerA.dc());
            var bodyA = registerA.body();
            assertEquals("stub-a", bodyA.getString("Name"));
            assertEquals("stub-a-1", bodyA.getString("ID"));
            assertEquals("10.0.0.1", bodyA.getString("Address"));
            assertEquals(8081, bodyA.getInteger("Port"));
            assertEquals("http://10.0.0.1:8081/health/ready", bodyA.getJsonObject("Check").getString("HTTP"));
            context.destroy();
            awaitTrue("A deregister", () -> agentA.requests("deregister").size() == 1);
            var deregisterA = agentA.requests("deregister").getFirst();
            assertEquals("/v1/agent/service/deregister/stub-a-1", deregisterA.path());
            assertEquals("fake-acl-token-a", deregisterA.token());
            assertTrue(ConsulPreStartup.getNamedConsulOptions().isEmpty());
            assertTrue(ConsulPreStartup.getPackageConsulOptions().isEmpty());
            int aTotal = agentA.log.size();

            // B rotates token, datacenter, agent endpoint, service identity, address, port and health check.
            generation(previous, agentB, "fake-acl-token-b", "dc-b", "stub-b", "stub-b-1", "10.0.0.2", 8082);
            start(context);
            awaitTrue("B register", () -> agentB.requests("register").size() == 1);
            var registerB = agentB.requests("register").getFirst();
            assertEquals("fake-acl-token-b", registerB.token());
            assertEquals("dc-b", registerB.dc());
            assertEquals("stub-b-1", registerB.body().getString("ID"));
            assertEquals("10.0.0.2", registerB.body().getString("Address"));
            assertEquals(8082, registerB.body().getInteger("Port"));
            assertEquals("http://10.0.0.2:8082/health/ready", registerB.body().getJsonObject("Check").getString("HTTP"));
            assertEquals(aTotal, agentA.log.size(), "B must not contact A's agent or reuse A's credential");
            context.destroy();
            awaitTrue("B deregister", () -> agentB.requests("deregister").size() == 1);
            assertEquals("/v1/agent/service/deregister/stub-b-1", agentB.requests("deregister").getFirst().path());
            assertEquals("fake-acl-token-b", agentB.requests("deregister").getFirst().token());
            assertEquals(2, agentB.log.size(), "only the owned registration is touched");
            assertEquals(aTotal, agentA.log.size());

            // Registration refused: nothing was advertised, so destroy must not deregister anything.
            generation(previous, agentC, "fake-acl-token-c", "dc-c", "stub-c", "stub-c-1", "10.0.0.3", 8083);
            start(context);
            awaitTrue("C register attempt", () -> agentC.requests("register").size() == 1);
            context.destroy();
            assertEquals(0, agentC.requests("deregister").size(), "an unregistered service is not deregistered");
            assertTrue(ConsulPreStartup.getNamedConsulOptions().isEmpty());

            // Deregistration refused: destroy completes, state is released, and the next generation is unaffected.
            generation(previous, agentD, "fake-acl-token-d", "dc-d", "stub-d", "stub-d-1", "10.0.0.4", 8084);
            start(context);
            awaitTrue("D register", () -> agentD.requests("register").size() == 1);
            context.destroy();
            assertEquals(1, agentD.requests("deregister").size());
            assertTrue(ConsulPreStartup.getNamedConsulOptions().isEmpty());
            generation(previous, agentA, "fake-acl-token-e", "dc-e", "stub-e", "stub-e-1", "10.0.0.5", 8085);
            start(context);
            awaitTrue("E register", () -> agentA.requests("register").size() == 2);
            assertEquals("fake-acl-token-e", agentA.requests("register").get(1).token());
            assertEquals("stub-e-1", agentA.requests("register").get(1).body().getString("ID"));
            context.destroy();
            awaitTrue("E deregister", () -> agentA.requests("deregister").size() == 2);
            assertEquals("/v1/agent/service/deregister/stub-e-1", agentA.requests("deregister").get(1).path());
        } finally {
            try {
                context.destroy();
            } finally {
                previous.forEach((key, value) -> {
                    if (value == null) System.clearProperty(key);
                    else System.setProperty(key, value);
                });
                await(externalVertx.close());
            }
        }
    }

    private static void generation(
            Map<String, String> previous,
            Agent agent,
            String token,
            String datacenter,
            String name,
            String id,
            String address,
            int port) {
        set(previous, "CONSUL_STUB_PORT", Integer.toString(agent.port));
        set(previous, "CONSUL_STUB_TOKEN", token);
        set(previous, "CONSUL_STUB_DATACENTER", datacenter);
        set(previous, "CONSUL_STUB_SERVICE_NAME", name);
        set(previous, "CONSUL_STUB_SERVICE_ID", id);
        set(previous, "CONSUL_STUB_SERVICE_ADDRESS", address);
        set(previous, "CONSUL_STUB_SERVICE_PORT", Integer.toString(port));
    }

    private static void set(Map<String, String> original, String key, String value) {
        String old = System.setProperty(key, value);
        original.putIfAbsent(key, old);
    }

    private static void start(IGuiceContext context) throws Exception {
        IGuiceContext.registerModule(ConsulStubResetTest.class);
        context.inject();
        await(context.getLoadingFinished());
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("Timed out waiting for: " + what);
            Thread.sleep(25);
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    record Request(String kind, String path, String token, String dc, JsonObject body) {}

    /** Loopback Consul agent: only the register and deregister endpoints, with a configurable status for each. */
    private static final class Agent {
        final List<Request> log = new CopyOnWriteArrayList<>();
        final HttpServer server;
        final int port;

        Agent(Vertx vertx, int registerStatus, int deregisterStatus) throws Exception {
            server = vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
                String path = request.path();
                String kind = path.equals("/v1/agent/service/register")
                        ? "register"
                        : path.startsWith("/v1/agent/service/deregister/") ? "deregister" : "other";
                log.add(new Request(
                        kind,
                        path,
                        request.getHeader("X-Consul-Token"),
                        request.getParam("dc"),
                        body.length() == 0 ? new JsonObject() : body.toJsonObject()));
                int status = kind.equals("register") ? registerStatus : kind.equals("deregister") ? deregisterStatus : 404;
                request.response().setStatusCode(status).end();
            }));
            server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            port = server.actualPort();
        }

        List<Request> requests(String kind) {
            return log.stream().filter(request -> request.kind().equals(kind)).toList();
        }
    }

    @ConsulOptions(value = "stub", registerService = true)
    public static final class Configuration {}

    public static final class StubDiscoveryFixture implements IGuiceDiscovery<StubDiscoveryFixture> {
        @Override
        public Collection<Class<?>> classes() {
            return Boolean.getBoolean("GUICEDEE_CONSUL_STUB_TEST") ? List.of(Configuration.class) : List.of();
        }
    }
}
