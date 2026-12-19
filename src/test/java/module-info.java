// SPDX-License-Identifier: Apache-2.0
import com.guicedee.client.services.websocket.GuicedWebSocketOnAddToGroup;
import com.guicedee.client.services.websocket.GuicedWebSocketOnPublish;
import com.guicedee.client.services.websocket.GuicedWebSocketOnRemoveFromGroup;
import com.guicedee.vertx.websockets.test.WebSocketsResetTest;

module guiced.vertx.tests.sockets {
    requires com.guicedee.vertx.sockets;
    requires com.google.guice;
    requires org.junit.jupiter.api;
    requires com.guicedee.client;
    requires com.guicedee.guicedinjection;
    requires transitive io.vertx.core;
    requires java.net.http;
    requires com.guicedee.jsonrepresentation;

    provides GuicedWebSocketOnAddToGroup with WebSocketsResetTest.MembershipHandler;
    provides GuicedWebSocketOnRemoveFromGroup with WebSocketsResetTest.MembershipHandler;
    provides GuicedWebSocketOnPublish with WebSocketsResetTest.DecliningPublisher, WebSocketsResetTest.SelectivePublisher;

    opens com.guicedee.vertx.websockets.test to
            com.google.guice,
            org.junit.platform.commons;
}
