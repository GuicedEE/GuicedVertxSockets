// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.websockets.test;

import com.guicedee.client.scopes.CallScopeProperties;
import com.guicedee.vertx.websockets.GuicedWebSocket;
import com.guicedee.vertx.websockets.VertxSocketHttpWebSocketConfigurator;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.guicedee.vertx.websockets.VertxSocketHttpWebSocketConfigurator.groupCallScopeProperties;
import static com.guicedee.vertx.websockets.VertxSocketHttpWebSocketConfigurator.groupConsumers;
import static com.guicedee.vertx.websockets.VertxSocketHttpWebSocketConfigurator.groupSockets;
import static org.junit.jupiter.api.Assertions.*;

class WebSocketDeliveryTest {
    private static final String DELIVERY_GROUP = "delivery-test-group";
    private static final String HANDLER_ID = "delivery-test-handler";
    private static final int MAX_MESSAGE_BYTES = 1024 * 1024;
    private static final int GROUP_CAPACITY = 4096;

    @Test
    void writesAtTheUtf8ByteLimitAndCleansUpAfterWriteFailure() {
        var fixture = new SocketFixture();
        String atLimit = "é".repeat(MAX_MESSAGE_BYTES / 2);
        register(fixture.socket);
        try {
            GuicedWebSocket.writeMessageToSocket(atLimit, fixture.socket);
            assertEquals(List.of(atLimit), fixture.writes);
            assertRegistered(fixture.socket);

            fixture.write.fail("write failed");

            assertRemoved();
            assertNull(fixture.closeCode);
        } finally {
            VertxSocketHttpWebSocketConfigurator.removeSocket(fixture.socket);
        }
    }

    @Test
    void closesOnAnOversizedMessageOrAFullWriteQueue() {
        assertSlowConsumerClosed(new SocketFixture(), "é".repeat(MAX_MESSAGE_BYTES / 2) + "a");

        var fixture = new SocketFixture();
        fixture.queueFull = true;
        assertSlowConsumerClosed(fixture, "within the byte limit");
    }

    @Test
    void removesAnAlreadyClosedSocketWithoutWriting() {
        var fixture = new SocketFixture();
        fixture.closed = true;
        register(fixture.socket);
        try {
            GuicedWebSocket.writeMessageToSocket("ignored", fixture.socket);

            assertRemoved();
            assertTrue(fixture.writes.isEmpty());
            assertNull(fixture.closeCode);
        } finally {
            VertxSocketHttpWebSocketConfigurator.removeSocket(fixture.socket);
        }
    }

    @Test
    void validatesGroupNamesAndKeepsOneConsumerUntilTheLastSocketLeaves() throws Exception {
        var first = new SocketFixture().socket;
        var second = new SocketFixture().socket;
        String group = "g".repeat(256);
        var vertx = Vertx.vertx();
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> VertxSocketHttpWebSocketConfigurator.configureGroupListener(vertx, null, first));
            assertThrows(IllegalArgumentException.class,
                    () -> VertxSocketHttpWebSocketConfigurator.configureGroupListener(vertx, group + "g", first));
            assertFalse(groupSockets.containsKey(group + "g"));
            assertFalse(groupConsumers.containsKey(group + "g"));

            VertxSocketHttpWebSocketConfigurator.configureGroupListener(vertx, group, first);
            VertxSocketHttpWebSocketConfigurator.configureGroupListener(vertx, group, first);
            VertxSocketHttpWebSocketConfigurator.configureGroupListener(vertx, group, second);
            assertEquals(List.of(first, second), groupSockets.get(group));
            assertEquals(1, groupConsumers.get(group).size());
            var consumer = groupConsumers.get(group).getFirst();
            consumer.completion().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

            VertxSocketHttpWebSocketConfigurator.removeFromGroup(group, first);
            assertEquals(List.of(second), groupSockets.get(group));
            assertSame(consumer, groupConsumers.get(group).getFirst());
            assertTrue(consumer.isRegistered());

            VertxSocketHttpWebSocketConfigurator.removeFromGroup(group, second);
            assertFalse(groupSockets.containsKey(group));
            assertFalse(groupConsumers.containsKey(group));
        } finally {
            VertxSocketHttpWebSocketConfigurator.removeFromGroup(group, first);
            VertxSocketHttpWebSocketConfigurator.removeFromGroup(group, second);
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void rejectsNewGroupsAndRecipientsAtCapacity() throws Exception {
        var member = new SocketFixture().socket;
        var newcomer = new SocketFixture().socket;
        String fullGroup = "delivery-test-full-group";
        String newGroup = "delivery-test-new-group";
        var occupiedGroups = new ArrayList<String>();
        var recipients = new ArrayList<>(Collections.nCopies(GROUP_CAPACITY, member));
        var vertx = Vertx.vertx();
        try {
            groupSockets.put(fullGroup, recipients);
            for (int index = 1; index < GROUP_CAPACITY; index++) {
                String occupiedGroup = "delivery-test-occupied-" + index;
                groupSockets.put(occupiedGroup, List.of());
                occupiedGroups.add(occupiedGroup);
            }

            var groupFailure = assertThrows(IllegalStateException.class,
                    () -> VertxSocketHttpWebSocketConfigurator.configureGroupListener(vertx, newGroup, newcomer));
            assertEquals("WebSocket group capacity reached", groupFailure.getMessage());
            assertFalse(groupSockets.containsKey(newGroup));
            assertFalse(groupConsumers.containsKey(newGroup));

            var recipientFailure = assertThrows(IllegalStateException.class,
                    () -> VertxSocketHttpWebSocketConfigurator.configureGroupListener(vertx, fullGroup, newcomer));
            assertEquals("WebSocket recipient capacity reached", recipientFailure.getMessage());
            assertEquals(GROUP_CAPACITY, recipients.size());
            assertFalse(recipients.contains(newcomer));
        } finally {
            groupSockets.remove(fullGroup);
            groupSockets.keySet().removeAll(occupiedGroups);
            groupConsumers.remove(fullGroup);
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    private static void assertSlowConsumerClosed(SocketFixture fixture, String message) {
        register(fixture.socket);
        try {
            GuicedWebSocket.writeMessageToSocket(message, fixture.socket);

            assertRemoved();
            assertTrue(fixture.writes.isEmpty());
            assertEquals(Short.valueOf((short) 1013), fixture.closeCode);
            assertEquals("Slow consumer", fixture.closeReason);
        } finally {
            VertxSocketHttpWebSocketConfigurator.removeSocket(fixture.socket);
        }
    }

    private static void register(ServerWebSocket socket) {
        groupSockets.put(DELIVERY_GROUP, new ArrayList<>(List.of(socket)));
        groupCallScopeProperties.put(HANDLER_ID, new CallScopeProperties());
    }

    private static void assertRegistered(ServerWebSocket socket) {
        assertEquals(List.of(socket), groupSockets.get(DELIVERY_GROUP));
        assertTrue(groupCallScopeProperties.containsKey(HANDLER_ID));
    }

    private static void assertRemoved() {
        assertFalse(groupSockets.containsKey(DELIVERY_GROUP));
        assertFalse(groupCallScopeProperties.containsKey(HANDLER_ID));
    }

    private static final class SocketFixture {
        final Promise<Void> write = Promise.promise();
        final List<String> writes = new ArrayList<>();
        boolean closed;
        boolean queueFull;
        Short closeCode;
        String closeReason;

        final ServerWebSocket socket = (ServerWebSocket) Proxy.newProxyInstance(
                ServerWebSocket.class.getClassLoader(),
                new Class<?>[]{ServerWebSocket.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isClosed" -> closed;
                    case "writeQueueFull" -> queueFull;
                    case "textHandlerID" -> HANDLER_ID;
                    case "headers" -> MultiMap.caseInsensitiveMultiMap();
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "writeTextMessage" -> {
                        writes.add((String) args[0]);
                        yield write.future();
                    }
                    case "shutdown" -> {
                        closeCode = (Short) args[1];
                        closeReason = (String) args[2];
                        yield Future.succeededFuture();
                    }
                    default -> throw new AssertionError("Unexpected socket call: " + method);
                });
    }
}
