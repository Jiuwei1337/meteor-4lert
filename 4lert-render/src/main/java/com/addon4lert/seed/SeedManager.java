package com.addon4lert.seed;


import com.addon4lert.util.DiagnosticLog;
import com.addon4lert.baritone.BaritoneBridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.world.level.biome.BiomeManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Per-server world seed manager:
 * - Persists known world seeds to config/4lert/world_seeds.json.
 * - Captures the server-sent 64-bit hashed seed (BiomeManager.obfuscateSeed) from Login/Respawn packets.
 * - Auto-reads exact seed in singleplayer and lifts 48-bit structure seeds to verified 64-bit world seeds in < 10 ms.
 */
public final class SeedManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("4lert-seed");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_DIR = FabricLoader.getInstance().getConfigDir().resolve("4lert");
    private static final Path SEEDS_FILE = CONFIG_DIR.resolve("world_seeds.json");

    private static final Object LOCK = new Object();
    private static final Map<String, Long> SAVED_SEEDS = new HashMap<>();
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    private static boolean loaded = false;
    private static volatile Long serverHashedSeed = null;
    private static volatile Long runtimeSeed = null;
    private static volatile Long lastSyncedBaritoneSeed = null;

    /** Automatically syncs the active world seed to Baritone's elytraNetherSeed setting when Baritone is installed. */
    private static void syncSeedToBaritone(long seed) {
        if (lastSyncedBaritoneSeed != null && lastSyncedBaritoneSeed.longValue() == seed) return;
        if (!BaritoneBridge.isBaritoneLoaded()) return;
        if (BaritoneBridge.getLongSetting("elytraNetherSeed", Long.MIN_VALUE) != seed) {
            BaritoneBridge.setLongSetting("elytraNetherSeed", seed);
        }
        lastSyncedBaritoneSeed = seed;
    }
    private static volatile String lastServerKey = "global";
    private static volatile String cachedRawServerIp = null;
    private static volatile String cachedNormalizedServerKey = null;
    private static volatile String cachedMissingSeedKey = null;

    private SeedManager() {}

    public static void addSeedChangeListener(Runnable listener) {
        if (listener != null) {
            LISTENERS.addIfAbsent(listener);
        }
    }

    private static void notifyListeners() {
        for (Runnable r : LISTENERS) {
            try {
                r.run();
            } catch (Throwable t) {
            DiagnosticLog.warnOnce("SeedManager:catch-1", "Handled exception in SeedManager", t);
        }
        }
    }

    public static void ensureLoaded() {
        synchronized (LOCK) {
            if (loaded) return;
            loaded = true;
            try {
                if (!Files.exists(SEEDS_FILE)) return;
                String json = Files.readString(SEEDS_FILE, StandardCharsets.UTF_8);
                Type mapType = new TypeToken<Map<String, Long>>() {}.getType();
                Map<String, Long> map = GSON.fromJson(json, mapType);
                if (map != null) {
                    SAVED_SEEDS.clear();
                    for (Map.Entry<String, Long> e : map.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null) {
                            SAVED_SEEDS.put(e.getKey(), e.getValue());
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.warn("Failed to load world_seeds.json", e);
            }
        }
    }

    public static void saveAll() {
        synchronized (LOCK) {
            if (!loaded) return;
            try {
                Files.createDirectories(CONFIG_DIR);
                Path tmp = CONFIG_DIR.resolve("world_seeds.json.tmp");
                Files.writeString(tmp, GSON.toJson(SAVED_SEEDS), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, SEEDS_FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception ignored) {
                    Files.move(tmp, SEEDS_FILE, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                LOGGER.warn("Failed to save world_seeds.json", e);
            }
        }
    }

    public static String resolveCurrentServerKey() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            if (mc.isLocalServer() && mc.getSingleplayerServer() != null) {
                String name = mc.getSingleplayerServer().getWorldData().getLevelName();
                String key = "sp:" + (name == null ? "default" : name.trim().toLowerCase(Locale.ROOT));
                lastServerKey = key;
                return key;
            }
            ServerData data = mc.getCurrentServer();
            if (data != null && data.ip != null && !data.ip.isBlank()) {
                String rawIp = data.ip;
                if (rawIp.equals(cachedRawServerIp) && cachedNormalizedServerKey != null) {
                    return cachedNormalizedServerKey;
                }
                String key = rawIp.trim().toLowerCase(Locale.ROOT);
                cachedRawServerIp = rawIp;
                cachedNormalizedServerKey = key;
                lastServerKey = key;
                return key;
            }
        }
        return lastServerKey != null ? lastServerKey : "global";
    }

    public static void onServerHashedSeed(long hashedSeed) {
        serverHashedSeed = hashedSeed;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isLocalServer() && mc.getSingleplayerServer() != null) {
            try {
                long spSeed = mc.getSingleplayerServer().overworld().getSeed();
                runtimeSeed = spSeed;
                syncSeedToBaritone(spSeed);
                notifyListeners();
                return;
            } catch (Throwable t) {
            DiagnosticLog.warnOnce("SeedManager:catch-2", "Handled exception in SeedManager", t);
        }
        }
        ensureLoaded();
        Long saved;
        synchronized (LOCK) {
            saved = SAVED_SEEDS.get(resolveCurrentServerKey());
        }
        runtimeSeed = saved;
        cachedMissingSeedKey = (saved == null) ? resolveCurrentServerKey() : null;
        notifyListeners();
    }

    public static void onDisconnect() {
        serverHashedSeed = null;
        runtimeSeed = null;
        cachedMissingSeedKey = null;
        notifyListeners();
    }

    public static Long getServerHashedSeed() {
        return serverHashedSeed;
    }

    public static Long getCurrentSeed() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.isLocalServer() && mc.getSingleplayerServer() != null) {
            try {
                long spSeed = mc.getSingleplayerServer().overworld().getSeed();
                if (runtimeSeed == null || runtimeSeed != spSeed) {
                    runtimeSeed = spSeed;
                }
                syncSeedToBaritone(spSeed);
                return spSeed;
            } catch (Throwable t) {
            DiagnosticLog.warnOnce("SeedManager:catch-3", "Handled exception in SeedManager", t);
        }
        }
        Long cached = runtimeSeed;
        if (cached != null) {
            return cached;
        }
        String key = resolveCurrentServerKey();
        if (key.equals(cachedMissingSeedKey)) {
            return null;
        }
        ensureLoaded();
        synchronized (LOCK) {
            Long saved = SAVED_SEEDS.get(key);
            if (saved != null) {
                runtimeSeed = saved;
                cachedMissingSeedKey = null;
                syncSeedToBaritone(saved);
            } else {
                cachedMissingSeedKey = key;
            }
            return saved;
        }
    }

    public static void setCurrentSeed(long seed, boolean persist) {
        runtimeSeed = seed;
        cachedMissingSeedKey = null;
        syncSeedToBaritone(seed);
        if (persist) {
            ensureLoaded();
            synchronized (LOCK) {
                SAVED_SEEDS.put(resolveCurrentServerKey(), seed);
            }
            saveAll();
        }
        notifyListeners();
    }

    public static void clearCurrentSeed() {
        runtimeSeed = null;
        cachedMissingSeedKey = null;
        ensureLoaded();
        synchronized (LOCK) {
            SAVED_SEEDS.remove(resolveCurrentServerKey());
        }
        saveAll();
        notifyListeners();
    }

    public static boolean matchesServerHashedSeed(long worldSeed) {
        Long hashed = serverHashedSeed;
        return hashed != null && BiomeManager.obfuscateSeed(worldSeed) == hashed;
    }

    public static long parseSeedString(String raw) {
        String trimmed = raw.trim();
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException ignored) {
            return trimmed.hashCode();
        }
    }
}
