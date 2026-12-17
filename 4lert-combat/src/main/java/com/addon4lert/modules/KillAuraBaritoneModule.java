package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.util.KillAuraOverrideCoordinator;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;

public class KillAuraBaritoneModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Boolean> baritoneAutoAttack = sgGeneral.add(new BoolSetting.Builder()
            .name("baritone-auto-attack")
            .description("Automatically disable KillAura's Only On Click (enable auto-attack) while Baritone is pathing.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> pathing360Fov = sgGeneral.add(new BoolSetting.Builder()
            .name("pathing-360-fov")
            .description("Temporarily disable FOV limit (360-deg attack) while Baritone is pathing.")
            .defaultValue(true)
            .visible(baritoneAutoAttack::get)
            .build());

    private final Setting<Boolean> pathingAutoSwitch = sgGeneral.add(new BoolSetting.Builder()
            .name("pathing-auto-switch")
            .description("Temporarily enable KillAura's Auto Switch while Baritone is pathing.")
            .defaultValue(true)
            .visible(baritoneAutoAttack::get)
            .build());

    private final Setting<Boolean> pathingEnableKillAura = sgGeneral.add(new BoolSetting.Builder()
            .name("pathing-enable-killaura")
            .description("Also turn on KillAura while pathing if it was off, then turn it back off afterwards.")
            .defaultValue(false)
            .visible(baritoneAutoAttack::get)
            .build());

    private final Setting<Boolean> pathingDisableOnlyOnLook = sgGeneral.add(new BoolSetting.Builder()
            .name("pathing-disable-only-on-look")
            .description("Also temporarily disable KillAura's Only On Look while pathing.")
            .defaultValue(false)
            .visible(baritoneAutoAttack::get)
            .build());

    private final Setting<Integer> pathingRestoreDelay = sgGeneral.add(new IntSetting.Builder()
            .name("pathing-restore-delay")
            .description("Ticks to wait after Baritone stops pathing before restoring KillAura settings.")
            .defaultValue(10)
            .range(0, 60)
            .sliderRange(0, 40)
            .visible(baritoneAutoAttack::get)
            .build());

    private boolean pathingActive = false;
    private int pathingIdleTicks = 0;

    public KillAuraBaritoneModule() {
        super(Addon4lert.CATEGORY_PLUS, "killaura-baritone",
                "Automatically switches KillAura to auto-attack, Auto Switch, and 360-deg FOV while Baritone is pathing.");
    }

    @Override
    public void onActivate() {
        pathingActive = false;
        pathingIdleTicks = 0;
    }

    @Override
    public void onDeactivate() {
        pathingActive = false;
        pathingIdleTicks = 0;
        KillAuraOverrideCoordinator.updateBaritone(false, false, false, false, false);
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        pathingActive = false;
        pathingIdleTicks = 0;
        KillAuraOverrideCoordinator.updateBaritone(false, false, false, false, false);
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null) return;

        boolean isPathingNow = baritoneAutoAttack.get() && BaritoneTimerBridge.isBaritonePathingNow();
        if (isPathingNow) {
            pathingActive = true;
            pathingIdleTicks = 0;
        } else if (pathingActive) {
            pathingIdleTicks++;
            if (pathingIdleTicks >= pathingRestoreDelay.get()) {
                pathingActive = false;
                pathingIdleTicks = 0;
            }
        }

        KillAuraOverrideCoordinator.updateBaritone(
                pathingActive,
                pathing360Fov.get(),
                pathingAutoSwitch.get(),
                pathingEnableKillAura.get(),
                pathingDisableOnlyOnLook.get()
        );
    }

    @Override
    public String getInfoString() {
        return pathingActive ? (pathing360Fov.get() ? "Path 360°" : "Path") : null;
    }
}
