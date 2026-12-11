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
package org.apache.pulsar.io.kinesis;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.fail;
import com.google.common.util.concurrent.SettableFuture;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.schema.GenericObject;
import org.apache.pulsar.functions.api.Record;
import org.apache.pulsar.io.core.SinkContext;
import org.awaitility.Awaitility;
import org.testng.annotations.Test;
import software.amazon.kinesis.producer.IrrecoverableError;
import software.amazon.kinesis.producer.KinesisProducer;
import software.amazon.kinesis.producer.KinesisProducerConfiguration;
import software.amazon.kinesis.producer.UserRecordResult;

/**
 * Tests the shutdown behaviour of {@link KinesisSink} using a mocked {@link KinesisProducer}, so that neither
 * the native KPL daemon nor Kinesis (localstack) is needed.
 */
public class KinesisSinkCloseTest {

    /**
     * A publish failure (e.g. "Rate exceeded for shard") with retainOrdering=true makes the next write() throw,
     * which makes the function instance close the sink. While closing, KPL fails all in-flight records with
     * "IrrecoverableError: Destroy is called", which re-schedules retries on the sink's scheduled executor.
     *
     * After close() the sink must not leave any live non-daemon thread behind. A leaked non-daemon thread keeps
     * the JVM alive after the function instance has shut down, so the process neither exits nor gets restarted
     * and nothing consumes from the topic anymore.
     */
    @Test
    public void testCloseAfterPublishFailureDoesNotLeakNonDaemonThreads() throws Exception {
        final Queue<SettableFuture<UserRecordResult>> pendingFutures = new ConcurrentLinkedQueue<>();
        final KinesisProducer producer = mock(KinesisProducer.class);
        when(producer.addUserRecord(anyString(), anyString(), any(ByteBuffer.class))).thenAnswer(invocation -> {
            SettableFuture<UserRecordResult> future = SettableFuture.create();
            pendingFutures.add(future);
            return future;
        });
        // like the real KPL, destroy() fails everything that is still in flight. It then stays busy for a while,
        // so that a retry scheduled by the failure callback (retry delay is 1 ms) would fire before close() returns,
        // i.e. before the executor is shut down. Only the "closed" guard can prevent that retry.
        doAnswer(invocation -> {
            SettableFuture<UserRecordResult> future;
            while ((future = pendingFutures.poll()) != null) {
                future.setException(new IrrecoverableError("Destroy is called"));
            }
            Thread.sleep(200);
            return null;
        }).when(producer).destroy();

        final Set<Thread> threadsBefore = new HashSet<>(Thread.getAllStackTraces().keySet());

        final KinesisSink sink = new KinesisSink() {
            @Override
            KinesisProducer createKinesisProducer(KinesisProducerConfiguration kinesisConfig) {
                return producer;
            }
        };
        sink.open(createConfig(), mock(SinkContext.class));

        // 1. first record is published, but Kinesis rejects it
        sink.write(createRecord());
        assertEquals(pendingFutures.size(), 1);
        pendingFutures.poll().setException(new RuntimeException("Rate exceeded for shard"));

        // 2. the failure triggers a background retry of the same record, which is in flight again
        Awaitility.await().untilAsserted(() -> verify(producer, times(2))
                .addUserRecord(anyString(), anyString(), any(ByteBuffer.class)));

        // 3. the next write fails fast because of retainOrdering, this is what makes the instance close the sink
        try {
            sink.write(createRecord());
            fail("write() is expected to fail after a failed publish when retainOrdering is enabled");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("publish failure"), expected.getMessage());
        }

        // 4. the function instance closes the sink
        sink.close();

        // the failure caused by destroy() must not be retried: no further publish after the initial one and
        // the single retry from step 2
        verify(producer, times(2)).addUserRecord(anyString(), anyString(), any(ByteBuffer.class));

        // 5. nothing started by the sink may stay alive and keep the JVM from exiting
        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            Set<String> leaked = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> !threadsBefore.contains(t))
                    .filter(Thread::isAlive)
                    .filter(t -> !t.isDaemon())
                    // awaitility's own polling thread is created lazily, after the snapshot was taken
                    .filter(t -> !t.getName().startsWith("awaitility-thread"))
                    .map(Thread::getName)
                    .collect(Collectors.toSet());
            assertTrue(leaked.isEmpty(), "KinesisSink.close() leaked non-daemon threads: " + leaked);
        });
    }

    private static Record<GenericObject> createRecord() {
        Message<GenericObject> message = mock(Message.class);
        when(message.getData()).thenReturn("hello".getBytes(StandardCharsets.UTF_8));
        return new Record<GenericObject>() {
            @Override
            public Optional<String> getKey() {
                return Optional.of("key");
            }

            @Override
            public GenericObject getValue() {
                // value comes from the raw message data, not from the GenericObject
                return null;
            }

            @Override
            public Optional<Message<GenericObject>> getMessage() {
                return Optional.of(message);
            }
        };
    }

    private static Map<String, Object> createConfig() {
        Map<String, Object> map = new HashMap<>();
        map.put("awsKinesisStreamName", "my-stream");
        map.put("awsRegion", "us-east-1");
        map.put("awsCredentialPluginParam", "{\"accessKey\":\"access\",\"secretKey\":\"secret\"}");
        map.put("retainOrdering", true);
        map.put("retryInitialDelayInMillis", 1);
        return map;
    }
}
