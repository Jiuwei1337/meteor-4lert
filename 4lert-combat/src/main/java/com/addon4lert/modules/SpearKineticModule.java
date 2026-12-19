package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.combat.FlightPauseCoordinator;
import com.addon4lert.combat.TargetTrackingHelper;
import com.addon4lert.util.AntiSetbackController;
import com.addon4lert.util.PacketTpEngine;
import com.addon4lert.util.SafePathFinder;
import com.addon4lert.util.PacketTrailRenderer;
import com.addon4lert.util.SpearPoseState;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.friends.Friends;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.AttackRange;
import net.minecraft.world.item.component.KineticWeapon;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * Paper-tuned MC 26.3 spear kinetic damage booster ({@link DataComponents#KINETIC_WEAPON}).
 *
 * <p>Paper-specific tuning note:
 * Built specifically for Paper servers (not vanilla). Strictly paces movement at 1 packet per tick
 * ({@link PacketTpEngine#SAFE_RECOVER_STEP} = 5.5 blocks default), yields cleanly whenever
 * {@code EndermanDodgeEngine} is actively silent-blinking, uses COLLIDER-verified silent-aim
 * {@link ServerboundMovePlayerPacket.PosRot} so low-to-high ledge fights clear floor blocks,
 * adapts step distance to target HP/armor when {@code adaptive-step} is enabled, and keeps
 * backsteps strictly flat &amp; solid-floor-backed to prevent Paper setbacks.
 */
public class SpearKineticModule extends Module {
    private static final double MIN_SAFE_STEP = 1.5;
    private static final double MIN_STRIKE_VELOCITY = 2.0;
    private static final double STEP_SEARCH_DECREMENT = 0.5;
    private static final double FLAT_ELEVATION_TOLERANCE = 0.25;
    private static final double MAX_3D_HOP_STEP = 3.2;
    private static final double DIAG_RAD_1 = Math.toRadians(25.0);
    private static final double DIAG_RAD_2 = Math.toRadians(50.0);
    private static final double DIAG_RAD_3 = Math.toRadians(65.0);
    private static final double DIAG_RAD_4 = Math.toRadians(72.0);
    private static final double MIN_IN_RANGE_FWD = 1.4;
    private static final int BUDGET_SAFETY_HEADROOM = 6;
    private static final int RUBBERBAND_BACKOFF_TICKS = 25;

    private record WindupStrikePair(Vec3 windupPos, Vec3 strikePos, double forwardVel, double distToOrigin) {}

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgSafety = settings.createGroup("Safety");
    private final SettingGroup sgRender = settings.createGroup("Render");

    private final Setting<Double> lungeStep = sgGeneral.add(new DoubleSetting.Builder()
            .name("lunge-step")
            .description("Max adaptive final strike step in blocks/tick (auto-calculates the minimum step needed to one-shot the target based on HP, armor, toughness, and Protection).")
            .defaultValue(6.2)
            .range(2.0, 20.0)
            .sliderRange(2.0, 10.0)
            .build());

    private final Setting<Boolean> extendedReach = sgGeneral.add(new BoolSetting.Builder()
            .name("extended-reach")
            .description("Paper-safe multi-hop 3D lunge to strike distant or elevated targets beyond the backstep window.")
            .defaultValue(true)
            .build());

    private final Setting<Double> maxRange = sgGeneral.add(new DoubleSetting.Builder()
            .name("max-range")
            .description("Maximum target detection distance ahead of the player (up to 200m).")
            .defaultValue(18.0)
            .range(2.0, 200.0)
            .sliderRange(4.0, 200.0)
            .build());

    private final Setting<Double> targetFov = sgGeneral.add(new DoubleSetting.Builder()
            .name("target-fov")
            .description("Maximum angle (degrees) from crosshair to lock onto a target (1-5 deg = strict crosshair precision).")
            .defaultValue(18.0)
            .range(1.0, 90.0)
            .sliderRange(1.0, 45.0)
            .build());

    private final Setting<Boolean> walls = sgGeneral.add(new BoolSetting.Builder()
            .name("walls")
            .description("Allow locking onto targets behind walls/blocks and routing around them via 3D A*.")
            .defaultValue(false)
            .build());

    private final Setting<Double> wallsRange = sgGeneral.add(new DoubleSetting.Builder()
            .name("walls-range")
            .description("Max distance to lock onto targets behind walls when Walls is enabled.")
            .defaultValue(20.0)
            .range(1.0, 200.0)
            .sliderRange(2.0, 100.0)
            .visible(walls::get)
            .build());

    private final Setting<Boolean> returnToOrigin = sgGeneral.add(new BoolSetting.Builder()
            .name("return-to-origin")
            .description("Step back to your live position after a strike (in-range backstep mode always snaps back).")
            .defaultValue(true)
            .build());

    private final Setting<Integer> returnDelayTicks = sgGeneral.add(new IntSetting.Builder()
            .name("return-delay-ticks")
            .description("Ticks to hold at the strike position before hopping back (0 = return next tick immediately; 1+ recommended so Paper evaluates forward velocity first).")
            .defaultValue(1)
            .range(0, 3)
            .sliderRange(0, 3)
            .visible(returnToOrigin::get)
            .build());

    private final Setting<Integer> cooldownTicks = sgGeneral.add(new IntSetting.Builder()
            .name("cooldown-ticks")
            .description("Cooldown ticks between kinetic velocity sequences.")
            .defaultValue(7)
            .range(0, 40)
            .sliderRange(0, 20)
            .build());

    private final Setting<Boolean> autoRecharge = sgGeneral.add(new BoolSetting.Builder()
            .name("auto-recharge")
            .description("Automatically release and re-charge the spear right before its KineticWeapon window expires while holding right-click.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> rechargeBeforeDroop = sgGeneral.add(new BoolSetting.Builder()
            .name("recharge-before-droop")
            .description("Re-charge early before Stage 3 droop (optional; Lock Stage 1 Animation already prevents visual drooping).")
            .defaultValue(false)
            .visible(autoRecharge::get)
            .build());

    private final Setting<Boolean> keepStage1Pose = sgGeneral.add(new BoolSetting.Builder()
            .name("keep-stage1-pose")
            .description("Re-charge before Stage 2 shake animation starts (uses dismountConditions window so spear stays in Stage 1).")
            .defaultValue(true)
            .visible(() -> autoRecharge.get() && rechargeBeforeDroop.get())
            .build());

    private final Setting<Integer> rechargeMarginTicks = sgGeneral.add(new IntSetting.Builder()
            .name("recharge-margin-ticks")
            .description("Ticks before the kinetic damage window expires to reset and begin recharging.")
            .defaultValue(2)
            .range(0, 15)
            .sliderRange(0, 10)
            .visible(autoRecharge::get)
            .build());

    private final Setting<Boolean> onlyLiving = sgSafety.add(new BoolSetting.Builder()
            .name("only-living")
            .description("Only trigger when targeting LivingEntity mobs or players.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> ignoreFriends = sgSafety.add(new BoolSetting.Builder()
            .name("ignore-friends")
            .description("Do not trigger against Meteor Friends.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> pauseFlight = sgSafety.add(new BoolSetting.Builder()
            .name("pause-flight")
            .description("Temporarily disable Meteor Flight Anti-Kick drop during active packet-TP sequences without turning off Flight.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> paperRotBoost = sgSafety.add(new BoolSetting.Builder()
            .name("paper-rot-boost")
            .description("Pad clear straight-line final strikes with Paper Rot pre-packets for longer single-hop distance and higher spear kinetic damage.")
            .defaultValue(true)
            .build());

    private final Setting<Integer> maxRotPrePackets = sgSafety.add(new IntSetting.Builder()
            .name("max-rot-pre-packets")
            .description("Maximum Rot pre-packets sent per boosted hop (hard-capped at 2 so total move packets stay <= 3/tick with jitter headroom under Paper's 5-pkt cutoff).")
            .defaultValue(2)
            .range(0, 2)
            .sliderRange(0, 2)
            .visible(paperRotBoost::get)
            .build());

    private final Setting<Integer> packetsPerTick = sgSafety.add(new IntSetting.Builder()
            .name("packets-per-tick")
            .description("Max movement packets sent per tick during cruise and return (final strike hop stays isolated). 1 = Paper-safe, 2-5 = faster on Vanilla.")
            .defaultValue(2)
            .range(1, 5)
            .sliderRange(1, 5)
            .build());

    private final Setting<Double> cruiseStep = sgSafety.add(new DoubleSetting.Builder()
            .name("cruise-step")
            .description("Max adaptive hop size in blocks/tick for windup, approach, and return (auto-scales smaller at close range and larger at far range up to this ceiling).")
            .defaultValue(2.8)
            .range(1.5, 100.0)
            .sliderRange(1.8, 50.0)
            .build());

    private final Setting<Integer> settlePauseTicks = sgSafety.add(new IntSetting.Builder()
            .name("settle-pause-ticks")
            .description("Zero-move pause ticks right before the high-speed strike hop to prevent Velocity/Paper from coalescing it with the previous hop.")
            .defaultValue(1)
            .range(0, 3)
            .sliderRange(0, 3)
            .build());

    private final Setting<Boolean> strictFloorBackstep = sgSafety.add(new BoolSetting.Builder()
            .name("strict-floor-backstep")
            .description("Never step backward into mid-air off ledges/platforms (prevents Paper moved-wrongly setbacks on high platforms).")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> allowMidair3D = sgSafety.add(new BoolSetting.Builder()
            .name("allow-midair-3d")
            .description("Allow 3D mid-air dive/return hops against targets on a different Y level (uses safe 2.8m cruise hops + settle pause).")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> allowElytra = sgSafety.add(new BoolSetting.Builder()
            .name("allow-elytra")
            .description("Allow spear kinetic lunge while Elytra gliding (forces onGround=false on packets so gliding is not cancelled).")
            .defaultValue(true)
            .build());

    private final Setting<Double> elytraTargetFov = sgSafety.add(new DoubleSetting.Builder()
            .name("elytra-target-fov")
            .description("Target FOV (degrees) automatically used while gliding with Elytra.")
            .defaultValue(25.0)
            .range(1.0, 90.0)
            .sliderRange(1.0, 60.0)
            .visible(allowElytra::get)
            .build());

    private final Setting<Double> elytraCruiseStep = sgSafety.add(new DoubleSetting.Builder()
            .name("elytra-cruise-step")
            .description("Cruise step (blocks/packet) automatically used while gliding with Elytra (Vanilla/Paper limit ~17.3m).")
            .defaultValue(14.0)
            .range(1.5, 17.0)
            .sliderRange(2.0, 16.5)
            .visible(allowElytra::get)
            .build());

    private final Setting<Double> elytraLungeStep = sgSafety.add(new DoubleSetting.Builder()
            .name("elytra-lunge-step")
            .description("Final lunge step (blocks/packet) automatically used while gliding with Elytra (Vanilla/Paper limit ~17.3m).")
            .defaultValue(15.0)
            .range(2.0, 17.0)
            .sliderRange(2.0, 16.5)
            .visible(allowElytra::get)
            .build());

    private final Setting<Double> approachPitch = sgGeneral.add(new DoubleSetting.Builder()
            .name("approach-pitch")
            .description("Base diagonal pitch angle used while turned away on non-strike hops & early-poke guard (auto-pitches diagonally down for targets above and diagonally up for targets below).")
            .defaultValue(55.0)
            .range(-89.0, 89.0)
            .sliderRange(-89.0, 89.0)
            .build());

    private final Setting<Boolean> leadPrediction = sgGeneral.add(new BoolSetting.Builder()
            .name("lead-prediction")
            .description("Predict moving target positions using their velocity vector and ping (greatly improves hits on Withers, Phantoms, Bats, and moving players).")
            .defaultValue(true)
            .build());

    private final Setting<Double> leadScale = sgGeneral.add(new DoubleSetting.Builder()
            .name("lead-scale")
            .description("Multiplier for velocity-vector lead prediction (1.0 = auto ping + tick lead; raise slightly if shots trail behind fast targets).")
            .defaultValue(1.0)
            .range(0.0, 2.5)
            .sliderRange(0.0, 2.0)
            .visible(leadPrediction::get)
            .build());

    private final Setting<Boolean> midFlightTracking = sgGeneral.add(new BoolSetting.Builder()
            .name("mid-flight-tracking")
            .description("Dynamically re-route remaining 6-neighbor 3D A* approach hops mid-flight if a fast target (Bat/Wither) drifts away.")
            .defaultValue(true)
            .build());

    private final Setting<Double> repathDrift = sgGeneral.add(new DoubleSetting.Builder()
            .name("repath-drift")
            .description("Minimum target drift (blocks) required to trigger a mid-flight 3D A* re-route.")
            .defaultValue(2.5)
            .range(1.0, 8.0)
            .sliderRange(1.5, 6.0)
            .visible(midFlightTracking::get)
            .build());

    private final Setting<Boolean> avoidEarlyPoke = sgSafety.add(new BoolSetting.Builder()
            .name("avoid-early-poke")
            .description("When holding right-click with a spear near a mob (before lunge fires), turn server-side pitch/yaw away to prevent accidental 10-tick contact immunity.")
            .defaultValue(true)
            .build());

    private final Setting<Double> earlyPokeRange = sgSafety.add(new DoubleSetting.Builder()
            .name("early-poke-range")
            .description("Proximity radius (blocks) to trigger the early-poke server-side head turn while holding right-click.")
            .defaultValue(5.0)
            .range(2.0, 8.0)
            .sliderRange(2.5, 7.0)
            .visible(avoidEarlyPoke::get)
            .build());

    private final Setting<Boolean> earlyPokeTurnBack = sgSafety.add(new BoolSetting.Builder()
            .name("early-poke-turn-back")
            .description("Also turn server-side yaw 180 degrees away from the nearest mob when avoid-early-poke triggers.")
            .defaultValue(true)
            .visible(avoidEarlyPoke::get)
            .build());

    private final Setting<Boolean> noFall = sgSafety.add(new BoolSetting.Builder()
            .name("no-fall")
            .description("Clamp downward hops to <= 2.9 blocks and send onGround=true (non-Elytra) for true zero fall damage on high-to-low attacks.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> orthogonal3DPath = sgSafety.add(new BoolSetting.Builder()
            .name("orthogonal-3d-path")
            .description("Approach & return always use TpPickup-style orthogonal 3D A* (never Y-diagonal); only the final strike segment is a straight line.")
            .defaultValue(true)
            .visible(allowMidair3D::get)
            .build());

    private final Setting<Boolean> debugLog = sgSafety.add(new BoolSetting.Builder()
            .name("debug-log")
            .description("Print chat diagnostics when Spear Kinetic triggers, skips, recharges, or backs off after a setback.")
            .defaultValue(false)
            .build());

    private final Setting<Boolean> lockStage1Animation = sgRender.add(new BoolSetting.Builder()
            .name("lock-stage1-animation")
            .description("Client-side visual lock: keep first-person spear pose in Stage 1 upright stance (never sways or droops).")
            .defaultValue(true)
            .onChanged(v -> SpearPoseState.lockStage1Animation = v)
            .build());

    private final Deque<Vec3> outboundHops = new ArrayDeque<>();
    private final Deque<Vec3> returnHops = new ArrayDeque<>();

    private int activeTargetId = -1;
    private double activeIdealDist = 3.25;
    private Vec3 lastSentServerPos = null;
    private Vec3 savedBackstepOrigin = null;
    private boolean active3DMode = false;
    private boolean pendingReturnToLive = false;
    private final List<Vec3> savedOutboundForFallback = new ArrayList<>();
    private int cooldownRemaining = 0;
    private int rubberbandCooldown = 0;
    private volatile boolean pendingSetbackReset = false;
    private double dynamicStepPenalty = 0.0;
    private static final int PATH_FAIL_COOLDOWN_TICKS = 7;
    private int lastFailedPathTargetId = -1;
    private long pathFailCooldownUntilTick = 0L;
    private Vec3 lastFailedOrigin = null;
    private Vec3 lastFailedTargetPos = null;
    private int cleanStrikeStreak = 0;
    private final List<Vec3> visualTrail = new ArrayList<>();
    private int visualStrikeIndex = -1;
    private long visualExpireAtMs = 0L;
    private boolean pendingSnapToLocal = false;
    private int snapTargetId = -1;
    private int holdBeforeReturnTicks = 0;
    private static final int MAX_SEQUENCE_TICKS = 100;
    private static final int MAX_RETURN_STALL_TICKS = 3;
    private int preStrikePauseTicks = 0;
    private int sequenceActiveTicks = 0;
    private int returnStallTicks = 0;
    private int midFlightRepathCount = 0;
    private Vec3 activePlannedTargetPos = null;
    private boolean sendingInternal = false;
    private boolean serverShiftSuppressed = false;
    private InteractionHand pendingRechargeHand = null;
    private int lockedStage1Slot = -1;
    private float lastAwayYaw = 0.0f;
    private float lastAwayPitch = 55.0f;
    private boolean hasLastAwayRot = false;
    private int trackedVelEntityId = -1;
    private Vec3 trackedVelLastPos = null;
    private Vec3 trackedSmoothVel = Vec3.ZERO;
    private int trackedTurnDampTicks = 0;
    private double lastBoostDist = 0.0;
    private long lastBoostAtMs = 0L;
    private long lastDebugMs = 0L;
    private int debugSeqTotalHops = 0;
    private int debugSeqSentHops = 0;
    private String debugLastHopPhase = "idle";
    private Vec3 debugLastHopFrom = null;
    private Vec3 debugLastHopTo = null;
    private boolean debugLastHopGround = false;
    private String debugPairedPreHop = null;
    private volatile Vec3 debugSetbackSrvPos = null;
    private volatile long lastInternalMoveMs = 0L;
    private final Runnable setbackListener = this::onUnifiedSetback;

    private static volatile SpearKineticModule cachedInstance;

    public static boolean isSequenceActiveStatic() {
        SpearKineticModule inst = cachedInstance;
        return inst != null && inst.isActive() && inst.isSequenceActive();
    }

    public SpearKineticModule() {
        super(Addon4lert.CATEGORY_COMBAT, "spear-kinetic",
                "Paper-tuned MC 26.3 spear kinetic booster with small-step cruise, isolated full-step strike hop, floor-safe backstep, and auto-recharge.");
        cachedInstance = this;
    }

    @Override
    public void onActivate() {
        resetState();
        SpearPoseState.lockStage1Animation = lockStage1Animation.get();
        PacketTpEngine.registerSetbackListener(setbackListener);
    }

    @Override
    public void onDeactivate() {
        PacketTpEngine.unregisterSetbackListener(setbackListener);
        resetState();
        SpearPoseState.clearRuntimeOverrides();
        SpearPoseState.lockStage1Animation = false;
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        resetState();
    }

    private void resetState() {
        clearActiveSequence();
        cooldownRemaining = 0;
        rubberbandCooldown = 0;
        pendingSetbackReset = false;
        dynamicStepPenalty = 0.0;
        clearPathFailThrottle();
        cleanStrikeStreak = 0;
        visualTrail.clear();
        visualStrikeIndex = -1;
        visualExpireAtMs = 0L;
        sendingInternal = false;
        pendingRechargeHand = null;
        lockedStage1Slot = -1;
        hasLastAwayRot = false;
        trackedVelEntityId = -1;
        trackedVelLastPos = null;
        trackedSmoothVel = Vec3.ZERO;
        trackedTurnDampTicks = 0;
        SpearPoseState.clearRuntimeOverrides();
        lastBoostDist = 0.0;
        lastBoostAtMs = 0L;
        lastDebugMs = 0L;
        lastInternalMoveMs = 0L;
    }

    private void clearPathFailThrottle() {
        lastFailedPathTargetId = -1;
        pathFailCooldownUntilTick = 0L;
        lastFailedOrigin = null;
        lastFailedTargetPos = null;
    }

    private void markPathFailed(Entity target, Vec3 origin) {
        if (mc == null || mc.level == null || target == null) return;
        lastFailedPathTargetId = target.getId();
        pathFailCooldownUntilTick = mc.level.getGameTime() + PATH_FAIL_COOLDOWN_TICKS;
        lastFailedOrigin = origin;
        lastFailedTargetPos = target.position();
    }

    private void clearActiveSequence() {
        restoreServerShiftIfNeeded();
        outboundHops.clear();
        returnHops.clear();
        activeTargetId = -1;
        snapTargetId = -1;
        lastSentServerPos = null;
        savedBackstepOrigin = null;
        active3DMode = false;
        pendingReturnToLive = false;
        savedOutboundForFallback.clear();
        pendingSnapToLocal = false;
        holdBeforeReturnTicks = 0;
        preStrikePauseTicks = 0;
        sequenceActiveTicks = 0;
        returnStallTicks = 0;
        midFlightRepathCount = 0;
        activePlannedTargetPos = null;
        FlightPauseCoordinator.setSpearActive(false);
    }

    private boolean isSequenceActive() {
        return !outboundHops.isEmpty() || !returnHops.isEmpty() || pendingReturnToLive
                || holdBeforeReturnTicks > 0 || preStrikePauseTicks > 0 || pendingSnapToLocal;
    }

    private void ensureServerUnsneaked() {
        PacketTpEngine.ensureServerUnsneaked(mc);
        serverShiftSuppressed = PacketTpEngine.isServerShiftSuppressed();
    }

    private void restoreServerShiftIfNeeded() {
        PacketTpEngine.restoreServerShiftIfNeeded(mc);
        serverShiftSuppressed = false;
    }

    private void logDebug(String fmt, Object... args) {
        if (!debugLog.get()) return;
        long now = System.currentTimeMillis();
        if (now - lastDebugMs < 350L) return;
        lastDebugMs = now;
        info("[v1.74] " + fmt, args);
    }

    private void logDebugCritical(String fmt, Object... args) {
        if (!debugLog.get()) return;
        info("[v1.74] " + fmt, args);
    }

    private boolean isEndermanDodgeBusy() {
        return EndermanDodgeModule.isDodgeBusyStatic();
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    private void onPacketSend(PacketEvent.Send event) {
        if (event.packet instanceof ServerboundMovePlayerPacket) {
            if (PacketTpEngine.isSendingInternalMove() || PacketTpEngine.isTeleportConfirmMovePacket(event.packet)) {
                return;
            }
            if (pendingSetbackReset || isEndermanDodgeBusy()) {
                return;
            }
            if (isSequenceActive()) {
                event.cancel();
            }
            return;
        }
        if (sendingInternal || PacketTpEngine.isSendingInternalShift() || PacketTpEngine.isSendingInternalSprint()) return;
        if (event.packet instanceof ServerboundPlayerCommandPacket cmd
                && cmd.getAction() == ServerboundPlayerCommandPacket.Action.START_SPRINTING) {
            if (!pendingSetbackReset && !isEndermanDodgeBusy() && isSequenceActive()) {
                event.cancel();
            }
            return;
        }
        if (event.packet instanceof ServerboundPlayerInputPacket pkt) {
            if (!pendingSetbackReset && !isEndermanDodgeBusy() && isSequenceActive() && pkt.input().shift()) {
                event.cancel();
            }
        }
    }

    @EventHandler
    private void onTickPre(TickEvent.Pre event) {
        // Always use Meteor Rotations so client renders the turned-back pose visibly (never packet-only)
        SpearPoseState.hasServerRotOverride = false;
        if (mc == null || mc.player == null || mc.level == null) {
            SpearPoseState.suppressClientEarlyPoke = false;
            FlightPauseCoordinator.setSpearActive(false);
            return;
        }
        boolean seqActive = isSequenceActive();
        FlightPauseCoordinator.setSpearActive(pauseFlight.get() && seqActive);
        if (pauseFlight.get() && seqActive) {
            FlightPauseCoordinator.maintainHover(mc);
        }
        if (seqActive) {
            boolean nextIsOutboundFinal = !pendingSnapToLocal && outboundHops.size() == 1 && preStrikePauseTicks <= 0;
            boolean nextIsBackstepFinal = pendingSnapToLocal && outboundHops.isEmpty() && preStrikePauseTicks <= 0;
            boolean nextIsPreAimPause = ((!pendingSnapToLocal && outboundHops.size() == 1) || (pendingSnapToLocal && outboundHops.isEmpty()))
                    && preStrikePauseTicks > 0;
            Entity seqTarget = resolveSequenceTarget();
            Vec3 refPos = lastSentServerPos != null ? lastSentServerPos : mc.player.position();
            if ((nextIsOutboundFinal || nextIsBackstepFinal) && isValidTarget(seqTarget)) {
                Vec3 strikePos = nextIsOutboundFinal ? outboundHops.peekFirst() : mc.player.position();
                if (strikePos == null) strikePos = refPos;
                float[] strikeRot = computeStrikeRot(strikePos, seqTarget);
                Rotations.rotate(strikeRot[0], strikeRot[1], 100);
                SpearPoseState.suppressClientEarlyPoke = false;
            } else if (nextIsPreAimPause && isValidTarget(seqTarget)) {
                // Pre-aim server yHeadRot to strikeYaw 1 tick before strike while keeping vertical pitch safely away from target
                Vec3 plannedStrike = !pendingSnapToLocal ? outboundHops.peekFirst() : mc.player.position();
                float preYaw = computePredictedStrikeYaw(plannedStrike != null ? plannedStrike : refPos, seqTarget, 1.0);
                float safePitch = computePreAimSafePitch(refPos, seqTarget);
                Rotations.rotate(preYaw, safePitch, 100);
                SpearPoseState.suppressClientEarlyPoke = true;
            } else {
                Entity awayTarget = isValidTarget(seqTarget) ? seqTarget : findNearestLivingWithin(earlyPokeRange.get());
                float awayYaw = computeAwayYaw(refPos, awayTarget);
                float awayPitch = computeAwayPitch(refPos, awayTarget);
                Rotations.rotate(awayYaw, awayPitch, 100);
                SpearPoseState.suppressClientEarlyPoke = true;
            }
            PacketTpEngine.suppressVanillaMoveThisTick();
            return;
        }
        if (avoidEarlyPoke.get() && mc.player.isUsingItem()) {
            ItemStack useStack = mc.player.getUseItem();
            if (!useStack.isEmpty() && useStack.get(DataComponents.KINETIC_WEAPON) != null) {
                Entity nearMob = findNearestLivingWithin(earlyPokeRange.get());
                if (nearMob != null) {
                    float awayYaw = earlyPokeTurnBack.get()
                            ? computeAwayYaw(mc.player.position(), nearMob)
                            : mc.player.getYRot();
                    float awayPitch = computeAwayPitch(mc.player.position(), nearMob);
                    Rotations.rotate(awayYaw, awayPitch, 100);
                    SpearPoseState.suppressClientEarlyPoke = true;
                    return;
                }
            }
        }
        SpearPoseState.suppressClientEarlyPoke = false;
    }

    private void onUnifiedSetback() {
        if (!isActive() || mc == null || mc.player == null || mc.level == null) return;
        if (PacketTpEngine.isInAnyTeleportGrace()) {
            return;
        }
        boolean spearActive = isSequenceActive()
                || (System.currentTimeMillis() - lastInternalMoveMs <= 450L);
        if (spearActive) {
            debugSetbackSrvPos = AntiSetbackController.getLastObservedSetbackServerPos();
            pendingSetbackReset = true;
        }
    }

    @EventHandler
    private void onTickPost(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) {
            resetState();
            return;
        }

        if (pendingSetbackReset) {
            handlePendingSetbackReset();
            return;
        }

        if (isEndermanDodgeBusy()) {
            if (isSequenceActive()) {
                clearActiveSequence();
                logDebug("Yielded to EndermanDodge silent-blink.");
            }
            return;
        }

        updateTrackedTargetVelocity();

        // Self-heal orphaned preStrikePauseTicks when no outbound strike hop or backstep snap remains
        if (outboundHops.isEmpty() && !pendingSnapToLocal && preStrikePauseTicks > 0) {
            logDebug("Cleared orphaned preStrikePauseTicks (%d).", preStrikePauseTicks);
            preStrikePauseTicks = 0;
        }
        if (isSequenceActive()) {
            sequenceActiveTicks++;
            if (sequenceActiveTicks > MAX_SEQUENCE_TICKS) {
                logDebugCritical("Sequence watchdog reset after %dt (out=%d ret=%d hold=%d pause=%d snap=%s retLive=%s).",
                        sequenceActiveTicks, outboundHops.size(), returnHops.size(),
                        holdBeforeReturnTicks, preStrikePauseTicks, pendingSnapToLocal, pendingReturnToLive);
                clearActiveSequence();
            }
        } else {
            sequenceActiveTicks = 0;
            returnStallTicks = 0;
        }

        if (updateStage1PoseAndAutoRecharge()) {
            return;
        }

        if (rubberbandCooldown > 0) {
            rubberbandCooldown--;
            return;
        }

        double effLunge = getEffectiveLungeStep();
        double maxAllowedStep = Math.max(Math.min(2.4, effLunge), Math.min(20.0, effLunge) - dynamicStepPenalty);

        // 1. Continue active outbound hops (pause before final strike hop so Velocity never coalesces it)
        if (!outboundHops.isEmpty()) {
            tickActiveOutboundHops(maxAllowedStep);
            return;
        }

        // 2. Hold at strike position for returnDelayTicks so Paper evaluates the forward velocity hit
        if (holdBeforeReturnTicks > 0) {
            holdBeforeReturnTicks--;
            return;
        }

        // 2b. Plan fast return directly from strikePos (b) to CURRENT live client position (a2) via orthogonal 3D A*
        if (pendingReturnToLive) {
            planReturnToLivePosition();
        }

        // 3. Continue active return-to-origin hops with fast returnStep & live player re-tracking
        if (!returnHops.isEmpty()) {
            tickActiveReturnHops();
            return;
        }

        // 4. Phase 2 of backstep: pause if needed, then snap forward in one isolated strike hop
        if (pendingSnapToLocal) {
            tickPendingBackstepSnap(maxAllowedStep);
            return;
        }

        if (cooldownRemaining > 0) {
            cooldownRemaining--;
            return;
        }

        tryAcquireAndExecuteStrike(maxAllowedStep);
    }

    private void handlePendingSetbackReset() {
        pendingSetbackReset = false;
        Vec3 srvPos = debugSetbackSrvPos;
        debugSetbackSrvPos = null;
        boolean realPenalty = PacketTpEngine.isInSetbackBackoff()
                && (System.currentTimeMillis() - lastInternalMoveMs <= 450L);
        int remOut = outboundHops.size();
        int remRet = returnHops.size();
        boolean debugOn = debugLog.get();
        String lastInfo = "none";
        if (debugOn && debugLastHopFrom != null && debugLastHopTo != null) {
            Vec3 d = debugLastHopTo.subtract(debugLastHopFrom);
            lastInfo = String.format("dx=%.1f dy=%.1f dz=%.1f dist=%.2fm g=%s",
                    d.x, d.y, d.z, d.length(), debugLastHopGround ? "T" : "F");
            if (debugPairedPreHop != null) {
                lastInfo = "pre(" + debugPairedPreHop + ") -> " + lastInfo;
            }
        }
        String nextInfo = "";
        if (debugOn) {
            Vec3 peekRem = !outboundHops.isEmpty() ? outboundHops.peekFirst() : returnHops.peekFirst();
            if (peekRem != null && debugLastHopTo != null) {
                Vec3 nd = peekRem.subtract(debugLastHopTo);
                nextInfo = String.format(" next=[dx=%.1f dy=%.1f dz=%.1f]", nd.x, nd.y, nd.z);
            }
        }
        String srvInfo = (debugOn && srvPos != null)
                ? String.format("(%.1f,%.1f,%.1f)", srvPos.x, srvPos.y, srvPos.z)
                : "(?)";
        boolean wasSneaking = mc.player.isShiftKeyDown();
        boolean wasSuppressed = serverShiftSuppressed;
        clearActiveSequence();
        if (realPenalty) {
            rubberbandCooldown = RUBBERBAND_BACKOFF_TICKS;
            cleanStrikeStreak = 0;
            dynamicStepPenalty = Math.min(2.0, dynamicStepPenalty + 0.4);
            logDebugCritical("SETBACK [%s hop %d/%d, rem out=%d ret=%d] last=[%s]%s srv=%s sneak=%s/%s (damp -%.1fm)",
                    debugLastHopPhase, debugSeqSentHops, debugSeqTotalHops, remOut, remRet, lastInfo, nextInfo, srvInfo,
                    wasSneaking ? "T" : "F", wasSuppressed ? "U" : "-", dynamicStepPenalty);
        } else {
            logDebug("Aborted active sequence cleanly on non-penalized position sync.");
        }
    }

    private boolean updateStage1PoseAndAutoRecharge() {
        // Track Stage-1 pose lock across seamless background recharges while right-click stays held on same spear slot
        if (mc.options.keyUse.isDown() && mc.player.isUsingItem()) {
            ItemStack curUse = mc.player.getUseItem();
            KineticWeapon curKinetic = !curUse.isEmpty() ? curUse.get(DataComponents.KINETIC_WEAPON) : null;
            if (curKinetic != null) {
                int curSlot = mc.player.getInventory().getSelectedSlot();
                if (lockedStage1Slot != -1 && lockedStage1Slot != curSlot) {
                    SpearPoseState.stage1LockedActive = false;
                    lockedStage1Slot = -1;
                }
                if (mc.player.getTicksUsingItem() >= curKinetic.delayTicks()) {
                    SpearPoseState.stage1LockedActive = true;
                    lockedStage1Slot = curSlot;
                }
            } else {
                SpearPoseState.stage1LockedActive = false;
                lockedStage1Slot = -1;
            }
        } else if (pendingRechargeHand == null) {
            SpearPoseState.stage1LockedActive = false;
            lockedStage1Slot = -1;
        }

        // Fallback: re-initiate spear charging on the next tick if same-tick restart was skipped
        if (pendingRechargeHand != null) {
            InteractionHand hand = pendingRechargeHand;
            pendingRechargeHand = null;
            if (autoRecharge.get() && mc.options.keyUse.isDown() && !mc.player.isUsingItem() && mc.gameMode != null) {
                ItemStack handStack = mc.player.getItemInHand(hand);
                if (!handStack.isEmpty() && handStack.get(DataComponents.KINETIC_WEAPON) != null) {
                    SpearPoseState.suppressEquipReset = true;
                    try {
                        mc.gameMode.useItem(mc.player, hand);
                    } finally {
                        SpearPoseState.suppressEquipReset = false;
                    }
                }
            }
        }

        // Check auto-recharge even during rubberbandCooldown so 25-tick setback pauses never let the spear droop
        if (!isSequenceActive() && mc.player.isUsingItem()) {
            ItemStack checkStack = mc.player.getUseItem();
            KineticWeapon checkKinetic = !checkStack.isEmpty() ? checkStack.get(DataComponents.KINETIC_WEAPON) : null;
            if (checkKinetic != null && autoRecharge.get() && mc.options.keyUse.isDown() && mc.gameMode != null) {
                int usedNow = mc.player.getTicksUsingItem();
                int fullWindow = checkKinetic.computeDamageUseDuration();
                int activeWindow = fullWindow;
                if (rechargeBeforeDroop.get()) {
                    int preDroop = checkKinetic.knockbackConditions()
                            .map(c -> Math.max(checkKinetic.delayTicks() + 1, checkKinetic.delayTicks() + c.maxDurationTicks() - 21))
                            .orElse(fullWindow);
                    if (keepStage1Pose.get()) {
                        int preStage2 = checkKinetic.dismountConditions()
                                .map(c -> Math.max(checkKinetic.delayTicks() + 1, checkKinetic.delayTicks() + c.maxDurationTicks() - 21))
                                .orElse(preDroop);
                        activeWindow = Math.min(fullWindow, Math.min(preDroop, preStage2));
                    } else {
                        activeWindow = Math.min(fullWindow, preDroop);
                    }
                }
                if (activeWindow > checkKinetic.delayTicks()) {
                    int resetThreshold = Math.max(checkKinetic.delayTicks() + 1, activeWindow - Math.max(1, rechargeMarginTicks.get()));
                    if (usedNow >= resetThreshold) {
                        InteractionHand hand = mc.player.getUsedItemHand();
                        int slotNow = mc.player.getInventory().getSelectedSlot();
                        boolean keepStage1 = SpearPoseState.stage1LockedActive || usedNow >= checkKinetic.delayTicks();
                        SpearPoseState.suppressEquipReset = true;
                        try {
                            mc.gameMode.releaseUsingItem(mc.player);
                        } finally {
                            SpearPoseState.suppressEquipReset = false;
                        }
                        pendingRechargeHand = hand;
                        if (keepStage1) {
                            SpearPoseState.stage1LockedActive = true;
                            lockedStage1Slot = slotNow;
                        }
                        logDebug("Auto-recharging spear (1-tick safe, %d/%d ticks).", usedNow, activeWindow);
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void tickActiveOutboundHops(double maxAllowedStep) {
        if (!pendingSnapToLocal && outboundHops.size() == 1 && preStrikePauseTicks > 0) {
            // Pre-aim server yRot -> yHeadRot on the settle pause tick (pitch stays at approachPitch so zero premature poke)
            Entity pauseTarget = activeTargetId != -1 ? mc.level.getEntity(activeTargetId) : null;
            Vec3 plannedStrike = outboundHops.peekFirst();
            if (isValidTarget(pauseTarget) && plannedStrike != null) {
                Vec3 pausePos = lastSentServerPos != null ? lastSentServerPos : mc.player.position();
                boolean effGround = !mc.player.isFallFlying() && (noFall.get() || (lastSentServerPos != null && SafePathFinder.hasSolidFloor(mc.level, lastSentServerPos)));
                sendInternalPreAimLookOnly(pausePos, plannedStrike, pauseTarget, effGround);
            }
            preStrikePauseTicks--;
            return;
        }
        Entity liveTarget = activeTargetId != -1 ? mc.level.getEntity(activeTargetId) : null;

        // Mid-Flight Tracking: compare raw target displacement (prevents false lead-offset triggers),
        // enforce Paper multi-packet step caps, verify all segments, and keep savedOutboundForFallback synced.
        if (midFlightTracking.get() && !pendingSnapToLocal && debugSeqSentHops >= 1 && outboundHops.size() >= 2
                && lastSentServerPos != null && activePlannedTargetPos != null && isValidTarget(liveTarget)) {
            Vec3 rawTargetPos = liveTarget.position();
            double effDrift = TargetTrackingHelper.adaptiveDriftThreshold(repathDrift.get(), outboundHops.size());
            if (TargetTrackingHelper.shouldMidFlightRepath(activePlannedTargetPos, rawTargetPos, effDrift, midFlightRepathCount, 5)) {
                double remTicks = Math.min(3.0, Math.max(0.5,
                        outboundHops.size() / (double) Math.max(1, Math.min(2, packetsPerTick.get()))));
                Vec3 predTargetPos = rawTargetPos.add(predictTargetOffset(liveTarget, remTicks));
                double halfW = Math.max(0.3, liveTarget.getBbWidth() * 0.5);
                double baseIdeal = activeIdealDist > 0.5 ? activeIdealDist : 2.55;
                double targetIdealDist = Math.max(halfW + 1.45, Math.min(2.85, baseIdeal));
                Vec3 toFrom = lastSentServerPos.subtract(predTargetPos);
                double hLen = Math.hypot(toFrom.x, toFrom.z);
                double dx = hLen > 1e-3 ? toFrom.x / hLen : 1.0;
                double dz = hLen > 1e-3 ? toFrom.z / hLen : 0.0;
                double centerAlignedY = active3DMode
                        ? (predTargetPos.y + liveTarget.getBbHeight() * 0.5 - mc.player.getEyeHeight())
                        : predTargetPos.y;
                Vec3 newStrike = new Vec3(predTargetPos.x + dx * targetIdealDist, centerAlignedY, predTargetPos.z + dz * targetIdealDist);
                if (!PacketTpEngine.isPlayerBoxClear(mc, newStrike.x, newStrike.y, newStrike.z)) {
                    newStrike = new Vec3(predTargetPos.x + dx * targetIdealDist, predTargetPos.y, predTargetPos.z + dz * targetIdealDist);
                }
                if (PacketTpEngine.isPlayerBoxClear(mc, newStrike.x, newStrike.y, newStrike.z)) {
                    double distToNew = lastSentServerPos.distanceTo(newStrike);
                    double safeCap = Math.min(getEffectiveCruiseStep(), getOptimalMultiPacketStepCap());
                    double cStep = Math.max(2.0, Math.min(safeCap, getAdaptiveCruiseStep(distToNew)));
                    double lungeStep = (paperRotBoost.get() && maxRotPrePackets.get() > 0)
                            ? Math.min(12.0, Math.max(6.5, maxAllowedStep))
                            : Math.min(8.5, Math.max(5.5, maxAllowedStep));

                    List<Vec3> replanned = null;
                    boolean directLunge = false;
                    // Case A: already at a clean high-speed lunge distance straight to newStrike
                    if (distToNew >= 4.5 && distToNew <= lungeStep
                            && SafePathFinder.isPathCompletelyClear(mc, lastSentServerPos, newStrike)) {
                        replanned = List.of(newStrike);
                        directLunge = true;
                    } else {
                        // Case B: route 6-neighbor orthogonal 3D A* to a windup point behind newStrike,
                        // preserving a full-speed final lunge (windup -> newStrike) instead of a 0.4m stub.
                        Vec3 windup = new Vec3(newStrike.x + dx * lungeStep, newStrike.y, newStrike.z + dz * lungeStep);
                        if (PacketTpEngine.isPlayerBoxClear(mc, windup.x, windup.y, windup.z)
                                && SafePathFinder.isPathCompletelyClear(mc, windup, newStrike)) {
                            double distToWindup = lastSentServerPos.distanceTo(windup);
                            if (distToWindup <= 1.2 && SafePathFinder.isPathCompletelyClear(mc, lastSentServerPos, newStrike)) {
                                replanned = List.of(newStrike);
                                directLunge = true;
                            } else {
                                int wRad = Math.max(20, (int) Math.ceil(distToWindup) + 8);
                                List<Vec3> toWindup = SafePathFinder.findOrthogonalHops(
                                        mc, lastSentServerPos, windup, cStep, wRad, 1200, isNoFallActive());
                                if (!toWindup.isEmpty() && toWindup.size() <= 26
                                        && fitsTickBudget(lastSentServerPos, toWindup.get(0), 1)
                                        && verifyAllSegmentsSafe(lastSentServerPos, toWindup, cStep)) {
                                    List<Vec3> combined = new ArrayList<>(toWindup.size() + 1);
                                    combined.addAll(toWindup);
                                    combined.add(newStrike);
                                    replanned = combined;
                                }
                            }
                        }
                        // Fallback: standard orthogonal repath to newStrike
                        if (replanned == null) {
                            int rad = Math.max(20, (int) Math.ceil(distToNew) + 8);
                            List<Vec3> rawRepath = SafePathFinder.findOrthogonalHops(
                                    mc, lastSentServerPos, newStrike, cStep, rad, 1200, isNoFallActive());
                            if (rawRepath.size() >= 2 && rawRepath.size() <= 28
                                    && fitsTickBudget(lastSentServerPos, rawRepath.get(0), 1)
                                    && verifyAllSegmentsSafe(lastSentServerPos, rawRepath, cStep)) {
                                replanned = rawRepath;
                            }
                        }
                    }

                    if (replanned != null && !replanned.isEmpty()) {
                        outboundHops.clear();
                        for (Vec3 rp : replanned) outboundHops.addLast(rp);
                        if (returnToOrigin.get() && !savedOutboundForFallback.isEmpty()) {
                            int flownCount = Math.min(savedOutboundForFallback.size(), debugSeqSentHops + 1);
                            List<Vec3> synced = new ArrayList<>(flownCount + replanned.size());
                            for (int i = 0; i < flownCount; i++) {
                                synced.add(savedOutboundForFallback.get(i));
                            }
                            synced.addAll(replanned);
                            savedOutboundForFallback.clear();
                            savedOutboundForFallback.addAll(synced);
                        }
                        debugSeqTotalHops = debugSeqSentHops + replanned.size();
                        activePlannedTargetPos = rawTargetPos;
                        midFlightRepathCount++;
                        logDebug("Mid-flight repath #%d (%d hops, %s) -> %s",
                                midFlightRepathCount, replanned.size(),
                                directLunge ? String.format(Locale.ROOT, "direct-lunge=%.2fm", distToNew)
                                            : String.format(Locale.ROOT, "step<=%.2f+lunge=%.1fm", cStep, lungeStep),
                                liveTarget.getName().getString());
                    }
                }
            }
        }

        Vec3 peekNext = outboundHops.peekFirst();
        boolean wouldBeFinal = !pendingSnapToLocal && outboundHops.size() == 1;

        // If flying target (e.g. Wither/Ghast) drifted vertically during approach, insert 1 pure-vertical chase hop first
        boolean isHorizFinal = peekNext != null && lastSentServerPos != null
                && Math.hypot(peekNext.x - lastSentServerPos.x, peekNext.z - lastSentServerPos.z) >= 0.15;
        if (wouldBeFinal && isHorizFinal && orthogonal3DPath.get() && isValidTarget(liveTarget)) {
            Vec3 leadOffVert = predictTargetOffset(liveTarget, 1.0);
            double targetDy = (liveTarget.getY() + leadOffVert.y) - lastSentServerPos.y;
            double cStepVert = getAdaptiveCruiseStep(Math.abs(targetDy));
            if (isNoFallActive() && targetDy < 0.0) {
                cStepVert = Math.min(cStepVert, SafePathFinder.NO_FALL_MAX_DOWN_STEP);
            }
            if (Math.abs(targetDy) > 0.45 && Math.abs(targetDy) <= cStepVert + 0.25) {
                Vec3 vertAdj = new Vec3(lastSentServerPos.x, liveTarget.getY() + leadOffVert.y, lastSentServerPos.z);
                if (PacketTpEngine.isPlayerBoxClear(mc, vertAdj.x, vertAdj.y, vertAdj.z)
                        && SafePathFinder.isPathCompletelyClear(mc, lastSentServerPos, vertAdj)) {
                    sendInternalAwayPos(vertAdj, liveTarget, SafePathFinder.hasSolidFloor(mc.level, vertAdj));
                    lastSentServerPos = vertAdj;
                    // Keep the final horizontal strike hop at the new Y for the next tick
                    outboundHops.pollFirst();
                    outboundHops.addFirst(new Vec3(peekNext.x, vertAdj.y, peekNext.z));
                    return;
                }
            }
        }

        Vec3 prevHopPos = lastSentServerPos != null ? lastSentServerPos : mc.player.position();
        Vec3 next = outboundHops.pollFirst();

        // Prevent tiny low-velocity stub final strikes (<4.5m): collapse penultimate + final into one fast lunge
        if (!pendingSnapToLocal && outboundHops.size() == 1 && next != null && isValidTarget(liveTarget)) {
            Vec3 finalCandidate = outboundHops.peekFirst();
            if (finalCandidate != null && next.distanceTo(finalCandidate) < 4.5) {
                double mergeCap = maxAllowedStep;
                if (paperRotBoost.get() && maxRotPrePackets.get() > 0) {
                    int maxRot = Math.min(2, maxRotPrePackets.get());
                    mergeCap = Math.min(16.5, maxAllowedStep + maxRot * 4.5);
                }
                double directDist = prevHopPos.distanceTo(finalCandidate);
                if (directDist >= 3.5 && directDist <= mergeCap
                        && SafePathFinder.isPathCompletelyClear(mc, prevHopPos, finalCandidate)) {
                    if (preStrikePauseTicks > 0) {
                        boolean effGround = !mc.player.isFallFlying() && (noFall.get() || (lastSentServerPos != null && SafePathFinder.hasSolidFloor(mc.level, lastSentServerPos)));
                        sendInternalPreAimLookOnly(prevHopPos, finalCandidate, liveTarget, effGround);
                        preStrikePauseTicks--;
                        debugSeqSentHops++;
                        return;
                    }
                    next = outboundHops.pollFirst();
                    debugSeqSentHops++;
                }
            }
        }
        boolean isFinalStrike = !pendingSnapToLocal && outboundHops.isEmpty();

        double effFinalMaxStep = maxAllowedStep;
        if (isFinalStrike && paperRotBoost.get() && maxRotPrePackets.get() > 0 && lastSentServerPos != null) {
            int maxRot = Math.min(2, maxRotPrePackets.get());
            effFinalMaxStep = Math.min(16.5, maxAllowedStep + maxRot * 4.5);
        }
        if (isFinalStrike && isValidTarget(liveTarget) && lastSentServerPos != null) {
            Vec3 refined = refineFinalStrikeHop(lastSentServerPos, next, liveTarget, effFinalMaxStep);
            if (refined != null) next = refined;
        }
        // If stepping horizontally into mid-air (g=F, dy≈0) and the next non-final hop(s) continue
        // horizontally at the same Y toward a drop within TpPickup's 5.5m single-packet step,
        // coalesce them so we reach the drop column in 1 packet and pair immediately with the drop.
        if (!isFinalStrike
                && Math.abs(next.y - prevHopPos.y) < 0.15
                && !SafePathFinder.hasSolidFloor(mc.level, next)) {
            while (outboundHops.size() > 1) {
                Vec3 peekNextHoriz = outboundHops.peekFirst();
                if (peekNextHoriz == null
                        || Math.abs(peekNextHoriz.y - next.y) >= 0.15
                        || prevHopPos.distanceTo(peekNextHoriz) > 5.5
                        || !SafePathFinder.isPathCompletelyClear(mc, prevHopPos, peekNextHoriz)) {
                    break;
                }
                next = outboundHops.pollFirst();
                debugSeqSentHops++;
            }
        }
        debugSeqSentHops++;
        debugLastHopPhase = isFinalStrike ? "STRIKE" : "OUT";
        debugLastHopFrom = prevHopPos;
        debugLastHopTo = next;
        debugLastHopGround = SafePathFinder.hasSolidFloor(mc.level, next);
        debugPairedPreHop = null;
        if (isFinalStrike && isValidTarget(liveTarget)) {
            double strikeDistSq = next.distanceToSqr(prevHopPos);
            double padMult = mc.player.isFallFlying() ? 285.0 : 94.0;
            if (paperRotBoost.get() && maxRotPrePackets.get() > 0 && strikeDistSq > padMult
                    && SafePathFinder.isPathCompletelyClear(mc, prevHopPos, next)) {
                int neededRot = Math.min(2, Math.min(maxRotPrePackets.get(), Math.max(1, (int) Math.ceil(strikeDistSq / padMult) - 1)));
                float[] sRot = computeStrikeRot(next, liveTarget);
                sendingInternal = true;
                try {
                    for (int r = 0; r < neededRot; r++) {
                        PacketTpEngine.sendLookOnly(mc, sRot[0], sRot[1], false);
                    }
                } finally {
                    sendingInternal = false;
                }
            }
            sendInternalStrikePosRot(next, liveTarget);
            Vec3 dStrike = next.subtract(prevHopPos);
            double eyeToTgt = next.add(0.0, mc.player.getEyeHeight(), 0.0).distanceTo(liveTarget.getBoundingBox().getCenter());
            logDebugCritical("STRIKE SENT [hop %d/%d] d=(%.1f,%.1f,%.1f) dist=%.2fm targetDist=%.2fm",
                    debugSeqSentHops, debugSeqTotalHops, dStrike.x, dStrike.y, dStrike.z, dStrike.length(), eyeToTgt);
            lastSentServerPos = next;
        } else {
            if (!pendingSnapToLocal && outboundHops.size() == 1 && preStrikePauseTicks <= 0 && isValidTarget(liveTarget) && outboundHops.peekFirst() != null) {
                sendInternalPreAimPos(next, outboundHops.peekFirst(), liveTarget, debugLastHopGround);
            } else {
                sendInternalAwayPos(next, liveTarget, debugLastHopGround);
            }
            lastSentServerPos = next;
            int outSentThisTick = 1;
            int maxOutPkts = Math.max(1, packetsPerTick.get());
            Vec3 tickStartPos = prevHopPos;
            Vec3 curOutPos = next;
            // TpPickup-style ledge-drop pairing: if we just stepped horizontally into mid-air (dy≈0, g=F)
            // and the very next non-final hop drops vertically (dy < -0.25), send the drop in the same tick
            // so the server never evaluates a lone mid-air horizontal hover tick.
            if (!debugLastHopGround
                    && Math.abs(curOutPos.y - prevHopPos.y) < 0.15
                    && outboundHops.size() > 1) {
                Vec3 dropHop = outboundHops.peekFirst();
                if (dropHop != null
                        && dropHop.y < curOutPos.y - 0.25
                        && Math.hypot(dropHop.x - curOutPos.x, dropHop.z - curOutPos.z) < 0.25
                        && prevHopPos.distanceToSqr(dropHop) <= 120.0
                        && SafePathFinder.isPathCompletelyClear(mc, curOutPos, dropHop)) {
                    if (debugLog.get()) {
                        Vec3 preD = curOutPos.subtract(prevHopPos);
                        debugPairedPreHop = String.format("dx=%.1f dy=%.1f dz=%.1f", preD.x, preD.y, preD.z);
                    }
                    outboundHops.pollFirst();
                    debugSeqSentHops++;
                    debugLastHopPhase = "OUT";
                    debugLastHopFrom = curOutPos;
                    debugLastHopTo = dropHop;
                    debugLastHopGround = SafePathFinder.hasSolidFloor(mc.level, dropHop);
                    sendInternalAwayPos(dropHop, liveTarget, debugLastHopGround);
                    lastSentServerPos = dropHop;
                    curOutPos = dropHop;
                    outSentThisTick++;
                }
            }
            // Multi-packet/tick outbound cruise burst (never consumes the isolated final strike hop)
            // Keep vertical-UP climbs (dy > 0.15) isolated on their own tick to prevent Paper moved-wrongly setbacks.
            boolean sentVerticalUp = (curOutPos.y > prevHopPos.y + 0.15);
            while (!sentVerticalUp && outSentThisTick < maxOutPkts && outboundHops.size() > 1
                    && PacketTpEngine.getRemainingTickMoveSlots() > 1) {
                Vec3 nextExtra = outboundHops.peekFirst();
                if (nextExtra == null
                        || nextExtra.y > curOutPos.y + 0.15
                        || !fitsTickBudget(tickStartPos, nextExtra, outSentThisTick + 1)
                        || !SafePathFinder.isPathCompletelyClear(mc, curOutPos, nextExtra)) break;
                if (debugLog.get()) {
                    Vec3 preD = curOutPos.subtract(debugLastHopFrom != null ? debugLastHopFrom : prevHopPos);
                    debugPairedPreHop = String.format("dx=%.1f dy=%.1f dz=%.1f", preD.x, preD.y, preD.z);
                }
                outboundHops.pollFirst();
                debugSeqSentHops++;
                debugLastHopPhase = "OUT";
                debugLastHopFrom = curOutPos;
                debugLastHopTo = nextExtra;
                debugLastHopGround = SafePathFinder.hasSolidFloor(mc.level, nextExtra);
                if (!pendingSnapToLocal && outboundHops.size() == 1 && preStrikePauseTicks <= 0 && isValidTarget(liveTarget) && outboundHops.peekFirst() != null) {
                    sendInternalPreAimPos(nextExtra, outboundHops.peekFirst(), liveTarget, debugLastHopGround);
                } else {
                    sendInternalAwayPos(nextExtra, liveTarget, debugLastHopGround);
                }
                lastSentServerPos = nextExtra;
                curOutPos = nextExtra;
                outSentThisTick++;
            }
        }
        if (isFinalStrike) {
            preStrikePauseTicks = 0;
            activeTargetId = -1;
            if (!returnToOrigin.get()) {
                mc.player.setPos(next.x, next.y, next.z);
                lastSentServerPos = null;
                restoreServerShiftIfNeeded();
            } else if (!pendingReturnToLive && holdBeforeReturnTicks == 0 && returnHops.isEmpty()) {
                lastSentServerPos = null;
                restoreServerShiftIfNeeded();
            }
        }
    }

    private void appendSubdividedReturnSegment(Vec3 from, Vec3 to, double maxStep) {
        if (from == null || to == null) return;
        double dist = from.distanceTo(to);
        if (dist < 0.05) return;
        double safeStep = Math.max(1.5, Math.min(maxStep, 8.5));
        int count = Math.max(1, (int) Math.ceil(dist / safeStep));
        if (isNoFallActive() && from.y - to.y > SafePathFinder.NO_FALL_MAX_DOWN_STEP) {
            int downCount = (int) Math.ceil((from.y - to.y) / SafePathFinder.NO_FALL_MAX_DOWN_STEP);
            count = Math.max(count, downCount);
        }
        for (int s = 1; s <= count; s++) {
            double t = (double) s / count;
            returnHops.addLast(new Vec3(
                    from.x + (to.x - from.x) * t,
                    from.y + (to.y - from.y) * t,
                    from.z + (to.z - from.z) * t
            ));
        }
    }

    private void planReturnToLivePosition() {
        pendingReturnToLive = false;
        Vec3 liveGoal = mc.player.position();
        if (lastSentServerPos != null && lastSentServerPos.distanceToSqr(liveGoal) > 0.04) {
            double retStep = getReturnStep();
            // Fast open-air 2-leg orthogonal return (avoids 3D A* node exhaustion when flying or at 50m+ range)
            List<Vec3> retPath = planHighToLowTopFirstApproach(lastSentServerPos, liveGoal, retStep);
            if (retPath.isEmpty()) {
                retPath = planLowToHighClimbFirstApproach(lastSentServerPos, liveGoal, retStep);
            }
            if (retPath.isEmpty()) {
                int retRad = Math.max(24, (int) Math.ceil(Math.max(maxRange.get(), lastSentServerPos.distanceTo(liveGoal))) + 8);
                int retNodes = Math.min(5000, Math.max(800, retRad * 55));
                retPath = SafePathFinder.findOrthogonalHops(mc, lastSentServerPos, liveGoal, retStep, retRad, retNodes, isNoFallActive());
            }
            if (!retPath.isEmpty()) {
                Vec3 prev = lastSentServerPos;
                for (Vec3 rp : retPath) {
                    appendSubdividedReturnSegment(prev, rp, retStep);
                    prev = rp;
                }
            } else if (!savedOutboundForFallback.isEmpty()) {
                // Subdivide every reversed outbound segment so a 10.5m-13.9m Rot-padded strike lunge
                // is never sent raw as a single unpadded return hop (fixes moved-too-quickly on RET hop 1).
                Vec3 prev = lastSentServerPos;
                for (int i = savedOutboundForFallback.size() - 2; i >= 0; i--) {
                    Vec3 wp = savedOutboundForFallback.get(i);
                    appendSubdividedReturnSegment(prev, wp, retStep);
                    prev = wp;
                }
                appendSubdividedReturnSegment(prev, liveGoal, retStep);
            } else {
                appendSubdividedReturnSegment(lastSentServerPos, liveGoal, retStep);
            }
        } else {
            lastSentServerPos = null;
            restoreServerShiftIfNeeded();
        }
        savedOutboundForFallback.clear();
    }

    private void tickActiveReturnHops() {
        Vec3 initLivePos = mc.player.position();
        Vec3 initPrevPos = lastSentServerPos != null ? lastSentServerPos : initLivePos;
        // Fast-path 0: Rot-padded return (up to ~19m/tick using <= 3 Rot + 1 PosRot = 4 move pkts/tick, safely below Paper's i > 5 cliff).
        // Case 0A: finish directly in 1 tick when livePos is within maxRotReach.
        // Case 0B: multi-tick ~19m/tick Rot-padded chase so 50m+ returns & Flight movement catch up in 2-3 ticks.
        int retSlotsAvail = PacketTpEngine.getRemainingTickMoveSlots();
        if (paperRotBoost.get() && maxRotPrePackets.get() > 0 && !mc.player.isPassenger()
                && retSlotsAvail >= 2
                && lastSentServerPos != null && initPrevPos.distanceToSqr(initLivePos) > 0.04) {
            int maxRetPads = Math.min(2, Math.min(maxRotPrePackets.get(), Math.max(0, retSlotsAvail - 2)));
            double maxRotReach = Math.sqrt((maxRetPads + 1) * (isElytraProfileActive() ? 275.0 : 92.0));
            double totalToLive = initPrevPos.distanceTo(initLivePos);
            boolean descendingTooFar = isNoFallActive() && (initPrevPos.y - initLivePos.y) > 2.9;

            // Case 0A: direct 1-tick finish to livePos
            if (totalToLive <= maxRotReach && !descendingTooFar
                    && PacketTpEngine.isPlayerBoxClear(mc, initLivePos.x, initLivePos.y, initLivePos.z)) {
                boolean landGround = !mc.player.isFallFlying() && (noFall.get() || SafePathFinder.hasSolidFloor(mc.level, initLivePos));
                sendingInternal = true;
                boolean rotReturned;
                try {
                    rotReturned = PacketTpEngine.sendPaddedSingleHop(
                            mc, initPrevPos, initLivePos, landGround, true, false, maxRetPads, -1L);
                } finally {
                    sendingInternal = false;
                }
                if (rotReturned) {
                    returnStallTicks = 0;
                    returnHops.clear();
                    debugLastHopPhase = "RET";
                    debugLastHopFrom = initPrevPos;
                    debugLastHopTo = initLivePos;
                    debugLastHopGround = landGround;
                    debugPairedPreHop = null;
                    lastSentServerPos = null;
                    restoreServerShiftIfNeeded();
                    return;
                }
            }

            // Case 0B: multi-tick ~19m/tick Rot-padded stride toward livePos (horizontal-first when descending with noFall)
            if (maxRetPads >= 1 && totalToLive > 8.5) {
                Vec3 strideTarget = null;
                double strideLen = Math.max(8.0, maxRotReach - 0.5);
                if (descendingTooFar) {
                    // Fly horizontally at current Y first so downward drop stays 0 (zero fall damage)
                    Vec3 horizGoal = new Vec3(initLivePos.x, initPrevPos.y, initLivePos.z);
                    double hDist = initPrevPos.distanceTo(horizGoal);
                    if (hDist > 4.0) {
                        double t = Math.min(1.0, strideLen / hDist);
                        strideTarget = new Vec3(
                                initPrevPos.x + (horizGoal.x - initPrevPos.x) * t,
                                initPrevPos.y,
                                initPrevPos.z + (horizGoal.z - initPrevPos.z) * t
                        );
                    }
                } else {
                    double t = Math.min(1.0, strideLen / totalToLive);
                    strideTarget = new Vec3(
                            initPrevPos.x + (initLivePos.x - initPrevPos.x) * t,
                            initPrevPos.y + (initLivePos.y - initPrevPos.y) * t,
                            initPrevPos.z + (initLivePos.z - initPrevPos.z) * t
                    );
                }
                if (strideTarget != null
                        && PacketTpEngine.isPlayerBoxClear(mc, strideTarget.x, strideTarget.y, strideTarget.z)) {
                    boolean stepGround = !mc.player.isFallFlying() && (noFall.get() || SafePathFinder.hasSolidFloor(mc.level, strideTarget));
                    sendingInternal = true;
                    boolean rotStepped;
                    try {
                        rotStepped = PacketTpEngine.sendPaddedSingleHop(
                                mc, initPrevPos, strideTarget, stepGround, true, false, maxRetPads, -1L);
                    } finally {
                        sendingInternal = false;
                    }
                    if (rotStepped) {
                        returnStallTicks = 0;
                        lastSentServerPos = strideTarget;
                        debugLastHopPhase = "RET";
                        debugLastHopFrom = initPrevPos;
                        debugLastHopTo = strideTarget;
                        debugLastHopGround = stepGround;
                        debugPairedPreHop = null;
                        // Keep return queue active toward livePos for next tick
                        returnHops.clear();
                        appendSubdividedReturnSegment(strideTarget, initLivePos, getReturnStep());
                        return;
                    }
                }
            }
        }

        // Cap return burst to <= 3 move packets/tick and keep 1 slot spare so multi-tick 50m returns
        // never coalesce past Paper's 5-packet/tick cutoff (if (i > 5) i = 1) on minor network jitter.
        int maxRetPkts = Math.max(1, Math.min(packetsPerTick.get(), 2));
        int retSentThisTick = 0;
        boolean retSentVerticalUp = false;
        boolean retLastWasVertical = false;
        Vec3 retTickStartPos = initPrevPos;
        while (retSentThisTick < maxRetPkts && !retSentVerticalUp && !returnHops.isEmpty()) {
            if (retSentThisTick > 0 && PacketTpEngine.getRemainingTickMoveSlots() <= 1) break;
            Vec3 livePos = mc.player.position();
            Vec3 prevRetPos = lastSentServerPos != null ? lastSentServerPos : livePos;
            double retStep = getReturnStep();

            // Fast-path A: if we can snap straight to the player's current livePos in 1 safe hop, finish immediately
            boolean directOrthoOk = !orthogonal3DPath.get()
                    || Math.abs(livePos.y - prevRetPos.y) < 0.12
                    || Math.hypot(livePos.x - prevRetPos.x, livePos.z - prevRetPos.z) < 0.12;
            if (directOrthoOk
                    && (!isNoFallActive() || (prevRetPos.y - livePos.y) <= 2.9)
                    && prevRetPos.distanceTo(livePos) <= retStep + 0.15
                    && fitsTickBudget(retTickStartPos, livePos, retSentThisTick + 1)
                    && PacketTpEngine.isPlayerBoxClear(mc, livePos.x, livePos.y, livePos.z)
                    && SafePathFinder.isPathCompletelyClear(mc, prevRetPos, livePos)) {
                // Keep final return landing on its own clean tick to avoid Paper multi-packet landing setbacks
                if (retSentThisTick > 0) {
                    returnHops.clear();
                    returnHops.addLast(livePos);
                    break;
                }
                returnHops.clear();
                debugLastHopPhase = "RET";
                debugLastHopFrom = prevRetPos;
                debugLastHopTo = livePos;
                debugLastHopGround = SafePathFinder.hasSolidFloor(mc.level, livePos);
                debugPairedPreHop = null;
                sendInternalReturnLandingPosRot(livePos, debugLastHopGround);
                lastSentServerPos = null;
                restoreServerShiftIfNeeded();
                return;
            }

            // Fast-path B: if player ran > 2.0m away from the planned return destination, dynamically re-plan toward livePos
            if (retSentThisTick == 0) {
                Vec3 plannedGoal = returnHops.peekLast();
                if (plannedGoal != null && plannedGoal.distanceToSqr(livePos) > 4.0) {
                    int retRad = Math.max(24, (int) Math.ceil(prevRetPos.distanceTo(livePos)) + 8);
                    int retNodes = Math.min(3000, Math.max(600, retRad * 45));
                    List<Vec3> replanned = SafePathFinder.findOrthogonalHops(mc, prevRetPos, livePos, retStep, retRad, retNodes, isNoFallActive());
                    if (!replanned.isEmpty()) {
                        returnHops.clear();
                        for (Vec3 rp : replanned) returnHops.addLast(rp);
                    }
                }
            }

            Vec3 peekNextRet = returnHops.peekFirst();
            if (retSentThisTick > 0 && peekNextRet != null) {
                boolean nextIsVert = Math.abs(peekNextRet.y - prevRetPos.y) >= 0.15;
                if (peekNextRet.y > prevRetPos.y + 0.15
                        || nextIsVert != retLastWasVertical
                        || !fitsTickBudget(retTickStartPos, peekNextRet, retSentThisTick + 1)) {
                    break;
                }
            }
            Vec3 next = returnHops.pollFirst();
            // Hard single-hop clamp: never send an unpadded return hop longer than retStep (or >2.9m down with noFall)
            if (next != null) {
                double hopDist = prevRetPos.distanceTo(next);
                double downDrop = prevRetPos.y - next.y;
                double safeMax = Math.max(1.5, Math.min(retStep, 8.5));
                boolean tooLong = hopDist > safeMax + 0.15;
                boolean tooFarDown = isNoFallActive() && downDrop > SafePathFinder.NO_FALL_MAX_DOWN_STEP + 0.05;
                if (tooLong || tooFarDown) {
                    int pieces = Math.max(2, (int) Math.ceil(hopDist / safeMax));
                    if (tooFarDown) {
                        pieces = Math.max(pieces, (int) Math.ceil(downDrop / SafePathFinder.NO_FALL_MAX_DOWN_STEP));
                    }
                    Vec3 dest = next;
                    for (int s = pieces; s >= 2; s--) {
                        double t = (double) s / pieces;
                        returnHops.addFirst(new Vec3(
                                prevRetPos.x + (dest.x - prevRetPos.x) * t,
                                prevRetPos.y + (dest.y - prevRetPos.y) * t,
                                prevRetPos.z + (dest.z - prevRetPos.z) * t
                        ));
                    }
                    double t1 = 1.0 / pieces;
                    next = new Vec3(
                            prevRetPos.x + (dest.x - prevRetPos.x) * t1,
                            prevRetPos.y + (dest.y - prevRetPos.y) * t1,
                            prevRetPos.z + (dest.z - prevRetPos.z) * t1
                    );
                }
            }
            // Pre-send collision check: terrain may have changed mid-fight (e.g. Wither explosions)
            if (next != null && (!PacketTpEngine.isPlayerBoxClear(mc, next.x, next.y, next.z)
                    || !SafePathFinder.isPathCompletelyClear(mc, prevRetPos, next))) {
                int retRad = Math.max(24, (int) Math.ceil(prevRetPos.distanceTo(livePos)) + 8);
                int retNodes = Math.min(3000, Math.max(600, retRad * 45));
                List<Vec3> replanned = SafePathFinder.findOrthogonalHops(mc, prevRetPos, livePos, retStep, retRad, retNodes, isNoFallActive());
                returnHops.clear();
                if (!replanned.isEmpty()) {
                    for (Vec3 rp : replanned) returnHops.addLast(rp);
                    next = returnHops.pollFirst();
                    if (retSentThisTick > 0 && next != null) {
                        boolean replanIsVert = Math.abs(next.y - prevRetPos.y) >= 0.15;
                        if (next.y > prevRetPos.y + 0.15
                                || replanIsVert != retLastWasVertical
                                || !fitsTickBudget(retTickStartPos, next, retSentThisTick + 1)) {
                            returnHops.addFirst(next);
                            break;
                        }
                    }
                } else {
                    if (prevRetPos.distanceTo(livePos) > 1.5
                            && SafePathFinder.isPathCompletelyClear(mc, prevRetPos, livePos)
                            && returnStallTicks < 2) {
                        returnStallTicks++;
                        appendSubdividedReturnSegment(prevRetPos, livePos, retStep);
                        return;
                    }
                    logDebugCritical("Aborted blocked return (dist=%.1fm, stall=%dt); resuming normal movement.",
                            prevRetPos.distanceTo(livePos), returnStallTicks);
                    clearActiveSequence();
                    return;
                }
            }
            boolean isFinalReturn = returnHops.isEmpty();

            if (isFinalReturn) {
                if (retSentThisTick > 0) {
                    returnHops.addFirst(next);
                    break;
                }
                debugLastHopPhase = "RET";
                debugLastHopFrom = prevRetPos;
                debugLastHopTo = next;
                debugLastHopGround = SafePathFinder.hasSolidFloor(mc.level, next);
                debugPairedPreHop = null;
                sendInternalReturnLandingPosRot(next, debugLastHopGround);
                retSentThisTick++;
                if (livePos.distanceTo(next) > 0.6) {
                    int tailRad = Math.max(24, (int) Math.ceil(next.distanceTo(livePos)) + 8);
                    int tailNodes = Math.min(3000, Math.max(600, tailRad * 45));
                    List<Vec3> tail = planHighToLowTopFirstApproach(next, livePos, retStep);
                    if (tail.isEmpty()) {
                        tail = planLowToHighClimbFirstApproach(next, livePos, retStep);
                    }
                    if (tail.isEmpty()) {
                        tail = SafePathFinder.findOrthogonalHops(mc, next, livePos, retStep, tailRad, tailNodes, isNoFallActive());
                    }
                    if (!tail.isEmpty()) {
                        Vec3 prevT = next;
                        for (Vec3 tp : tail) {
                            appendSubdividedReturnSegment(prevT, tp, retStep);
                            prevT = tp;
                        }
                    } else {
                        appendSubdividedReturnSegment(next, livePos, retStep);
                    }
                    lastSentServerPos = next;
                } else {
                    lastSentServerPos = null;
                    restoreServerShiftIfNeeded();
                    return;
                }
            } else {
                // Coalesce consecutive same-Y horizontal return hops up to retStep (8.5m) when clear
                if (Math.abs(next.y - prevRetPos.y) < 0.15) {
                    while (returnHops.size() > 1) {
                        Vec3 peekNextHoriz = returnHops.peekFirst();
                        if (peekNextHoriz == null
                                || Math.abs(peekNextHoriz.y - next.y) >= 0.15
                                || prevRetPos.distanceTo(peekNextHoriz) > retStep
                                || !fitsTickBudget(retTickStartPos, peekNextHoriz, retSentThisTick + 1)
                                || !SafePathFinder.isPathCompletelyClear(mc, prevRetPos, peekNextHoriz)) {
                            break;
                        }
                        next = returnHops.pollFirst();
                    }
                }
                if (retSentThisTick > 0 && debugLog.get() && debugLastHopFrom != null && debugLastHopTo != null) {
                    Vec3 preD = debugLastHopTo.subtract(debugLastHopFrom);
                    debugPairedPreHop = String.format("dx=%.1f dy=%.1f dz=%.1f", preD.x, preD.y, preD.z);
                } else {
                    debugPairedPreHop = null;
                }
                debugLastHopPhase = "RET";
                debugLastHopFrom = prevRetPos;
                debugLastHopTo = next;
                debugLastHopGround = SafePathFinder.hasSolidFloor(mc.level, next);
                sendInternalAwayPos(next, findNearestLivingWithin(earlyPokeRange.get()), debugLastHopGround);
                lastSentServerPos = next;
                retLastWasVertical = Math.abs(next.y - prevRetPos.y) >= 0.15;
                retSentThisTick++;
                if (next.y > prevRetPos.y + 0.15) {
                    retSentVerticalUp = true;
                    break;
                }
                // Same ledge-drop pairing on return (mid-air horizontal + immediate vertical drop)
                if (retSentThisTick < maxRetPkts
                        && !debugLastHopGround
                        && Math.abs(next.y - prevRetPos.y) < 0.15
                        && returnHops.size() > 1) {
                    Vec3 dropHop = returnHops.peekFirst();
                    if (dropHop != null
                            && dropHop.y < next.y - 0.25
                            && Math.hypot(dropHop.x - next.x, dropHop.z - next.z) < 0.25
                            && fitsTickBudget(retTickStartPos, dropHop, retSentThisTick + 1)
                            && SafePathFinder.isPathCompletelyClear(mc, next, dropHop)) {
                        returnHops.pollFirst();
                        debugLastHopPhase = "RET";
                        debugLastHopFrom = next;
                        debugLastHopTo = dropHop;
                        debugLastHopGround = SafePathFinder.hasSolidFloor(mc.level, dropHop);
                        sendInternalAwayPos(dropHop, findNearestLivingWithin(earlyPokeRange.get()), debugLastHopGround);
                        lastSentServerPos = dropHop;
                        retSentThisTick++;
                    }
                }
            }
        }
        if (retSentThisTick > 0) {
            returnStallTicks = 0;
        } else if (!returnHops.isEmpty()) {
            returnStallTicks++;
            if (returnStallTicks >= MAX_RETURN_STALL_TICKS) {
                logDebugCritical("Aborted stalled return after %dt (rem=%d); resuming normal movement.",
                        returnStallTicks, returnHops.size());
                clearActiveSequence();
            }
        }
    }

    private void tickPendingBackstepSnap(double maxAllowedStep) {
        if (preStrikePauseTicks > 0) {
            Entity pauseSnapTarget = snapTargetId != -1 ? mc.level.getEntity(snapTargetId) : null;
            if (isValidTarget(pauseSnapTarget)) {
                Vec3 pausePos = lastSentServerPos != null ? lastSentServerPos : mc.player.position();
                boolean effGround = !mc.player.isFallFlying() && (noFall.get() || (lastSentServerPos != null && SafePathFinder.hasSolidFloor(mc.level, lastSentServerPos)));
                sendInternalPreAimLookOnly(pausePos, mc.player.position(), pauseSnapTarget, effGround);
            }
            preStrikePauseTicks--;
            return;
        }
        pendingSnapToLocal = false;
        Vec3 livePos = mc.player.position();
        Vec3 snapPos = livePos;

        Vec3 serverPos = lastSentServerPos;
        Vec3 backOrigin = savedBackstepOrigin;
        if (serverPos != null && backOrigin != null) {
            boolean liveSafe = livePos.distanceTo(serverPos) <= maxAllowedStep + 0.2
                    && PacketTpEngine.isPlayerBoxClear(mc, livePos.x, livePos.y, livePos.z)
                    && SafePathFinder.isPathCompletelyClear(mc, serverPos, livePos);
            if (!liveSafe) {
                snapPos = backOrigin;
                if (livePos.distanceTo(backOrigin) > 0.5
                        && livePos.distanceTo(backOrigin) <= maxAllowedStep + 0.2
                        && SafePathFinder.isPathCompletelyClear(mc, backOrigin, livePos)) {
                    returnHops.addLast(livePos);
                }
            }
        }
        savedBackstepOrigin = null;

        Entity snapTarget = snapTargetId != -1 ? mc.level.getEntity(snapTargetId) : null;
        snapTargetId = -1;
        if (serverPos != null) {
            debugLastHopPhase = "BACKSTEP-SNAP";
            debugLastHopFrom = serverPos;
            debugLastHopTo = snapPos;
            debugLastHopGround = SafePathFinder.hasSolidFloor(mc.level, snapPos);
            debugPairedPreHop = null;

            double snapDistSq = snapPos.distanceToSqr(serverPos);
            double snapMult = mc.player.isFallFlying() ? 285.0 : 94.0;
            if (paperRotBoost.get() && maxRotPrePackets.get() > 0 && snapDistSq > snapMult
                    && SafePathFinder.isPathCompletelyClear(mc, serverPos, snapPos)) {
                int neededRot = Math.min(2, Math.min(maxRotPrePackets.get(), Math.max(1, (int) Math.ceil(snapDistSq / snapMult) - 1)));
                float yaw = mc.player.getYRot();
                float pitch = Math.max(-90.0f, Math.min(90.0f, mc.player.getXRot()));
                if (isValidTarget(snapTarget)) {
                    float[] sRot = computeStrikeRot(snapPos, snapTarget);
                    yaw = sRot[0];
                    pitch = Math.max(-90.0f, Math.min(90.0f, sRot[1]));
                }
                sendingInternal = true;
                try {
                    for (int r = 0; r < neededRot; r++) {
                        PacketTpEngine.sendLookOnly(mc, yaw, pitch, false);
                    }
                } finally {
                    sendingInternal = false;
                }
            }
        }
        if (isValidTarget(snapTarget)) {
            sendInternalStrikePosRot(snapPos, snapTarget);
        } else {
            sendInternalPosRot(snapPos, mc.player.getYRot(), mc.player.getXRot(),
                    SafePathFinder.hasSolidFloor(mc.level, snapPos));
        }
        lastSentServerPos = returnHops.isEmpty() ? null : snapPos;
        if (returnHops.isEmpty()) {
            restoreServerShiftIfNeeded();
            cleanStrikeStreak++;
            if (cleanStrikeStreak >= 3 && dynamicStepPenalty > 0.0) {
                dynamicStepPenalty = Math.max(0.0, dynamicStepPenalty - 0.2);
                cleanStrikeStreak = 0;
            }
        }
    }

    private void tryAcquireAndExecuteStrike(double maxAllowedStep) {
        if (mc.player.isPassenger()) return;
        boolean elytraGliding = mc.player.isFallFlying();
        if (elytraGliding && !allowElytra.get()) return;
        if (!elytraGliding && mc.player.getDeltaMovement().y < -0.65) return;

        if (!mc.player.isUsingItem()) return;
        ItemStack useStack = mc.player.getUseItem();
        if (useStack.isEmpty()) return;

        KineticWeapon kinetic = useStack.get(DataComponents.KINETIC_WEAPON);
        if (kinetic == null) return;

        int usedTicks = mc.player.getTicksUsingItem();
        int maxWindow = kinetic.computeDamageUseDuration();

        if (usedTicks < kinetic.delayTicks()) return;
        if (maxWindow > kinetic.delayTicks() && usedTicks > maxWindow) return;

        Entity target = findForwardTarget(maxRange.get());
        if (target == null) return;

        if (target.getId() == lastFailedPathTargetId
                && mc.level.getGameTime() < pathFailCooldownUntilTick
                && lastFailedOrigin != null
                && lastFailedTargetPos != null
                && mc.player.position().distanceToSqr(lastFailedOrigin) < 1.0
                && target.position().distanceToSqr(lastFailedTargetPos) < 1.0) {
            return;
        }

        AttackRange atkRange = mc.player.getAttackRangeWith(useStack);
        double minReach = Math.max(1.8, atkRange.effectiveMinRange(mc.player));
        double maxReach = Math.max(minReach + 1.5, atkRange.effectiveMaxRange(mc.player));
        double targetHalfSpan = Math.min(2.0, Math.max(target.getBbWidth(), target.getBbHeight()) * 0.35);
        double idealDist = minReach + (maxReach - minReach) * 0.48 + Math.max(0.0, targetHalfSpan - 0.45);
        if (!target.onGround()) {
            // Keep airborne targets (Wither/Bat) dead-center in [minReach(2.0), maxReach(4.5)] so +/-1m drift stays hittable
            double sweetMin = minReach + targetHalfSpan + 0.75;
            double sweetMax = Math.max(sweetMin, maxReach - 0.85);
            idealDist = Math.max(sweetMin, Math.min(sweetMax, idealDist));
        }

        Vec3 origin = mc.player.position();
        double eyeHeight = mc.player.getEyeHeight();
        Vec3 eyePos = origin.add(0.0, eyeHeight, 0.0);

        Vec3 aimPoint = findClearAimPoint(eyePos, target);
        Vec3 toTarget = aimPoint.subtract(eyePos);
        double eyeDist = toTarget.length();
        if (eyeDist < 1e-4) return;
        Vec3 aimDir = toTarget.scale(1.0 / eyeDist);
        boolean originRayClear = isColliderRayClear(eyePos, aimPoint);

        // Adaptive lunge-step: user setting is the ceiling; computes minimum step to one-shot target (HP + armor + toughness + Protection)
        double step = computeAdaptiveLungeStep(target, useStack, kinetic, maxAllowedStep);

        double elevDiff = Math.abs(target.getY() - origin.y);
        boolean isFlat = elevDiff < FLAT_ELEVATION_TOLERANCE;


        // Case A: Ground-Safe 2-Tick Backstep
        if (tryInRangeBackstepStrike(origin, target, aimPoint, aimDir, eyeDist, minReach, maxReach, idealDist, step, maxAllowedStep, originRayClear, isFlat)) {
            return;
        }

        // Case B: Point-blank (< minReach + 0.35, inside spear's ~2.0m blind spot)
        if (tryPointBlankBackstepStrike(origin, target, aimPoint, aimDir, eyeDist, minReach, maxReach, idealDist, step, isFlat)) {
            return;
        }

        // Case C: Distant target, blocked ledge ray, or elevated target
        planAndStartDistantStrike(origin, eyePos, eyeHeight, target, aimPoint, aimDir, eyeDist, minReach, maxReach, idealDist, step, maxAllowedStep, originRayClear, isFlat, elytraGliding);
    }

    private boolean tryInRangeBackstepStrike(
            Vec3 origin, Entity target, Vec3 aimPoint, Vec3 aimDir,
            double eyeDist, double minReach, double maxReach, double idealDist,
            double step, double maxAllowedStep, boolean originRayClear, boolean isFlat
    ) {
        boolean canInRangeBackstep = originRayClear || (eyeDist <= (maxReach - 0.15) && Math.abs(target.getY() - origin.y) < 0.8);
        if (canInRangeBackstep && eyeDist >= (minReach + 0.35) && eyeDist <= (maxReach - 0.15)) {
            Vec3 backPos = findFloorSafeHorizontalBackstep(origin, aimDir, step);
            if (backPos == null && step < maxAllowedStep - 0.2) {
                backPos = findFloorSafeHorizontalBackstep(origin, aimDir, maxAllowedStep);
            }
            if (backPos == null && eyeDist <= maxReach) {
                List<Vec3> cornerPlan = findCornerEscapeBackstep(origin, aimDir, Math.min(maxAllowedStep, Math.max(step, 3.5)));
                if (cornerPlan != null) {
                    // Queue: cornerPlan.get(0) (side) -> cornerPlan.get(1) (windup) -> origin (strike!)
                    Vec3 sidePos = cornerPlan.get(0);
                    Vec3 windupPos = cornerPlan.get(1);
                    outboundHops.addLast(windupPos);
                    outboundHops.addLast(origin);
                    activeTargetId = target.getId();
                    activeIdealDist = idealDist;
                    active3DMode = false;
                    sendInternalAwayPos(sidePos, target, SafePathFinder.hasSolidFloor(mc.level, sidePos));
                    lastSentServerPos = sidePos;
                    recordVisualTrail(List.of(origin, sidePos, windupPos, origin), 3);
                    lastBoostDist = origin.distanceTo(windupPos);
                    lastBoostAtMs = System.currentTimeMillis();
                    cooldownRemaining = cooldownTicks.get() + 2;
                    logDebug("Triggered [Corner Backstep] %.1fm -> %s (eyeDist %.1fm)",
                            lastBoostDist, target.getName().getString(), eyeDist);
                    return true;
                }
            }
            if (backPos != null) {
                double forwardMotion = origin.subtract(backPos).dot(aimDir);
                double minFwd = MIN_IN_RANGE_FWD;
                if (forwardMotion >= minFwd && eyeDist <= (maxReach - 0.15)) {
                    double backDist = origin.distanceTo(backPos);
                    double cStep = getAdaptiveCruiseStep(backDist);
                    savedBackstepOrigin = origin;
                    pendingSnapToLocal = true;
                    snapTargetId = target.getId();
                    preStrikePauseTicks = settlePauseTicks.get();
                    holdBeforeReturnTicks = 0;
                    lastBoostDist = backDist;
                    lastBoostAtMs = System.currentTimeMillis();
                    cooldownRemaining = cooldownTicks.get();
                    List<Vec3> visPts = new ArrayList<>();
                    visPts.add(origin);
                    if (backDist > cStep + 0.1) {
                        List<Vec3> windupHops = planHorizontalHops(origin, backPos, cStep);
                        if (windupHops.isEmpty()) windupHops = List.of(backPos);
                        visPts.addAll(windupHops);
                        Vec3 firstWindup = windupHops.get(0);
                        for (int i = 1; i < windupHops.size(); i++) {
                            outboundHops.addLast(windupHops.get(i));
                        }
                        sendInternalAwayPos(firstWindup, target, SafePathFinder.hasSolidFloor(mc.level, firstWindup));
                        lastSentServerPos = firstWindup;
                    } else {
                        visPts.add(backPos);
                        if (preStrikePauseTicks <= 0) {
                            sendInternalPreAimPos(backPos, origin, target, SafePathFinder.hasSolidFloor(mc.level, backPos));
                        } else {
                            sendInternalAwayPos(backPos, target, SafePathFinder.hasSolidFloor(mc.level, backPos));
                        }
                        lastSentServerPos = backPos;
                    }
                    visPts.add(origin);
                    recordVisualTrail(visPts, visPts.size() - 1);
                    logDebug("Triggered [Backstep] %.1fm (cruise %.1fm, pause %dt) -> %s (eyeDist %.1fm)",
                            backDist, cStep, preStrikePauseTicks, target.getName().getString(), eyeDist);
                    return true;
                }
            } else if (eyeDist <= maxReach && !allowMidair3D.get()) {
                logDebug("Backstep blocked behind player (eyeDist %.1fm, step %.1f/%.1f, ray %s).",
                        eyeDist, step, maxAllowedStep, originRayClear);
                return true;
            }
        }
        return false;
    }

    private boolean tryPointBlankBackstepStrike(
            Vec3 origin, Entity target, Vec3 aimPoint, Vec3 aimDir,
            double eyeDist, double minReach, double maxReach,
            double idealDist, double step, boolean isFlat
    ) {
        if (eyeDist < (minReach + 0.35)) {
            double cStep = getAdaptiveCruiseStep(Math.max(idealDist, eyeDist));
            List<Vec3> pbPlan = findUniversalPointBlankPlan(
                    origin, target, aimPoint, aimDir, minReach, maxReach, idealDist, cStep, step);
            if (!pbPlan.isEmpty()) {
                boolean pb3D = !isFlat;
                for (Vec3 pt : pbPlan) {
                    if (Math.abs(pt.y - origin.y) > 0.15) {
                        pb3D = true;
                        break;
                    }
                }
                dispatchSequence(pbPlan, origin, target, idealDist, pb3D, "PointBlankBackstep");
                return true;
            }
        }
        return false;
    }

    private void planAndStartDistantStrike(
            Vec3 origin, Vec3 eyePos, double eyeHeight, Entity target, Vec3 aimPoint, Vec3 aimDir,
            double eyeDist, double minReach, double maxReach, double idealDist,
            double step, double maxAllowedStep, boolean originRayClear, boolean isFlat, boolean elytraGliding
    ) {
        if (!isFlat && !allowMidair3D.get() && !elytraGliding) {
            logDebug("Skipped 3D mid-air lunge (dy %.1f, enable allow-midair-3d to force).",
                    target.getY() - origin.y);
            return;
        }
        double cStep = getAdaptiveCruiseStep(eyeDist);
        double hopStep = (isFlat || !orthogonal3DPath.get())
                ? maxAllowedStep
                : Math.min(maxAllowedStep, Math.max(cStep, MAX_3D_HOP_STEP));
        double approachStep = cStep;
        double estPlanFlightTicks = Math.max(0.5, Math.min(3.5, (eyeDist / Math.max(2.0, approachStep * Math.max(1, packetsPerTick.get()))) * 0.65));
        Vec3 planLeadOffset = predictTargetOffset(target, estPlanFlightTicks);
        Vec3 idealAnchor = ((target.getY() + planLeadOffset.y) - origin.y > 0.6)
                ? target.getPosition(1.0F).add(0.0, target.getBbHeight() * 0.78, 0.0).add(planLeadOffset)
                : target.getBoundingBox().getCenter().add(planLeadOffset);
        Vec3 strikeDir = idealAnchor.subtract(eyePos).normalize();
        Vec3 strikePos;
        if (!isFlat && orthogonal3DPath.get()) {
            // Place strikePos on target's horizontal plane so vertical travel and horizontal strike are strictly separated
            Vec3 horizToTarget = horizUnit(new Vec3(idealAnchor.x - origin.x, 0.0, idealAnchor.z - origin.z));
            double targetStrikeY = target.getY() + planLeadOffset.y;
            if (horizToTarget != null) {
                strikePos = new Vec3(
                        idealAnchor.x - horizToTarget.x * idealDist,
                        targetStrikeY,
                        idealAnchor.z - horizToTarget.z * idealDist
                );
            } else {
                strikePos = new Vec3(origin.x, targetStrikeY, origin.z);
            }
            if (!PacketTpEngine.isPlayerBoxClear(mc, strikePos.x, strikePos.y, strikePos.z)) {
                Vec3 nudged = findClearNearStrikePos(strikePos, horizToTarget != null ? horizToTarget : strikeDir);
                if (nudged != null) strikePos = nudged;
            }
        } else {
            Vec3 strikeEye = idealAnchor.subtract(strikeDir.scale(idealDist));
            strikePos = new Vec3(strikeEye.x, strikeEye.y - eyeHeight, strikeEye.z);
            if (isFlat) {
                strikePos = new Vec3(strikePos.x, origin.y, strikePos.z);
            } else if (!PacketTpEngine.isPlayerBoxClear(mc, strikePos.x, strikePos.y, strikePos.z)) {
                Vec3 nudged = findClearNearStrikePos(strikePos, strikeDir);
                if (nudged != null) strikePos = nudged;
            }
        }

        boolean use3DPath = !isFlat;
        List<Vec3> planned = List.of();
        // Hybrid TpPickup-approach + straight-line final strike:
        // 1) Always route approach via 6-neighbor orthogonal 3D A* (never Y-diagonal -> zero height-diff setbacks),
        //    then execute ONLY the final strike segment as a direct straight-line lunge into the target.
        double strikeStepReq = Math.min(maxAllowedStep, Math.max(step, isFlat ? 3.2 : 4.8));
        planned = findOrthogonalHorizontalStrikePlan(origin, target, idealDist, minReach, maxReach, approachStep, strikeStepReq);
        if (planned.isEmpty() && !isFlat && origin.y > target.getY() + 1.5) {
            planned = findOrthogonalVerticalDivePlan(origin, target, minReach, maxReach, approachStep, strikeStepReq);
        }
        if (planned.isEmpty()) {
            // Fallback: orthogonal A* to strikePos (never 3D diagonal approach)
            int rad = Math.max(24, (int) Math.ceil(maxRange.get()) + 8);
            int nodes = Math.min(5000, Math.max(800, rad * 55));
            if (!isFlat) {
                planned = SafePathFinder.findOrthogonalHops(mc, origin, strikePos, approachStep, rad, nodes, isNoFallActive());
            } else {
                double totalDist = origin.distanceTo(strikePos);
                if (!extendedReach.get() && totalDist > hopStep) {
                    Vec3 dir = strikePos.subtract(origin).normalize();
                    strikePos = origin.add(dir.scale(hopStep));
                }
                planned = planHorizontalHops(origin, strikePos, approachStep);
                if (planned.isEmpty()) {
                    planned = SafePathFinder.findOrthogonalHops(mc, origin, strikePos, approachStep, rad, nodes, isNoFallActive());
                }
            }
        }
        if (!planned.isEmpty()) {
            for (Vec3 pt : planned) {
                if (Math.abs(pt.y - origin.y) > 0.15) {
                    use3DPath = true;
                    break;
                }
            }
        }

        // If already near idealDist and pathing back to strikePos failed, allow striking directly at origin
        if (planned.isEmpty() && eyeDist >= (minReach + 0.1) && eyeDist <= (maxReach - 0.15) && originRayClear) {
            planned = List.of(origin);
        }

        if (planned.isEmpty()) {
            markPathFailed(target, origin);
            logDebug("Skipped: %s path blocked (eyeDist %.1fm, dy %.1f).",
                    use3DPath ? "3D" : "horizontal", eyeDist, target.getY() - origin.y);
            return;
        }
        clearPathFailThrottle();

        double maxVerifiedStep = Math.max(2.6, Math.max(cStep, Math.max(hopStep, maxAllowedStep)));
        if (!verifyAllSegmentsSafe(origin, planned, maxVerifiedStep)) {
            logDebug("Skipped: segment exceeded safe step %.1fm.", maxVerifiedStep);
            return;
        }

        // Compress final approach tail into one full-power isolated strike hop up to maxAllowedStep (Lunge Step)
        Vec3 finalPos = planned.get(planned.size() - 1);
        Vec3 finalEye = finalPos.add(0.0, eyeHeight, 0.0);
        Vec3 finalAimPoint = findClearAimPoint(finalEye, target);
        Vec3 strikeToTarget = finalAimPoint.subtract(finalEye);
        Vec3 strikeAimDir = strikeToTarget.lengthSqr() > 1e-4 ? strikeToTarget.normalize() : strikeDir;

        if (planned.size() >= 2) {
            int bestAnchorIdx = planned.size() - 2;
            for (int idx = -1; idx < planned.size() - 2; idx++) {
                Vec3 anchor = (idx == -1) ? origin : planned.get(idx);
                if (orthogonal3DPath.get() && Math.abs(anchor.y - finalPos.y) > 0.15) continue;
                double d = anchor.distanceTo(finalPos);
                double compressCap = Math.min(maxAllowedStep, Math.max(step, 3.2));
                if (d <= compressCap + 0.05
                        && finalPos.subtract(anchor).dot(strikeAimDir) >= MIN_STRIKE_VELOCITY
                        && SafePathFinder.isPathCompletelyClear(mc, anchor, finalPos)) {
                    bestAnchorIdx = idx;
                    break;
                }
            }
            if (bestAnchorIdx < planned.size() - 2) {
                List<Vec3> compressed = new ArrayList<>();
                for (int i = 0; i <= bestAnchorIdx; i++) compressed.add(planned.get(i));
                compressed.add(finalPos);
                planned = compressed;
            }
        }

        Vec3 prevBeforeFinal = planned.size() >= 2 ? planned.get(planned.size() - 2) : origin;
        double finalForwardVel = finalPos.subtract(prevBeforeFinal).dot(strikeAimDir);

        if (finalForwardVel < MIN_STRIKE_VELOCITY) {
            // If a single backward hop from origin caused negative velocity, windup from origin -> windup -> finalPos directly
            boolean replaceSingle = (planned.size() == 1);
            Vec3 windupAnchor = replaceSingle ? origin : prevBeforeFinal;
            double approachLimit = Math.max(cStep, hopStep);
            double effectiveStrike = Math.min(maxAllowedStep, Math.max(step, 2.8));
            double strikeLimit = (isFlat || !orthogonal3DPath.get())
                    ? effectiveStrike
                    : Math.max(Math.min(hopStep, effectiveStrike), Math.min(effectiveStrike, 5.5));
            Vec3 windup = findAngledOr3DWindupPos(windupAnchor, finalPos, strikeAimDir, approachLimit, strikeLimit, allowMidair3D.get());
            if (windup == null && replaceSingle && !finalPos.equals(origin)
                    && eyeDist >= (minReach + 0.1) && eyeDist <= (maxReach - 0.15) && originRayClear) {
                finalPos = origin;
                windup = findAngledOr3DWindupPos(origin, origin, aimDir, approachLimit, strikeLimit, allowMidair3D.get());
                if (windup != null) use3DPath = use3DPath || Math.abs(windup.y - origin.y) > 0.2;
            }
            if (windup != null) {
                if (replaceSingle) {
                    planned = List.of(windup, finalPos);
                } else {
                    List<Vec3> boosted = new ArrayList<>(planned);
                    boosted.add(boosted.size() - 1, windup);
                    planned = boosted;
                }
                if (Math.abs(windup.y - finalPos.y) > 0.2) use3DPath = true;
            } else {
                logDebug("Skipped: final strike speed %.1fm too low (no windup).", finalForwardVel);
                return;
            }
        }

        dispatchSequence(planned, origin, target, idealDist, use3DPath, use3DPath ? "3D" : "Extended");
    }

    private Vec3 findClearAimPoint(Vec3 eyePos, Entity target) {
        AABB box = target.getBoundingBox();
        Vec3 center = box.getCenter();
        double minY = box.minY;
        double h = target.getBbHeight();
        double rx = Math.min(0.30, (box.maxX - box.minX) * 0.25);
        double rz = Math.min(0.30, (box.maxZ - box.minZ) * 0.25);

        Vec3[] candidates = {
                center,
                new Vec3(center.x, minY + h * 0.78, center.z),
                new Vec3(center.x, minY + h * 0.92, center.z),
                new Vec3(center.x, minY + h * 0.28, center.z),
                // Side hitbox offsets for wide mobs (e.g. Iron Golems) peeking through 1-block farm windows
                new Vec3(center.x + rx, center.y, center.z),
                new Vec3(center.x - rx, center.y, center.z),
                new Vec3(center.x, center.y, center.z + rz),
                new Vec3(center.x, center.y, center.z - rz),
                new Vec3(center.x + rx, minY + h * 0.75, center.z + rz),
                new Vec3(center.x - rx, minY + h * 0.75, center.z - rz)
        };
        for (Vec3 pt : candidates) {
            if (isColliderRayClear(eyePos, pt)) {
                return pt;
            }
        }
        return center;
    }

    private boolean isColliderRayClear(Vec3 from, Vec3 to) {
        BlockHitResult hit = mc.level.clip(new ClipContext(
                from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
        return hit.getType() == HitResult.Type.MISS;
    }

    /**
     * Universal point-blank backstep planner when the target is closer than spear minReach (~2.0m).
     * Works from ANY position (flat, midair, slopes, corners, walls):
     * 1) Finds a clear strikePos at valid spear distance [minReach+0.2, maxReach-0.15] (horizontal, angled, or 3D up).
     * 2) Finds a clear windupPos behind strikePos (horizontal, angled, or 3D up) with strong forward velocity.
     * 3) Routes origin -> windupPos using safe cruiseStep hops (direct 3D when clear, 3D A* when blocked), then -> strikePos.
     */
    private List<Vec3> findUniversalPointBlankPlan(Vec3 origin, Entity target, Vec3 targetAimPoint, Vec3 aimDir,
                                                   double minReach, double maxReach, double idealDist,
                                                   double cStep, double strikeStep) {
        double eyeHeight = mc.player.getEyeHeight();
        Vec3 horizBack = horizUnit(new Vec3(origin.x - targetAimPoint.x, 0.0, origin.z - targetAimPoint.z));
        if (horizBack == null) {
            horizBack = horizUnit(aimDir.scale(-1.0));
        }
        if (horizBack == null) {
            horizBack = new Vec3(-Math.sin(Math.toRadians(mc.player.getYRot())), 0.0, Math.cos(Math.toRadians(mc.player.getYRot()))).normalize();
        }

        double[] strikeAngles = {
                0.0,
                Math.toRadians(28.0), -Math.toRadians(28.0),
                Math.toRadians(55.0), -Math.toRadians(55.0),
                Math.toRadians(85.0), -Math.toRadians(85.0),
                Math.toRadians(120.0), -Math.toRadians(120.0),
                Math.PI
        };
        double[] strikeYOffsets = allowMidair3D.get()
                ? new double[]{0.0, 0.6, 1.5, 2.5, -0.5}
                : new double[]{0.0};
        double targetDist = Math.min(maxReach - 0.25, Math.max(minReach + 0.35, idealDist));
        double[] strikeDists = {targetDist, minReach + 0.45, Math.min(maxReach - 0.2, targetDist + 0.6)};

        for (double yOff : strikeYOffsets) {
            for (double angle : strikeAngles) {
                Vec3 dir = rotateHoriz(horizBack, angle);
                for (double sDist : strikeDists) {
                    Vec3 strikeEye = new Vec3(
                            targetAimPoint.x + dir.x * sDist,
                            origin.y + eyeHeight + yOff,
                            targetAimPoint.z + dir.z * sDist
                    );
                    Vec3 strikePos = new Vec3(strikeEye.x, strikeEye.y - eyeHeight, strikeEye.z);
                    double realDist = strikeEye.distanceTo(targetAimPoint);
                    if (realDist < minReach + 0.15 || realDist > maxReach - 0.1) continue;
                    if (!PacketTpEngine.isPlayerBoxClear(mc, strikePos.x, strikePos.y, strikePos.z)) continue;
                    Vec3 strikeAimPt = findClearAimPoint(strikeEye, target);
                    if (!isColliderRayClear(strikeEye, strikeAimPt)) continue;

                    Vec3 strikeToTarget = strikeAimPt.subtract(strikeEye);
                    if (strikeToTarget.lengthSqr() < 1e-4) continue;
                    Vec3 strikeAimDir = strikeToTarget.normalize();

                    // Find windup position behind strikePos (3D allowed anywhere when allowMidair3D is on)
                    Vec3 windupPos = findPointBlankWindup(strikePos, strikeAimDir, strikeStep);
                    if (windupPos == null) continue;

                    // Route origin -> windupPos safely (direct 3D hops when clear, else 3D A* around obstacles)
                    List<Vec3> backHops;
                    boolean pbSameY = Math.abs(windupPos.y - origin.y) < 0.12;
                    if (origin.distanceToSqr(windupPos) <= 0.04) {
                        backHops = List.of();
                    } else if (pbSameY && SafePathFinder.isPathCompletelyClear(mc, origin, windupPos)) {
                        int maxH = Math.max(3, (int) Math.ceil(origin.distanceTo(windupPos) / Math.max(1.5, cStep)) + 1);
                        backHops = plan3DHops(origin, windupPos, cStep, maxH);
                    } else {
                        int rad = Math.max(16, (int) Math.ceil(origin.distanceTo(windupPos)) + 6);
                        backHops = SafePathFinder.findOrthogonalHops(mc, origin, windupPos, cStep, rad, 800, isNoFallActive());
                    }
                    if (origin.distanceToSqr(windupPos) > 0.04 && backHops.isEmpty()) continue;

                    List<Vec3> full = new ArrayList<>(backHops.size() + 1);
                    full.addAll(backHops);
                    full.add(strikePos);
                    return full;
                }
            }
        }
        return List.of();
    }

    private Vec3 findPointBlankWindup(Vec3 strikePos, Vec3 strikeAimDir, double maxStrikeStep) {
        Vec3 backDir = strikeAimDir.scale(-1.0);
        Vec3 horizBack = horizUnit(backDir);
        double[] angles = {
                0.0,
                Math.toRadians(28.0), -Math.toRadians(28.0),
                Math.toRadians(55.0), -Math.toRadians(55.0),
                Math.toRadians(85.0), -Math.toRadians(85.0)
        };
        double[] yOffsets = allowMidair3D.get()
                ? new double[]{0.0, 0.8, 1.8, 2.8, 3.8}
                : new double[]{0.0};
        double startDist = Math.max(2.0, Math.min(maxStrikeStep, 6.0));
        double maxStepSq = (maxStrikeStep + 0.05) * (maxStrikeStep + 0.05);

        // Prefer pure 3D back along -strikeAimDir when midair 3D is allowed
        if (allowMidair3D.get()) {
            for (double d = startDist; d >= 1.8 - 1e-6; d -= 0.5) {
                Vec3 cand = strikePos.add(backDir.x * d, backDir.y * d, backDir.z * d);
                if (cand.distanceToSqr(strikePos) > maxStepSq) continue;
                if (strikePos.subtract(cand).dot(strikeAimDir) < MIN_STRIKE_VELOCITY) continue;
                if (PacketTpEngine.isPlayerBoxClear(mc, cand.x, cand.y, cand.z)
                        && SafePathFinder.isPathCompletelyClear(mc, cand, strikePos)) {
                    return cand;
                }
            }
        }

        if (horizBack == null) return null;
        for (double yOff : yOffsets) {
            for (double angle : angles) {
                Vec3 dir = rotateHoriz(horizBack, angle);
                for (double d = startDist; d >= 1.8 - 1e-6; d -= 0.5) {
                    Vec3 cand = new Vec3(
                            strikePos.x + dir.x * d,
                            strikePos.y + yOff,
                            strikePos.z + dir.z * d
                    );
                    if (cand.distanceToSqr(strikePos) > maxStepSq) continue;
                    if (strikePos.subtract(cand).dot(strikeAimDir) < MIN_STRIKE_VELOCITY) continue;
                    if (PacketTpEngine.isPlayerBoxClear(mc, cand.x, cand.y, cand.z)
                            && SafePathFinder.isPathCompletelyClear(mc, cand, strikePos)) {
                        return cand;
                    }
                }
            }
        }
        return null;
    }

    private Vec3 findFloorSafeHorizontalBackstep(Vec3 origin, Vec3 aimDir, double maxStep) {
        Vec3 horizBack = horizUnit(aimDir.scale(-1.0));
        if (horizBack == null) return null;

        double[] angles = {0.0, DIAG_RAD_1, -DIAG_RAD_1, DIAG_RAD_2, -DIAG_RAD_2, DIAG_RAD_3, -DIAG_RAD_3, DIAG_RAD_4, -DIAG_RAD_4};
        Vec3 bestFloored = null;
        double bestFlooredDot = MIN_IN_RANGE_FWD;
        Vec3 bestAny = null;
        double bestAnyDot = MIN_IN_RANGE_FWD;

        for (double angle : angles) {
            Vec3 dir = rotateHoriz(horizBack, angle);
            Vec3 floored = findFlatHorizontalPos(origin, dir, maxStep, true);
            if (floored != null) {
                double dot = origin.subtract(floored).dot(aimDir);
                if (dot > bestFlooredDot) {
                    bestFloored = floored;
                    bestFlooredDot = dot;
                    if (angle == 0.0 && dot >= Math.min(2.8, maxStep * 0.8)) return bestFloored;
                }
            }
            if (bestFloored == null && !strictFloorBackstep.get()) {
                Vec3 unfloored = findFlatHorizontalPos(origin, dir, maxStep, false);
                if (unfloored != null) {
                    double dot = origin.subtract(unfloored).dot(aimDir);
                    if (dot > bestAnyDot) {
                        bestAny = unfloored;
                        bestAnyDot = dot;
                    }
                }
            }
        }
        return bestFloored != null ? bestFloored : bestAny;
    }

    /**
     * Pure flat (dy = 0, solid-floor) 2-hop corner-escape backstep when the player's back is
     * against a wall but left/right side space is open (e.g. farm killing windows):
     * origin -> sidePos (out past wall) -> windupPos (behind origin) -> origin (strike!).
     */
    private List<Vec3> findCornerEscapeBackstep(Vec3 origin, Vec3 aimDir, double maxStep) {
        Vec3 horizBack = horizUnit(aimDir.scale(-1.0));
        if (horizBack == null) return null;

        double[] sideAngles = {Math.toRadians(90.0), -Math.toRadians(90.0), Math.toRadians(75.0), -Math.toRadians(75.0)};
        double[] windupAngles = {0.0, DIAG_RAD_1, -DIAG_RAD_1, DIAG_RAD_2, -DIAG_RAD_2};

        for (double sAngle : sideAngles) {
            Vec3 sideDir = rotateHoriz(horizBack, sAngle);
            for (double sDist = Math.min(3.5, maxStep); sDist >= 1.5 - 1e-6; sDist -= STEP_SEARCH_DECREMENT) {
                Vec3 sidePos = origin.add(sideDir.x * sDist, 0.0, sideDir.z * sDist);
                if (!SafePathFinder.hasSolidFloor(mc.level, sidePos)) continue;
                if (!PacketTpEngine.isPlayerBoxClear(mc, sidePos.x, sidePos.y, sidePos.z)
                        || !SafePathFinder.isPathCompletelyClear(mc, origin, sidePos)) continue;

                // From sidePos, step backward so windupPos -> origin is clear, <= maxStep, and >= 1.8m forward!
                for (double wAngle : windupAngles) {
                    Vec3 wDir = rotateHoriz(horizBack, wAngle);
                    for (double wDist = Math.min(maxStep, 4.0); wDist >= 2.0 - 1e-6; wDist -= STEP_SEARCH_DECREMENT) {
                        Vec3 windupPos = origin.add(wDir.x * wDist, 0.0, wDir.z * wDist);
                        if (origin.subtract(windupPos).dot(aimDir) < 1.8) continue;
                        if (sidePos.distanceTo(windupPos) > maxStep + 0.05) continue;
                        if (windupPos.distanceTo(origin) > maxStep + 0.05) continue;
                        if (!SafePathFinder.hasSolidFloor(mc.level, windupPos)) continue;
                        if (PacketTpEngine.isPlayerBoxClear(mc, windupPos.x, windupPos.y, windupPos.z)
                                && SafePathFinder.isPathCompletelyClear(mc, sidePos, windupPos)
                                && SafePathFinder.isPathCompletelyClear(mc, windupPos, origin)) {
                            return List.of(sidePos, windupPos);
                        }
                    }
                }
            }
        }
        return null;
    }

    private Vec3 findAngledOr3DWindupPos(Vec3 fromPos, Vec3 strikePos, Vec3 strikeAimDir,
                                         double maxApproachStep, double maxStrikeStep, boolean allow3D) {
        if (orthogonal3DPath.get() && Math.abs(fromPos.y - strikePos.y) > 0.12) {
            return null;
        }

        double startDist = Math.min(maxStrikeStep, Math.max(2.6, Math.min(maxStrikeStep, 4.5)));
        Vec3 best = null;
        double bestVel = MIN_STRIKE_VELOCITY - 1e-6;

        // 0. True 3D reverse along -strikeAimDir first: dot(strikeAimDir) == dist (100% immune to height/pitch difference)
        if (allow3D && !orthogonal3DPath.get()) {
            Vec3 back3D = strikeAimDir.scale(-1.0);
            for (double dist = startDist; dist >= MIN_STRIKE_VELOCITY + 0.05; dist -= 0.4) {
                Vec3 cand = strikePos.add(back3D.scale(dist));
                if (fromPos.distanceTo(cand) > maxApproachStep + 0.05) continue;
                if (cand.distanceTo(strikePos) > maxStrikeStep + 0.05) continue;
                if (!PacketTpEngine.isPlayerBoxClear(mc, cand.x, cand.y, cand.z)) continue;
                if (!SafePathFinder.isPathCompletelyClear(mc, fromPos, cand)) continue;
                if (!SafePathFinder.isPathCompletelyClear(mc, cand, strikePos)) continue;
                return cand;
            }
        }

        Vec3 horizBack = horizUnit(strikeAimDir.scale(-1.0));
        if (horizBack == null) return null;

        double[] angles = {
                0.0,
                Math.toRadians(28.0), -Math.toRadians(28.0),
                Math.toRadians(55.0), -Math.toRadians(55.0),
                Math.toRadians(80.0), -Math.toRadians(80.0),
                Math.toRadians(105.0), -Math.toRadians(105.0)
        };
        double[] yOffsets = (allow3D && !orthogonal3DPath.get())
                ? new double[]{0.0, 0.8, -0.8, 1.6, -1.6, 2.6}
                : new double[]{0.0};

        for (double yOff : yOffsets) {
            for (double angle : angles) {
                Vec3 dir = rotateHoriz(horizBack, angle);
                for (double dist = startDist; dist >= 1.8 - 1e-6; dist -= 0.5) {
                    Vec3 cand = new Vec3(
                            strikePos.x + dir.x * dist,
                            strikePos.y + yOff,
                            strikePos.z + dir.z * dist
                    );
                    double vel = strikePos.subtract(cand).dot(strikeAimDir);
                    if (vel < MIN_STRIKE_VELOCITY) continue;
                    if (fromPos.distanceTo(cand) > maxApproachStep + 0.05) continue;
                    if (cand.distanceTo(strikePos) > maxStrikeStep + 0.05) continue;
                    if (!PacketTpEngine.isPlayerBoxClear(mc, cand.x, cand.y, cand.z)) continue;
                    if (!SafePathFinder.isPathCompletelyClear(mc, fromPos, cand)) continue;
                    if (!SafePathFinder.isPathCompletelyClear(mc, cand, strikePos)) continue;
                    if (vel > bestVel) {
                        best = cand;
                        bestVel = vel;
                        if (yOff == 0.0 && angle == 0.0 && vel >= 2.8) return best;
                    }
                }
            }
            if (best != null) return best;
        }
        return best;
    }

    private Vec3 rotateHoriz(Vec3 unitDir, double angleRad) {
        if (angleRad == 0.0) return unitDir;
        double cos = Math.cos(angleRad);
        double sin = Math.sin(angleRad);
        return new Vec3(
                unitDir.x * cos - unitDir.z * sin,
                0.0,
                unitDir.x * sin + unitDir.z * cos
        ).normalize();
    }

    /**
     * Adaptive cruise step: cruise-step setting acts as the max ceiling (up to 100m).
     * Automatically scales down at close range and scales up smoothly at far range.
     */
    /**
     * Adaptive lunge step: user's lunge-step setting acts as the max ceiling.
     * Calculates the minimum strike step (blocks/tick) needed to one-shot the target,
     * factoring in target HP + absorption, armor + toughness (both synced attributes and worn gear),
     * Protection enchantments, Resistance effect, and player spear enchantments / Strength.
     */
    private double computeAdaptiveLungeStep(Entity target, ItemStack weapon, KineticWeapon kinetic, double maxCeiling) {
        double minStep = Math.min(maxCeiling, 2.4);
        if (!(target instanceof LivingEntity living)) {
            return minStep;
        }

        double targetHp = Math.max(1.0, living.getHealth() + living.getAbsorptionAmount());
        // Safety buffer (+6% + 1.5 HP) to cover minor aim cosine loss and integer floor rounding
        double neededDmg = targetHp * 1.06 + 1.5;

        // 1. Target armor & toughness: combine synced attributes with worn armor ItemStack modifiers
        //    (client-side remote players often do not sync Attributes.ARMOR, so reading worn gear is essential)
        double[] gearStats = new double[2]; // [0] = armor, [1] = toughness
        int totalProtLevel = 0;
        int unknownEnchantedPieces = 0;
        EquipmentSlot[] armorSlots = {
                EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
        };
        for (EquipmentSlot slot : armorSlots) {
            ItemStack piece = living.getItemBySlot(slot);
            if (piece.isEmpty()) continue;
            piece.forEachModifier(slot, (attr, mod) -> {
                if (mod.operation() != AttributeModifier.Operation.ADD_VALUE) return;
                if (attr.equals(Attributes.ARMOR)) {
                    gearStats[0] += mod.amount();
                } else if (attr.equals(Attributes.ARMOR_TOUGHNESS)) {
                    gearStats[1] += mod.amount();
                }
            });
            ItemEnchantments pieceEnchs = piece.get(DataComponents.ENCHANTMENTS);
            int pieceProt = 0;
            boolean hasAnyReadableEnch = false;
            if (pieceEnchs != null) {
                for (var entry : pieceEnchs.entrySet()) {
                    hasAnyReadableEnch = true;
                    if (entry.getKey().is(Enchantments.PROTECTION)) {
                        pieceProt += entry.getIntValue();
                    }
                }
            }
            if (pieceProt > 0) {
                totalProtLevel += pieceProt;
            } else if (!hasAnyReadableEnch && piece.hasFoil()) {
                // Server hid enchantment NBT but armor glows: conservatively assume Prot IV
                unknownEnchantedPieces++;
            }
        }
        double armor = Math.max(living.getArmorValue(), gearStats[0]);
        double toughness = Math.max(
                living.getAttributes().hasAttribute(Attributes.ARMOR_TOUGHNESS)
                        ? living.getAttributeValue(Attributes.ARMOR_TOUGHNESS) : 0.0,
                gearStats[1]
        );
        int epf = Math.min(20, totalProtLevel + unknownEnchantedPieces * 4);

        // Target Resistance potion effect
        double resistanceMult = 1.0;
        MobEffectInstance res = living.getEffect(MobEffects.RESISTANCE);
        if (res != null) {
            resistanceMult = Math.max(0.0, 1.0 - 0.2 * (res.getAmplifier() + 1));
        }
        if (resistanceMult <= 0.01) {
            return maxCeiling;
        }

        // 2. Attacker base damage + weapon enchantments + Strength/Weakness
        double baseAttack = mc.player.getAttributeBaseValue(Attributes.ATTACK_DAMAGE);
        double enchantBonus = 0.0;
        ItemEnchantments wepEnchs = weapon.get(DataComponents.ENCHANTMENTS);
        if (wepEnchs != null) {
            boolean undead = living.is(EntityTypeTags.SENSITIVE_TO_SMITE)
                    || living.is(EntityTypeTags.UNDEAD);
            boolean arthropod = living.is(EntityTypeTags.SENSITIVE_TO_BANE_OF_ARTHROPODS)
                    || living.is(EntityTypeTags.ARTHROPOD);
            for (var entry : wepEnchs.entrySet()) {
                int lvl = entry.getIntValue();
                if (lvl <= 0) continue;
                if (entry.getKey().is(Enchantments.SHARPNESS)) {
                    enchantBonus += 0.5 * lvl + 0.5;
                } else if (undead && entry.getKey().is(Enchantments.SMITE)) {
                    enchantBonus += 2.5 * lvl;
                } else if (arthropod && entry.getKey().is(Enchantments.BANE_OF_ARTHROPODS)) {
                    enchantBonus += 2.5 * lvl;
                }
            }
        }
        double potionBonus = 0.0;
        MobEffectInstance str = mc.player.getEffect(MobEffects.STRENGTH);
        if (str != null) potionBonus += 3.0 * (str.getAmplifier() + 1);
        MobEffectInstance weak = mc.player.getEffect(MobEffects.WEAKNESS);
        if (weak != null) potionBonus -= 4.0 * (weak.getAmplifier() + 1);

        double dmgMult = Math.max(0.1, kinetic.damageMultiplier());
        double protMult = 1.0 - epf / 25.0;
        double f = 2.0 + toughness / 4.0;

        final double fixedBonus = baseAttack + enchantBonus + potionBonus;
        final double resMultFinal = resistanceMult;
        // Predict final post-defense damage for a given strike step (blocks/tick -> *20 blocks/s)
        java.util.function.DoubleUnaryOperator predictDmg = (s) -> {
            double raw = Math.max(0.0, fixedBonus + Math.floor(s * 20.0 * dmgMult));
            double effArmor = Math.max(armor / 5.0, armor - raw / f);
            double afterArmor = raw * (1.0 - Math.min(20.0, effArmor) / 25.0);
            return afterArmor * resMultFinal * protMult;
        };

        if (predictDmg.applyAsDouble(minStep) >= neededDmg) {
            return minStep;
        }
        if (predictDmg.applyAsDouble(maxCeiling) < neededDmg) {
            return maxCeiling;
        }

        double lo = minStep;
        double hi = maxCeiling;
        for (int i = 0; i < 16; i++) {
            double mid = (lo + hi) * 0.5;
            if (predictDmg.applyAsDouble(mid) >= neededDmg) {
                hi = mid;
            } else {
                lo = mid;
            }
        }
        return Math.min(maxCeiling, Math.max(minStep, hi + 0.15));
    }

    private boolean isElytraProfileActive() {
        return allowElytra.get() && mc != null && mc.player != null && mc.player.isFallFlying();
    }

    private double getEffectiveTargetFov() {
        return isElytraProfileActive() ? elytraTargetFov.get() : targetFov.get();
    }

    private double getEffectiveCruiseStep() {
        return isElytraProfileActive() ? elytraCruiseStep.get() : cruiseStep.get();
    }

    private double getEffectiveLungeStep() {
        return isElytraProfileActive() ? elytraLungeStep.get() : lungeStep.get();
    }

    private double getTickBudgetPerPacketSq() {
        return isElytraProfileActive() ? 275.0 : 92.0;
    }

    /**
     * Vanilla/Paper measures (toPos - firstGoodPos)^2 <= 100.0 * k (300.0 * k for Elytra),
     * where firstGoodPos resets once per tick. For k collinear packets in 1 tick, each packet
     * must stay <= sqrt(budget / k) so (k * step)^2 never exceeds budget * k.
     */
    private double getOptimalMultiPacketStepCap() {
        int k = Math.max(1, packetsPerTick.get());
        return Math.sqrt(getTickBudgetPerPacketSq() / k);
    }

    private boolean fitsTickBudget(Vec3 tickStartPos, Vec3 dest, int packetIndexInTick) {
        if (tickStartPos == null || dest == null || packetIndexInTick <= 1) return true;
        return tickStartPos.distanceToSqr(dest) <= getTickBudgetPerPacketSq() * packetIndexInTick;
    }

    private double getAdaptiveCruiseStep(double totalDist) {
        double maxStep = Math.max(1.5, Math.min(getOptimalMultiPacketStepCap(), getEffectiveCruiseStep()));
        if (totalDist <= 0.1) return Math.min(maxStep, 2.5);
        if (totalDist <= 6.0) {
            return Math.min(maxStep, Math.max(1.8, totalDist * 0.5));
        }
        return Math.min(maxStep, Math.max(3.0, totalDist / 3.0));
    }

    private double getReturnStep() {
        double effCruise = getEffectiveCruiseStep();
        double effLunge = getEffectiveLungeStep();
        double cap = Math.min(isElytraProfileActive() ? 16.5 : 9.4, getOptimalMultiPacketStepCap());
        double base = Math.max(Math.min(effCruise, cap), Math.min(cap + 0.3, effLunge - dynamicStepPenalty));
        return Math.max(2.5, Math.min(cap, base));
    }

    private boolean verifyAllSegmentsSafe(Vec3 origin, List<Vec3> planned, double maxStep) {
        Vec3 prev = origin;
        for (Vec3 p : planned) {
            if (prev.distanceTo(p) > maxStep + 0.15) return false;
            if (!PacketTpEngine.isPlayerBoxClear(mc, p.x, p.y, p.z)) return false;
            if (!SafePathFinder.isPathCompletelyClear(mc, prev, p)) return false;
            prev = p;
        }
        return true;
    }

    private Vec3 horizUnit(Vec3 v) {
        Vec3 h = new Vec3(v.x, 0.0, v.z);
        return h.lengthSqr() > 1e-4 ? h.normalize() : null;
    }

    private void dispatchSequence(List<Vec3> planned, Vec3 origin, Entity target,
                                  double idealDist, boolean use3D, String label) {
        // Pre-flight spear damage window guard: avoid launching a multi-hop flight that expires before the strike hop
        if (mc.player != null && mc.player.isUsingItem()) {
            ItemStack useStack = mc.player.getUseItem();
            KineticWeapon kinetic = !useStack.isEmpty() ? useStack.get(DataComponents.KINETIC_WEAPON) : null;
            if (kinetic != null) {
                int usedNow = mc.player.getTicksUsingItem();
                int fullWindow = kinetic.computeDamageUseDuration();
                int cruiseRate = Math.min(2, Math.max(1, packetsPerTick.get()));
                int estFlightTicks = 1 + (int) Math.ceil(Math.max(0, planned.size() - 1) / (double) cruiseRate)
                        + (planned.size() > 1 ? Math.max(0, settlePauseTicks.get()) : 0) + 3;
                if (fullWindow > kinetic.delayTicks() && (usedNow + estFlightTicks) > fullWindow) {
                    if (autoRecharge.get() && mc.options.keyUse.isDown() && mc.gameMode != null) {
                        InteractionHand hand = mc.player.getUsedItemHand();
                        mc.gameMode.releaseUsingItem(mc.player);
                        pendingRechargeHand = hand;
                        logDebug("Pre-recharging spear before %d-hop flight (%d+%d > %d ticks).",
                                planned.size(), usedNow, estFlightTicks, fullWindow);
                    } else {
                        logDebug("Skipped %d-hop flight: spear window too short (%d+%d > %d ticks).",
                                planned.size(), usedNow, estFlightTicks, fullWindow);
                    }
                    return;
                }
            }
        }

        Vec3 firstHop = planned.get(0);
        for (Vec3 hop : planned) {
            outboundHops.addLast(hop);
        }
        boolean singleHop = (planned.size() == 1);
        activeTargetId = target.getId();
        activeIdealDist = idealDist;
        active3DMode = use3D;
        activePlannedTargetPos = target.position();
        midFlightRepathCount = 0;
        if (pauseFlight.get()) {
            FlightPauseCoordinator.setSpearActive(true);
        }

        if (!singleHop) {
            preStrikePauseTicks = Math.max(1, settlePauseTicks.get());
        } else if (hasLastAwayRot || avoidEarlyPoke.get()) {
            preStrikePauseTicks = Math.max(1, settlePauseTicks.get());
        }
        if (returnToOrigin.get()) {
            holdBeforeReturnTicks = Math.max(0, returnDelayTicks.get());
            pendingReturnToLive = true;
            savedOutboundForFallback.clear();
            savedOutboundForFallback.add(origin);
            savedOutboundForFallback.addAll(planned);
        }

        // Queue-first like TpPickupModule: let next tick suppress vanilla movement packet before sending hop 1
        debugSeqTotalHops = planned.size();
        debugSeqSentHops = 0;
        debugLastHopPhase = "QUEUED";
        debugLastHopFrom = origin;
        debugLastHopTo = origin;
        debugLastHopGround = SafePathFinder.hasSolidFloor(mc.level, origin);
        debugPairedPreHop = null;
        lastSentServerPos = origin;

        List<Vec3> visPts = new ArrayList<>();
        visPts.add(origin);
        visPts.addAll(planned);
        int strikeIdx = visPts.size() - 1;
        if (!returnHops.isEmpty()) {
            visPts.addAll(returnHops);
        }
        recordVisualTrail(visPts, strikeIdx);

        double totalDist = planned.get(planned.size() - 1).distanceTo(origin);
        lastBoostDist = totalDist;
        lastBoostAtMs = System.currentTimeMillis();
        cooldownRemaining = cooldownTicks.get() + planned.size();
        double firstHopDist = origin.distanceTo(firstHop);
        double lastHopDist = planned.size() >= 2
                ? planned.get(planned.size() - 2).distanceTo(planned.get(planned.size() - 1))
                : firstHopDist;
        logDebugCritical("Triggered [%s %d-Hop] %.1fm -> %s (dy %.1f, hop1=%.1fm, last=%.1fm)",
                label, planned.size(), totalDist, target.getName().getString(), target.getY() - origin.y, firstHopDist, lastHopDist);
    }

    private List<Vec3> plan3DWithPlatformEdgeBypass(Vec3 origin, Vec3 strikePos, double maxStep) {
        int rad = Math.max(24, (int) Math.ceil(maxRange.get()) + 8);
        int nodes = Math.min(5000, Math.max(800, rad * 55));
        if (orthogonal3DPath.get()) {
            return SafePathFinder.findOrthogonalHops(mc, origin, strikePos, maxStep, rad, nodes, isNoFallActive());
        }
        if (SafePathFinder.isPathCompletelyClear(mc, origin, strikePos)) {
            int neededDirect = Math.max(3, (int) Math.ceil(origin.distanceTo(strikePos) / Math.max(1.5, maxStep)) + 1);
            List<Vec3> direct = plan3DHops(origin, strikePos, maxStep, neededDirect);
            if (!direct.isEmpty() && direct.get(direct.size() - 1).distanceTo(strikePos) <= 1.5) {
                return direct;
            }
        }
        List<Vec3> astar = SafePathFinder.findOrthogonalHops(mc, origin, strikePos, maxStep, rad, nodes, isNoFallActive());
        if (!astar.isEmpty()) {
            return astar;
        }
        int neededDirect = Math.min(8, Math.max(3, (int) Math.ceil(origin.distanceTo(strikePos) / Math.max(1.5, maxStep)) + 1));
        List<Vec3> direct = plan3DHops(origin, strikePos, maxStep, neededDirect);
        if (!direct.isEmpty() && direct.get(direct.size() - 1).distanceTo(strikePos) <= 1.5) {
            return direct;
        }

        Vec3 horizToStrike = new Vec3(strikePos.x - origin.x, 0.0, strikePos.z - origin.z);
        double horizLen = horizToStrike.length();
        Vec3 edgePivot = horizLen > 2.5
                ? new Vec3(origin.x + horizToStrike.x * ((horizLen - 2.0) / horizLen), origin.y, origin.z + horizToStrike.z * ((horizLen - 2.0) / horizLen))
                : new Vec3(strikePos.x, origin.y, strikePos.z);
        if (edgePivot.distanceTo(origin) >= 1.0) {
            List<Vec3> outHops = planHorizontalHops(origin, edgePivot, maxStep);
            if (!outHops.isEmpty() && outHops.size() <= 5) {
                Vec3 pivotReached = outHops.get(outHops.size() - 1);
                List<Vec3> downHops = plan3DHops(pivotReached, strikePos, maxStep, 4);
                if (!downHops.isEmpty() && downHops.get(downHops.size() - 1).distanceTo(strikePos) <= 1.5) {
                    List<Vec3> combined = new ArrayList<>(outHops);
                    combined.addAll(downHops);
                    return combined;
                }
            }
        }

        Vec3 lifted = origin.add(0.0, 1.5, 0.0);
        if (PacketTpEngine.isPlayerBoxClear(mc, lifted.x, lifted.y, lifted.z)
                && SafePathFinder.isPathCompletelyClear(mc, origin, lifted)) {
            List<Vec3> afterLift = plan3DHops(lifted, strikePos, maxStep, 5);
            if (!afterLift.isEmpty() && afterLift.get(afterLift.size() - 1).distanceTo(strikePos) <= 1.5) {
                List<Vec3> combined = new ArrayList<>();
                combined.add(lifted);
                combined.addAll(afterLift);
                return combined;
            }
        }

        return List.of();
    }

    /**
     * For high-to-low attacks (origin well above windupPos), routes horizontally at origin.y first
     * to (windupPos.x, origin.y, windupPos.z) and then drops straight down to windupPos (clamped to <= 2.9m
     * per hop when NoFall is active). This keeps the descent far away from the target and guarantees a
     * clean, unobstructed final horizontal lunge.
     */
    private List<Vec3> planHighToLowTopFirstApproach(Vec3 origin, Vec3 windupPos, double approachStep) {
        if (origin == null || windupPos == null || origin.y <= windupPos.y + 1.5) return List.of();
        Vec3 topCorner = new Vec3(windupPos.x, origin.y, windupPos.z);
        if (!PacketTpEngine.isPlayerBoxClear(mc, topCorner.x, topCorner.y, topCorner.z)) return List.of();
        if (!SafePathFinder.isPathCompletelyClear(mc, origin, topCorner)) return List.of();
        if (!SafePathFinder.isPathCompletelyClear(mc, topCorner, windupPos)) return List.of();

        List<Vec3> hops = new ArrayList<>();
        double hStep = Math.max(1.5, approachStep);
        double hDist = origin.distanceTo(topCorner);
        if (hDist >= 0.08) {
            int hCount = Math.max(1, (int) Math.ceil(hDist / hStep));
            for (int i = 1; i <= hCount; i++) {
                double t = (double) i / hCount;
                hops.add(new Vec3(
                        origin.x + (topCorner.x - origin.x) * t,
                        origin.y,
                        origin.z + (topCorner.z - origin.z) * t
                ));
            }
        }
        double vStep = isNoFallActive()
                ? Math.min(Math.max(1.5, approachStep), SafePathFinder.NO_FALL_MAX_DOWN_STEP)
                : Math.max(1.5, approachStep);
        double vDist = topCorner.y - windupPos.y;
        int vCount = Math.max(1, (int) Math.ceil(vDist / vStep));
        for (int i = 1; i <= vCount; i++) {
            double t = (double) i / vCount;
            hops.add(new Vec3(
                    windupPos.x,
                    topCorner.y - vDist * t,
                    windupPos.z
            ));
        }
        return hops;
    }

    /**
     * Direct 2-leg orthogonal approach for low-to-high (or flat) open-air windup spots:
     * climbs vertically straight up to windup Y first, then flies horizontally to windupPos.
     * Prevents 3D A* node exhaustion in wide-open air from falling back to low-damage 4.8m strikes.
     */
    private List<Vec3> planLowToHighClimbFirstApproach(Vec3 origin, Vec3 windupPos, double approachStep) {
        if (origin == null || windupPos == null || windupPos.y < origin.y - 0.5) return List.of();
        Vec3 climbCorner = new Vec3(origin.x, windupPos.y, origin.z);
        if (!PacketTpEngine.isPlayerBoxClear(mc, climbCorner.x, climbCorner.y, climbCorner.z)) return List.of();
        if (!SafePathFinder.isPathCompletelyClear(mc, origin, climbCorner)) return List.of();
        if (!SafePathFinder.isPathCompletelyClear(mc, climbCorner, windupPos)) return List.of();

        List<Vec3> hops = new ArrayList<>();
        double vStep = Math.max(1.5, Math.min(approachStep, 4.5));
        double vDist = climbCorner.y - origin.y;
        if (Math.abs(vDist) >= 0.08) {
            int vCount = Math.max(1, (int) Math.ceil(Math.abs(vDist) / vStep));
            for (int i = 1; i <= vCount; i++) {
                double t = (double) i / vCount;
                hops.add(new Vec3(
                        origin.x,
                        origin.y + vDist * t,
                        origin.z
                ));
            }
        }
        double hStep = Math.max(1.5, approachStep);
        double hDist = climbCorner.distanceTo(windupPos);
        if (hDist >= 0.08) {
            int hCount = Math.max(1, (int) Math.ceil(hDist / hStep));
            for (int i = 1; i <= hCount; i++) {
                double t = (double) i / hCount;
                hops.add(new Vec3(
                        climbCorner.x + (windupPos.x - climbCorner.x) * t,
                        windupPos.y,
                        climbCorner.z + (windupPos.z - climbCorner.z) * t
                ));
            }
        }
        return hops;
    }

    /**
     * Multi-angle windup-first orthogonal planner:
     * Samples open (windupPos, strikePos) pairs at the target's elevation (same Y, pure-horizontal final lunge),
     * then plans a strictly 6-neighbor orthogonal 3D A* path from origin -> windupPos and appends strikePos.
     */
    private List<Vec3> findOrthogonalHorizontalStrikePlan(Vec3 origin, Entity target,
                                                          double idealDist, double minReach, double maxReach,
                                                          double approachStep, double maxStrikeStep) {
        double eyeHeight = mc.player.getEyeHeight();
        Vec3 targetCenter = target.getBoundingBox().getCenter();
        Vec3 baseHoriz = horizUnit(new Vec3(targetCenter.x - origin.x, 0.0, targetCenter.z - origin.z));
        if (baseHoriz == null) baseHoriz = new Vec3(1.0, 0.0, 0.0);

        double[] approachAngles = {
                0.0,
                Math.toRadians(30.0), -Math.toRadians(30.0),
                Math.toRadians(60.0), -Math.toRadians(60.0),
                Math.toRadians(90.0), -Math.toRadians(90.0),
                Math.toRadians(120.0), -Math.toRadians(120.0),
                Math.toRadians(150.0), -Math.toRadians(150.0),
                Math.PI
        };
        double[] strikeDists = {
                idealDist,
                Math.max(minReach + 0.55, idealDist - 0.75),
                Math.min(maxReach - 0.35, idealDist + 0.75)
        };
        double[] yOffsets = {0.0, 0.5};
        double[] windupAngles = {0.0, Math.toRadians(25.0), -Math.toRadians(25.0), Math.toRadians(45.0), -Math.toRadians(45.0)};
        double maxWindup = Math.max(2.4, maxStrikeStep);

        List<WindupStrikePair> candidates = new ArrayList<>();
        for (double ang : approachAngles) {
            Vec3 attackDir = rotateHoriz(baseHoriz, ang);
            WindupStrikePair bestForAngle = null;

            for (double yOff : yOffsets) {
                double sy = target.getY() + yOff;
                for (double sDist : strikeDists) {
                    Vec3 candStrike = new Vec3(
                            targetCenter.x - attackDir.x * sDist,
                            sy,
                            targetCenter.z - attackDir.z * sDist
                    );
                    if (!PacketTpEngine.isPlayerBoxClear(mc, candStrike.x, candStrike.y, candStrike.z)) continue;

                    Vec3 strikeEye = candStrike.add(0.0, eyeHeight, 0.0);
                    Vec3 aimPt = findClearAimPoint(strikeEye, target);
                    Vec3 toTgt = aimPt.subtract(strikeEye);
                    double aimDist = toTgt.length();
                    if (aimDist < minReach + 0.1 || aimDist > maxReach - 0.1) continue;
                    if (!isColliderRayClear(strikeEye, aimPt)) continue;
                    Vec3 strikeAimDir = toTgt.scale(1.0 / aimDist);

                    Vec3 backDir = attackDir.scale(-1.0);
                    for (double wAng : windupAngles) {
                        Vec3 wDir = rotateHoriz(backDir, wAng);
                        for (double wDist = maxWindup; wDist >= 2.2 - 1e-6; wDist -= 0.5) {
                            Vec3 candWindup = new Vec3(
                                    candStrike.x + wDir.x * wDist,
                                    sy,
                                    candStrike.z + wDir.z * wDist
                            );
                            double fwdVel = candStrike.subtract(candWindup).dot(strikeAimDir);
                            if (fwdVel < MIN_STRIKE_VELOCITY) continue;
                            if (!PacketTpEngine.isPlayerBoxClear(mc, candWindup.x, candWindup.y, candWindup.z)) continue;
                            if (!SafePathFinder.isPathCompletelyClear(mc, candWindup, candStrike)) continue;

                            double dOrig = origin.distanceTo(candWindup);
                            if (bestForAngle == null
                                    || fwdVel > bestForAngle.forwardVel() + 0.35
                                    || (Math.abs(fwdVel - bestForAngle.forwardVel()) <= 0.35 && dOrig < bestForAngle.distToOrigin())) {
                                bestForAngle = new WindupStrikePair(candWindup, candStrike, fwdVel, dOrig);
                            }
                            break;
                        }
                        if (bestForAngle != null && bestForAngle.forwardVel() >= maxWindup * 0.85) break;
                    }
                    if (bestForAngle != null && bestForAngle.forwardVel() >= maxWindup * 0.85) break;
                }
                if (bestForAngle != null) break;
            }

            if (bestForAngle != null) {
                candidates.add(bestForAngle);
            }
        }

        if (candidates.isEmpty()) return List.of();
        candidates.sort((a, b) -> {
            // Prioritize full-speed windup velocity (up to maxWindup) over short close windups
            double scoreA = a.distToOrigin() - Math.min(a.forwardVel(), maxWindup) * 2.0;
            double scoreB = b.distToOrigin() - Math.min(b.forwardVel(), maxWindup) * 2.0;
            return Double.compare(scoreA, scoreB);
        });

        int rad = Math.max(24, (int) Math.ceil(maxRange.get()) + 10);
        int nodes = Math.min(5000, Math.max(900, rad * 55));
        int maxTries = Math.min(6, candidates.size());

        for (int i = 0; i < maxTries; i++) {
            WindupStrikePair pair = candidates.get(i);
            if (origin.distanceTo(pair.windupPos()) < 0.25) {
                if (SafePathFinder.isPathCompletelyClear(mc, origin, pair.strikePos())
                        && origin.distanceTo(pair.strikePos()) <= maxStrikeStep + 0.05) {
                    return List.of(pair.strikePos());
                }
                continue;
            }
            List<Vec3> approach = planHighToLowTopFirstApproach(origin, pair.windupPos(), approachStep);
            if (approach.isEmpty()) {
                approach = planLowToHighClimbFirstApproach(origin, pair.windupPos(), approachStep);
            }
            if (approach.isEmpty()) {
                approach = SafePathFinder.findOrthogonalHops(mc, origin, pair.windupPos(), approachStep, rad, nodes, isNoFallActive());
            }
            if (!approach.isEmpty()) {
                List<Vec3> combined = new ArrayList<>(approach.size() + 1);
                combined.addAll(approach);
                combined.add(pair.strikePos());
                return combined;
            }
        }
        return List.of();
    }

    /**
     * Narrow-pit fallback: pure-vertical dive strike (windupPos directly above strikePos above target).
     * Strictly 6-neighbor orthogonal (dx = dz = 0) while aligning downward velocity with downward aim.
     */
    private List<Vec3> findOrthogonalVerticalDivePlan(Vec3 origin, Entity target,
                                                      double minReach, double maxReach,
                                                      double approachStep, double maxStrikeStep) {
        double eyeHeight = mc.player.getEyeHeight();
        AABB box = target.getBoundingBox();
        Vec3 targetTop = new Vec3(box.getCenter().x, box.maxY - 0.15, box.getCenter().z);

        double[] extraHeights = {1.2, 1.8, 0.7, 2.3};
        double maxDive = Math.min(maxStrikeStep, 6.0);
        int rad = Math.max(24, (int) Math.ceil(maxRange.get()) + 10);
        int nodes = Math.min(5000, Math.max(900, rad * 55));

        for (double extraH : extraHeights) {
            Vec3 candStrike = new Vec3(targetTop.x, box.maxY + extraH, targetTop.z);
            if (!PacketTpEngine.isPlayerBoxClear(mc, candStrike.x, candStrike.y, candStrike.z)) continue;

            Vec3 strikeEye = candStrike.add(0.0, eyeHeight, 0.0);
            double aimDist = strikeEye.distanceTo(targetTop);
            if (aimDist < minReach + 0.1 || aimDist > maxReach - 0.1) continue;
            if (!isColliderRayClear(strikeEye, targetTop)) continue;
            Vec3 strikeAimDir = targetTop.subtract(strikeEye).normalize();

            for (double dive = maxDive; dive >= 2.2 - 1e-6; dive -= 0.5) {
                Vec3 candWindup = new Vec3(candStrike.x, candStrike.y + dive, candStrike.z);
                double fwdVel = candStrike.subtract(candWindup).dot(strikeAimDir);
                if (fwdVel < MIN_STRIKE_VELOCITY) continue;
                if (!PacketTpEngine.isPlayerBoxClear(mc, candWindup.x, candWindup.y, candWindup.z)) continue;
                if (!SafePathFinder.isPathCompletelyClear(mc, candWindup, candStrike)) continue;

                if (origin.distanceTo(candWindup) < 0.25) {
                    return List.of(candStrike);
                }
                List<Vec3> approach = SafePathFinder.findOrthogonalHops(mc, origin, candWindup, approachStep, rad, nodes, isNoFallActive());
                if (!approach.isEmpty()) {
                    List<Vec3> combined = new ArrayList<>(approach.size() + 1);
                    combined.addAll(approach);
                    combined.add(candStrike);
                    return combined;
                }
                break;
            }
        }
        return List.of();
    }

    private Vec3 findClearNearStrikePos(Vec3 base, Vec3 aimDir) {
        for (double back : new double[]{0.5, 1.0, -0.5}) {
            Vec3 c = base.subtract(aimDir.scale(back));
            if (PacketTpEngine.isPlayerBoxClear(mc, c.x, c.y, c.z)) return c;
        }
        for (double up : new double[]{0.5, 1.0}) {
            Vec3 c = base.add(0.0, up, 0.0);
            if (PacketTpEngine.isPlayerBoxClear(mc, c.x, c.y, c.z)) return c;
        }
        return null;
    }

    private Vec3 refineFinalStrikeHop(Vec3 fromPos, Vec3 plannedDest, Entity target, double step) {
        double maxAllowed = step;
        Vec3 fromEye = fromPos.add(0.0, mc.player.getEyeHeight(), 0.0);
        Vec3 targetPoint = findPredictedClearAimPoint(fromEye, target, 0.0);
        Vec3 toTarget = targetPoint.subtract(fromEye);
        if (toTarget.lengthSqr() < 1e-4) return plannedDest;

        boolean plannedVerticalDive = orthogonal3DPath.get()
                && Math.hypot(fromPos.x - plannedDest.x, fromPos.z - plannedDest.z) < 0.12
                && Math.abs(fromPos.y - plannedDest.y) >= 0.15;
        if (plannedVerticalDive) {
            // Keep pure-vertical dive strictly orthogonal (fixed XZ, only track target Y)
            double diveY = target.getY() + predictTargetOffset(target, 0.5).y + target.getBbHeight() + 1.4;
            Vec3 liveDive = new Vec3(fromPos.x, diveY, fromPos.z);
            double diveDist = fromPos.distanceTo(liveDive);
            if (diveDist >= MIN_SAFE_STEP && diveDist <= maxAllowed
                    && (!isNoFallActive() || (fromPos.y - liveDive.y) <= 2.85)
                    && PacketTpEngine.isPlayerBoxClear(mc, liveDive.x, liveDive.y, liveDive.z)
                    && SafePathFinder.isPathCompletelyClear(mc, fromPos, liveDive)) {
                return liveDive;
            }
            return plannedDest;
        }

        Vec3 aimDir = toTarget.normalize();
        Vec3 strikeEye = targetPoint.subtract(aimDir.scale(activeIdealDist));
        boolean keepFlatY = !active3DMode;
        Vec3 liveGoal = keepFlatY
                ? new Vec3(strikeEye.x, fromPos.y, strikeEye.z)
                : new Vec3(strikeEye.x, strikeEye.y - mc.player.getEyeHeight(), strikeEye.z);
        if (isNoFallActive() && (fromPos.y - liveGoal.y) > 2.85) {
            liveGoal = new Vec3(liveGoal.x, fromPos.y - 2.85, liveGoal.z);
        }

        double dist = fromPos.distanceTo(liveGoal);
        if (dist > maxAllowed && dist > 1e-4) {
            // Target moved slightly farther during flight: clamp along live vector to maxAllowed
            Vec3 clamped = fromPos.add(liveGoal.subtract(fromPos).scale(maxAllowed / dist));
            double eyeToTarget = clamped.add(0.0, mc.player.getEyeHeight(), 0.0).distanceTo(targetPoint);
            if (eyeToTarget <= Math.max(4.5, activeIdealDist + 1.8)) {
                liveGoal = clamped;
                dist = maxAllowed;
            } else {
                return plannedDest;
            }
        }
        if (dist < MIN_SAFE_STEP) return plannedDest;

        if (PacketTpEngine.isPlayerBoxClear(mc, liveGoal.x, liveGoal.y, liveGoal.z)
                && SafePathFinder.isPathCompletelyClear(mc, fromPos, liveGoal)) {
            return liveGoal;
        }
        return plannedDest;
    }

    private List<Vec3> plan3DHops(Vec3 origin, Vec3 goal, double maxStep, int maxHops) {
        List<Vec3> hops = new ArrayList<>();
        Vec3 cur = origin;

        for (int h = 0; h < maxHops; h++) {
            Vec3 delta = goal.subtract(cur);
            double remaining = delta.length();
            if (remaining < 0.4) break;

            Vec3 dir = delta.scale(1.0 / remaining);
            double seg = (remaining > maxStep && remaining - maxStep < 2.5)
                    ? Math.max(2.5, remaining * 0.5)
                    : Math.min(maxStep, remaining);
            Vec3 next = findSafe3DPos(cur, dir, seg);
            if (next == null) break;

            double moved = next.distanceTo(cur);
            hops.add(next);
            cur = next;
            if (moved < seg - 0.6) break;
        }
        return hops;
    }

    private List<Vec3> planHorizontalHops(Vec3 origin, Vec3 goal, double maxStep) {
        List<Vec3> hops = new ArrayList<>();
        Vec3 cur = origin;
        Vec3 horizDelta = new Vec3(goal.x - origin.x, 0.0, goal.z - origin.z);
        double totalDist = horizDelta.length();
        if (totalDist < MIN_SAFE_STEP) return hops;

        Vec3 horizDir = horizDelta.scale(1.0 / totalDist);
        double remaining = totalDist;
        int maxHops = Math.max(6, (int) Math.ceil(totalDist / Math.max(1.5, maxStep)) + 2);

        for (int h = 0; h < maxHops && remaining >= 0.6; h++) {
            double seg = (remaining > maxStep && remaining - maxStep < 2.5)
                    ? Math.max(2.5, remaining * 0.5)
                    : Math.min(maxStep, remaining);
            Vec3 next = findSafeHorizontalPos(cur, horizDir, seg);
            if (next == null) break;
            double moved = next.distanceTo(cur);
            hops.add(next);
            cur = next;
            remaining -= moved;
            if (moved < seg - 0.6) break;
        }
        return hops;
    }

    private Vec3 findSafe3DPos(Vec3 origin, Vec3 unitDir, double maxDist) {
        double clampedMax = Math.min(100.0, Math.max(0.5, maxDist));
        double[] yAdjusts = {0.0, 0.5};
        for (double yAdj : yAdjusts) {
            for (double dist = clampedMax; dist >= 0.5 - 1e-6; dist -= STEP_SEARCH_DECREMENT) {
                double d = Math.max(0.5, dist);
                Vec3 candidate = origin.add(unitDir.x * d, unitDir.y * d + yAdj, unitDir.z * d);
                if (candidate.distanceTo(origin) > clampedMax + 0.05) continue;
                if (PacketTpEngine.isPlayerBoxClear(mc, candidate.x, candidate.y, candidate.z)
                        && SafePathFinder.isPathCompletelyClear(mc, origin, candidate)) {
                    return candidate;
                }
                if (d <= 0.5 + 1e-6) break;
            }
        }
        return null;
    }

    private Vec3 findFlatHorizontalPos(Vec3 origin, Vec3 horizUnitDir, double maxDist, boolean requireFloor) {
        if (horizUnitDir == null) return null;
        double clampedMax = Math.min(100.0, Math.max(0.6, maxDist));
        for (double dist = clampedMax; dist >= 0.6 - 1e-6; dist -= STEP_SEARCH_DECREMENT) {
            double d = Math.max(0.6, dist);
            Vec3 candidate = origin.add(horizUnitDir.x * d, 0.0, horizUnitDir.z * d);
            if (candidate.distanceTo(origin) > clampedMax + 0.05) continue;
            if (requireFloor && !SafePathFinder.hasSolidFloor(mc.level, candidate)) continue;
            if (PacketTpEngine.isPlayerBoxClear(mc, candidate.x, candidate.y, candidate.z)
                    && SafePathFinder.isPathCompletelyClear(mc, origin, candidate)) {
                return candidate;
            }
            if (d <= 0.6 + 1e-6) break;
        }
        return null;
    }

    private Vec3 findSafeHorizontalPos(Vec3 origin, Vec3 horizUnitDir, double maxDist) {
        if (horizUnitDir == null) return null;
        double clampedMax = Math.min(100.0, Math.max(0.6, maxDist));
        double[] yOffsets = {0.0, 0.55};
        for (double yLift : yOffsets) {
            for (double dist = clampedMax; dist >= 0.6 - 1e-6; dist -= STEP_SEARCH_DECREMENT) {
                double d = Math.max(0.6, dist);
                Vec3 candidate = origin.add(horizUnitDir.x * d, yLift, horizUnitDir.z * d);
                if (candidate.distanceTo(origin) > clampedMax + 0.05) continue;
                if (PacketTpEngine.isPlayerBoxClear(mc, candidate.x, candidate.y, candidate.z)
                        && SafePathFinder.isPathCompletelyClear(mc, origin, candidate)) {
                    return candidate;
                }
                if (d <= 0.6 + 1e-6) break;
            }
        }
        return null;
    }

    private boolean isNoFallActive() {
        return noFall.get() && (mc == null || mc.player == null || !mc.player.isFallFlying());
    }

    private void updateTrackedTargetVelocity() {
        Entity tgt = resolveSequenceTarget();
        if (!isValidTarget(tgt)) {
            if (!isSequenceActive()) {
                trackedVelEntityId = -1;
                trackedVelLastPos = null;
                trackedSmoothVel = Vec3.ZERO;
            }
            return;
        }
        Vec3 curPos = tgt.position();
        if (tgt.getId() != trackedVelEntityId || trackedVelLastPos == null) {
            trackedVelEntityId = tgt.getId();
            trackedVelLastPos = curPos;
            Vec3 initDelta = curPos.subtract(tgt.xo, tgt.yo, tgt.zo);
            if (initDelta.lengthSqr() < 1e-6) {
                initDelta = tgt.getDeltaMovement();
            }
            trackedSmoothVel = initDelta.lengthSqr() <= 20.25 ? clampVelocity(initDelta) : Vec3.ZERO;
            return;
        }
        Vec3 rawDelta = curPos.subtract(trackedVelLastPos);
        trackedVelLastPos = curPos;
        if (rawDelta.lengthSqr() > 20.25) {
            // Teleport (> 4.5 blocks/tick): reset velocity so lead does not overshoot
            trackedSmoothVel = Vec3.ZERO;
            return;
        }
        Vec3 clamped = clampVelocity(rawDelta);
        if (TargetTrackingHelper.isSharpTurnOrDecel(trackedSmoothVel, clamped)) {
            trackedTurnDampTicks = 2;
        } else if (trackedTurnDampTicks > 0) {
            trackedTurnDampTicks--;
        }
        trackedSmoothVel = trackedSmoothVel.scale(0.35).add(clamped.scale(0.65));
    }

    private static Vec3 clampVelocity(Vec3 v) {
        double lenSq = v.lengthSqr();
        double maxSpeed = 2.2; // blocks/tick ceiling (covers fast Withers, Phantoms, and Elytra players)
        if (lenSq > maxSpeed * maxSpeed) {
            return v.scale(maxSpeed / Math.sqrt(lenSq));
        }
        return v;
    }

    private Vec3 estimateTargetVelocity(Entity target) {
        if (target == null) return Vec3.ZERO;
        if (target.getId() == trackedVelEntityId && trackedVelLastPos != null) {
            return trackedSmoothVel;
        }
        Vec3 delta = target.position().subtract(target.xo, target.yo, target.zo);
        if (delta.lengthSqr() < 1e-6) {
            delta = target.getDeltaMovement();
        }
        if (delta.lengthSqr() > 20.25) return Vec3.ZERO;
        return clampVelocity(delta);
    }

    private double getOneWayPingTicks() {
        if (mc == null || mc.player == null || mc.getConnection() == null) return 0.5;
        PlayerInfo info = mc.getConnection().getPlayerInfo(mc.player.getUUID());
        if (info == null) return 0.5;
        int rttMs = info.getLatency();
        if (rttMs <= 15) return 0.0;
        // One-way latency in 50ms ticks = (rttMs / 2.0) / 50.0 = rttMs / 100.0
        return Math.max(0.15, Math.min(3.0, rttMs / 100.0));
    }

    private Vec3 predictTargetOffset(Entity target, double extraTicks) {
        if (!leadPrediction.get() || target == null) return Vec3.ZERO;
        double scale = leadScale.get();
        if (scale <= 0.01) return Vec3.ZERO;
        Vec3 vel = estimateTargetVelocity(target);
        if (vel.lengthSqr() < 1e-5) return Vec3.ZERO;
        if (target.getId() == trackedVelEntityId && trackedTurnDampTicks > 0) {
            vel = vel.scale(0.5);
        }
        double leadTicks = Math.min(6.0, Math.max(0.0, (extraTicks + getOneWayPingTicks()) * scale));
        Vec3 offset = vel.scale(leadTicks);
        double maxDisp = 6.5;
        if (offset.lengthSqr() > maxDisp * maxDisp) {
            offset = offset.scale(maxDisp / offset.length());
        }
        return offset;
    }

    private Vec3 findPredictedClearAimPoint(Vec3 eyePos, Entity target, double extraTicks) {
        Vec3 baseAim = findClearAimPoint(eyePos, target);
        Vec3 offset = predictTargetOffset(target, extraTicks);
        if (offset.lengthSqr() < 1e-6) return baseAim;
        Vec3 predicted = baseAim.add(offset);
        if (isColliderRayClear(eyePos, predicted)) {
            return predicted;
        }
        // Fallback: try half-lead if full lead clips behind a block corner
        Vec3 halfPredicted = baseAim.add(offset.scale(0.5));
        if (isColliderRayClear(eyePos, halfPredicted)) {
            return halfPredicted;
        }
        return baseAim;
    }

    private float computePredictedStrikeYaw(Vec3 fromFeetPos, Entity target, double extraTicks) {
        if (fromFeetPos == null || target == null || mc == null || mc.player == null) {
            return (mc != null && mc.player != null) ? mc.player.getYRot() : 0.0f;
        }
        Vec3 eye = fromFeetPos.add(0.0, mc.player.getEyeHeight(), 0.0);
        Vec3 aimPoint = findPredictedClearAimPoint(eye, target, extraTicks);
        double dx = aimPoint.x - eye.x;
        double dz = aimPoint.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        return (horiz > 1e-4)
                ? (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0)
                : mc.player.getYRot();
    }

    private float computeStrikeYaw(Vec3 fromFeetPos, Entity target) {
        if (fromFeetPos == null || target == null || mc == null || mc.player == null) {
            return (mc != null && mc.player != null) ? mc.player.getYRot() : 0.0f;
        }
        Vec3 eye = fromFeetPos.add(0.0, mc.player.getEyeHeight(), 0.0);
        Vec3 aimPoint = findClearAimPoint(eye, target);
        double dx = aimPoint.x - eye.x;
        double dz = aimPoint.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        return (horiz > 1e-4)
                ? (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0)
                : mc.player.getYRot();
    }

    private Entity findNearestLivingWithin(double radius) {
        if (mc == null || mc.player == null || mc.level == null) return null;
        double rSq = radius * radius;
        AABB box = mc.player.getBoundingBox().inflate(radius);
        Entity best = null;
        double bestSq = rSq;
        for (Entity e : mc.level.getEntities(mc.player, box, this::isValidTarget)) {
            double dSq = mc.player.distanceToSqr(e);
            if (dSq < bestSq) {
                bestSq = dSq;
                best = e;
            }
        }
        return best;
    }

    private Entity resolveSequenceTarget() {
        if (mc == null || mc.level == null) return null;
        if (activeTargetId != -1) {
            Entity e = mc.level.getEntity(activeTargetId);
            if (isValidTarget(e)) return e;
        }
        if (snapTargetId != -1) {
            Entity e = mc.level.getEntity(snapTargetId);
            if (isValidTarget(e)) return e;
        }
        return null;
    }

    private float[] computeStrikeRot(Vec3 strikePos, Entity target) {
        Vec3 eye = strikePos.add(0.0, mc.player.getEyeHeight(), 0.0);
        // Aim directly at live hitbox center with SpearKill-style vertical height-diff bias for flying targets
        Vec3 aimPoint = findPredictedClearAimPoint(eye, target, 0.0);
        if (target != null) {
            AABB tBox = target.getBoundingBox();
            double boxHeight = tBox.maxY - tBox.minY;
            double heightDiff = aimPoint.y - eye.y;
            if (boxHeight > 0.2 && Math.abs(heightDiff) >= 1.0) {
                double offsetFrac = Math.min(Math.abs(heightDiff) / 5.0, 0.4);
                double adjY = heightDiff > 0.0
                        ? aimPoint.y - boxHeight * offsetFrac
                        : aimPoint.y + boxHeight * offsetFrac;
                Vec3 biased = new Vec3(aimPoint.x, Mth.clamp(adjY, tBox.minY + 0.08, tBox.maxY - 0.08), aimPoint.z);
                if (isColliderRayClear(eye, biased)) {
                    aimPoint = biased;
                }
            }
        }
        double dx = aimPoint.x - eye.x;
        double dy = aimPoint.y - eye.y;
        double dz = aimPoint.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yRot = (horiz > 1e-4)
                ? (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0)
                : mc.player.getYRot();
        float xRot = (float) (-Math.toDegrees(Math.atan2(dy, Math.max(1e-4, horiz))));
        return new float[]{yRot, xRot};
    }

    private float computeAwayYaw(Vec3 fromFeetPos, Entity target) {
        if (fromFeetPos != null && target != null) {
            float yaw = Mth.wrapDegrees(computeStrikeYaw(fromFeetPos, target) + 180.0f);
            lastAwayYaw = yaw;
            hasLastAwayRot = true;
            return yaw;
        }
        if (hasLastAwayRot) return lastAwayYaw;
        return (mc != null && mc.player != null) ? Mth.wrapDegrees(mc.player.getYRot() + 180.0f) : 0.0f;
    }

    private float computeAwayPitch(Vec3 fromFeetPos, Entity target) {
        float baseMag = Math.max(45.0f, Math.min(75.0f, Math.abs(approachPitch.get().floatValue())));
        if (fromFeetPos != null && target != null && mc != null && mc.player != null) {
            Vec3 eye = fromFeetPos.add(0.0, mc.player.getEyeHeight(), 0.0);
            Vec3 aimPoint = findClearAimPoint(eye, target);
            double dx = aimPoint.x - eye.x;
            double dy = aimPoint.y - eye.y;
            double dz = aimPoint.z - eye.z;
            double horiz = Math.sqrt(dx * dx + dz * dz);
            float strikePitch = (float) (-Math.toDegrees(Math.atan2(dy, Math.max(1e-4, horiz))));
            float pitch;
            if (dy > 0.35) {
                // Target is above -> look diagonally down (+45..+75 deg)
                pitch = Mth.clamp(Math.max(45.0f, Math.abs(strikePitch) + 20.0f), 45.0f, 75.0f);
            } else if (dy < -0.35) {
                // Target is below -> look diagonally up (-45..-75 deg)
                pitch = -Mth.clamp(Math.max(45.0f, Math.abs(strikePitch) + 20.0f), 45.0f, 75.0f);
            } else {
                // Level target -> look diagonally down-back to also stay clear of overhead flying mobs
                pitch = baseMag;
            }
            lastAwayPitch = pitch;
            hasLastAwayRot = true;
            return pitch;
        }
        if (hasLastAwayRot) return lastAwayPitch;
        return baseMag;
    }

    /**
     * Vertical-safe pitch used ONLY on the 1-tick pre-aim right before the final strike,
     * where server yRot must align with strikeYaw so LivingEntity.tick() syncs yHeadRot before
     * ProjectileUtil.getHitEntitiesAlong() evaluates getHeadLookAngle() on the strike tick.
     */
    private float computePreAimSafePitch(Vec3 fromFeetPos, Entity target) {
        if (fromFeetPos != null && target != null && mc != null && mc.player != null) {
            Vec3 eye = fromFeetPos.add(0.0, mc.player.getEyeHeight(), 0.0);
            Vec3 aimPoint = findClearAimPoint(eye, target);
            double dy = aimPoint.y - eye.y;
            if (dy > 0.35) {
                return 75.0f;  // Target above -> look steeply down
            } else if (dy < -0.35) {
                return -75.0f; // Target below -> look steeply up
            }
        }
        return 85.0f; // Level target -> look down at feet (avoids both ground and overhead mobs)
    }

    private void sendInternalPreAimLookOnly(Vec3 curPos, Vec3 plannedStrikePos, Entity target, boolean onGround) {
        float preYaw = computePredictedStrikeYaw(plannedStrikePos, target, 1.0);
        float safePitch = computePreAimSafePitch(curPos, target);
        Rotations.rotate(preYaw, safePitch, 100);
        sendInternalLookOnly(preYaw, safePitch, onGround);
    }

    private void sendInternalPreAimPos(Vec3 pos, Vec3 plannedStrikePos, Entity target, boolean onGround) {
        float preYaw = computePredictedStrikeYaw(plannedStrikePos, target, 1.0);
        float safePitch = computePreAimSafePitch(pos, target);
        Rotations.rotate(preYaw, safePitch, 100);
        boolean elytra = mc != null && mc.player != null && mc.player.isFallFlying();
        boolean effectiveGround = !elytra && (onGround || noFall.get());
        ensureServerUnsneaked();
        sendingInternal = true;
        lastInternalMoveMs = System.currentTimeMillis();
        try {
            PacketTpEngine.sendPosRot(mc, pos, preYaw, safePitch, effectiveGround, false);
        } finally {
            sendingInternal = false;
        }
    }

    private void sendInternalAwayLookOnly(Vec3 pos, Entity target, boolean onGround) {
        float awayYaw = computeAwayYaw(pos, target);
        float awayPitch = computeAwayPitch(pos, target);
        Rotations.rotate(awayYaw, awayPitch, 100);
        sendInternalLookOnly(awayYaw, awayPitch, onGround);
    }

    private void sendInternalAwayPos(Vec3 pos, Entity target, boolean onGround) {
        float awayYaw = computeAwayYaw(pos, target);
        float awayPitch = computeAwayPitch(pos, target);
        Rotations.rotate(awayYaw, awayPitch, 100);
        boolean elytra = mc != null && mc.player != null && mc.player.isFallFlying();
        boolean effectiveGround = !elytra && (onGround || noFall.get());
        ensureServerUnsneaked();
        sendingInternal = true;
        lastInternalMoveMs = System.currentTimeMillis();
        try {
            PacketTpEngine.sendPosRot(mc, pos, awayYaw, awayPitch, effectiveGround, false);
        } finally {
            sendingInternal = false;
        }
    }

    private void sendInternalReturnLandingPosRot(Vec3 pos, boolean onGround) {
        if (avoidEarlyPoke.get() && mc != null && mc.player != null && mc.player.isUsingItem()) {
            Entity nearMob = findNearestLivingWithin(earlyPokeRange.get());
            if (nearMob != null) {
                float awayYaw = earlyPokeTurnBack.get() ? computeAwayYaw(pos, nearMob) : mc.player.getYRot();
                float awayPitch = computeAwayPitch(pos, nearMob);
                Rotations.rotate(awayYaw, awayPitch, 100);
                sendInternalPosRot(pos, awayYaw, awayPitch, onGround);
                return;
            }
        }
        sendInternalPosRot(pos, mc.player.getYRot(), mc.player.getXRot(), onGround);
    }

    private void sendInternalLookOnly(float yRot, float xRot, boolean onGround) {
        sendingInternal = true;
        lastInternalMoveMs = System.currentTimeMillis();
        try {
            PacketTpEngine.sendLookOnly(mc, yRot, xRot, onGround);
        } finally {
            sendingInternal = false;
        }
    }

    private void sendInternalPos(Vec3 pos, boolean onGround) {
        float yRot = (mc != null && mc.player != null) ? mc.player.getYRot() : 0.0f;
        sendInternalPosWithYaw(pos, yRot, onGround);
    }

    private void sendInternalPosWithYaw(Vec3 pos, float yRot, boolean onGround) {
        boolean elytra = mc != null && mc.player != null && mc.player.isFallFlying();
        boolean effectiveGround = !elytra && (onGround || noFall.get());
        ensureServerUnsneaked();
        sendingInternal = true;
        lastInternalMoveMs = System.currentTimeMillis();
        try {
            float xRot = approachPitch.get().floatValue();
            PacketTpEngine.sendPosRot(mc, pos, yRot, xRot, effectiveGround, false);
        } finally {
            sendingInternal = false;
        }
    }

    private void sendInternalPosRot(Vec3 pos, float yRot, float xRot, boolean onGround) {
        boolean elytra = mc != null && mc.player != null && mc.player.isFallFlying();
        boolean effectiveGround = !elytra && (onGround || noFall.get());
        ensureServerUnsneaked();
        sendingInternal = true;
        lastInternalMoveMs = System.currentTimeMillis();
        try {
            PacketTpEngine.sendPosRot(mc, pos, yRot, xRot, effectiveGround, true);
        } finally {
            sendingInternal = false;
        }
    }

    private void sendInternalStrikePosRot(Vec3 strikePos, Entity target) {
        float[] strikeRot = computeStrikeRot(strikePos, target);
        Rotations.rotate(strikeRot[0], strikeRot[1], 100);
        sendInternalPosRot(strikePos, strikeRot[0], strikeRot[1], SafePathFinder.hasSolidFloor(mc.level, strikePos));
    }

    private Entity findForwardTarget(double range) {
        if (mc.hitResult instanceof EntityHitResult ehr) {
            Entity hit = ehr.getEntity();
            if (isValidTarget(hit) && mc.player.distanceTo(hit) <= range) {
                return hit;
            }
        }

        Vec3 eye = mc.player.getEyePosition();
        Vec3 look = mc.player.getLookAngle().normalize();
        Vec3 end = eye.add(look.scale(range));
        double fovDeg = Math.max(1.0, Math.min(90.0, getEffectiveTargetFov()));
        double cosThreshold = Math.cos(Math.toRadians(fovDeg));
        double boxInflate = fovDeg <= 5.0 ? 0.05 : Math.min(0.45, fovDeg * 0.015);
        double searchInflate = Math.max(2.0, Math.min(range * Math.sin(Math.toRadians(fovDeg)) + 1.5, 24.0));
        AABB searchBox = mc.player.getBoundingBox().expandTowards(look.scale(range)).inflate(searchInflate);

        double rangeSq = range * range;
        Entity best = null;
        double bestScore = Double.MAX_VALUE;

        for (Entity candidate : mc.level.getEntities(mc.player, searchBox, this::isValidTarget)) {
            double distSq = mc.player.distanceToSqr(candidate);
            if (distSq > rangeSq) continue;
            double dist = Math.sqrt(distSq);

            AABB box = candidate.getBoundingBox();
            boolean exactRayHit = box.inflate(boxInflate).clip(eye, end).isPresent();
            Vec3 toCenter = box.getCenter().subtract(eye);
            double len = toCenter.length();
            if (len < 1e-4) continue;
            double cos = toCenter.dot(look) / len;

            if (!exactRayHit && cos < cosThreshold) continue;
            boolean hasLos = mc.player.hasLineOfSight(candidate);
            if (!hasLos && (!walls.get() || dist > wallsRange.get())) continue;

            // Prioritize visible targets first, then smallest angle from crosshair, then distance
            double angleRad = Math.acos(Math.max(-1.0, Math.min(1.0, cos)));
            double score = exactRayHit ? (dist * 0.01) : (angleRad * 100.0 + dist * 0.25);
            if (!hasLos) score += 15.0;
            if (score < bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        return best;
    }

    private boolean isValidTarget(Entity entity) {
        if (entity == null || entity == mc.player || !entity.isAlive() || entity.isSpectator()) return false;
        if (onlyLiving.get() && !(entity instanceof LivingEntity)) return false;
        if (ignoreFriends.get() && entity instanceof Player p && Friends.get().isFriend(p)) return false;
        return true;
    }


    private void recordVisualTrail(List<Vec3> pts, int strikeIndex) {
        if (!PacketTrailRenderer.enabled || pts == null || pts.size() < 2) return;
        visualTrail.clear();
        visualTrail.addAll(pts);
        visualStrikeIndex = strikeIndex;
        visualExpireAtMs = System.currentTimeMillis() + PacketTrailRenderer.durationMs;
    }

    // Rendered globally by PacketTrailRenderer; keep no-op handler unsubscribed to avoid per-frame overhead
    private void onRender3D(Render3DEvent event) {
        // Rendered globally by PacketTrailRenderer for every actual sent packet (prevents duplicate overlapping boxes)
        if (true) return;
        if (!PacketTrailRenderer.enabled || visualTrail.size() < 2) return;
        long now = System.currentTimeMillis();
        boolean active = isSequenceActive();
        if (active) {
            visualExpireAtMs = Math.max(visualExpireAtMs, now + PacketTrailRenderer.durationMs);
        }
        if (now >= visualExpireAtMs) {
            visualTrail.clear();
            return;
        }

        double totalMs = Math.max(100.0, PacketTrailRenderer.durationMs);
        double frac = active ? 1.0 : Math.max(0.0, Math.min(1.0, (visualExpireAtMs - now) / totalMs));
        int lineAlpha = (int) Math.round(235 * frac);
        int sideAlpha = (int) Math.round(45 * frac);
        if (lineAlpha < 8) return;

        Color approachLine = new Color(0, 210, 255, lineAlpha);
        Color approachSide = new Color(0, 210, 255, sideAlpha);
        Color strikeLine = new Color(255, 55, 130, lineAlpha);
        Color strikeSide = new Color(255, 55, 130, Math.min(255, sideAlpha + 25));
        Color returnLine = new Color(80, 255, 150, lineAlpha);
        Color returnSide = new Color(80, 255, 150, sideAlpha);

        for (int i = 0; i < visualTrail.size() - 1; i++) {
            Vec3 a = visualTrail.get(i);
            Vec3 b = visualTrail.get(i + 1);
            Color lc;
            if (i + 1 == visualStrikeIndex) {
                lc = strikeLine;
            } else if (visualStrikeIndex >= 0 && i >= visualStrikeIndex) {
                lc = returnLine;
            } else {
                lc = approachLine;
            }
            event.renderer.line(a.x, a.y + 0.9, a.z, b.x, b.y + 0.9, b.z, lc);
        }

        Vec3 originPos = visualTrail.get(0);
        for (int i = 1; i < visualTrail.size(); i++) {
            Vec3 p = visualTrail.get(i);
            boolean isStrike = (i == visualStrikeIndex);
            boolean isReturn = (visualStrikeIndex >= 0 && i > visualStrikeIndex);
            if (isReturn && i == visualTrail.size() - 1 && p.distanceToSqr(originPos) < 0.04) {
                continue;
            }
            Color lc = isStrike ? strikeLine : (isReturn ? returnLine : approachLine);
            Color sc = isStrike ? strikeSide : (isReturn ? returnSide : approachSide);
            event.renderer.box(
                    p.x - 0.3, p.y, p.z - 0.3,
                    p.x + 0.3, p.y + 1.8, p.z + 0.3,
                    sc, lc, ShapeMode.Both, 0
            );
        }
    }

    @Override
    public String getInfoString() {
        if (lastBoostDist <= 0.0) return null;
        if (!isSequenceActive() && System.currentTimeMillis() - lastBoostAtMs > 3000L) {
            lastBoostDist = 0.0;
            return null;
        }
        return String.format("%.1fm", lastBoostDist);
    }
}