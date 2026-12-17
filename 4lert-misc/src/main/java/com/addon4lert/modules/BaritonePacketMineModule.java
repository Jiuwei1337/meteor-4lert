package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.baritonetimer.BaritoneTimerConfig;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.orbit.EventHandler;

public class BaritonePacketMineModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private BaritoneTimerModule cachedTimerModule;

    private final Setting<Boolean> breakAssist = sgGeneral.add(new BoolSetting.Builder()
            .name("break-assist")
            .description("Prevents Baritone break aborts when mining blocks.")
            .defaultValue(true)
            .onChanged(v -> {
                if (isActive()) BaritoneTimerConfig.setBaritoneBreakAssist(v);
                if (!v) BaritoneTimerBridge.clearPacketMineStateIfIdle();
            })
            .build());

    private final Setting<Boolean> packetMine = sgGeneral.add(new BoolSetting.Builder()
            .name("baritone-packet-mine")
            .description("Uses direct START/STOP_DESTROY_BLOCK packet mining during Baritone pathing.")
            .defaultValue(true)
            .onChanged(v -> {
                if (isActive()) BaritoneTimerConfig.setBaritonePacketMine(v);
                if (!v) BaritoneTimerBridge.clearPacketMineStateIfIdle();
            })
            .build());

    private final Setting<Boolean> baritoneDoubleMine = sgGeneral.add(new BoolSetting.Builder()
            .name("baritone-double-mine")
            .description("Concurrently mines two upcoming path blocks (e.g. head + feet) while Baritone is pathing.")
            .defaultValue(false)
            .onChanged(v -> {
                if (isActive()) BaritoneTimerConfig.setBaritoneDoubleMine(v);
                if (!v) BaritoneTimerBridge.clearPacketMineStateIfIdle();
            })
            .build());

    private final Setting<Double> packetMineThreshold = sgGeneral.add(new DoubleSetting.Builder()
            .name("packet-mine-threshold")
            .description("Progress threshold (0.0 - 1.0) at which STOP_DESTROY_BLOCK is sent.")
            .defaultValue(0.70)
            .range(0.0, 1.0)
            .sliderRange(0.0, 1.0)
            .onChanged(v -> BaritoneTimerConfig.setPacketMineThreshold(v.floatValue()))
            .build());

    public BaritonePacketMineModule() {
        super(Addon4lert.CATEGORY_PLUS, "baritone-mine",
                "Break Assist, PacketMine, and Baritone DoubleMine during Baritone pathing.");
    }

    private void syncMiningConfig(boolean active) {
        BaritoneTimerConfig.setBaritoneBreakAssist(active && breakAssist.get());
        BaritoneTimerConfig.setBaritonePacketMine(active && packetMine.get());
        BaritoneTimerConfig.setBaritoneDoubleMine(active && baritoneDoubleMine.get());
        BaritoneTimerConfig.setAlwaysDoubleMine(false);
        BaritoneTimerConfig.setPacketMineThreshold(packetMineThreshold.get().floatValue());
    }

    @Override
    public void onActivate() {
        syncMiningConfig(true);
    }

    @Override
    public void onDeactivate() {
        syncMiningConfig(false);
        BaritoneTimerBridge.clearBreakLock();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        BaritoneTimerModule timer = cachedTimerModule;
        if (timer == null) {
            Modules modules = Modules.get();
            timer = modules != null ? modules.get(BaritoneTimerModule.class) : null;
            cachedTimerModule = timer;
        }
        if (timer == null || !timer.isActive()) {
            BaritoneTimerBridge.onClientTick();
        }
    }

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        BaritoneTimerBridge.onRender3D(event);
    }

    @Override
    public String getInfoString() {
        if (baritoneDoubleMine.get()) return "Double";
        return packetMine.get() ? "Packet" : "Assist";
    }
}
