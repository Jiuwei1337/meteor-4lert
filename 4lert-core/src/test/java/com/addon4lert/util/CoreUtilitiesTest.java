package com.addon4lert.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CoreUtilitiesTest {

    @AfterEach
    void tearDown() {
        SessionStateRegistry.clearForTests();
        DiagnosticLog.resetLoggedKeys();
    }

    @Test
    void diagnosticLogDeduplicatesPerKey() {
        assertFalse(DiagnosticLog.wasLogged("test-key"));
        DiagnosticLog.warnOnce("test-key", "First warning");
        DiagnosticLog.warnOnce("test-key", "Duplicate warning");
        DiagnosticLog.debugOnce("test-key-2", "Debug message", new RuntimeException("boom"));

        assertTrue(DiagnosticLog.wasLogged("test-key"));
        assertTrue(DiagnosticLog.wasLogged("test-key-2"));
        assertEquals(2, DiagnosticLog.getLoggedCount());

        DiagnosticLog.resetLoggedKeys();
        assertEquals(0, DiagnosticLog.getLoggedCount());
    }

    @Test
    void sessionStateRegistryIsolatesFailuresAndRespectsReason() {
        List<String> calls = new ArrayList<>();
        AtomicInteger disconnectOnlyCount = new AtomicInteger();

        SessionStateRegistry.register("first", reason -> calls.add("first:" + reason));
        SessionStateRegistry.register("failing", reason -> {
            calls.add("failing:" + reason);
            throw new IllegalStateException("simulated failure");
        });
        SessionStateRegistry.registerOnDisconnect("disconnectOnly", disconnectOnlyCount::incrementAndGet);
        SessionStateRegistry.registerOnAll("last", () -> calls.add("last"));

        int joinExecuted = SessionStateRegistry.resetAll(SessionStateRegistry.ResetReason.JOIN);
        assertEquals(3, joinExecuted); // first, disconnectOnly (no-op), last; failing threw
        assertEquals(0, disconnectOnlyCount.get());
        assertTrue(calls.contains("first:JOIN"));
        assertTrue(calls.contains("last"));
        assertTrue(DiagnosticLog.wasLogged("session-reset:failing"));

        SessionStateRegistry.resetAll(SessionStateRegistry.ResetReason.DISCONNECT);
        assertEquals(1, disconnectOnlyCount.get());
    }
}
