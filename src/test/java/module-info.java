// SPDX-License-Identifier: Apache-2.0
open module com.guicedee.consul.test {
    requires transitive com.guicedee.consul;
    requires com.guicedee.guicedinjection;
    requires com.google.guice;
    requires io.vertx.core;
    requires io.vertx.consul.client;
    requires org.testcontainers;
    requires org.junit.jupiter;
    requires java.net.http;

    provides com.guicedee.client.services.IGuiceDiscovery with
            com.guicedee.consul.test.ConsulResetTest.DiscoveryFixture,
            com.guicedee.consul.test.ConsulStubResetTest.StubDiscoveryFixture,
            com.guicedee.consul.test.ConsulAgentResetTest.DiscoveryFixture;
}
