package com.addon4lert.util;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Centralized registry for session-scoped state resets across all 4lert packs.
 * Eliminates ad-hoc manual static field cleanup on JOIN / DISCONNECT / respawn
 * and guarantees every registered component is reset even if one handler fails.
 */
public final class SessionStateRegistry {
    public enum ResetReason {
        JOIN,
        DISCONNECT,
        WORLD_CHANGE,
        MANUAL
    }

    private static final Map<String, Consumer<ResetReason>> HANDLERS =
            Collections.synchronizedMap(new LinkedHashMap<>());

    private SessionStateRegistry() {
    }

    public static void register(String name, Consumer<ResetReason> handler) {
        if (name == null || name.isBlank() || handler == null) return;
        HANDLERS.put(name, handler);
    }

    public static void registerOnDisconnect(String name, Runnable handler) {
        if (handler == null) return;
        register(name, reason -> {
            if (reason == ResetReason.DISCONNECT || reason == ResetReason.MANUAL) {
                handler.run();
            }
        });
    }

    public static void registerOnAll(String name, Runnable handler) {
        if (handler == null) return;
        register(name, reason -> handler.run());
    }

    public static int resetAll(ResetReason reason) {
        ResetReason effective = reason != null ? reason : ResetReason.MANUAL;
        Map<String, Consumer<ResetReason>> snapshot;
        synchronized (HANDLERS) {
            snapshot = new LinkedHashMap<>(HANDLERS);
        }
        int executed = 0;
        for (Map.Entry<String, Consumer<ResetReason>> entry : snapshot.entrySet()) {
            try {
                entry.getValue().accept(effective);
                executed++;
            } catch (Throwable t) {
                DiagnosticLog.warnOnce(
                        "session-reset:" + entry.getKey(),
                        "Session state reset failed for " + entry.getKey() + " (" + effective + ")",
                        t
                );
            }
        }
        return executed;
    }

    public static Set<String> registeredNames() {
        synchronized (HANDLERS) {
            return Set.copyOf(HANDLERS.keySet());
        }
    }

    public static void clearForTests() {
        HANDLERS.clear();
    }
}
