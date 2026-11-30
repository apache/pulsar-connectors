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

import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.fail;
import com.hivemq.client.mqtt.MqttClientConfig;
import com.hivemq.client.mqtt.MqttClientState;
import com.hivemq.client.mqtt.lifecycle.MqttClientDisconnectedContext;
import com.hivemq.client.mqtt.lifecycle.MqttClientReconnector;
import com.hivemq.client.mqtt.lifecycle.MqttDisconnectSource;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5ClientBuilder;
import com.hivemq.client.mqtt.mqtt5.message.connect.Mqtt5ConnectBuilder;
import com.hivemq.client.mqtt.mqtt5.message.connect.connack.Mqtt5ConnAck;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.pulsar.functions.api.Record;
import org.apache.pulsar.io.core.SinkContext;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

public class MqttSinkTest {

    @Test
    public void writeShouldCallFailWhenPublishThrowsSynchronously() {
        Mqtt5AsyncClient mqttClient = mock(Mqtt5AsyncClient.class);
        when(mqttClient.publishWith()).thenThrow(new RuntimeException("publish failed"));
        MqttSink sink = newSinkWithOpenedClient(mqttClient);
        TestRecord record = new TestRecord("x".getBytes(), new CountDownLatch(1), new AtomicBoolean(false));

        sink.write(record);

        assertTrue(record.isFailed(), "record.fail() should be called");
    }

    @Test(expectedExceptions = IllegalArgumentException.class,
            expectedExceptionsMessageRegExp = "password cannot be set when username is blank")
    public void openShouldPropagateConfigValidationFailure() throws Exception {
        Map<String, Object> invalidConfig = baseConfigMap();
        invalidConfig.put("username", "");
        invalidConfig.put("password", "pwd");
        try (MqttSink sink = new MqttSink()) {
            sink.open(invalidConfig, mock(SinkContext.class));
        }
    }

    @Test
    public void closeShouldBeSafeWhenSinkWasNeverOpened() {
        new MqttSink().close();
    }

    @Test
    public void clientShouldDisableReconnectWhenConfigured() {
        Map<String, Object> config = baseConfigMap();
        config.put("reconnectEnabled", false);
        MqttSink sink = newSinkWithOpenedClient(mock(Mqtt5AsyncClient.class), config);

        assertFalse(clientConfigOf(sink).getAutomaticReconnect().isPresent());
    }

    @DataProvider(name = "reconnectSettings")
    public Object[][] reconnectSettings() {
        return new Object[][] {{true}, {false}};
    }

    @Test(dataProvider = "reconnectSettings")
    public void disconnectShouldOnlyLogStackTraceAtDebug(boolean reconnect) {
        Map<String, Object> config = baseConfigMap();
        config.put("reconnectEnabled", reconnect);
        MqttSink sink = newSinkWithOpenedClient(mock(Mqtt5AsyncClient.class), config);
        Throwable cause = new IllegalStateException("broker unavailable");
        MqttClientReconnector reconnector = mock(MqttClientReconnector.class, Mockito.RETURNS_SELF);
        when(reconnector.isReconnect()).thenReturn(reconnect);
        when(reconnector.getAttempts()).thenReturn(2);
        MqttClientDisconnectedContext context = mock(MqttClientDisconnectedContext.class);
        when(context.getSource()).thenReturn(MqttDisconnectSource.CLIENT);
        when(context.getCause()).thenReturn(cause);
        when(context.getReconnector()).thenReturn(reconnector);

        List<LogEvent> events = captureDisconnectLogs(sink, context);

        assertEquals(events.size(), 2);
        LogEvent warning = events.get(0);
        assertEquals(warning.getLevel(), Level.WARN);
        assertNull(warning.getThrown(), "WARN must not include the stack trace");
        String message = warning.getMessage().getFormattedMessage();
        assertTrue(message.contains("localhost:1883"));
        assertTrue(message.contains("reconnect=" + reconnect));
        assertTrue(message.contains("attempts=2"));
        assertTrue(message.contains("broker unavailable"));
        assertEquals(events.get(1).getLevel(), Level.DEBUG);
        assertSame(events.get(1).getThrown(), cause);
    }

    @Test(timeOut = 20_000)
    public void closeAfterFailedOpenShouldCancelPendingReconnect() throws Exception {
        int port = freePort();
        Map<String, Object> config = baseConfigMap();
        config.put("serverHost", "127.0.0.1");
        config.put("serverPort", port);
        config.put("clientId", "mqtt-sink-close-cancels-reconnect");
        config.put("connectionTimeoutMs", 500L);

        MqttSink sink = new MqttSink();
        try {
            sink.open(config, mock(SinkContext.class));
            fail("open should time out when the broker is unreachable");
        } catch (TimeoutException expected) {
            await().atMost(5, TimeUnit.SECONDS)
                    .until(() -> sink.clientState() == MqttClientState.DISCONNECTED_RECONNECT);
        } finally {
            sink.close();
        }

        // Make the broker reachable while the previously queued attempt would still be waiting.
        try (ServerSocket server = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(4_000);
            try (Socket accepted = server.accept()) {
                fail("MQTT client connected after close(), state=" + sink.clientState());
            } catch (SocketTimeoutException expected) {
            }
        }
        assertEquals(sink.clientState(), MqttClientState.DISCONNECTED);
    }

    @Test
    public void resolveTopicShouldUseDynamicTopicFromRecordProperty() {
        Map<String, Object> config = baseConfigMap();
        config.put("topicProperty", "mqttTopic");
        MqttSink sink = newSinkWithOpenedClient(mock(Mqtt5AsyncClient.class), config);

        TestRecord record = new TestRecord(
                "x".getBytes(),
                new CountDownLatch(1),
                new AtomicBoolean(false),
                Map.of("mqttTopic", "dynamic/topic"));

        assertEquals(sink.resolveTopic(record), "dynamic/topic");
    }

    @Test
    public void resolveTopicShouldFallBackToDefaultTopicWhenPropertyMissing() {
        Map<String, Object> config = baseConfigMap();
        config.put("topicProperty", "mqttTopic");
        MqttSink sink = newSinkWithOpenedClient(mock(Mqtt5AsyncClient.class), config);

        TestRecord record = new TestRecord(
                "x".getBytes(),
                new CountDownLatch(1),
                new AtomicBoolean(false),
                Collections.emptyMap());

        assertEquals(sink.resolveTopic(record), "test/topic");
    }

    @Test
    public void resolveTopicShouldFallBackToDefaultTopicWhenPropertiesNull() {
        Map<String, Object> config = baseConfigMap();
        config.put("topicProperty", "mqttTopic");
        MqttSink sink = newSinkWithOpenedClient(mock(Mqtt5AsyncClient.class), config);

        TestRecord record = new TestRecord(
                "x".getBytes(),
                new CountDownLatch(1),
                new AtomicBoolean(false),
                null);

        assertEquals(sink.resolveTopic(record), "test/topic");
    }

    private static MqttClientConfig clientConfigOf(MqttSink sink) {
        ArgumentCaptor<Mqtt5ClientBuilder> builder = ArgumentCaptor.forClass(Mqtt5ClientBuilder.class);
        verify(sink).buildClient(builder.capture());
        return builder.getValue().buildAsync().getConfig();
    }

    private static List<LogEvent> captureDisconnectLogs(MqttSink sink, MqttClientDisconnectedContext context) {
        List<LogEvent> events = new ArrayList<>();
        Appender appender = mock(Appender.class);
        when(appender.getName()).thenReturn("mqtt-sink-test");
        when(appender.isStarted()).thenReturn(true);
        doAnswer(invocation -> {
            events.add(((LogEvent) invocation.getArgument(0)).toImmutable());
            return null;
        }).when(appender).append(any(LogEvent.class));
        Logger logger = (Logger) LogManager.getLogger(MqttSink.class);
        Level originalLevel = logger.getLevel();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            var listeners = clientConfigOf(sink).getDisconnectedListeners();
            listeners.get(listeners.size() - 1).onDisconnected(context);
        } finally {
            logger.removeAppender(appender);
            logger.setLevel(originalLevel);
        }
        return events;
    }

    private MqttSink newSinkWithOpenedClient(Mqtt5AsyncClient mqttClient) {
        return newSinkWithOpenedClient(mqttClient, baseConfigMap());
    }

    private MqttSink newSinkWithOpenedClient(Mqtt5AsyncClient mqttClient, Map<String, Object> config) {
        try {
            @SuppressWarnings("unchecked")
            Mqtt5ConnectBuilder.Send<CompletableFuture<Mqtt5ConnAck>> connectBuilder =
                    mock(Mqtt5ConnectBuilder.Send.class, Mockito.RETURNS_SELF);
            when(mqttClient.connectWith()).thenReturn(connectBuilder);
            when(connectBuilder.send())
                    .thenReturn(CompletableFuture.completedFuture(null));

            MqttSink sink = Mockito.spy(new MqttSink());
            doReturn(mqttClient).when(sink).buildClient(any());
            sink.open(config, mock(SinkContext.class));
            return sink;
        } catch (Exception e) {
            throw new AssertionError("Failed to initialize MqttSink test fixture", e);
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static Map<String, Object> baseConfigMap() {
        Map<String, Object> config = new HashMap<>();
        config.put("serverHost", "localhost");
        config.put("serverPort", 1883);
        config.put("topic", "test/topic");
        config.put("qos", 1);
        config.put("connectionTimeoutMs", 1000L);
        config.put("keepAliveIntervalSec", 60);
        config.put("cleanStart", true);
        return config;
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

        private boolean isFailed() {
            return failCalled.get();
        }
    }
}
