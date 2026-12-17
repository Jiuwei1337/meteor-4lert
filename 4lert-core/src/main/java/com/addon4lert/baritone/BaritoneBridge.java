package com.addon4lert.baritone;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.utils.SettingsUtil;
import com.addon4lert.util.DiagnosticLog;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Unified soft-dependency bridge to BaritoneAPI.
 * Direct BaritoneAPI calls are isolated inside {@link DirectAccess} so Baritone classes
 * are never loaded when Baritone is absent, falling back to chat commands (#command).
 */
public final class BaritoneBridge {
    public static volatile BooleanSupplier showHintsSupplier = () -> true;

    private static volatile Boolean baritonePresent = null;
    private static final Map<String, Optional<Field>> SETTING_FIELD_CACHE = new ConcurrentHashMap<>();

    private BaritoneBridge() {
    }

    /** Isolated holder so BaritoneAPI bytecode is only verified when Baritone is installed. */
    private static final class DirectAccess {
        static Settings getSettings() {
            return BaritoneAPI.getSettings();
        }

        static IBaritone getPrimary() {
            return BaritoneAPI.getProvider().getPrimaryBaritone();
        }

        static boolean execute(String command) {
            IBaritone primary = getPrimary();
            return primary != null && primary.getCommandManager().execute(command);
        }

        static void saveSettings(Settings settings) {
            SettingsUtil.save(settings);
        }

        static boolean isPathing() {
            IBaritone primary = getPrimary();
            return primary != null && primary.getPathingBehavior().isPathing();
        }

        @SuppressWarnings("unchecked")
        static Object readSettingValue(Settings settings, Field field) throws IllegalAccessException {
            Object obj = field.get(settings);
            if (obj instanceof Settings.Setting<?> setting) {
                return setting.value;
            }
            return null;
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        static boolean writeSettingValue(Settings settings, Field field, Object value) throws IllegalAccessException {
            Object obj = field.get(settings);
            if (obj instanceof Settings.Setting setting) {
                setting.value = value;
                return true;
            }
            return false;
        }
    }

    public static boolean isBaritoneLoaded() {
        Boolean cached = baritonePresent;
        if (cached != null) return cached;
        boolean ok;
        try {
            Class.forName("baritone.api.BaritoneAPI", false, BaritoneBridge.class.getClassLoader());
            ok = true;
        } catch (Throwable ignored) {
            ok = false;
        }
        baritonePresent = ok;
        return ok;
    }

    public static boolean isPathing() {
        if (!isBaritoneLoaded()) return false;
        try {
            return DirectAccess.isPathing();
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("baritone:isPathing", "Failed to query Baritone pathing state", t);
            return false;
        }
    }

    private static Field resolveSettingField(Object settingsObj, String key) {
        return SETTING_FIELD_CACHE.computeIfAbsent(key, k -> {
            try {
                return Optional.of(settingsObj.getClass().getField(k));
            } catch (Throwable t) {
                DiagnosticLog.debugOnce("baritone:field:" + k, "Baritone setting field not found: " + k, t);
                return Optional.empty();
            }
        }).orElse(null);
    }

    private static Object getSettingValue(String key) {
        if (!isBaritoneLoaded()) return null;
        try {
            Settings settings = DirectAccess.getSettings();
            if (settings == null) return null;
            Field f = resolveSettingField(settings, key);
            return f != null ? DirectAccess.readSettingValue(settings, f) : null;
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("baritone:read:" + key, "Failed to read Baritone setting: " + key, t);
            return null;
        }
    }

    private static boolean setSettingValue(String key, Object value, boolean save) {
        if (!isBaritoneLoaded()) return false;
        try {
            Settings settings = DirectAccess.getSettings();
            if (settings == null) return false;
            Field f = resolveSettingField(settings, key);
            if (f == null || !DirectAccess.writeSettingValue(settings, f, value)) return false;
            if (save) {
                try {
                    DirectAccess.saveSettings(settings);
                } catch (Throwable t) {
                    DiagnosticLog.warnOnce("baritone:save", "Failed to persist Baritone settings", t);
                }
            }
            return true;
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("baritone:write:" + key, "Failed to write Baritone setting: " + key, t);
            return false;
        }
    }

    public static boolean getBooleanSetting(String key, boolean fallback) {
        Object val = getSettingValue(key);
        return val instanceof Boolean b ? b : fallback;
    }

    public static boolean setBooleanSetting(String key, boolean value) {
        if (setSettingValue(key, value, true)) return true;
        execute("set " + key + " " + value);
        return false;
    }

    public static boolean setBooleanSettingInMemory(String key, boolean value) {
        return setSettingValue(key, value, false);
    }

    public static int getIntSetting(String key, int fallback) {
        Object val = getSettingValue(key);
        return val instanceof Integer i ? i : fallback;
    }

    public static boolean setIntSettingInMemory(String key, int value) {
        return setSettingValue(key, value, false);
    }

    public static double getDoubleSetting(String key, double fallback) {
        Object val = getSettingValue(key);
        return val instanceof Number n ? n.doubleValue() : fallback;
    }

    public static boolean setDoubleSettingInMemory(String key, double value) {
        return setSettingValue(key, value, false);
    }

    public static long getLongSetting(String key, long fallback) {
        Object val = getSettingValue(key);
        return val instanceof Number n ? n.longValue() : fallback;
    }

    public static boolean setLongSettingInMemory(String key, long value) {
        return setSettingValue(key, value, false);
    }

    public static boolean setLongSetting(String key, long value) {
        if (setSettingValue(key, value, true)) return true;
        execute("set " + key + " " + value);
        return false;
    }

    public static void execute(String rawCommand) {
        if (rawCommand == null) return;
        String cmd = rawCommand.trim();
        if (cmd.isEmpty()) return;
        if (cmd.startsWith("#")) {
            cmd = cmd.substring(1).trim();
        }
        if (cmd.isEmpty()) return;

        if (isBaritoneLoaded()) {
            try {
                if (DirectAccess.execute(cmd)) {
                    return;
                }
            } catch (Throwable t) {
                DiagnosticLog.warnOnce("baritone:exec", "Failed to execute Baritone API command: " + cmd, t);
            }
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && mc.getConnection() != null) {
            mc.getConnection().sendChat("#" + cmd);
        } else if (mc.player != null && showHintsSupplier.getAsBoolean()) {
            mc.player.sendSystemMessage(Component.literal("§c[Baritone Panel] Baritone not detected or not currently in a world."));
        }
    }
}
