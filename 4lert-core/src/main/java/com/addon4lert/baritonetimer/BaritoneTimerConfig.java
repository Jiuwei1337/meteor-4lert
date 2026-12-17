package com.addon4lert.baritonetimer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class BaritoneTimerConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("4lert-baritone-timer-cfg");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("4lert").resolve("baritone_timer.json");
    private static final java.util.concurrent.ExecutorService SAVE_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "baritone-timer-saver");
                t.setDaemon(true);
                return t;
            });

    private static volatile boolean baritoneAutoTimer = false;
    private static volatile float baritoneTimerSpeed = 2.5F;
    private static volatile boolean baritoneBreakAssist = true;
    private static volatile boolean baritonePacketMine = true;
    private static volatile boolean alwaysDoubleMine = false;
    private static volatile boolean baritoneDoubleMine = false;
    private static volatile float packetMineThreshold = 0.70F;
    private static volatile boolean autoAllowInventory = true;
    private static volatile boolean smoothTimer = true;
    private static volatile boolean elytraAutoTimer = false;
    private static volatile float elytraTimerSpeed = 1.5F;
    private static volatile boolean elytraSmoothTimer = true;
    private static volatile boolean packetLimitSync = true;

    private static class Data {
        boolean baritoneAutoTimer = false;
        float baritoneTimerSpeed = 2.5F;
        boolean baritoneBreakAssist = true;
        boolean baritonePacketMine = true;
        boolean alwaysDoubleMine = false;
        boolean baritoneDoubleMine = false;
        float packetMineThreshold = 0.70F;
        boolean autoAllowInventory = true;
        boolean elytraAutoTimer = false;
        float elytraTimerSpeed = 1.5F;
        boolean elytraSmoothTimer = true;
        boolean packetLimitSync = true;
    }

    static { load(); }
    private BaritoneTimerConfig() {}

    private static float clampSpeed(float s, float def) {
        if (Float.isNaN(s) || Float.isInfinite(s) || s <= 0.0F) return def;
        return Math.max(0.01F, Math.round(s * 100.0F) / 100.0F);
    }

    private static float clampThreshold(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v) || v < 0.0F) return 0.70F;
        float clamped = Math.max(0.0F, Math.min(1.00F, v));
        return Math.round(clamped * 100.0F) / 100.0F;
    }

    public static void load() {
        try {
            if (!Files.exists(CONFIG_PATH)) { save(); return; }
            Data d = GSON.fromJson(Files.readString(CONFIG_PATH), Data.class);
            if (d != null) {
                baritoneAutoTimer = d.baritoneAutoTimer;
                baritoneTimerSpeed = clampSpeed(d.baritoneTimerSpeed, 2.5F);
                baritoneBreakAssist = d.baritoneBreakAssist;
                baritonePacketMine = d.baritonePacketMine;
                alwaysDoubleMine = d.alwaysDoubleMine;
                baritoneDoubleMine = d.baritoneDoubleMine;
                packetMineThreshold = clampThreshold(d.packetMineThreshold);
                autoAllowInventory = d.autoAllowInventory;
                elytraAutoTimer = d.elytraAutoTimer;
                elytraTimerSpeed = clampSpeed(d.elytraTimerSpeed, 1.5F);
                elytraSmoothTimer = d.elytraSmoothTimer;
                packetLimitSync = d.packetLimitSync;
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to load baritone_timer.json", e);
        }
    }

    public static void save() {
        try {
            Data d = new Data();
            d.baritoneAutoTimer = baritoneAutoTimer;
            d.baritoneTimerSpeed = baritoneTimerSpeed;
            d.baritoneBreakAssist = baritoneBreakAssist;
            d.baritonePacketMine = baritonePacketMine;
            d.alwaysDoubleMine = alwaysDoubleMine;
            d.baritoneDoubleMine = baritoneDoubleMine;
            d.packetMineThreshold = packetMineThreshold;
            d.autoAllowInventory = autoAllowInventory;
            d.elytraAutoTimer = elytraAutoTimer;
            d.elytraTimerSpeed = elytraTimerSpeed;
            d.elytraSmoothTimer = elytraSmoothTimer;
            d.packetLimitSync = packetLimitSync;
            final String json = GSON.toJson(d);
            SAVE_EXECUTOR.execute(() -> {
                try {
                    Files.createDirectories(CONFIG_PATH.getParent());
                    Path tmp = CONFIG_PATH.resolveSibling("baritone_timer.json.tmp");
                    Files.writeString(tmp, json);
                    try {
                        Files.move(tmp, CONFIG_PATH, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (Exception atomicEx) {
                        Files.move(tmp, CONFIG_PATH, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (Exception e) {
                    LOGGER.warn("Failed to save baritone_timer.json", e);
                }
            });
        } catch (Exception e) {
            LOGGER.warn("Failed to serialize baritone_timer.json", e);
        }
    }

    public static void batchUpdate(boolean autoTimer, float timerSpeed, boolean allowInv,
                                   boolean breakAssist, boolean packetMine,
                                   boolean baritoneDouble, boolean alwaysDouble, float threshold) {
        baritoneAutoTimer = autoTimer;
        baritoneTimerSpeed = clampSpeed(timerSpeed, 2.5F);
        autoAllowInventory = allowInv;
        baritoneBreakAssist = breakAssist;
        baritonePacketMine = packetMine;
        baritoneDoubleMine = baritoneDouble;
        alwaysDoubleMine = alwaysDouble;
        packetMineThreshold = clampThreshold(threshold);
        save();
    }

    public static boolean isBaritoneAutoTimer() { return baritoneAutoTimer; }
    public static void setBaritoneAutoTimer(boolean v) { baritoneAutoTimer = v; save(); }
    public static float getBaritoneTimerSpeed() { return baritoneTimerSpeed; }
    public static void setBaritoneTimerSpeed(float s) { baritoneTimerSpeed = clampSpeed(s, 2.5F); save(); }
    public static boolean isBaritoneBreakAssist() { return baritoneBreakAssist; }
    public static void setBaritoneBreakAssist(boolean v) { baritoneBreakAssist = v; save(); }
    public static boolean isBaritonePacketMine() { return baritonePacketMine; }
    public static void setBaritonePacketMine(boolean v) { baritonePacketMine = v; save(); }
    public static boolean isAlwaysDoubleMine() { return alwaysDoubleMine; }
    public static void setAlwaysDoubleMine(boolean v) { alwaysDoubleMine = v; save(); }
    public static boolean isBaritoneDoubleMine() { return baritoneDoubleMine; }
    public static void setBaritoneDoubleMine(boolean v) { baritoneDoubleMine = v; save(); }
    public static float getPacketMineThreshold() { return packetMineThreshold; }
    public static void setPacketMineThreshold(float v) { packetMineThreshold = clampThreshold(v); save(); }
    public static boolean isAutoAllowInventory() { return autoAllowInventory; }
    public static boolean isSmoothTimer() { return smoothTimer; }
    public static void setSmoothTimer(boolean v) { smoothTimer = v; }
    public static void setAutoAllowInventory(boolean v) { autoAllowInventory = v; save(); }
    public static boolean isElytraAutoTimer() { return elytraAutoTimer; }
    public static void setElytraAutoTimer(boolean v) { elytraAutoTimer = v; save(); }
    public static float getElytraTimerSpeed() { return elytraTimerSpeed; }
    public static void setElytraTimerSpeed(float s) { elytraTimerSpeed = clampSpeed(s, 1.5F); save(); }
    public static boolean isElytraSmoothTimer() { return elytraSmoothTimer; }
    public static void setElytraSmoothTimer(boolean v) { elytraSmoothTimer = v; save(); }
    public static boolean isPacketLimitSync() { return packetLimitSync; }
    public static void setPacketLimitSync(boolean v) { packetLimitSync = v; save(); }
}
