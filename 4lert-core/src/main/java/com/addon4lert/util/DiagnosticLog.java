package com.addon4lert.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rate-limited diagnostic logger for reflection bridges, compatibility hooks,
 * and non-fatal runtime fallbacks. Ensures failures are surfaced once per key
 * instead of being silently swallowed or spamming the game log at 20 TPS.
 */
public final class DiagnosticLog {
    private static final Logger LOGGER = LoggerFactory.getLogger("4lert");
    private static final int MAX_TRACKED_KEYS = 512;
    private static final Set<String> LOGGED_KEYS = ConcurrentHashMap.newKeySet();

    private DiagnosticLog() {
    }

    public static void warnOnce(String key, String message, Throwable cause) {
        if (!recordKey(key)) return;
        if (cause != null) {
            LOGGER.warn("[4lert] {} ({}: {})", message, cause.getClass().getSimpleName(), cause.getMessage(), cause);
        } else {
            LOGGER.warn("[4lert] {}", message);
        }
    }

    public static void warnOnce(String key, String message) {
        warnOnce(key, message, null);
    }

    public static void debugOnce(String key, String message, Throwable cause) {
        if (!recordKey(key)) return;
        if (cause != null) {
            LOGGER.debug("[4lert] {} ({}: {})", message, cause.getClass().getSimpleName(), cause.getMessage());
        } else {
            LOGGER.debug("[4lert] {}", message);
        }
    }

    public static void debugOnce(String key, String message) {
        debugOnce(key, message, null);
    }

    public static boolean wasLogged(String key) {
        return key != null && LOGGED_KEYS.contains(key);
    }

    public static int getLoggedCount() {
        return LOGGED_KEYS.size();
    }

    public static void resetLoggedKeys() {
        LOGGED_KEYS.clear();
    }

    private static boolean recordKey(String key) {
        if (key == null || key.isEmpty()) return true;
        if (LOGGED_KEYS.size() >= MAX_TRACKED_KEYS && !LOGGED_KEYS.contains(key)) {
            LOGGED_KEYS.clear();
        }
        return LOGGED_KEYS.add(key);
    }
}
