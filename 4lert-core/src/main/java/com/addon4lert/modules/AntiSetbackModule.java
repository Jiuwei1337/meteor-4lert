package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.util.AntiSetbackController;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;

/**
 * Paper-tuned silent anti-setback module.
 * Swallows recoverable server position corrections locally (no camera or position snap),
 * acknowledges the teleport ID cleanly in background, and re-teleports back on the next tick.
 */
public class AntiSetbackModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgSafety = settings.createGroup("Safety");

    private final Setting<Boolean> silentReTp = sgGeneral.add(new BoolSetting.Builder()
            .name("silent-re-tp")
            .description("Swallow server rubberbands locally without snapping camera/position and auto-re-TP back on the next tick.")
            .defaultValue(true)
            .build());

    private final Setting<Double> maxRecoverDistance = sgGeneral.add(new DoubleSetting.Builder()
            .name("max-recover-distance")
            .description("Maximum distance (blocks) between setback coordinate and live player position to attempt silent re-TP.")
            .defaultValue(22.0)
            .range(3.0, 60.0)
            .sliderRange(5.0, 40.0)
            .visible(silentReTp::get)
            .build());

    private final Setting<Integer> maxRetriesPerWindow = sgSafety.add(new IntSetting.Builder()
            .name("max-retries-per-sec")
            .description("Circuit breaker: max absorbed setbacks per ~1.2s before letting a real setback resync you (prevents infinite loops on walls/Grim).")
            .defaultValue(2)
            .range(1, 5)
            .sliderRange(1, 5)
            .visible(silentReTp::get)
            .build());

    private final Setting<Boolean> keepCameraRotation = sgGeneral.add(new BoolSetting.Builder()
            .name("keep-camera-rotation")
            .description("Prevent server teleports/setbacks from snapping your local crosshair rotation.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> emptyPacketPad = sgGeneral.add(new BoolSetting.Builder()
            .name("rot-packet-pad")
            .description("Use Rot pre-packet stacking + 1 PosRot hop on straight clear recoveries (zero ClientTickEnd overhead; OFF = multi-hop Pos batches).")
            .defaultValue(true)
            .visible(silentReTp::get)
            .build());

    private final Setting<Boolean> debugLog = sgSafety.add(new BoolSetting.Builder()
            .name("debug-log")
            .description("Log absorbed setbacks and circuit-breaker trips in chat.")
            .defaultValue(false)
            .build());

    private static volatile AntiSetbackModule cachedInstance;

    public AntiSetbackModule() {
        super(Addon4lert.CATEGORY_MOVE, "anti-setback",
                "Paper-tuned silent anti-setback: swallows server rubberbands without camera jerk and auto-re-teleports back on next tick.");
        cachedInstance = this;
    }

    public static AntiSetbackModule getInstance() {
        AntiSetbackModule inst = cachedInstance;
        if (inst != null) return inst;
        Modules modules = Modules.get();
        inst = modules == null ? null : modules.get(AntiSetbackModule.class);
        if (inst != null) cachedInstance = inst;
        return inst;
    }

    @Override
    public void onDeactivate() {
        AntiSetbackController.reset();
    }

    @Override
    public String getInfoString() {
        int absorbed = AntiSetbackController.getAbsorbedCount();
        return absorbed > 0 ? String.valueOf(absorbed) : null;
    }

    public boolean isSilentReTp() { return silentReTp.get(); }
    public double getMaxRecoverDistance() { return maxRecoverDistance.get(); }
    public int getMaxRetriesPerWindow() { return maxRetriesPerWindow.get(); }
    public boolean isKeepCameraRotation() { return keepCameraRotation.get(); }
    public boolean isEmptyPacketPad() { return emptyPacketPad.get(); }
    public boolean isDebugLog() { return debugLog.get(); }

    public void logDebugMsg(String fmt, Object... args) {
        if (debugLog.get()) {
            info(fmt, args);
        }
    }
}