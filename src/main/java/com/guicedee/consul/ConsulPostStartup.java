// SPDX-License-Identifier: Apache-2.0
package com.guicedee.consul;

import com.guicedee.client.services.lifecycle.IGuicePostStartup;
import com.guicedee.client.services.lifecycle.IGuicePreDestroy;
import com.guicedee.vertx.spi.VertXPreStartup;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Future;
import io.vertx.ext.consul.*;
import lombok.extern.log4j.Log4j2;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * Post-startup hook that registers services with Consul and attaches health checks
 * based on discovered {@link ConsulOptions} configurations.
 */
@Log4j2
public class ConsulPostStartup implements IGuicePostStartup<ConsulPostStartup>, IGuicePreDestroy<ConsulPostStartup> {
    private static final ConcurrentLinkedQueue<Registration> REGISTRATIONS = new ConcurrentLinkedQueue<>();

    private record Registration(ConsulClient client, String serviceId, Future<Void> result) {}

    @Override
    public List<Uni<Boolean>> postLoad() {
        return List.of(Uni.createFrom().item(() -> {
            var options = ConsulPreStartup.getNamedConsulOptions();
            for (var entry : options.entrySet()) {
                String name = entry.getKey();
                ConsulOptions opts = entry.getValue();

                if (opts.registerService() && !opts.serviceName().isEmpty()) {
                    registerService(name, opts);
                }
            }
            return true;
        }));
    }

    private void registerService(String name, ConsulOptions opts) {
        log.info("🚀 Registering service '{}' with Consul (name='{}')", opts.serviceName(), name);

        ConsulClientOptions clientOptions = new ConsulClientOptions()
                .setHost(opts.host())
                .setPort(opts.port())
                .setSsl(opts.ssl());
        if (!opts.token().isEmpty()) clientOptions.setAclToken(opts.token());
        if (!opts.datacenter().isEmpty()) clientOptions.setDc(opts.datacenter());

        ConsulClient client = ConsulClient.create(VertXPreStartup.getVertx(), clientOptions);

        ServiceOptions serviceOptions =
                new ServiceOptions().setName(opts.serviceName()).setPort(opts.servicePort());

        if (!opts.serviceId().isEmpty()) {
            serviceOptions.setId(opts.serviceId());
        }
        if (!opts.serviceAddress().isEmpty()) {
            serviceOptions.setAddress(opts.serviceAddress());
        }

        // Register health check
        if (!opts.healthPath().isEmpty() && opts.servicePort() > 0) {
            String checkUrl = "http://" + (opts.serviceAddress().isEmpty() ? "localhost" : opts.serviceAddress()) + ":"
                    + opts.servicePort() + opts.healthPath();
            CheckOptions check = new CheckOptions()
                    .setHttp(checkUrl)
                    .setInterval(opts.healthInterval())
                    .setDeregisterAfter(opts.deregisterAfter());
            serviceOptions.setCheckOptions(check);
        }

        String serviceId = opts.serviceId().isEmpty() ? opts.serviceName() : opts.serviceId();
        Future<Void> result = client.registerService(serviceOptions)
                .onSuccess(v -> log.info("✅ Service '{}' registered with Consul", opts.serviceName()))
                .onFailure(err -> log.warn(
                        "⚠️ Failed to register service '{}' with Consul: {}", opts.serviceName(), err.getMessage()));
        REGISTRATIONS.add(new Registration(client, serviceId, result));
    }

    @Override
    public void onDestroy() {
        List<Registration> registrations = new ArrayList<>();
        for (Registration registration; (registration = REGISTRATIONS.poll()) != null; ) {
            registrations.add(registration);
        }
        try {
            List<Future<Void>> deregistrations = registrations.stream()
                    .map(registration -> registration.result()
                            .compose(ignored -> registration.client().deregisterService(registration.serviceId()))
                            .onSuccess(ignored -> log.info("Service '{}' deregistered from Consul",
                                    registration.serviceId()))
                            .onFailure(error -> log.debug("Consul cleanup for '{}': {}",
                                    registration.serviceId(), error.getMessage())))
                    .toList();
            Future.join(deregistrations).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.warn("Consul deregistration interrupted");
        } catch (Exception error) {
            log.warn("Consul deregistration did not complete successfully", error);
        } finally {
            try {
                registrations.forEach(registration -> registration.client().close());
            } finally {
                ConsulPreStartup.getNamedConsulOptions().clear();
                ConsulPreStartup.getPackageConsulOptions().clear();
            }
        }
    }

    @Override
    public Integer sortOrder() {
        return Integer.MIN_VALUE + 700;
    }
}
