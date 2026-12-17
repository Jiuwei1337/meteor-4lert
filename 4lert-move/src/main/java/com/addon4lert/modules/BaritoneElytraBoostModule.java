package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.elytra.BaritoneElytraBoostBridge;
import com.addon4lert.util.PacketTpEngine;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;

public class BaritoneElytraBoostModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Boolean> elytraBoostBridge = sgGeneral.add(new BoolSetting.Builder()
            .name("elytra-boost-bridge")
            .description("Automatically trigger Meteor ElytraBoost during Baritone #elytra pathing (zero real fireworks needed).")
            .defaultValue(true)
            .onChanged(v -> BaritoneElytraBoostBridge.setBridgeEnabled(isActive() && v))
            .build());

    private final Setting<Boolean> elytraAutoTakeoff = sgGeneral.add(new BoolSetting.Builder()
            .name("elytra-auto-takeoff")
            .description("Automatically jump and open Elytra when Baritone #elytra starts on the ground.")
            .defaultValue(true)
            .visible(elytraBoostBridge::get)
            .build());

    private final Setting<Double> elytraBoostCooldown = sgGeneral.add(new DoubleSetting.Builder()
            .name("elytra-boost-cooldown")
            .description("Minimum seconds between automatic ElytraBoost triggers.")
            .defaultValue(1.2)
            .range(0.3, 5.0)
            .sliderRange(0.5, 3.0)
            .visible(elytraBoostBridge::get)
            .build());

    private final Setting<Double> elytraMinSpeed = sgGeneral.add(new DoubleSetting.Builder()
            .name("elytra-min-speed")
            .description("Trigger ElytraBoost when Baritone #elytra speed (blocks/tick) drops below this value.")
            .defaultValue(1.35)
            .range(0.4, 3.0)
            .sliderRange(0.6, 2.5)
            .visible(elytraBoostBridge::get)
            .build());

    private final Setting<Boolean> elytraRotAntiSetback = sgGeneral.add(new BoolSetting.Builder()
            .name("elytra-rot-anti-setback")
            .description("Pre-send 1-2 Rot packets on clear high-speed Elytra ticks (>16.8m/tick) to prevent Paper moved-too-quickly setbacks.")
            .defaultValue(true)
            .build());

    private final Setting<Integer> elytraMaxRotPads = sgGeneral.add(new IntSetting.Builder()
            .name("elytra-max-rot-pads")
            .description("Maximum Rot pre-packets per tick during high-speed Elytra flight (1 = ~23.8m/tick, 2 = ~29.2m/tick).")
            .defaultValue(2)
            .range(1, 3)
            .sliderRange(1, 3)
            .visible(elytraRotAntiSetback::get)
            .build());

    private static volatile BaritoneElytraBoostModule cachedInstance;

    public BaritoneElytraBoostModule() {
        super(Addon4lert.CATEGORY_PLUS, "elytra-boost+",
                "Automatically triggers Meteor ElytraBoost during Baritone #elytra flight without real fireworks.");
        cachedInstance = this;
    }

    public static BaritoneElytraBoostModule getInstance() {
        BaritoneElytraBoostModule inst = cachedInstance;
        if (inst != null) return inst;
        Modules modules = Modules.get();
        inst = modules == null ? null : modules.get(BaritoneElytraBoostModule.class);
        if (inst != null) cachedInstance = inst;
        return inst;
    }

    public static void padElytraMoveBeforeSend(LocalPlayer player, double xLast, double yLast, double zLast) {
        BaritoneElytraBoostModule inst = getInstance();
        if (inst == null || !inst.isActive() || !inst.elytraRotAntiSetback.get()) return;
        if (player == null || !player.isFallFlying() || player.isPassenger()) return;
        double dx = player.getX() - xLast;
        double dy = player.getY() - yLast;
        double dz = player.getZ() - zLast;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq <= 285.0 || distSq >= 10000.0) return;
        PacketTpEngine.padUpcomingVanillaMoveIfNeeded(
                Minecraft.getInstance(),
                new Vec3(xLast, yLast, zLast),
                player.position(),
                inst.elytraMaxRotPads.get()
        );
    }

    @Override
    public void onActivate() {
        BaritoneElytraBoostBridge.setBridgeEnabled(elytraBoostBridge.get());
    }

    @Override
    public void onDeactivate() {
        BaritoneElytraBoostBridge.setBridgeEnabled(false);
        BaritoneElytraBoostBridge.reset();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        BaritoneElytraBoostBridge.onClientTick(
                elytraBoostBridge.get(),
                elytraAutoTakeoff.get(),
                elytraBoostCooldown.get(),
                elytraMinSpeed.get()
        );
    }

    @Override
    public String getInfoString() {
        return (elytraBoostBridge.get() && BaritoneElytraBoostBridge.isBaritoneElytraActive()) ? "Active" : null;
    }
}