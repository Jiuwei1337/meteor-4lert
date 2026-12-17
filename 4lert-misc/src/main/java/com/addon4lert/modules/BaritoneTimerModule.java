package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.baritonetimer.BaritoneTimerConfig;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.gui.GuiTheme;
import meteordevelopment.meteorclient.gui.widgets.WWidget;
import meteordevelopment.meteorclient.gui.widgets.containers.WHorizontalList;
import meteordevelopment.meteorclient.gui.widgets.containers.WVerticalList;
import meteordevelopment.meteorclient.gui.widgets.pressable.WButton;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.orbit.EventHandler;

public class BaritoneTimerModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Boolean> autoTimer = sgGeneral.add(new BoolSetting.Builder()
            .name("baritone-auto-timer")
            .description("Smoothly speeds up game time while Baritone is pathing, dropping to 1.0x when mining/eating/flying.")
            .defaultValue(true)
            .onChanged(v -> { if (isActive()) BaritoneTimerConfig.setBaritoneAutoTimer(v); })
            .build());

    private final Setting<Double> autoTimerSpeed = sgGeneral.add(new DoubleSetting.Builder()
            .name("auto-timer-speed")
            .description("Target speed multiplier during Baritone pathing (slider up to 20, manual up to 50).")
            .defaultValue(2.5)
            .min(0.2)
            .max(50.0)
            .sliderRange(0.2, 20.0)
            .onChanged(v -> BaritoneTimerConfig.setBaritoneTimerSpeed(v.floatValue()))
            .build());

    private final Setting<Boolean> smoothTimer = sgGeneral.add(new BoolSetting.Builder()
            .name("smooth-timer")
            .description("Smoothly ramp timer speed while pathing (turn off for instant jump to target speed).")
            .defaultValue(true)
            .onChanged(BaritoneTimerConfig::setSmoothTimer)
            .build());

    private final Setting<Boolean> elytraAutoTimer = sgGeneral.add(new BoolSetting.Builder()
            .name("elytra-auto-timer")
            .description("Separate timer speed control while Baritone #elytra is flying (drops to 1.0x on landing/eating).")
            .defaultValue(false)
            .onChanged(v -> { if (isActive()) BaritoneTimerConfig.setElytraAutoTimer(v); })
            .build());

    private final Setting<Double> elytraTimerSpeed = sgGeneral.add(new DoubleSetting.Builder()
            .name("elytra-timer-speed")
            .description("Target speed multiplier during Baritone #elytra flight (slider up to 20, manual up to 50).")
            .defaultValue(1.5)
            .min(0.2)
            .max(50.0)
            .sliderRange(0.2, 20.0)
            .visible(elytraAutoTimer::get)
            .onChanged(v -> BaritoneTimerConfig.setElytraTimerSpeed(v.floatValue()))
            .build());

    private final Setting<Boolean> elytraSmoothTimer = sgGeneral.add(new BoolSetting.Builder()
            .name("elytra-smooth-timer")
            .description("Smoothly ramp timer acceleration/deceleration during Baritone #elytra flight (turn off for instant jump).")
            .defaultValue(true)
            .visible(elytraAutoTimer::get)
            .onChanged(BaritoneTimerConfig::setElytraSmoothTimer)
            .build());

    private final Setting<Boolean> autoAllowInventory = sgGeneral.add(new BoolSetting.Builder()
            .name("auto-allow-inventory")
            .description("Automatically enables Baritone allowInventory only while pathing, restoring false when idle.")
            .defaultValue(true)
            .onChanged(v -> { if (isActive()) BaritoneTimerConfig.setAutoAllowInventory(v); })
            .build());

    private final Setting<Boolean> packetLimitSync = sgGeneral.add(new BoolSetting.Builder()
            .name("packet-limit-sync")
            .description("Progressively pause DoubleMine (>=65%), AutoTimer (>=78%), and PacketMine (>=85%) when approaching PacketLimiter's window or 1s burst cap.")
            .defaultValue(true)
            .onChanged(v -> { if (isActive()) BaritoneTimerConfig.setPacketLimitSync(v); })
            .build());

    private final Setting<Boolean> showHints = sgGeneral.add(new BoolSetting.Builder()
            .name("show-hints")
            .description("Show chat and actionbar status hints from Baritone Timer.")
            .defaultValue(false)
            .onChanged(v -> BaritoneTimerBridge.showHints = v)
            .build());

    public BaritoneTimerModule() {
        super(Addon4lert.CATEGORY_PLUS, "baritone-timer",
                "Adaptive AutoTimer, Elytra Timer, Auto Allow Inventory, and PacketLimiter sync for Baritone.");
    }

    private void syncTimerConfig(boolean active) {
        BaritoneTimerBridge.showHints = showHints.get();
        BaritoneTimerConfig.setBaritoneAutoTimer(active && autoTimer.get());
        BaritoneTimerConfig.setBaritoneTimerSpeed(autoTimerSpeed.get().floatValue());
        BaritoneTimerConfig.setSmoothTimer(smoothTimer.get());
        BaritoneTimerConfig.setElytraAutoTimer(active && elytraAutoTimer.get());
        BaritoneTimerConfig.setElytraTimerSpeed(elytraTimerSpeed.get().floatValue());
        BaritoneTimerConfig.setElytraSmoothTimer(elytraSmoothTimer.get());
        BaritoneTimerConfig.setAutoAllowInventory(active && autoAllowInventory.get());
        BaritoneTimerConfig.setPacketLimitSync(active && packetLimitSync.get());
    }

    @Override
    public void onActivate() {
        syncTimerConfig(true);
    }

    @Override
    public void onDeactivate() {
        syncTimerConfig(false);
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        BaritoneTimerBridge.onClientTick();
    }

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        BaritonePacketMineModule pm = Modules.get() != null ? Modules.get().get(BaritonePacketMineModule.class) : null;
        if (pm == null || !pm.isActive()) {
            BaritoneTimerBridge.onRender3D(event);
        }
    }

    @Override
    public WWidget getWidget(GuiTheme theme) {
        WVerticalList list = theme.verticalList();
        WHorizontalList row1 = list.add(theme.horizontalList()).expandX().widget();
        WButton boostBtn = row1.add(theme.button("Apply Boost Preset")).expandX().widget();
        boostBtn.action = BaritoneTimerBridge::applyBaritoneBoostPreset;
        return list;
    }

    @Override
    public String getInfoString() {
        int syncStage = BaritoneTimerBridge.getPacketSyncStage();
        if (syncStage > 0) return "Sync-" + syncStage;
        return String.format("%.1fx", autoTimerSpeed.get());
    }
}
