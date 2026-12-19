// SPDX-License-Identifier: Apache-2.0
package com.guicedee.consul.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.consul.ConsulOptions;
import com.guicedee.consul.ConsulPreStartup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.ext.consul.ConsulClient;
import io.vertx.ext.consul.ConsulClientOptions;
import io.vertx.ext.consul.ServiceOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Tag("integration")
public class ConsulResetTest {
    @Test
    void deregistersOwnedAdvertisementsAcrossRestartAndPreservesExternalService() throws Exception {
        assumeTrue(isDockerAvailable(),
                "Docker is not available; ConsulStubResetTest covers the loopback-stub subset");
        var image = DockerImageName.parse("hashicorp/consul:1.21@sha256:6126c30072690cb3173a450ff5bde120c3a01e11c9dccab83b1b2314d4c828bd");
        try (var agent = new GenericContainer<>(image)
                .withExposedPorts(8500)
                .withCommand("agent", "-dev", "-client=0.0.0.0")
                .waitingFor(Wait.forHttp("/v1/status/leader").forResponsePredicate(leader -> leader.length() > 2).withStartupTimeout(Duration.ofSeconds(30)))) {
            agent.start();
            var externalVertx = Vertx.vertx();
            var observer = ConsulClient.create(externalVertx,
                    new ConsulClientOptions().setHost(agent.getHost()).setPort(agent.getMappedPort(8500)));
            var previous = new HashMap<String, String>();
            var context = IGuiceContext.instance();
            try {
                set(previous, "GUICEDEE_DISCOVERY_MODE", "spi");
                set(previous, "GUICEDEE_CONSUL_RESET_TEST", "true");
                set(previous, "CONSUL_RESET_HOST", agent.getHost());
                set(previous, "CONSUL_RESET_PORT", Integer.toString(agent.getMappedPort(8500)));
                set(previous, "CONSUL_RESET_NAME", "consul-a");
                set(previous, "CONSUL_RESET_SERVICE_NAME", "reset-a");
                await(observer.registerService(new ServiceOptions().setId("external").setName("external")));
                start(context);
                waitFor(observer, "reset-a", true);
                context.destroy();
                waitFor(observer, "reset-a", false);
                assertFalse(ConsulPreStartup.getNamedConsulOptions().containsKey("consul-a"));
                waitFor(observer, "external", true);

                System.setProperty("CONSUL_RESET_NAME", "consul-b");
                System.setProperty("CONSUL_RESET_SERVICE_NAME", "reset-b");
                start(context);
                waitFor(observer, "reset-b", true);
                waitFor(observer, "reset-a", false);
                context.destroy();
                waitFor(observer, "reset-b", false);
                waitFor(observer, "external", true);
            } finally {
                try {
                    context.destroy();
                } finally {
                    previous.forEach((key, value) -> {
                        if (value == null) System.clearProperty(key);
                        else System.setProperty(key, value);
                    });
                    observer.close();
                    await(externalVertx.close());
                }
            }
        }
    }

    private static boolean isDockerAvailable() {
        try {
            Process process = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void set(Map<String, String> original, String key, String value) {
        original.put(key, System.setProperty(key, value));
    }

    private static void start(IGuiceContext context) throws Exception {
        IGuiceContext.registerModule(ConsulResetTest.class);
        context.inject();
        await(context.getLoadingFinished());
    }

    private static void waitFor(ConsulClient client, String name, boolean expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            boolean present = !await(client.catalogServiceNodes(name)).getList().isEmpty();
            if (present == expected) return;
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        fail("Unexpected Consul catalog state for " + name + ", expected present=" + expected);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @ConsulOptions(value = "reset", registerService = true, healthPath = "")
    public static final class Configuration {}

    public static final class DiscoveryFixture implements IGuiceDiscovery<DiscoveryFixture> {
        @Override
        public List<Class<?>> classes() {
            return Boolean.getBoolean("GUICEDEE_CONSUL_RESET_TEST") ? List.of(Configuration.class) : List.of();
        }
    }
}
