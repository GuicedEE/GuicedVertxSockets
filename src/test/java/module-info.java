module guiced.vertx.tests.sockets {
    requires com.guicedee.vertx.sockets;
    requires com.google.guice;
    requires org.junit.jupiter.api;
    requires com.guicedee.client;
    requires com.guicedee.guicedinjection;
    requires transitive io.vertx.core;
    requires java.net.http;
    requires com.guicedee.jsonrepresentation;

    opens com.guicedee.vertx.websockets.test to
            com.google.guice,
            org.junit.platform.commons;
}
