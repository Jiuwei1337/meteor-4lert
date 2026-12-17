package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.util.PacketTpEngine;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.movement.Flight;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.phys.Vec3;

import java.util.Locale;

/**
 * Adaptive speed controller for Meteor's built-in Flight module.
 * Automatically backs off speed on server position setbacks, pauses briefly to resync,
 * clamps single-tick 3D velocity below Paper's 10.0 blocks/tick cliff, and smoothly ramps back up.
 */
public class FlightPlusModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgSafety = settings.createGroup("Safety");

    private final Setting<Double> minSpeed = sgGeneral.add(new DoubleSetting.Builder()
            .name("min-speed")
            .description("Minimum Flight speed floor after setback backoff.")
            .defaultValue(0.15)
            .range(0.05, 5.0)
            .sliderRange(0.05, 1.0)
            .build());

    private final Setting<Double> maxSpeed = sgGeneral.add(new DoubleSetting.Builder()
            .name("max-speed")
            .description("Target maximum Flight speed when flying cleanly without setbacks.")
            .defaultValue(0.85)
            .range(0.10, 10.0)
            .sliderRange(0.20, 3.0)
            .build());

    private final Setting<Double> backoffFactor = sgGeneral.add(new DoubleSetting.Builder()
            .name("backoff-factor")
            .description("Multiplier applied to Flight speed when a server setback occurs.")
            .defaultValue(0.78)
            .range(0.30, 0.95)
            .sliderRange(0.50, 0.95)
            .build());

    private final Setting<Double> recoveryDelaySec = sgGeneral.add(new DoubleSetting.Builder()
            .name("recovery-delay-sec")
            .description("Seconds of clean flight without setbacks before ramping speed back up.")
            .defaultValue(2.5)
            .range(0.5, 15.0)
            .sliderRange(0.5, 8.0)
            .build());

    private final Setting<Double> rampStepPerSec = sgGeneral.add(new DoubleSetting.Builder()
            .name("ramp-step-per-sec")
            .description("Speed increase per second while recovering cleanly.")
            .defaultValue(0.08)
            .range(0.01, 2.0)
            .sliderRange(0.02, 0.50)
            .build());

    private final Setting<Integer> setbackPauseTicks = sgSafety.add(new IntSetting.Builder()
            .name("setback-pause-ticks")
            .description("Ticks to damp local velocity after a setback so client and server resync cleanly.")
            .defaultValue(4)
            .range(0, 20)
            .sliderRange(0, 10)
            .build());

    private final Setting<Boolean> autoClampVelocity = sgSafety.add(new BoolSetting.Builder()
            .name("auto-clamp-velocity")
            .description("Clamp single-tick 3D velocity below Paper's moved-too-quickly cliff while Flight is active.")
            .defaultValue(true)
            .build());

    private final Setting<Double> maxTickVelocity = sgSafety.add(new DoubleSetting.Builder()
            .name("max-tick-velocity")
            .description("Fallback 3D velocity cap in blocks/tick when Rot padding is off or path is obstructed (Paper kicks/warns above 10.0 blocks/tick without pads).")
            .defaultValue(9.0)
            .range(1.0, 9.8)
            .sliderRange(2.0, 9.5)
            .visible(autoClampVelocity::get)
            .build());

    private final Setting<Boolean> rotPacketPad = sgSafety.add(new BoolSetting.Builder()
            .name("rot-packet-pad")
            .description("Pre-send Rot packets before high-speed Flight moves (>9.2m/tick) on clear paths to bypass Paper's 10m/tick moved-too-quickly cliff.")
            .defaultValue(true)
            .build());

    private final Setting<Integer> maxRotPads = sgSafety.add(new IntSetting.Builder()
            .name("max-rot-pads")
            .description("Maximum Rot pre-packets per tick while flying (3 pads = ~19.3m/tick safe ceiling; keeps total <= 4 pkts/tick).")
            .defaultValue(3)
            .range(1, 4)
            .sliderRange(1, 4)
            .visible(rotPacketPad::get)
            .build());

    private final Setting<Boolean> zeroSaturationDrain = sgSafety.add(new BoolSetting.Builder()
            .name("zero-saturation-drain")
            .description("Automatically sends STOP_SPRINTING to the server while Flight is active (and restores sprint when Flight turns off) so flying never drains saturation/hunger.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> debugChat = sgSafety.add(new BoolSetting.Builder()
            .name("debug-chat")
            .description("Print adaptive Flight speed adjustments in chat.")
            .defaultValue(false)
            .build());

    private double currentSpeed = -1.0;
    private double softCeiling = Double.MAX_VALUE;
    private long softCeilingUntilMs = 0L;
    private long lastSetbackMs = 0L;
    private long prevSetbackMs = 0L;
    private int pauseTicksRemaining = 0;
    private boolean wasFlightActive = false;
    private boolean sprintSuppressed = false;
    private LocalPlayer lastUnsprintedPlayer = null;
    private boolean sendingInternalSprint = false;
    private final Runnable setbackListener = this::onUnifiedSetback;
    private static volatile FlightPlusModule cachedInstance;

    public FlightPlusModule() {
        super(Addon4lert.CATEGORY_MOVE, "flight+",
                "Adaptive speed limiter for Meteor Flight: auto-backs off on Paper setbacks and smoothly ramps back up.");
        cachedInstance = this;
    }

    public static FlightPlusModule getInstance() {
        FlightPlusModule inst = cachedInstance;
        if (inst != null) return inst;
        Modules modules = Modules.get();
        inst = modules == null ? null : modules.get(FlightPlusModule.class);
        if (inst != null) cachedInstance = inst;
        return inst;
    }

    @Override
    public void onActivate() {
        resetState();
        PacketTpEngine.registerSetbackListener(setbackListener);
    }

    @Override
    public void onDeactivate() {
        PacketTpEngine.unregisterSetbackListener(setbackListener);
        restoreServerSprintIfNeeded();
        resetState();
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        resetState();
    }

    private void resetState() {
        currentSpeed = -1.0;
        softCeiling = Double.MAX_VALUE;
        softCeilingUntilMs = 0L;
        lastSetbackMs = 0L;
        prevSetbackMs = 0L;
        pauseTicksRemaining = 0;
        wasFlightActive = false;
        sprintSuppressed = false;
        lastUnsprintedPlayer = null;
        sendingInternalSprint = false;
    }

    @SuppressWarnings("unchecked")
    private Setting<Double> getFlightSpeedSetting(Flight flight) {
        if (flight == null) return null;
        Setting<?> raw = flight.settings.get("speed");
        if (raw instanceof DoubleSetting ds) {
            return ds;
        }
        try {
            return (Setting<Double>) raw;
        } catch (ClassCastException ignored) {
            return null;
        }
    }

    private void ensureServerUnsprinted() {
        if (mc == null || mc.player == null || mc.getConnection() == null) return;
        if (sprintSuppressed && lastUnsprintedPlayer == mc.player) return;
        sendingInternalSprint = true;
        try {
            mc.getConnection().send(new ServerboundPlayerCommandPacket(
                    mc.player, ServerboundPlayerCommandPacket.Action.STOP_SPRINTING));
            sprintSuppressed = true;
            lastUnsprintedPlayer = mc.player;
        } finally {
            sendingInternalSprint = false;
        }
    }

    private void restoreServerSprintIfNeeded() {
        if (!sprintSuppressed) return;
        sprintSuppressed = false;
        lastUnsprintedPlayer = null;
        if (mc == null || mc.player == null || mc.getConnection() == null) return;
        if (!mc.player.isSprinting()) return;
        sendingInternalSprint = true;
        try {
            mc.getConnection().send(new ServerboundPlayerCommandPacket(
                    mc.player, ServerboundPlayerCommandPacket.Action.START_SPRINTING));
        } finally {
            sendingInternalSprint = false;
        }
    }

    @EventHandler
    private void onPacketSend(PacketEvent.Send event) {
        if (!zeroSaturationDrain.get() || sendingInternalSprint) return;
        if (event.packet instanceof ServerboundPlayerCommandPacket cmd
                && cmd.getAction() == ServerboundPlayerCommandPacket.Action.START_SPRINTING) {
            Flight flight = Modules.get().get(Flight.class);
            if (flight != null && flight.isActive()) {
                event.cancel();
            }
        }
    }

    private void onUnifiedSetback() {
        if (!isActive() || mc == null || mc.player == null || mc.level == null) return;
        if (PacketTpEngine.isInAnyTeleportGrace()) return;

        Flight flight = Modules.get().get(Flight.class);
        if (flight == null || !flight.isActive()) return;

        Setting<Double> speedSetting = getFlightSpeedSetting(flight);
        if (speedSetting == null) return;

        long now = System.currentTimeMillis();
        // Debounce multiple position packets arriving within the same 150ms burst
        if (now - lastSetbackMs < 150L) return;

        double floor = Math.min(minSpeed.get(), maxSpeed.get());
        double ceil = Math.max(minSpeed.get(), maxSpeed.get());
        double prev = currentSpeed > 0.0 ? currentSpeed : speedSetting.get();
        double next = Math.max(floor, Math.min(ceil, prev * backoffFactor.get()));

        // If two setbacks occur within 6 seconds, establish a temporary soft ceiling just below the failing speed
        if (lastSetbackMs > 0L && (now - lastSetbackMs) <= 6000L) {
            softCeiling = Math.max(floor, Math.min(softCeiling, prev * 0.90));
            softCeilingUntilMs = now + 15000L;
        }
        prevSetbackMs = lastSetbackMs;
        lastSetbackMs = now;
        currentSpeed = next;
        speedSetting.set(next);
        pauseTicksRemaining = setbackPauseTicks.get();

        if (debugChat.get()) {
            info("Setback backoff: %.3f -> %.3f (pause %dt)", prev, next, pauseTicksRemaining);
        }
    }

    public static void clampPositionDeltaBeforeSend(LocalPlayer player, double xLast, double yLast, double zLast) {
        FlightPlusModule inst = getInstance();
        if (inst == null || !inst.isActive() || (!inst.autoClampVelocity.get() && !inst.rotPacketPad.get()) || player == null) return;
        Modules modules = Modules.get();
        Flight flight = modules == null ? null : modules.get(Flight.class);
        if (flight == null || !flight.isActive()) return;

        if (inst.pauseTicksRemaining > 0) {
            player.setPos(xLast, yLast, zLast);
            player.setDeltaMovement(Vec3.ZERO);
            return;
        }
        double dx = player.getX() - xLast;
        double dy = player.getY() - yLast;
        double dz = player.getZ() - zLast;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (inst.rotPacketPad.get() && distSq > 94.0 && distSq < 10000.0) {
            Vec3 from = new Vec3(xLast, yLast, zLast);
            if (PacketTpEngine.padUpcomingVanillaMoveIfNeeded(Minecraft.getInstance(), from, player.position(), inst.maxRotPads.get())) {
                return;
            }
        }
        if (!inst.autoClampVelocity.get()) return;
        double maxVel = inst.maxTickVelocity.get();
        if (distSq > maxVel * maxVel && distSq < 10000.0) {
            double scale = maxVel / Math.sqrt(distSq);
            player.setPos(xLast + dx * scale, yLast + dy * scale, zLast + dz * scale);
            player.setDeltaMovement(player.getDeltaMovement().scale(scale));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    private void onTickPost(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null) return;

        Flight flight = Modules.get().get(Flight.class);
        boolean flightActive = flight != null && flight.isActive();
        if (!flightActive) {
            restoreServerSprintIfNeeded();
            wasFlightActive = false;
            pauseTicksRemaining = 0;
            return;
        }

        if (zeroSaturationDrain.get()) {
            ensureServerUnsprinted();
        } else {
            restoreServerSprintIfNeeded();
        }

        Setting<Double> speedSetting = getFlightSpeedSetting(flight);
        if (speedSetting == null) return;

        double floor = Math.min(minSpeed.get(), maxSpeed.get());
        double ceil = Math.max(minSpeed.get(), maxSpeed.get());
        if (!wasFlightActive || currentSpeed <= 0.0) {
            wasFlightActive = true;
            currentSpeed = Math.max(floor, Math.min(ceil, speedSetting.get()));
            speedSetting.set(currentSpeed);
        }

        // Brief velocity damp right after a setback so client doesn't stack movement onto a stale server position
        if (pauseTicksRemaining > 0) {
            pauseTicksRemaining--;
            mc.player.setDeltaMovement(Vec3.ZERO);
            return;
        }

        // Hard 3D single-tick velocity clamp (raised when Rot pre-packet padding is active)
        if (autoClampVelocity.get()) {
            Vec3 vel = mc.player.getDeltaMovement();
            double maxVel = rotPacketPad.get()
                    ? Math.max(maxTickVelocity.get(), Math.sqrt(94.0 * (maxRotPads.get() + 1)) - 0.2)
                    : maxTickVelocity.get();
            double lenSq = vel.lengthSqr();
            if (lenSq > maxVel * maxVel) {
                double scale = maxVel / Math.sqrt(lenSq);
                mc.player.setDeltaMovement(vel.scale(scale));
            }
        }

        long now = System.currentTimeMillis();
        if (now > softCeilingUntilMs) {
            softCeiling = Double.MAX_VALUE;
        }
        double effectiveCeil = Math.min(ceil, Math.max(floor, softCeiling));

        // Only ramp up while actually moving in mid-air and after clean recovery delay
        long delayMs = Math.round(recoveryDelaySec.get() * 1000.0);
        boolean moving = mc.player.getDeltaMovement().lengthSqr() > 0.0025;
        if (moving && (lastSetbackMs == 0L || (now - lastSetbackMs) >= delayMs)) {
            if (currentSpeed < effectiveCeil - 1e-4) {
                double step = rampStepPerSec.get() / 20.0;
                currentSpeed = Math.min(effectiveCeil, currentSpeed + step);
                speedSetting.set(currentSpeed);
            } else if (currentSpeed > effectiveCeil + 1e-4) {
                currentSpeed = effectiveCeil;
                speedSetting.set(currentSpeed);
            }
        }
    }

    @Override
    public String getInfoString() {
        if (currentSpeed <= 0.0) return null;
        String suffix = pauseTicksRemaining > 0 ? "!" : (System.currentTimeMillis() <= softCeilingUntilMs ? "*" : "");
        return String.format(Locale.ROOT, "%.2f%s", currentSpeed, suffix);
    }
}