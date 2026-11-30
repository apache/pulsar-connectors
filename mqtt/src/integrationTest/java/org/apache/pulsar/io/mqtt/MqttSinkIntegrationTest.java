/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.pulsar.io.mqtt;

import static org.mockito.Mockito.mock;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.fail;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.pulsar.functions.api.Record;
import org.apache.pulsar.io.core.SinkContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

public class MqttSinkIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(MqttSinkIntegrationTest.class);

    private static final int MQTT_PORT = 1883;
    private static final String TEST_TOPIC = "pulsar/mqtt/e2e";
    private static final String RECONNECT_TEST_TOPIC = "pulsar/mqtt/e2e/reconnect";
    private static final DockerImageName MOSQUITTO_IMAGE = DockerImageName.parse("eclipse-mosquitto:2");

    // Pinned so testReconnectAfterBrokerRestart keeps the same host port after the container restarts.
    private final int brokerHostPort = findFreePort();

    private final GenericContainer<?> mqttContainer = new GenericContainer<>(MOSQUITTO_IMAGE)
            .withExposedPorts(MQTT_PORT)
            // Without an explicit wait strategy and startup timeout, a stalled image pull hangs
            // @BeforeClass with no bound, taking the whole CI job to its 45-minute limit.
            .waitingFor(Wait.forListeningPort())
            .withStartupTimeout(Duration.ofMinutes(3))
            .withCreateContainerCmdModifier(cmd -> Objects.requireNonNull(cmd.getHostConfig())
                    .withPortBindings(new Ports(
                            new PortBinding(Ports.Binding.bindPort(brokerHostPort), new ExposedPort(MQTT_PORT)))));

    @BeforeClass(alwaysRun = true)
    public void beforeClass() {
        mqttContainer.start();
    }

    @AfterClass(alwaysRun = true)
    public void afterClass() {
        mqttContainer.stop();
    }

    @Test(timeOut = 120_000)
    public void testWriteE2EWithMosquitto() throws Exception {
        BlockingQueue<String> receivedPayloads = new LinkedBlockingQueue<>();
        CountDownLatch ackLatch = new CountDownLatch(3);
        AtomicBoolean failCalled = new AtomicBoolean(false);

        Mqtt5AsyncClient subscriber = connectSubscriber("mqtt-sink-e2e-subscriber");
        try {
            subscribe(subscriber, TEST_TOPIC, receivedPayloads);

            Map<String, Object> config = baseSinkConfig(TEST_TOPIC);
            config.put("clientId", "mqtt-sink-e2e-publisher");

            try (MqttSink sink = new MqttSink()) {
                sink.open(config, mock(SinkContext.class));

                for (int i = 0; i < 3; i++) {
                    sink.write(new TestRecord(("msg-" + i).getBytes(StandardCharsets.UTF_8), ackLatch, failCalled));
                }

                assertTrue(ackLatch.await(10, TimeUnit.SECONDS), "Timed out waiting for record.ack()");
                assertFalse(failCalled.get(), "record.fail() should not be called on successful publish");

                assertEquals(receivedPayloads.poll(10, TimeUnit.SECONDS), "msg-0");
                assertEquals(receivedPayloads.poll(10, TimeUnit.SECONDS), "msg-1");
                assertEquals(receivedPayloads.poll(10, TimeUnit.SECONDS), "msg-2");
            }
        } finally {
            disconnectQuietly(subscriber);
        }
    }

    @Test(timeOut = 120_000)
    public void testWriteE2EWithDynamicTopicProperty() throws Exception {
        String defaultTopic = "pulsar/mqtt/e2e/default";
        String dynamicTopic = "pulsar/mqtt/e2e/device-1";
        BlockingQueue<String> defaultPayloads = new LinkedBlockingQueue<>();
        BlockingQueue<String> dynamicPayloads = new LinkedBlockingQueue<>();
        CountDownLatch ackLatch = new CountDownLatch(2);
        AtomicBoolean failCalled = new AtomicBoolean(false);

        Mqtt5AsyncClient subscriber = connectSubscriber("mqtt-sink-e2e-dynamic-subscriber");
        try {
            subscribe(subscriber, defaultTopic, defaultPayloads);
            subscribe(subscriber, dynamicTopic, dynamicPayloads);

            Map<String, Object> config = baseSinkConfig(defaultTopic);
            config.put("topicProperty", "mqttTopic");
            config.put("clientId", "mqtt-sink-e2e-dynamic-publisher");

            try (MqttSink sink = new MqttSink()) {
                sink.open(config, mock(SinkContext.class));

                sink.write(new TestRecord(
                        "dynamic-msg".getBytes(StandardCharsets.UTF_8),
                        ackLatch,
                        failCalled,
                        Map.of("mqttTopic", dynamicTopic)));
                sink.write(new TestRecord(
                        "default-msg".getBytes(StandardCharsets.UTF_8),
                        ackLatch,
                        failCalled));

                assertTrue(ackLatch.await(10, TimeUnit.SECONDS), "Timed out waiting for record.ack()");
                assertFalse(failCalled.get(), "record.fail() should not be called on successful publish");

                assertEquals(dynamicPayloads.poll(10, TimeUnit.SECONDS), "dynamic-msg");
                assertEquals(defaultPayloads.poll(10, TimeUnit.SECONDS), "default-msg");
            }
        } finally {
            disconnectQuietly(subscriber);
        }
    }

    @Test(timeOut = 120_000)
    public void testReconnectAfterBrokerRestart() throws Exception {
        Map<String, Object> config = baseSinkConfig(RECONNECT_TEST_TOPIC);
        config.put("clientId", "mqtt-sink-e2e-reconnect-publisher");

        try (MqttSink sink = new MqttSink()) {
            sink.open(config, mock(SinkContext.class));

            CountDownLatch ackLatch = new CountDownLatch(1);
            AtomicBoolean failCalled = new AtomicBoolean(false);
            sink.write(new TestRecord("before-restart".getBytes(StandardCharsets.UTF_8), ackLatch, failCalled));
            assertTrue(ackLatch.await(10, TimeUnit.SECONDS), "publish was not acked before restart");
            assertFalse(failCalled.get(), "record.fail() should not be called on successful publish");

            DockerClientFactory.instance().client()
                    .restartContainerCmd(mqttContainer.getContainerId())
                    .withTimeout(5)
                    .exec();

            BlockingQueue<String> receivedPayloads = new LinkedBlockingQueue<>();
            Mqtt5AsyncClient subscriber = connectSubscriberWhenReady("mqtt-sink-e2e-reconnect-subscriber");
            try {
                subscribe(subscriber, RECONNECT_TEST_TOPIC, receivedPayloads);
                publishUntilReceived(sink, receivedPayloads, "after-restart");
            } finally {
                disconnectQuietly(subscriber);
            }
        }
    }

    // A docker-level restart bypasses the container's wait strategy, so the broker may not
    // accept connections right away.
    private Mqtt5AsyncClient connectSubscriberWhenReady(String clientId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        Exception lastFailure = null;
        while (System.nanoTime() < deadline) {
            try {
                return connectSubscriber(clientId);
            } catch (Exception e) {
                lastFailure = e;
                TimeUnit.MILLISECONDS.sleep(500);
            }
        }
        throw new AssertionError("Broker did not accept connections after restart", lastFailure);
    }

    // Waiting for the ack is not enough after a connection loss: the record may be dropped
    // with fail() while the client is still reconnecting.
    private void publishUntilReceived(MqttSink sink, BlockingQueue<String> receivedPayloads,
                                      String payload) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            CountDownLatch ackLatch = new CountDownLatch(1);
            sink.write(new TestRecord(payload.getBytes(StandardCharsets.UTF_8), ackLatch, new AtomicBoolean(false)));
            if (ackLatch.await(1, TimeUnit.SECONDS)
                    && payload.equals(receivedPayloads.poll(10, TimeUnit.SECONDS))) {
                return;
            }
        }
        fail("Timed out waiting for payload '" + payload + "' to be delivered");
    }

    private Mqtt5AsyncClient connectSubscriber(String clientId) throws Exception {
        Mqtt5AsyncClient subscriber = MqttClient.builder()
                .useMqttVersion5()
                .serverHost(mqttContainer.getHost())
                .serverPort(mqttContainer.getMappedPort(MQTT_PORT))
                .identifier(clientId)
                .buildAsync();
        subscriber.connectWith()
                .cleanStart(true)
                .send()
                .get(10, TimeUnit.SECONDS);
        return subscriber;
    }

    private void subscribe(Mqtt5AsyncClient subscriber, String topic,
                           BlockingQueue<String> payloads) throws Exception {
        subscriber.subscribeWith()
                .topicFilter(topic)
                .callback(publish -> payloads.add(
                        new String(publish.getPayloadAsBytes(), StandardCharsets.UTF_8)))
                .send()
                .get(10, TimeUnit.SECONDS);
    }

    private static int findFreePort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to probe a free host port for the MQTT broker", e);
        }
    }

    private Map<String, Object> baseSinkConfig(String topic) {
        Map<String, Object> config = new HashMap<>();
        config.put("serverHost", mqttContainer.getHost());
        config.put("serverPort", mqttContainer.getMappedPort(MQTT_PORT));
        config.put("topic", topic);
        config.put("qos", 1);
        config.put("connectionTimeoutMs", 10000);
        return config;
    }

    private void disconnectQuietly(Mqtt5AsyncClient subscriber) {
        try {
            subscriber.disconnectWith()
                    .sessionExpiryInterval(0)
                    .send()
                    .get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("Failed to disconnect MQTT subscriber in test cleanup", e);
        }
    }

    private static final class TestRecord implements Record<byte[]> {
        private final byte[] value;
        private final CountDownLatch ackLatch;
        private final AtomicBoolean failCalled;
        private final Map<String, String> properties;

        private TestRecord(byte[] value, CountDownLatch ackLatch, AtomicBoolean failCalled) {
            this(value, ackLatch, failCalled, Collections.emptyMap());
        }

        private TestRecord(byte[] value, CountDownLatch ackLatch, AtomicBoolean failCalled,
                           Map<String, String> properties) {
            this.value = value;
            this.ackLatch = ackLatch;
            this.failCalled = failCalled;
            this.properties = properties;
        }

        @Override
        public byte[] getValue() {
            return value;
        }

        @Override
        public Map<String, String> getProperties() {
            return properties;
        }

        @Override
        public void ack() {
            ackLatch.countDown();
        }

        @Override
        public void fail() {
            failCalled.set(true);
        }
    }
}
