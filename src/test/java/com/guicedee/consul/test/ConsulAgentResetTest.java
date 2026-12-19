// SPDX-License-Identifier: Apache-2.0
package com.guicedee.consul.test;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.consul.ConsulOptions;
import com.guicedee.consul.ConsulPreStartup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.consul.CheckStatus;
import io.vertx.ext.consul.ConsulClient;
import io.vertx.ext.consul.ConsulClientOptions;
import io.vertx.ext.consul.ServiceOptions;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * Lifecycle reset against a real Consul agent in a disposable container, covering what the loopback stub in
 * {@link ConsulStubResetTest} cannot prove: ACL token enforcement by a real agent and real HTTP health checks.
 *
 * <p>Each generation reads its own settings from the environment. A destroy deregisters exactly what that
 * generation advertised, with that generation's own token, and leaves everything else in the catalog alone.
 */
@Tag("integration")
public class ConsulAgentResetTest {
    private static final DockerImageName IMAGE = DockerImageName.parse(
            "hashicorp/consul:1.21@sha256:6126c30072690cb3173a450ff5bde120c3a01e11c9dccab83b1b2314d4c828bd");
    private static final String ROOT_TOKEN = "fixture-root-token";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @SuppressWarnings("resource")
    private static GenericContainer<?> agent(String localConfig) {
        var container = new GenericContainer<>(IMAGE)
                .withExposedPorts(8500)
                .withCommand("agent", "-dev", "-client=0.0.0.0")
                .withExtraHost("host.docker.internal", "host-gateway")
                .waitingFor(Wait.forHttp("/v1/status/leader").forResponsePredicate(leader -> leader.length() > 2).withStartupTimeout(Duration.ofSeconds(60)));
        if (localConfig != null) container.withEnv("CONSUL_LOCAL_CONFIG", localConfig);
        return container;
    }

    @Test
    void tokenRotatesAcrossGenerationsAndIsEnforcedByARealAclAgent() throws Exception {
        String acl = "{\"acl\":{\"enabled\":true,\"default_policy\":\"deny\",\"tokens\":{\"initial_management\":\""
                + ROOT_TOKEN + "\",\"agent\":\"" + ROOT_TOKEN + "\"}}}";
        try (var consul = agent(acl)) {
            consul.start();
            String base = "http://" + consul.getHost() + ":" + consul.getMappedPort(8500);
            var externalVertx = Vertx.vertx();
            var observer = ConsulClient.create(
                    externalVertx,
                    new ConsulClientOptions()
                            .setHost(consul.getHost())
                            .setPort(consul.getMappedPort(8500))
                            .setAclToken(ROOT_TOKEN));
            var previous = new HashMap<String, String>();
            var context = IGuiceContext.instance();
            try {
                var tokenA = createToken(base, "reset-a");
                var tokenB = createToken(base, "reset-b");
                set(previous, "GUICEDEE_DISCOVERY_MODE", "spi");
                set(previous, "GUICEDEE_CONSUL_AGENT_TEST", "true");
                set(previous, "CONSUL_AGENT_HOST", consul.getHost());
                set(previous, "CONSUL_AGENT_PORT", Integer.toString(consul.getMappedPort(8500)));
                set(previous, "CONSUL_AGENT_HEALTH_PATH", "");
                await(observer.registerService(new ServiceOptions().setId("external").setName("external")));

                // Generation A holds a token that may only manage reset-a.
                generation(previous, tokenA.secret(), "reset-a");
                start(context);
                waitFor(observer, "reset-a", true);
                context.destroy();
                waitFor(observer, "reset-a", false); // deregistered with A's own token
                assertFalse(ConsulPreStartup.getNamedConsulOptions().containsKey("agent"));
                waitFor(observer, "external", true);

                // A's token is revoked; B must not depend on it.
                delete(base, "/v1/acl/token/" + tokenA.accessor());
                generation(previous, tokenB.secret(), "reset-b");
                start(context);
                waitFor(observer, "reset-b", true);
                waitFor(observer, "reset-a", false);
                context.destroy();
                waitFor(observer, "reset-b", false);
                waitFor(observer, "external", true);

                // The agent really enforces the token: a revoked credential cannot advertise anything, and the
                // refusal neither fails startup nor leaves a registration or state behind.
                generation(previous, tokenA.secret(), "reset-c");
                start(context);
                Thread.sleep(500);
                waitFor(observer, "reset-c", false);
                context.destroy();
                assertTrue(ConsulPreStartup.getNamedConsulOptions().isEmpty());
                waitFor(observer, "external", true);
            } finally {
                try {
                    context.destroy();
                } finally {
                    restore(previous);
                    observer.close();
                    await(externalVertx.close());
                }
            }
        }
    }

    @Test
    void realHealthChecksFollowTheGenerationThatAdvertisedThem() throws Exception {
        try (var consul = agent(null)) {
            consul.start();
            var externalVertx = Vertx.vertx();
            var observer = ConsulClient.create(
                    externalVertx,
                    new ConsulClientOptions().setHost(consul.getHost()).setPort(consul.getMappedPort(8500)));
            var hitsA = new AtomicInteger();
            var hitsB = new AtomicInteger();
            var healthyA = externalVertx
                    .createHttpServer()
                    .requestHandler(request -> {
                        hitsA.incrementAndGet();
                        request.response().setStatusCode(200).end("ok");
                    });
            var failingB = externalVertx
                    .createHttpServer()
                    .requestHandler(request -> {
                        hitsB.incrementAndGet();
                        request.response().setStatusCode(503).end("down");
                    });
            var previous = new HashMap<String, String>();
            var context = IGuiceContext.instance();
            try {
                await(healthyA.listen(0, "0.0.0.0"));
                await(failingB.listen(0, "0.0.0.0"));
                set(previous, "GUICEDEE_DISCOVERY_MODE", "spi");
                set(previous, "GUICEDEE_CONSUL_AGENT_TEST", "true");
                set(previous, "CONSUL_AGENT_HOST", consul.getHost());
                set(previous, "CONSUL_AGENT_PORT", Integer.toString(consul.getMappedPort(8500)));
                set(previous, "CONSUL_AGENT_TOKEN", "");
                set(previous, "CONSUL_AGENT_SERVICE_ADDRESS", "host.docker.internal");
                set(previous, "CONSUL_AGENT_HEALTH_INTERVAL", "1s");

                // Generation A: a real HTTP check against A's healthy endpoint turns passing.
                set(previous, "CONSUL_AGENT_SERVICE_NAME", "health-a");
                set(previous, "CONSUL_AGENT_SERVICE_PORT", Integer.toString(healthyA.actualPort()));
                set(previous, "CONSUL_AGENT_HEALTH_PATH", "/a");
                start(context);
                awaitTrue("A passing", () -> passing(observer, "health-a") == 1);
                assertTrue(hitsA.get() > 0, "The agent probed A's endpoint");
                var checksA = await(observer.healthChecks("health-a")).getList();
                assertEquals(1, checksA.size());
                assertEquals(CheckStatus.PASSING, checksA.getFirst().getStatus());
                context.destroy();
                waitFor(observer, "health-a", false);
                assertTrue(await(observer.healthChecks("health-a")).getList().isEmpty(), "A's check is removed with it");
                int hitsAfterDestroy = hitsA.get();

                // Generation B: its own check, against B's failing endpoint, goes critical; A's endpoint is not probed.
                set(previous, "CONSUL_AGENT_SERVICE_NAME", "health-b");
                set(previous, "CONSUL_AGENT_SERVICE_PORT", Integer.toString(failingB.actualPort()));
                set(previous, "CONSUL_AGENT_HEALTH_PATH", "/b");
                start(context);
                waitFor(observer, "health-b", true);
                awaitTrue("B probed", () -> hitsB.get() > 0);
                awaitTrue("B critical", () -> {
                    var checks = await(observer.healthChecks("health-b")).getList();
                    return checks.size() == 1 && checks.getFirst().getStatus() == CheckStatus.CRITICAL;
                });
                assertTrue(hitsB.get() > 0, "The agent probed B's endpoint");
                assertEquals(0, passing(observer, "health-b"), "A failing check keeps B out of the passing set");
                Thread.sleep(2500);
                assertEquals(hitsAfterDestroy, hitsA.get(), "A's endpoint is no longer probed after destroy");
                context.destroy();
                waitFor(observer, "health-b", false);
                assertTrue(await(observer.healthChecks("health-b")).getList().isEmpty());
            } finally {
                try {
                    context.destroy();
                } finally {
                    restore(previous);
                    observer.close();
                    await(healthyA.close());
                    await(failingB.close());
                    await(externalVertx.close());
                }
            }
        }
    }

    private static int passing(ConsulClient client, String name) throws Exception {
        return await(client.healthServiceNodes(name, true)).getList().size();
    }

    private record AclToken(String accessor, String secret) {}

    /** Creates a policy that can write one service name and a token that carries it. */
    private static AclToken createToken(String base, String service) throws Exception {
        var policy = new JsonObject()
                .put("Name", "write-" + service)
                .put("Rules", "service \"" + service + "\" { policy = \"write\" }");
        send(base, "PUT", "/v1/acl/policy", policy);
        var token = new JsonObject()
                .put("Description", "fixture " + service)
                .put("Policies", new io.vertx.core.json.JsonArray().add(new JsonObject().put("Name", "write-" + service)));
        var created = new JsonObject(send(base, "PUT", "/v1/acl/token", token));
        return new AclToken(created.getString("AccessorID"), created.getString("SecretID"));
    }

    private static void delete(String base, String path) throws Exception {
        send(base, "DELETE", path, null);
    }

    private static String send(String base, String method, String path, JsonObject body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path))
                .header("X-Consul-Token", ROOT_TOKEN)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.encode()))
                .build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), method + " " + path + ": " + response.body());
        return response.body();
    }

    private static void generation(Map<String, String> previous, String token, String serviceName) {
        set(previous, "CONSUL_AGENT_TOKEN", token);
        set(previous, "CONSUL_AGENT_SERVICE_NAME", serviceName);
    }

    private static void set(Map<String, String> original, String key, String value) {
        String old = System.setProperty(key, value);
        original.putIfAbsent(key, old);
    }

    private static void restore(Map<String, String> previous) {
        previous.forEach((key, value) -> {
            if (value == null) System.clearProperty(key);
            else System.setProperty(key, value);
        });
    }

    private static void start(IGuiceContext context) throws Exception {
        IGuiceContext.registerModule(ConsulAgentResetTest.class);
        context.inject();
        await(context.getLoadingFinished());
    }

    private interface ThrowingCondition {
        boolean test() throws Exception;
    }

    private static void awaitTrue(String what, ThrowingCondition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.test()) {
            if (System.nanoTime() > deadline) fail("Timed out waiting for: " + what);
            Thread.sleep(100);
        }
    }

    private static void waitFor(ConsulClient client, String name, boolean expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            boolean present = !await(client.catalogServiceNodes(name)).getList().isEmpty();
            if (present == expected) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        fail("Unexpected Consul catalog state for " + name + ", expected present=" + expected);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    @ConsulOptions(value = "agent", registerService = true, healthPath = "")
    public static final class Configuration {}

    public static final class DiscoveryFixture implements IGuiceDiscovery<DiscoveryFixture> {
        @Override
        public Collection<Class<?>> classes() {
            return Boolean.getBoolean("GUICEDEE_CONSUL_AGENT_TEST") ? List.of(Configuration.class) : List.of();
        }
    }
}
