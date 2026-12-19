// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.websockets.test;

import com.guicedee.vertx.websockets.WebSocketServerOptions;
import org.junit.jupiter.api.Test;

import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class WebSocketServerOptionsTest {
    @Test
    void acceptsDefaultsAndInclusiveCompressionEndpoints() {
        var options = new WebSocketServerOptions();
        assertFalse(options.isPerMessageCompressionSupported());
        assertDoesNotThrow(options::validate);

        options.setMaxChunkSize(1);
        options.setMaxFrameSize(1);
        options.setMaxGroupSize(1);
        options.setIdleTimeoutSeconds(1);
        options.setCompressionLevel(0);
        assertDoesNotThrow(options::validate);
        options.setCompressionLevel(9);
        assertDoesNotThrow(options::validate);
    }

    @Test
    void rejectsValuesImmediatelyOutsideTheSupportedRanges() {
        assertInvalid(options -> options.setMaxChunkSize(0), "maxChunkSize must be > 0");
        assertInvalid(options -> options.setMaxFrameSize(0), "maxFrameSize must be > 0");
        assertInvalid(options -> options.setCompressionLevel(-1), "compressionLevel must be 0-9");
        assertInvalid(options -> options.setCompressionLevel(10), "compressionLevel must be 0-9");
        assertInvalid(options -> options.setMaxGroupSize(0), "maxGroupSize must be > 0");
        assertInvalid(options -> options.setIdleTimeoutSeconds(0), "idleTimeoutSeconds must be > 0");
    }

    private static void assertInvalid(Consumer<WebSocketServerOptions> configure, String expectedMessage) {
        var options = new WebSocketServerOptions();
        configure.accept(options);
        assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, options::validate).getMessage());
    }
}
