// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.websockets;

import tools.jackson.databind.ObjectMapper;
import com.google.inject.Inject;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.scopes.CallScope;
import com.guicedee.client.scopes.CallScopeProperties;
import com.guicedee.client.services.websocket.IGuicedWebSocket;
import com.guicedee.client.services.websocket.WebSocketMessageReceiver;
import com.guicedee.client.services.websocket.GuicedWebSocketOnAddToGroup;
import com.guicedee.client.services.websocket.GuicedWebSocketOnPublish;
import com.guicedee.client.services.websocket.GuicedWebSocketOnRemoveFromGroup;
import io.smallrye.mutiny.Uni;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;
import lombok.extern.log4j.Log4j2;
import org.jspecify.annotations.NonNull;

import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ExecutionException;

/**
 * Call-scoped WebSocket facade that coordinates group membership, message
 * broadcasting, and inbound message dispatch.
 *
 * <p>This verticle integrates with Guiced SPI hooks to allow custom behavior
 * for group lifecycle and publish operations, while falling back to the default
 * group registry when no handlers are present.</p>
 *
 * @see GuicedWebSocketOnAddToGroup
 * @see GuicedWebSocketOnRemoveFromGroup
 * @see GuicedWebSocketOnPublish
 * @see VertxSocketHttpWebSocketConfigurator
 */
@CallScope
@Log4j2
public class GuicedWebSocket extends AbstractVerticle implements IGuicedWebSocket {
    static final String REQUEST_CONTEXT_ID = "RequestContextId";

    public GuicedWebSocket() {}

    public GuicedWebSocket(Vertx vertx, CallScopeProperties properties) {
        this.vertx = Objects.requireNonNull(vertx);
        this.callScopeProperties = Objects.requireNonNull(properties);
    }

    @Inject
    private CallScopeProperties callScopeProperties;

    @Inject
    void setVertx(Vertx vertx) {
        this.vertx = vertx;
    }

    /**
     * Adds this WebSocket connection to a named group.
     *
     * Attempts to use registered SPI handlers first; if none are found or if they
     * do not handle the add, falls back to the default group management system.
     *
     * @param groupName the group identifier (not null, e.g., "chat:lobby")
     * @throws WebSocketException if the group operation fails
     * @throws NullPointerException if groupName is null
     *
     * @see GuicedWebSocketOnAddToGroup
     * @see #removeFromGroup(String)
     */
    @Override
    public void addToGroup(@NonNull String groupName) throws WebSocketException {
        try {
            Set<? extends GuicedWebSocketOnAddToGroup<?>> handlers =
                IGuiceContext.loaderToSet(ServiceLoader.load(GuicedWebSocketOnAddToGroup.class));
            for (GuicedWebSocketOnAddToGroup<?> handler : handlers) {
                if (Boolean.TRUE.equals(handler.onAddToGroup(groupName).get())) {
                    return;
                }
            }
            VertxSocketHttpWebSocketConfigurator.addToGroup(groupName, IGuiceContext.get(ServerWebSocket.class));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebSocketException("Interrupted while attempting to add to group: " + groupName, e);
        } catch (ExecutionException | RuntimeException e) {
            throw new WebSocketException("Failed to add to group: " + groupName, e);
        }
    }

    /**
     * Removes this WebSocket connection from a named group.
     *
     * Attempts to use registered SPI handlers first; if none are found or if they
     * do not handle the removal, falls back to the default group management system.
     *
     * @param groupName the group identifier (not null, e.g., "chat:lobby")
     * @throws WebSocketException if the group operation fails
     * @throws NullPointerException if groupName is null
     *
     * @see GuicedWebSocketOnRemoveFromGroup
     * @see #addToGroup(String)
     */
    @Override
    public void removeFromGroup(@NonNull String groupName) throws WebSocketException {
        try {
            Set<? extends GuicedWebSocketOnRemoveFromGroup<?>> handlers =
                IGuiceContext.loaderToSet(ServiceLoader.load(GuicedWebSocketOnRemoveFromGroup.class));
            for (GuicedWebSocketOnRemoveFromGroup<?> handler : handlers) {
                if (Boolean.TRUE.equals(handler.onRemoveFromGroup(groupName).get())) {
                    return;
                }
            }
            VertxSocketHttpWebSocketConfigurator.removeFromGroup(groupName, IGuiceContext.get(ServerWebSocket.class));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebSocketException("Interrupted while attempting to remove from group: " + groupName, e);
        } catch (ExecutionException | RuntimeException e) {
            throw new WebSocketException("Failed to remove from group: " + groupName, e);
        }
    }

    /**
     * Broadcasts a message to all WebSocket connections in a named group.
     *
     * <p>This method publishes the message to the group's EventBus address;
     * all connected clients subscribed to the group receive the message.</p>
     *
     * @param groupName the group identifier (not null, e.g., "chat:lobby")
     * @param message the message payload (not null; will be text-encoded)
     * @throws WebSocketException if broadcast fails (e.g., EventBus error)
     * @throws NullPointerException if groupName or message is null
     *
     * @see #broadcastMessage(String)
     * @see #broadcastMessageSync(String, String)
     */
    public void broadcastMessage(@NonNull String groupName, @NonNull String message) throws WebSocketException {
        String contextId = Objects.toString(callScopeProperties.getProperties().get(REQUEST_CONTEXT_ID), "");
        if (!contextId.isEmpty() || !publishThroughHandlers(groupName, message)) {
            vertx.eventBus().publish(groupName, message);
        }
    }

    private boolean publishThroughHandlers(String groupName, String message) {
        Set<? extends GuicedWebSocketOnPublish<?>> handlers =
            IGuiceContext.loaderToSet(ServiceLoader.load(GuicedWebSocketOnPublish.class));
        try {
            for (GuicedWebSocketOnPublish<?> handler : handlers) {
                if (handler.publish(groupName, message)) {
                    return true;
                }
            }
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebSocketException("Interrupted while broadcasting to " + groupName, e);
        } catch (Exception e) {
            throw new WebSocketException("Failed to broadcast to " + groupName, e);
        }
    }

    /**
     * Writes a text message to a WebSocket.
     *
     * @param message the message to write (not null)
     * @param socket the WebSocket destination (not null)
     * @throws NullPointerException if message or socket is null
     */
    public static synchronized void writeMessageToSocket(@NonNull String message, @NonNull ServerWebSocket socket) {
        if (socket.isClosed()) {
            VertxSocketHttpWebSocketConfigurator.removeSocket(socket);
            return;
        }
        if (message.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 1024 * 1024 || socket.writeQueueFull()) {
            VertxSocketHttpWebSocketConfigurator.removeSocket(socket);
            com.guicedee.vertx.WebSocketBackpressure.close(socket, (short) 1013, "Slow consumer");
            return;
        }
        socket.writeTextMessage(message)
                .onFailure(ignored -> VertxSocketHttpWebSocketConfigurator.removeSocket(socket));
    }

    /**
     * Broadcasts a message to the current WebSocket connection.
     *
     * <p>Sends the message only to this connection's request context ID.</p>
     *
     * @param message the message payload (not null)
     * @throws NullPointerException if message is null
     *
     * @see #broadcastMessage(String, String)
     */
    public void broadcastMessage(@NonNull String message) {
        vertx.eventBus()
                .send(
                        callScopeProperties
                                .getProperties()
                                .get(REQUEST_CONTEXT_ID)
                                .toString(),
                        message);
    }

    /**
     * Broadcasts a message synchronously to the current WebSocket connection.
     *
     * <p>This is a synchronous variant that immediately writes to the socket,
     * without going through the EventBus.</p>
     *
     * @param groupName the group identifier (not null; preserved for context)
     * @param message the message payload (not null)
     * @throws NullPointerException if groupName or message is null
     *
     * @see #broadcastMessage(String, String)
     */
    public void broadcastMessageSync(@NonNull String groupName, @NonNull String message) {
        writeMessageToSocket(
                message, ((ServerWebSocket) callScopeProperties.getProperties().get("ServerWebSocket")));
    }

    /**
     * Receives and processes a text message from the WebSocket.
     *
     * <p>Deserializes the message as JSON, dispatches to registered handlers,
     * and returns an async Uni for non-blocking composition.</p>
     *
     * @param message the JSON message payload (not null)
     * @return a Uni that completes when message processing is done
     * @throws NullPointerException if message is null
     *
     * @see #receiveMessage(WebSocketMessageReceiver)
     */
    public Uni<Void> receiveMessage(@NonNull String message) {
        return Uni.createFrom()
                .item(() -> IGuiceContext.get(ObjectMapper.class).readValue(message, WebSocketMessageReceiver.class))
                .onItem().transformToUni(this::dispatchMessage)
                .onFailure().invoke(e -> log.error("WebSocket message dispatch failed", e))
                .replaceWithVoid();
    }

    /**
     * Receives and processes a deserialized message from the WebSocket.
     *
     * <p>Dispatches to registered handlers and returns an async Uni for
     * non-blocking composition.</p>
     *
     * @param messageReceived the deserialized message (not null)
     * @return a Uni that completes when message processing is done
     * @throws NullPointerException if messageReceived is null
     *
     * @see #receiveMessage(String)
     */
    public Uni<Void> receiveMessage(@NonNull WebSocketMessageReceiver<?> messageReceived) {
        return Uni.createFrom().deferred(() -> dispatchMessage(messageReceived))
                .onFailure().invoke(e -> log.error("WebSocket message dispatch failed", e))
                .replaceWithVoid();
    }

    private Uni<?> dispatchMessage(WebSocketMessageReceiver<?> message) {
        message.setBroadcastGroup(callScopeProperties.getProperties().get(REQUEST_CONTEXT_ID).toString());
        var receiver = IGuicedWebSocket.getMessagesListeners().get(message.getAction());
        if (receiver != null) {
            return receiver.receiveMessage(message);
        }
        log.warn("No WebSocket action registered for {}", message.getAction());
        return Uni.createFrom().voidItem();
    }
}
