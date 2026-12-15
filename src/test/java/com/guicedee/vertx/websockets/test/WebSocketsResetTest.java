package com.guicedee.vertx.websockets.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.scopes.CallScopeProperties;
import com.guicedee.client.scopes.CallScoper;
import com.guicedee.client.services.websocket.GuicedWebSocketOnAddToGroup;
import com.guicedee.client.services.websocket.GuicedWebSocketOnPublish;
import com.guicedee.client.services.websocket.GuicedWebSocketOnRemoveFromGroup;
import com.guicedee.client.services.websocket.IGuicedWebSocket;
import com.guicedee.client.services.websocket.IWebSocketMessageReceiver;
import com.guicedee.client.services.websocket.WebSocketMessageReceiver;
import com.guicedee.vertx.websockets.GuicedWebSocket;
import com.guicedee.vertx.websockets.VertxSocketHttpWebSocketConfigurator;
import com.guicedee.vertx.websockets.WebSocketException;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Vertx;
import io.vertx.core.http.ServerWebSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Owner-level evidence for GuicedEE/GuicedVertxWeb#4 (WebSockets): configuration A, connect, broadcast, destroy,
 * configuration B, connect, broadcast, in one JVM on loopback with free ports. A connected socket must be closed by
 * destroy, the static group registries must be empty, and B's sockets must be served by B's own event bus
 * consumers rather than a consumer left on A's.
 */
public class WebSocketsResetTest {
    private static final String HOST = "127.0.0.1";
    private static final String[] KEYS = {
        "HTTP_HOST", "HTTP_PORT", "HTTP_ENABLED", "HTTPS_ENABLED", "GUICEDEE_DISCOVERY_MODE"
    };

    private final Map<String, String> previous = new HashMap<>();

    @BeforeEach
    void isolate() {
        for (String key : KEYS) previous.put(key, System.getProperty(key));
        System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        System.setProperty("HTTP_HOST", HOST);
        System.setProperty("HTTP_ENABLED", "true");
        System.setProperty("HTTPS_ENABLED", "false");
    }

    @AfterEach
    void restore() {
        try {
            IGuiceContext.instance().destroy();
        } finally {
            previous.forEach((key, value) -> {
                if (value == null) System.clearProperty(key);
                else System.setProperty(key, value);
            });
        }
    }

    private static int freePort() throws Exception {
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            return socket.getLocalPort();
        }
    }

    private static void start(int port) throws Exception {
        System.setProperty("HTTP_PORT", Integer.toString(port));
        IGuiceContext.registerModule(WebSocketsResetTest.class);
        var context = IGuiceContext.instance();
        context.inject();
        context.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static void awaitTrue(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("Timed out waiting for: " + message);
            Thread.sleep(20);
        }
    }

    private static final class Client implements WebSocket.Listener {
        final CompletableFuture<String> firstMessage = new CompletableFuture<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        WebSocket socket;

        static Client connect(HttpClient http, int port) throws Exception {
            var client = new Client();
            client.socket = http.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .buildAsync(URI.create("ws://" + HOST + ":" + port + "/"), client)
                    .get(10, TimeUnit.SECONDS);
            return client;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            firstMessage.complete(data.toString());
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed.complete(statusCode);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closed.complete(-1);
        }
    }

    private static void broadcastEveryone(String text) {
        IGuiceContext.get(Vertx.class).eventBus().publish("Everyone", text);
    }

    /** One generation: start on its own port, serve a socket through the event bus, destroy, assert nothing is left. */
    private static void generation(HttpClient http, String text) throws Exception {
        int port = freePort();
        start(port);
        var client = Client.connect(http, port);
        awaitTrue(
                () -> VertxSocketHttpWebSocketConfigurator.groupSockets.containsKey("Everyone"),
                text + ": the socket joined Everyone");
        broadcastEveryone(text);
        assertEquals(text, client.firstMessage.get(10, TimeUnit.SECONDS), "served by the previous generation's consumer");
        assertFalse(VertxSocketHttpWebSocketConfigurator.groupCallScopeProperties.isEmpty());

        IGuiceContext.instance().destroy();
        assertNotNull(client.closed.get(10, TimeUnit.SECONDS), text + ": the connected socket was closed by destroy");
        try (var closed = new Socket()) {
            assertThrows(ConnectException.class, () -> closed.connect(new InetSocketAddress(HOST, port), 3000));
        }
        awaitTrue(
                () -> VertxSocketHttpWebSocketConfigurator.groupSockets.isEmpty()
                        && VertxSocketHttpWebSocketConfigurator.groupConsumers.isEmpty()
                        && VertxSocketHttpWebSocketConfigurator.groupCallScopeProperties.isEmpty(),
                text + ": group registries were emptied: sockets=" + VertxSocketHttpWebSocketConfigurator.groupSockets
                        + " consumers=" + VertxSocketHttpWebSocketConfigurator.groupConsumers.keySet()
                        + " scopes=" + VertxSocketHttpWebSocketConfigurator.groupCallScopeProperties.keySet());
    }

    @Test
    void connectionsGroupsAndConsumersDoNotSurviveDestroy() throws Exception {
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        for (int generation = 0; generation < 5; generation++) generation(http, "hello-" + generation);
    }

    @Test
    void nullMembershipResultsFallBackToTheLocalRegistry() throws Exception {
        int port = freePort();
        start(port);
        try (var http = HttpClient.newHttpClient()) {
            var client = Client.connect(http, port);
            try {
                var groups = VertxSocketHttpWebSocketConfigurator.groupSockets;
                awaitTrue(() -> !groups.getOrDefault("Everyone", List.of()).isEmpty(),
                        "client joined Everyone");
                ServerWebSocket serverSocket = groups.get("Everyone").getFirst();
                Vertx vertx = IGuiceContext.get(Vertx.class);
                vertx.executeBlocking(() -> {
                    var scoper = IGuiceContext.get(CallScoper.class);
                    scoper.enter();
                    try {
                        scoper.seed(ServerWebSocket.class, serverSocket);
                        var socket = new GuicedWebSocket(vertx, new CallScopeProperties());
                        socket.addToGroup("test-membership");
                        assertEquals(serverSocket, groups.get("test-membership").getFirst());
                        socket.removeFromGroup("test-membership");
                        assertFalse(groups.containsKey("test-membership"));
                        return null;
                    } finally {
                        scoper.exit();
                    }
                }).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            } finally {
                client.socket.abort();
            }
        }
    }

    @Test
    void interruptedMembershipHandlersPreserveTheInterruptFlag() throws Exception {
        start(freePort());
        var socket = new GuicedWebSocket(IGuiceContext.get(Vertx.class), new CallScopeProperties());

        assertPreservesInterrupt(() -> socket.addToGroup("test-interrupt"));
        assertPreservesInterrupt(() -> socket.removeFromGroup("test-interrupt"));
    }

    private static void assertPreservesInterrupt(Executable operation) {
        Thread.currentThread().interrupt();
        try {
            var failure = assertThrows(WebSocketException.class, operation);
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void laterPublishHandlerCanHandleAfterEarlierHandlerDeclines() throws Exception {
        start(freePort());
        var vertx = IGuiceContext.get(Vertx.class);
        var socket = new GuicedWebSocket(vertx, new CallScopeProperties());
        var bus = vertx.eventBus();
        var handled = new CompletableFuture<String>();
        var fallback = new CompletableFuture<String>();
        var handledConsumer = bus.<String>consumer("test-handled", msg -> handled.complete(msg.body()));
        var fallbackConsumer = bus.<String>consumer("test-fallback", msg -> fallback.complete(msg.body()));
        try {
            handledConsumer.completion().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            fallbackConsumer.completion().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            socket.broadcastMessage("test-handled", "original");
            bus.publish("test-handled", "sentinel");
            socket.broadcastMessage("test-fallback", "fallback");
            assertEquals("sentinel", handled.get(10, TimeUnit.SECONDS));
            assertEquals("fallback", fallback.get(10, TimeUnit.SECONDS));
        } finally {
            handledConsumer.unregister();
            fallbackConsumer.unregister();
        }
    }

    @Test
    void messageDispatchRecoversAfterMalformedJson() throws Exception {
        int port = freePort();
        start(port);
        IGuicedWebSocket.addReceiver(new EchoReceiver(), "test-echo");
        try (var http = HttpClient.newHttpClient()) {
            var client = Client.connect(http, port);
            try {
                client.socket.sendText("{", true).get(10, TimeUnit.SECONDS);
                client.socket.sendText("{\"action\":\"test-echo\"}", true).get(10, TimeUnit.SECONDS);
                assertEquals("test-echo", client.firstMessage.get(10, TimeUnit.SECONDS));
            } finally {
                client.socket.abort();
            }
        } finally {
            IGuicedWebSocket.messageListeners.remove("test-echo");
        }
    }

    private static final class EchoReceiver implements IWebSocketMessageReceiver<Void, EchoReceiver> {
        @Override
        public Set<String> messageNames() {
            return Set.of("test-echo");
        }

        @Override
        public Uni<Void> receiveMessage(WebSocketMessageReceiver<?> message) {
            IGuiceContext.get(GuicedWebSocket.class)
                    .broadcastMessageSync(message.getBroadcastGroup(), message.getAction());
            return Uni.createFrom().voidItem();
        }
    }

    public static final class MembershipHandler implements GuicedWebSocketOnAddToGroup<MembershipHandler>,
            GuicedWebSocketOnRemoveFromGroup<MembershipHandler> {
        @Override
        public CompletableFuture<Boolean> onAddToGroup(String group) {
            return "test-interrupt".equals(group) ? new CompletableFuture<>() : CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Boolean> onRemoveFromGroup(String group) {
            return onAddToGroup(group);
        }
    }

    public static final class DecliningPublisher implements GuicedWebSocketOnPublish<DecliningPublisher> {
        @Override
        public boolean publish(String group, String message) {
            return false;
        }

        @Override
        public Integer sortOrder() {
            return 1;
        }
    }

    public static final class SelectivePublisher implements GuicedWebSocketOnPublish<SelectivePublisher> {
        @Override
        public boolean publish(String group, String message) {
            return "test-handled".equals(group);
        }

        @Override
        public Integer sortOrder() {
            return 2;
        }
    }
}
