package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.combat.FlightPauseCoordinator;
import com.addon4lert.combat.TargetTrackingHelper;
import com.addon4lert.util.AntiSetbackController;
import com.addon4lert.util.PacketTpEngine;
import com.addon4lert.util.SafePathFinder;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.friends.Friends;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Paper-tuned vertical mace smash module using {@link PacketTpEngine},
 * with optional PaperDirect VClip ceiling-piercing and FOV remote 6-neighbor 3D A* approach/return.
 */
public class MaceSlamModule extends Module {
    private static final double PROBE_INCREMENT = 0.5;
    private static final int RUBBERBAND_BACKOFF_TICKS = 10;
    private static final double SERVER_ATTACK_REACH = 3.85;
    private static final int MAX_REMOTE_TICKS = 80;

    private static final Color TARGET_LINE_COLOR = new Color(255, 70, 170, 235);
    private static final Color TARGET_SIDE_COLOR = new Color(255, 70, 170, 45);
    private static final Color ACTIVE_LINE_COLOR = new Color(80, 230, 255, 240);
    private static final Color ACTIVE_SIDE_COLOR = new Color(80, 230, 255, 55);

    private enum RemotePhase {
        IDLE,
        APPROACHING,
        RETURNING
    }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgFov = settings.createGroup("FOV Target");
    private final SettingGroup sgAutoAttack = settings.createGroup("Auto Attack");
    private final SettingGroup sgVClip = settings.createGroup("VClip");
    private final SettingGroup sgSafety = settings.createGroup("Safety");

    private final Setting<Boolean> paperMultiTick = sgGeneral.add(new BoolSetting.Builder()
            .name("paper-multi-tick")
            .description("Paper-safe mode: hold the attack packet and spread rise/drop packets across ticks to prevent Paper moved-too-quickly setbacks.")
            .defaultValue(true)
            .build());

    private final Setting<Integer> packetsPerTick = sgGeneral.add(new IntSetting.Builder()
            .name("packets-per-tick")
            .description("Maximum vertical movement packets sent per tick in Paper Multi-Tick mode (1-2 is safest on strict Paper servers).")
            .defaultValue(PacketTpEngine.SAFE_CRUISE_PKTS)
            .range(1, 4)
            .sliderRange(1, 4)
            .visible(paperMultiTick::get)
            .build());

    private final Setting<Double> maxHeight = sgGeneral.add(new DoubleSetting.Builder()
            .name("max-height")
            .description("Maximum vertical rise height in blocks when clear headroom (or VClip ceiling opening) is available.")
            .defaultValue(100.0)
            .range(4.0, 250.0)
            .sliderRange(4.0, 150.0)
            .build());

    private final Setting<Boolean> adaptiveHeight = sgGeneral.add(new BoolSetting.Builder()
            .name("adaptive-height")
            .description("Auto-calculate the minimum rise height needed to one-shot the target based on HP, armor, toughness, Protection, Density, and Breach (capped by max-height).")
            .defaultValue(true)
            .build());

    private final Setting<Double> minHeight = sgGeneral.add(new DoubleSetting.Builder()
            .name("min-height")
            .description("Minimum vertical rise height required to trigger the slam.")
            .defaultValue(4.0)
            .range(1.5, 22.0)
            .sliderRange(1.5, 16.0)
            .build());

    private final Setting<Double> maxStep = sgGeneral.add(new DoubleSetting.Builder()
            .name("max-step")
            .description("Maximum vertical displacement per movement packet (4.85m = Paper 4-pkt/tick 19.4m/tick; 7.4m = burst).")
            .defaultValue(PacketTpEngine.SAFE_PAPER_QUAD_STEP)
            .range(2.0, 9.6)
            .sliderRange(3.0, 9.5)
            .build());

    private final Setting<Boolean> emptyPacketPad = sgGeneral.add(new BoolSetting.Builder()
            .name("empty-packet-pad")
            .description("In Instant mode, pad with StatusOnly packets when height > 9.5m (up to 17.0m in 1 tick under Paper's 5-pkt cap).")
            .defaultValue(true)
            .visible(() -> !paperMultiTick.get() && !this.vclipCeiling.get())
            .build());

    private final Setting<Integer> cooldownTicks = sgGeneral.add(new IntSetting.Builder()
            .name("cooldown-ticks")
            .description("Minimum ticks between consecutive mace slam triggers (10+ matches mob hurtTime invulnerability).")
            .defaultValue(10)
            .range(0, 40)
            .sliderRange(0, 20)
            .build());

    private final Setting<Boolean> silentSwing = sgGeneral.add(new BoolSetting.Builder()
            .name("silent-swing")
            .description("Intercept local left-click attack animation when Mace Slam handles the hit (hides client arm-swing).")
            .defaultValue(true)
            .build());

    // --- FOV Remote Target settings ---

    private final Setting<Boolean> fovTarget = sgFov.add(new BoolSetting.Builder()
            .name("fov-target")
            .description("Lock onto a distant target inside your crosshair FOV on left-click, route over via 6-neighbor 3D A*, smash with Mace/VClip, and return.")
            .defaultValue(true)
            .build());

    private final Setting<Double> maxRange = sgFov.add(new DoubleSetting.Builder()
            .name("max-range")
            .description("Maximum FOV target lock distance in blocks.")
            .defaultValue(40.0)
            .range(5.0, 150.0)
            .sliderRange(5.0, 100.0)
            .visible(fovTarget::get)
            .build());

    private final Setting<Double> targetFov = sgFov.add(new DoubleSetting.Builder()
            .name("target-fov")
            .description("Maximum angle (degrees) from crosshair to lock onto a target.")
            .defaultValue(12.0)
            .range(1.0, 90.0)
            .sliderRange(1.0, 45.0)
            .visible(fovTarget::get)
            .build());

    private final Setting<Boolean> throughWalls = sgFov.add(new BoolSetting.Builder()
            .name("through-walls")
            .description("Allow locking onto targets behind walls and routing around them via 6-neighbor 3D A*.")
            .defaultValue(false)
            .visible(fovTarget::get)
            .build());

    private final Setting<Double> approachStep = sgFov.add(new DoubleSetting.Builder()
            .name("approach-step")
            .description("Maximum blocks per orthogonal packet hop when approaching and returning.")
            .defaultValue(PacketTpEngine.SAFE_RECOVER_STEP)
            .range(2.0, 9.5)
            .sliderRange(3.0, 9.5)
            .visible(fovTarget::get)
            .build());

    private final Setting<Integer> approachPacketsPerTick = sgFov.add(new IntSetting.Builder()
            .name("approach-packets-per-tick")
            .description("Orthogonal approach/return hops sent per tick.")
            .defaultValue(PacketTpEngine.SAFE_CRUISE_PKTS)
            .range(1, 4)
            .sliderRange(1, 4)
            .visible(fovTarget::get)
            .build());

    private final Setting<Boolean> returnToOrigin = sgFov.add(new BoolSetting.Builder()
            .name("return-to-origin")
            .description("Route back to your real position via 6-neighbor orthogonal 3D A* after smashing.")
            .defaultValue(true)
            .visible(fovTarget::get)
            .build());

    private final Setting<Boolean> renderTarget = sgFov.add(new BoolSetting.Builder()
            .name("render-target")
            .description("Highlight the currently locked FOV target with a 3D box so you can see who left-click will smash.")
            .defaultValue(true)
            .visible(fovTarget::get)
            .build());

    private final Setting<Boolean> leadPrediction = sgFov.add(new BoolSetting.Builder()
            .name("lead-prediction")
            .description("Predict moving target positions using shared velocity vector + ping lead (improves hits on Bats, Withers, and moving targets).")
            .defaultValue(true)
            .visible(fovTarget::get)
            .build());

    private final Setting<Double> leadScale = sgFov.add(new DoubleSetting.Builder()
            .name("lead-scale")
            .description("Multiplier for velocity-vector lead prediction (1.0 = auto ping + flight time).")
            .defaultValue(1.0)
            .range(0.0, 2.5)
            .sliderRange(0.0, 2.0)
            .visible(() -> fovTarget.get() && leadPrediction.get())
            .build());

    private final Setting<Boolean> midFlightTracking = sgFov.add(new BoolSetting.Builder()
            .name("mid-flight-tracking")
            .description("Dynamically re-route remaining 6-neighbor 3D A* approach hops mid-flight if the target drifts away.")
            .defaultValue(true)
            .visible(fovTarget::get)
            .build());

    private final Setting<Double> repathDrift = sgFov.add(new DoubleSetting.Builder()
            .name("repath-drift")
            .description("Minimum target drift (blocks) required to trigger a mid-flight 3D A* re-route.")
            .defaultValue(2.5)
            .range(1.0, 8.0)
            .sliderRange(1.5, 6.0)
            .visible(() -> fovTarget.get() && midFlightTracking.get())
            .build());

    // --- Auto Attack (Hold Left-Click in FOV) settings ---

    private final Setting<Boolean> autoAttack = sgAutoAttack.add(new BoolSetting.Builder()
            .name("auto-attack")
            .description("Automatically chain Mace Slams on FOV targets while holding left-click.")
            .defaultValue(false)
            .build());

    private final Setting<Double> autoAttackRange = sgAutoAttack.add(new DoubleSetting.Builder()
            .name("auto-attack-range")
            .description("Maximum distance in blocks for Auto Attack to lock onto FOV targets.")
            .defaultValue(25.0)
            .range(3.0, 150.0)
            .sliderRange(3.0, 80.0)
            .visible(autoAttack::get)
            .build());

    private final Setting<Boolean> targetPlayers = sgAutoAttack.add(new BoolSetting.Builder()
            .name("target-players")
            .description("Allow Auto Attack to target players (respects Ignore Friends).")
            .defaultValue(true)
            .visible(autoAttack::get)
            .build());

    private final Setting<Boolean> targetHostile = sgAutoAttack.add(new BoolSetting.Builder()
            .name("target-hostile")
            .description("Allow Auto Attack to target hostile mobs (Zombies, Skeletons, Withers, etc.).")
            .defaultValue(true)
            .visible(autoAttack::get)
            .build());

    private final Setting<Boolean> targetNeutral = sgAutoAttack.add(new BoolSetting.Builder()
            .name("target-neutral")
            .description("Allow Auto Attack to target neutral mobs (Iron Golems, Endermen, Zombified Piglins, Spiders, Wolves, etc.).")
            .defaultValue(true)
            .visible(autoAttack::get)
            .build());

    private final Setting<Boolean> targetPassive = sgAutoAttack.add(new BoolSetting.Builder()
            .name("target-passive")
            .description("Allow Auto Attack to target passive mobs (Villagers, animals, etc.).")
            .defaultValue(false)
            .visible(autoAttack::get)
            .build());

    // --- VClip Ceiling-Piercing settings ---

    private final Setting<Boolean> vclipCeiling = sgVClip.add(new BoolSetting.Builder()
            .name("vclip-ceiling")
            .description("Pierce through solid ceilings using PaperDirect stationary pre-packets + direct vertical jump instead of stopping at overhead blocks.")
            .defaultValue(false)
            .build());

    private final Setting<Integer> vclipPrePackets = sgVClip.add(new IntSetting.Builder()
            .name("vclip-pre-packets")
            .description("Maximum Rot pre-packets per VClip tick (hard-capped at 2 = <=3 move packets/tick, ~16.5m/tick multi-tick ceiling-piercing with 2-packet jitter headroom under Paper's 5-pkt cutoff).")
            .defaultValue(2)
            .range(0, 2)
            .sliderRange(0, 2)
            .visible(vclipCeiling::get)
            .build());

    private final Setting<Boolean> vclipSplitTicks = sgVClip.add(new BoolSetting.Builder()
            .name("vclip-split-ticks")
            .description("Split VClip rise (Tick 1) and drop+attack (Tick 2) across 2 ticks for higher packet budget. Keep off (single-tick) for zero target-walk-away miss risk.")
            .defaultValue(false)
            .visible(vclipCeiling::get)
            .build());

    private final Setting<Boolean> vclipSkipBlocking = sgVClip.add(new BoolSetting.Builder()
            .name("vclip-skip-blocking")
            .description("Skip VClip smash when the target is actively blocking with a shield (prevents self fall damage from a blocked smash).")
            .defaultValue(true)
            .visible(vclipCeiling::get)
            .build());

    private final Setting<Boolean> autoCapVclipHeight = sgVClip.add(new BoolSetting.Builder()
            .name("auto-cap-vclip-height")
            .description("Automatically cap VClip rise height to the safe distance supported by vclip-pre-packets to prevent moved-too-quickly setbacks.")
            .defaultValue(true)
            .visible(vclipCeiling::get)
            .build());

    private final Setting<Boolean> useOffset = sgVClip.add(new BoolSetting.Builder()
            .name("use-offset")
            .description("Send a tiny post-smash micro-offset (onGround=false) after VClip attacks to prevent fall damage on packet hiccups.")
            .defaultValue(true)
            .visible(vclipCeiling::get)
            .build());

    private final Setting<Double> offsetHorizontal = sgVClip.add(new DoubleSetting.Builder()
            .name("offset-horizontal")
            .description("Horizontal micro-offset applied after VClip smash.")
            .defaultValue(0.05)
            .range(0.0, 0.99)
            .sliderRange(0.0, 0.5)
            .visible(() -> vclipCeiling.get() && useOffset.get())
            .build());

    private final Setting<Double> offsetY = sgVClip.add(new DoubleSetting.Builder()
            .name("offset-y")
            .description("Vertical micro-offset applied after VClip smash (0.01 recommended to prevent fall death).")
            .defaultValue(0.01)
            .range(0.0, 0.99)
            .sliderRange(0.0, 0.25)
            .visible(() -> vclipCeiling.get() && useOffset.get())
            .build());

    // --- Safety settings ---

    private final Setting<Integer> maxHoldTicks = sgSafety.add(new IntSetting.Builder()
            .name("max-hold-ticks")
            .description("Maximum ticks to hold an in-progress multi-tick mace sequence before aborting and resyncing.")
            .defaultValue(15)
            .range(3, 60)
            .sliderRange(5, 30)
            .visible(paperMultiTick::get)
            .build());

    private final Setting<Boolean> ignoreFriends = sgSafety.add(new BoolSetting.Builder()
            .name("ignore-friends")
            .description("Do not trigger mace slam when attacking Meteor Friends.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> pauseFlight = sgSafety.add(new BoolSetting.Builder()
            .name("pause-flight")
            .description("Temporarily disable Meteor Flight Anti-Kick drop during active mace sequences without turning off Flight.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> debugLog = sgSafety.add(new BoolSetting.Builder()
            .name("debug-log")
            .description("Print chat diagnostics when Mace Slam triggers, scales height, or backs off after a Paper setback.")
            .defaultValue(false)
            .build());

    private final Deque<Vec3> pendingWaypoints = new ArrayDeque<>();
    private final Deque<Vec3> remoteHops = new ArrayDeque<>();
    private final List<Vec3> savedOutboundHops = new ArrayList<>();
    private final Runnable setbackListener = this::onUnifiedSetback;

    private int pendingTargetId = -1;
    private Vec3 lastServerPos = null;
    private int holdElapsedTicks = 0;
    private boolean pendingPostInstantSync = false;
    private boolean sendingInternal = false;
    private int cooldownRemaining = 0;
    private int rubberbandCooldown = 0;
    private double lastSlamHeight = 0.0;
    private long lastDebugMs = 0L;

    // Multi-Tick Ceiling-Piercing VClip state (strictly <= 5 move packets/tick: <= 4 Rot + 1 Pos -> ~20m/tick)
    private boolean pendingVClipDrop = false;
    private int pendingVClipTargetId = -1;
    private Vec3 pendingVClipOrigin = null;
    private Vec3 pendingVClipApex = null;
    private double pendingVClipRise = 0.0;
    private int pendingVClipPreCount = 0;
    private final Deque<Vec3> vclipUpQueue = new ArrayDeque<>();
    private final Deque<Vec3> vclipDownQueue = new ArrayDeque<>();
    private boolean pendingReturnAfterStrike = false;
    private boolean pendingDeferredRemoteStrike = false;
    private boolean executingRemoteStrike = false;
    private Vec3 deferredStrikePos = null;

    // FOV Remote Strike state
    private RemotePhase remotePhase = RemotePhase.IDLE;
    private int remoteTargetId = -1;
    private int remoteElapsedTicks = 0;
    private Vec3 remotePlannedAnchor = null;
    private int remoteRepathCount = 0;
    private final TargetTrackingHelper.VelocityTracker velocityTracker = new TargetTrackingHelper.VelocityTracker();
    private boolean wasAttackDown = false;
    private boolean pendingFallResetBeforeReturn = false;
    private LivingEntity lockedPreviewTarget = null;

    // Per-tick headroom cache
    private long cachedHeadroomGameTime = Long.MIN_VALUE;
    private double cachedHeadroomX = Double.NaN;
    private double cachedHeadroomY = Double.NaN;
    private double cachedHeadroomZ = Double.NaN;
    private double cachedHeadroomMaxRise = 0.0;
    private double cachedHeadroomValue = 0.0;

    private static volatile MaceSlamModule cachedInstance;

    public MaceSlamModule() {
        super(Addon4lert.CATEGORY_COMBAT, "mace-slam",
                "Paper-tuned vertical mace smash module with FOV 3D A* remote strike, VClip ceiling piercing, multi-tick pacing, and setback protection.");
        cachedInstance = this;
    }

    /**
     * Called by MinecraftMaceInterceptMixin to suppress vanilla left-click swing animation
     * whenever Mace Slam is actively handling or locked onto a target.
     */
    public static boolean isSequenceActiveStatic() {
        MaceSlamModule inst = cachedInstance;
        return inst != null && inst.isActive() && (inst.isAnySequenceActive() || inst.pendingPostInstantSync);
    }

    public static boolean shouldInterceptLocalAttack() {
        MaceSlamModule inst = cachedInstance;
        if (inst == null || !inst.isActive() || !inst.silentSwing.get()) return false;
        if (inst.mc == null || inst.mc.player == null || inst.mc.level == null) return false;
        if (inst.mc.gui.screen() != null) return false;
        if (!inst.mc.player.getMainHandItem().is(Items.MACE)) return false;
        if (inst.isAnySequenceActive()) return true;
        if (inst.autoAttack.get()) {
            return inst.lockedPreviewTarget != null && inst.lockedPreviewTarget.isAlive();
        }
        if (inst.fovTarget.get() && inst.lockedPreviewTarget != null && inst.lockedPreviewTarget.isAlive()) {
            return true;
        }
        return inst.mc.hitResult instanceof EntityHitResult ehr
                && ehr.getEntity() instanceof LivingEntity le && le.isAlive();
    }

    @Override
    public void onActivate() {
        resetState();
        PacketTpEngine.registerSetbackListener(setbackListener);
    }

    @Override
    public void onDeactivate() {
        PacketTpEngine.unregisterSetbackListener(setbackListener);
        abortSequence("deactivated", false);
        resetState();
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        resetState();
    }

    private void resetState() {
        pendingWaypoints.clear();
        remoteHops.clear();
        savedOutboundHops.clear();
        pendingTargetId = -1;
        lastServerPos = null;
        holdElapsedTicks = 0;
        pendingPostInstantSync = false;
        sendingInternal = false;
        cooldownRemaining = 0;
        rubberbandCooldown = 0;
        lastSlamHeight = 0.0;
        lastDebugMs = 0L;
        clearPendingVClipState();
        remotePhase = RemotePhase.IDLE;
        remoteTargetId = -1;
        remoteElapsedTicks = 0;
        remotePlannedAnchor = null;
        remoteRepathCount = 0;
        velocityTracker.reset();
        pendingReturnAfterStrike = false;
        pendingDeferredRemoteStrike = false;
        executingRemoteStrike = false;
        deferredStrikePos = null;
        wasAttackDown = false;
        pendingFallResetBeforeReturn = false;
        lockedPreviewTarget = null;
        cachedHeadroomGameTime = Long.MIN_VALUE;
        FlightPauseCoordinator.setMaceActive(false);
    }

    private void clearPendingVClipState() {
        pendingVClipDrop = false;
        pendingVClipTargetId = -1;
        pendingVClipOrigin = null;
        pendingVClipApex = null;
        pendingVClipRise = 0.0;
        pendingVClipPreCount = 0;
        vclipUpQueue.clear();
        vclipDownQueue.clear();
    }

    private boolean isAnySequenceActive() {
        return !pendingWaypoints.isEmpty() || pendingVClipDrop || pendingDeferredRemoteStrike || executingRemoteStrike || remotePhase != RemotePhase.IDLE;
    }

    private void logDebug(String fmt, Object... args) {
        if (!debugLog.get()) return;
        long now = System.currentTimeMillis();
        if (now - lastDebugMs < 350L) return;
        lastDebugMs = now;
        info(fmt, args);
    }

    private void logDebugCritical(String fmt, Object... args) {
        if (!debugLog.get()) return;
        info("[v1.73] " + fmt, args);
    }

    private static String fmtPos(Vec3 p) {
        if (p == null) return "null";
        return String.format("(%.1f,%.2f,%.1f)", p.x, p.y, p.z);
    }

    private void onUnifiedSetback() {
        if (!isActive()) return;
        if (isAnySequenceActive() || pendingPostInstantSync) {
            Vec3 srv = AntiSetbackController.getLastObservedSetbackServerPos();
            Vec3 live = mc != null && mc.player != null ? mc.player.position() : null;
            logDebugCritical("SETBACK phase=%s wp=%d remHops=%d def=%s postSync=%s last=%s srv=%s live=%s",
                    remotePhase, pendingWaypoints.size(), remoteHops.size(),
                    pendingDeferredRemoteStrike, pendingPostInstantSync,
                    fmtPos(lastServerPos), fmtPos(srv), fmtPos(live));
        }
        abortSequence("server setback", false);
        clearPendingVClipState();
        remoteHops.clear();
        savedOutboundHops.clear();
        remotePhase = RemotePhase.IDLE;
        remoteTargetId = -1;
        remoteElapsedTicks = 0;
        pendingReturnAfterStrike = false;
        pendingDeferredRemoteStrike = false;
        executingRemoteStrike = false;
        deferredStrikePos = null;
        rubberbandCooldown = Math.max(rubberbandCooldown, RUBBERBAND_BACKOFF_TICKS);
    }

    @EventHandler
    private void onTickPre(TickEvent.Pre event) {
        boolean busy = isAnySequenceActive() || pendingPostInstantSync;
        FlightPauseCoordinator.setMaceActive(pauseFlight.get() && busy);
        if (pauseFlight.get() && busy) {
            FlightPauseCoordinator.maintainHover(mc);
        }
        if (busy) {
            PacketTpEngine.suppressVanillaMoveThisTick();
        }
    }

    @EventHandler
    private void onTickPost(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) {
            resetState();
            return;
        }

        boolean attackDown = mc.options.keyAttack.isDown() && mc.gui.screen() == null;
        boolean attackPressed = attackDown && !wasAttackDown;
        wasAttackDown = attackDown;

        // Refresh FOV target preview whenever holding a mace
        if ((fovTarget.get() || autoAttack.get()) && mc.player.getMainHandItem().is(Items.MACE)) {
            if (remoteTargetId != -1 && isAnySequenceActive()) {
                Entity e = mc.level.getEntity(remoteTargetId);
                lockedPreviewTarget = (e instanceof LivingEntity le && le.isAlive()) ? le : null;
            } else {
                double previewRange = autoAttack.get()
                        ? (fovTarget.get() ? Math.max(maxRange.get(), autoAttackRange.get()) : autoAttackRange.get())
                        : maxRange.get();
                lockedPreviewTarget = findFovTarget(previewRange, autoAttack.get());
            }
            if (lockedPreviewTarget != null) {
                velocityTracker.update(lockedPreviewTarget);
            }
        } else {
            lockedPreviewTarget = null;
            velocityTracker.reset();
        }

        if (pendingPostInstantSync) {
            pendingPostInstantSync = false;
            Vec3 base = lastServerPos != null ? lastServerPos : mc.player.position();
            if (PacketTpEngine.isPlayerBoxClear(mc, base.x, base.y + 0.06, base.z)) {
                sendingInternal = true;
                try {
                    PacketTpEngine.sendPos(mc, new Vec3(base.x, base.y + 0.06, base.z), false);
                } finally {
                    sendingInternal = false;
                }
            }
            sendRealPositionSync(mc.player.position());
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
        }

        if (rubberbandCooldown > 0) {
            rubberbandCooldown--;
            return;
        }

        if (PacketTpEngine.isInSetbackBackoff()) {
            if (!pendingWaypoints.isEmpty() || pendingTargetId != -1) {
                abortSequence("global setback backoff", false);
            }
            if (pendingVClipDrop) {
                clearPendingVClipState();
            }
            if (remotePhase != RemotePhase.IDLE) {
                remoteHops.clear();
                remotePhase = RemotePhase.IDLE;
                remoteTargetId = -1;
                pendingReturnAfterStrike = false;
            }
            return;
        }

        // 0. Execute deferred remote strike on a clean tick after FOV Approach finished
        if (pendingDeferredRemoteStrike) {
            pendingDeferredRemoteStrike = false;
            Vec3 strikeAt = deferredStrikePos;
            deferredStrikePos = null;
            Entity e = remoteTargetId != -1 ? mc.level.getEntity(remoteTargetId) : null;
            if (strikeAt != null && e instanceof LivingEntity target && target.isAlive()) {
                double dist = distanceFromEyeToEntityBox(strikeAt, mc.player.getEyeHeight(), target);
                if (dist <= SERVER_ATTACK_REACH) {
                    executeRemoteStrikeAt(strikeAt, target, returnToOrigin.get());
                } else if (dist <= 7.5 && remoteElapsedTicks < MAX_REMOTE_TICKS - 10) {
                    Vec3 catchPos = findBestStrikePosNear(strikeAt, target.position(), target);
                    if (catchPos != null) {
                        double cStep = getSafeMultiPacketStep(approachStep.get(), approachPacketsPerTick.get());
                        List<Vec3> tail = SafePathFinder.findOrthogonalHops(mc, strikeAt, catchPos, cStep, 16, 600, true);
                        if (!tail.isEmpty() && tail.size() <= 4) {
                            for (Vec3 wp : tail) {
                                remoteHops.addLast(wp);
                                savedOutboundHops.add(wp);
                            }
                            remotePhase = RemotePhase.APPROACHING;
                            return;
                        }
                    }
                    beginRemoteReturn("target left reach before strike tick");
                } else {
                    beginRemoteReturn("target left reach before strike tick");
                }
            } else {
                beginRemoteReturn("target left reach before strike tick");
            }
            return;
        }

        // 1. Complete Tick 2 of 2-Tick Split VClip (drop from apex + attack)
        if (pendingVClipDrop) {
            executePendingVClipDrop();
            return;
        }

        // 2. Advance active Paper Multi-Tick vertical sequence
        if (!pendingWaypoints.isEmpty()) {
            holdElapsedTicks++;
            if (holdElapsedTicks > maxHoldTicks.get()) {
                abortSequence("max-hold-ticks exceeded", true);
                return;
            }

            if (!mc.player.getMainHandItem().is(Items.MACE)
                    || mc.player.isInWater() || mc.player.isInLava()
                    || mc.player.isFallFlying() || mc.player.isPassenger()) {
                abortSequence("unsafe state or swapped off mace", true);
                return;
            }

            int budget = Math.min(Math.max(1, packetsPerTick.get()), PacketTpEngine.getRemainingTickMoveSlots());
            if (budget <= 0) return;
            PacketTpEngine.suppressVanillaMoveThisTick();
            sendingInternal = true;
            try {
                for (int i = 0; i < budget && !pendingWaypoints.isEmpty(); i++) {
                    Vec3 wp = pendingWaypoints.pollFirst();
                    boolean isFinalDrop = pendingWaypoints.isEmpty();
                    if (isFinalDrop && pendingTargetId != -1) {
                        Entity aimTarget = mc.level.getEntity(pendingTargetId);
                        if (aimTarget != null) {
                            float[] aim = computeAimAngles(wp, aimTarget);
                            PacketTpEngine.sendPosRot(mc, wp, aim[0], aim[1], false);
                        } else {
                            PacketTpEngine.sendPos(mc, wp, false);
                        }
                    } else {
                        PacketTpEngine.sendPos(mc, wp, false);
                    }
                    lastServerPos = wp;
                }

                if (pendingWaypoints.isEmpty()) {
                    dispatchHeldAttackAndResync("completed");
                }
            } finally {
                sendingInternal = false;
            }
            return;
        }

        // 3. Advance FOV Remote Approach / Return sequence
        if (remotePhase != RemotePhase.IDLE) {
            tickRemoteSequence();
            return;
        }

        if (cooldownRemaining > 0) {
            cooldownRemaining--;
            return;
        }

        // Yield to active EndermanDodge silent-blink before starting any new Mace Slam sequence
        if (EndermanDodgeModule.isDodgeBusyStatic()) {
            return;
        }

        // 4a. Auto Attack: hold left-click to chain Mace Slams on matching FOV targets within auto-attack-range
        if (autoAttack.get() && attackDown
                && mc.player.getMainHandItem().is(Items.MACE)
                && !mc.player.isInWater() && !mc.player.isInLava()
                && !mc.player.isFallFlying() && !mc.player.isPassenger()) {
            LivingEntity target = findFovTarget(autoAttackRange.get(), true);
            if (target != null && target.isAlive() && target.hurtTime <= 1) {
                startRemoteFovStrike(target);
                return;
            }
        }

        // 4b. Manual click: handle FOV remote targets (and point-blank targets when silentSwing intercepts vanilla click)
        if (attackPressed
                && mc.player.getMainHandItem().is(Items.MACE)
                && !mc.player.isInWater() && !mc.player.isInLava()
                && !mc.player.isFallFlying() && !mc.player.isPassenger()) {
            if (silentSwing.get() && mc.hitResult instanceof EntityHitResult ehr
                    && ehr.getEntity() instanceof LivingEntity directTarget
                    && directTarget.isAlive() && directTarget != mc.player) {
                if (!(ignoreFriends.get() && directTarget instanceof Player p && Friends.get().isFriend(p))
                        && directTarget.hurtTime <= 1) {
                    executeRemoteStrikeAt(mc.player.position(), directTarget, false);
                    return;
                }
            }
            if (fovTarget.get() && !(mc.hitResult instanceof EntityHitResult)) {
                LivingEntity target = lockedPreviewTarget != null ? lockedPreviewTarget : findFovTarget(maxRange.get(), false);
                if (target != null && target.isAlive() && target.hurtTime <= 1) {
                    startRemoteFovStrike(target);
                }
            }
        }
    }

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        if ((!fovTarget.get() && !autoAttack.get()) || !renderTarget.get()) return;
        if (mc == null || mc.player == null || mc.level == null) return;
        if (!mc.player.getMainHandItem().is(Items.MACE)) return;
        LivingEntity target = lockedPreviewTarget;
        if (target == null || !target.isAlive()) return;

        AABB box = target.getBoundingBox();
        boolean active = isAnySequenceActive() && target.getId() == remoteTargetId;
        Color line = active ? ACTIVE_LINE_COLOR : TARGET_LINE_COLOR;
        Color side = active ? ACTIVE_SIDE_COLOR : TARGET_SIDE_COLOR;
        event.renderer.box(
                box.minX, box.minY, box.minZ,
                box.maxX, box.maxY, box.maxZ,
                side, line, ShapeMode.Both, 0
        );
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    private void onPacketSend(PacketEvent.Send event) {
        // Suppress ALL non-PacketTpEngine movement packets (Pos, PosRot, Rot, StatusOnly) + sprint/sneak mid-sequence,
        // even while sendingInternal is true for our own ServerboundAttackPacket (prevents other mods/modules from
        // injecting a foreign live-pos move packet on attack, which caused slotsLeft=0 and moved-wrongly setbacks).
        if (isAnySequenceActive() || pendingPostInstantSync || sendingInternal) {
            if (event.packet instanceof ServerboundMovePlayerPacket) {
                if (PacketTpEngine.isSendingInternalMove() || PacketTpEngine.isTeleportConfirmMovePacket(event.packet)) {
                    return;
                }
                event.cancel();
                return;
            }
            if (!PacketTpEngine.isSendingInternalSprint()
                    && event.packet instanceof ServerboundPlayerCommandPacket cmd
                    && cmd.getAction() == ServerboundPlayerCommandPacket.Action.START_SPRINTING) {
                event.cancel();
                return;
            }
            if (!PacketTpEngine.isSendingInternalShift()
                    && event.packet instanceof ServerboundPlayerInputPacket inputPkt
                    && inputPkt.input().shift()) {
                event.cancel();
                return;
            }
        }

        if (sendingInternal || PacketTpEngine.isSendingInternalMove()
                || PacketTpEngine.isSendingInternalShift()
                || PacketTpEngine.isSendingInternalSprint()) {
            return;
        }

        if (!(event.packet instanceof ServerboundAttackPacket attackPacket)) return;
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) return;
        if (cooldownRemaining > 0 || rubberbandCooldown > 0 || PacketTpEngine.isInSetbackBackoff()
                || isAnySequenceActive() || EndermanDodgeModule.isDodgeBusyStatic()) {
            return;
        }

        if (!mc.player.getMainHandItem().is(Items.MACE)) return;
        if (mc.player.isInWater() || mc.player.isInLava() || mc.player.isFallFlying() || mc.player.isPassenger()) {
            return;
        }

        Entity entity = mc.level.getEntity(attackPacket.entityId());
        if (!(entity instanceof LivingEntity target) || !target.isAlive() || target == mc.player) return;
        if (ignoreFriends.get() && target instanceof Player p && Friends.get().isFriend(p)) return;
        if (target.hurtTime > 1) return;

        double targetMin = minHeight.get();
        double targetMax = Math.max(targetMin, maxHeight.get());
        if (adaptiveHeight.get()) {
            targetMax = computeAdaptiveRiseHeight(target, mc.player.getMainHandItem(), targetMin, targetMax);
        }

        Vec3 origin = mc.player.position();

        if (pauseFlight.get()) {
            FlightPauseCoordinator.setMaceActive(true);
        }

        // --- VClip Ceiling-Piercing Path ---
        if (vclipCeiling.get()) {
            handleVClipAttack(event, attackPacket, target, origin, targetMin, targetMax);
            if (!isAnySequenceActive() && !pendingPostInstantSync) {
                FlightPauseCoordinator.setMaceActive(false);
            }
            return;
        }

        // --- Standard Clear-Headroom Path ---
        handleStandardSlamAttack(event, attackPacket, target, origin, targetMin, targetMax, false);
        if (!isAnySequenceActive() && !pendingPostInstantSync) {
            FlightPauseCoordinator.setMaceActive(false);
        }
    }

    // ==================== FOV Remote Strike (6-Neighbor 3D A*) ====================

    private void startRemoteFovStrike(LivingEntity target) {
        Vec3 origin = mc.player.position();
        double currentDist = distanceFromEyeToEntityBox(origin, mc.player.getEyeHeight(), target);

        // Already within melee reach: strike immediately without approach hops
        if (currentDist <= SERVER_ATTACK_REACH - 0.3) {
            executeRemoteStrikeAt(origin, target, false);
            return;
        }

        double step = getSafeMultiPacketStep(approachStep.get(), approachPacketsPerTick.get());
        double estTicks = Math.min(4.5, Math.max(1.0,
                origin.distanceTo(target.position()) / Math.max(2.0, step * Math.max(1, approachPacketsPerTick.get())) + 1.0));
        Vec3 leadOff = predictMaceTargetOffset(target, estTicks);
        Vec3 predictedTargetPos = target.position().add(leadOff);

        Vec3 strikePos = findBestStrikePosNear(origin, predictedTargetPos, target);
        if (strikePos == null) {
            strikePos = findBestStrikePosNear(origin, target.position(), target);
        }
        if (strikePos == null) {
            logDebug("Skipped [FOV]: no clear strike spot near %s.", target.getName().getString());
            return;
        }

        int rad = Math.max(24, (int) Math.ceil(origin.distanceTo(strikePos)) + 10);
        int nodes = Math.min(6000, Math.max(1200, rad * 45));
        List<Vec3> path = SafePathFinder.findOrthogonalHops(mc, origin, strikePos, step, rad, nodes, true);
        if (path.isEmpty() || !isPathSegmentsClear(origin, path, step)) {
            logDebug("Skipped [FOV]: 3D A* path blocked to %s (%.1fm).",
                    target.getName().getString(), origin.distanceTo(target.position()));
            return;
        }

        remoteHops.clear();
        savedOutboundHops.clear();
        savedOutboundHops.add(origin);
        for (Vec3 wp : path) {
            remoteHops.addLast(wp);
            savedOutboundHops.add(wp);
        }
        remotePhase = RemotePhase.APPROACHING;
        remoteTargetId = target.getId();
        if (pauseFlight.get()) {
            FlightPauseCoordinator.setMaceActive(true);
        }
        remoteElapsedTicks = 0;
        remotePlannedAnchor = predictedTargetPos;
        remoteRepathCount = 0;
        lastServerPos = origin;
        cooldownRemaining = cooldownTicks.get();
        logDebugCritical("APPROACH [3D A*]: %d hops (%.1fm) from=%s to=%s -> %s (slots=%d)",
                remoteHops.size(), origin.distanceTo(strikePos), fmtPos(origin), fmtPos(strikePos),
                target.getName().getString(), PacketTpEngine.getRemainingTickMoveSlots());
    }

    private void tickRemoteSequence() {
        remoteElapsedTicks++;
        if (remoteElapsedTicks > MAX_REMOTE_TICKS) {
            logDebug("Aborted [FOV]: max remote ticks exceeded.");
            finishRemoteToOriginOrAbort(false);
            return;
        }

        if (remotePhase == RemotePhase.APPROACHING) {
            if (!mc.player.getMainHandItem().is(Items.MACE)
                    || mc.player.isInWater() || mc.player.isInLava()
                    || mc.player.isFallFlying() || mc.player.isPassenger()) {
                beginRemoteReturn("unsafe state or swapped off mace");
                return;
            }

            Entity e = mc.level.getEntity(remoteTargetId);
            if (!(e instanceof LivingEntity target) || !target.isAlive()) {
                beginRemoteReturn("target died during approach");
                return;
            }

            velocityTracker.update(target);

            // Shared Mid-Flight Tracking: re-plan remaining 6-neighbor 3D A* hops if target drifted
            if (midFlightTracking.get() && remoteHops.size() > 1 && lastServerPos != null) {
                double remTicks = Math.min(4.0, Math.max(1.0,
                        remoteHops.size() / (double) Math.max(1, approachPacketsPerTick.get()) + 1.0));
                Vec3 predPos = target.position().add(predictMaceTargetOffset(target, remTicks));
                double effDrift = TargetTrackingHelper.adaptiveDriftThreshold(repathDrift.get(), remoteHops.size());
                if (TargetTrackingHelper.shouldMidFlightRepath(remotePlannedAnchor, predPos, effDrift, remoteRepathCount, 5)) {
                    Vec3 newStrike = findBestStrikePosNear(lastServerPos, predPos, target);
                    if (newStrike != null) {
                        double step = getSafeMultiPacketStep(approachStep.get(), approachPacketsPerTick.get());
                        int rad = Math.max(20, (int) Math.ceil(lastServerPos.distanceTo(newStrike)) + 8);
                        List<Vec3> replanned = SafePathFinder.findOrthogonalHops(
                                mc, lastServerPos, newStrike, step, rad, 1200, true);
                        if (!replanned.isEmpty() && replanned.size() <= 32 && isPathSegmentsClear(lastServerPos, replanned, step)) {
                            remoteHops.clear();
                            for (Vec3 wp : replanned) {
                                remoteHops.addLast(wp);
                                savedOutboundHops.add(wp);
                            }
                            remotePlannedAnchor = predPos;
                            remoteRepathCount++;
                            logDebug("FOV Mid-flight repath #%d (%d hops) -> %s",
                                    remoteRepathCount, replanned.size(), target.getName().getString());
                        }
                    }
                }
            }

            int budget = Math.min(Math.max(1, approachPacketsPerTick.get()), PacketTpEngine.getRemainingTickMoveSlots());
            if (budget <= 0) return;

            PacketTpEngine.suppressVanillaMoveThisTick();
            sendingInternal = true;
            Vec3 tickStartPos = lastServerPos != null ? lastServerPos : mc.player.position();
            int sentThisTick = 0;
            try {
                while (sentThisTick < budget && !remoteHops.isEmpty()) {
                    Vec3 peek = remoteHops.peekFirst();
                    if (peek == null) break;
                    Vec3 prevPos = lastServerPos != null ? lastServerPos : tickStartPos;
                    if (sentThisTick > 0 && !fitsTickBudget(tickStartPos, peek, sentThisTick + 1)) {
                        break;
                    }
                    if (!PacketTpEngine.isPlayerBoxClear(mc, peek.x, peek.y, peek.z)
                            || !SafePathFinder.isPathCompletelyClear(mc, prevPos, peek)) {
                        remoteHops.clear();
                        break;
                    }
                    remoteHops.pollFirst();
                    if (!mc.player.isFallFlying() && peek.y < prevPos.y - 0.05) {
                        PacketTpEngine.sendPos(mc, peek, true);
                    } else {
                        PacketTpEngine.sendPosAutoGround(mc, peek);
                    }
                    lastServerPos = peek;
                    sentThisTick++;
                }
            } finally {
                sendingInternal = false;
            }

            logDebugCritical("APPROACH-TICK sent=%d rem=%d last=%s slotsLeft=%d",
                    sentThisTick, remoteHops.size(), fmtPos(lastServerPos), PacketTpEngine.getRemainingTickMoveSlots());

            if (remoteHops.isEmpty()) {
                Vec3 serverPos = lastServerPos != null ? lastServerPos : mc.player.position();
                double dist = distanceFromEyeToEntityBox(serverPos, mc.player.getEyeHeight(), target);
                if (dist <= SERVER_ATTACK_REACH) {
                    remotePhase = RemotePhase.IDLE;
                    pendingDeferredRemoteStrike = true;
                    deferredStrikePos = serverPos;
                } else if (dist <= 12.0 && remoteElapsedTicks < MAX_REMOTE_TICKS - 10) {
                    // Target walked slightly away during approach: re-plan a short catch-up tail
                    Vec3 newStrike = findBestStrikePosNear(serverPos, target.position().add(predictMaceTargetOffset(target, 1.0)), target);
                    if (newStrike != null) {
                        List<Vec3> tail = SafePathFinder.findOrthogonalHops(
                                mc, serverPos, newStrike, getSafeMultiPacketStep(approachStep.get(), approachPacketsPerTick.get()), 20, 800, true);
                        if (!tail.isEmpty()) {
                            for (Vec3 wp : tail) remoteHops.addLast(wp);
                            return;
                        }
                    }
                    beginRemoteReturn("target moved out of reach");
                } else {
                    beginRemoteReturn("target moved too far");
                }
            }
            return;
        }

        if (remotePhase == RemotePhase.RETURNING) {
            Vec3 livePos = mc.player.position();
            if (remoteHops.isEmpty()) {
                finishRemoteToOriginOrAbort(true);
                return;
            }

            int maxRetPkts = remoteElapsedTicks <= 1 ? 1 : Math.max(1, approachPacketsPerTick.get());
            int budget = Math.min(maxRetPkts, PacketTpEngine.getRemainingTickMoveSlots());
            if (budget <= 0) return;

            pendingFallResetBeforeReturn = false;
            PacketTpEngine.suppressVanillaMoveThisTick();
            sendingInternal = true;
            Vec3 retTickStart = lastServerPos != null ? lastServerPos : livePos;
            int retSent = 0;
            try {
                while (retSent < budget && !remoteHops.isEmpty()) {
                    Vec3 peek = remoteHops.peekFirst();
                    if (peek == null) break;
                    Vec3 prevPos = lastServerPos != null ? lastServerPos : retTickStart;
                    if (retSent > 0 && !fitsTickBudget(retTickStart, peek, retSent + 1)) {
                        break;
                    }
                    if (!PacketTpEngine.isPlayerBoxClear(mc, peek.x, peek.y, peek.z)) {
                        remoteHops.pollFirst();
                        continue;
                    }
                    remoteHops.pollFirst();
                    if (!mc.player.isFallFlying()) {
                        PacketTpEngine.sendPos(mc, peek, true);
                    } else {
                        PacketTpEngine.sendPosAutoGround(mc, peek);
                    }
                    lastServerPos = peek;
                    retSent++;
                }
            } finally {
                sendingInternal = false;
            }

            if (remoteHops.isEmpty()) {
                // If player moved > 0.6m while returning, append a clean orthogonal final leg (never diagonal jump!)
                if (lastServerPos != null && lastServerPos.distanceTo(livePos) > 0.6 && remoteElapsedTicks < MAX_REMOTE_TICKS - 5) {
                    double retStep = getSafeMultiPacketStep(approachStep.get(), approachPacketsPerTick.get());
                    List<Vec3> tail = SafePathFinder.findOrthogonalHops(
                            mc, lastServerPos, livePos, retStep, 24, 800, true);
                    if (!tail.isEmpty() && isPathSegmentsClear(lastServerPos, tail, retStep)) {
                        for (Vec3 wp : tail) remoteHops.addLast(wp);
                        return;
                    }
                }
                logDebugCritical("RETURN-DONE last=%s live=%s", fmtPos(lastServerPos), fmtPos(livePos));
                finishRemoteToOriginOrAbort(true);
            }
        }
    }

    private void executeRemoteStrikeAt(Vec3 strikePos, LivingEntity target, boolean shouldReturnAfter) {
        double targetMin = minHeight.get();
        double targetMax = Math.max(targetMin, maxHeight.get());
        if (adaptiveHeight.get()) {
            targetMax = computeAdaptiveRiseHeight(target, mc.player.getMainHandItem(), targetMin, targetMax);
        }

        pendingReturnAfterStrike = shouldReturnAfter;
        remoteTargetId = target.getId();
        executingRemoteStrike = true;
        if (pauseFlight.get()) {
            FlightPauseCoordinator.setMaceActive(true);
        }
        try {
            if (vclipCeiling.get()) {
                boolean started = executeRemoteVClipStrike(strikePos, target, targetMin, targetMax);
                if (!started) {
                    // Fallback: normal swing at strikePos if VClip couldn't find an opening or target is blocking
                    sendDirectAttackPacket(target.getId());
                    if (shouldReturnAfter) {
                        beginRemoteReturn("vclip fallback normal hit");
                    } else {
                        finishRemoteToOriginOrAbort(false);
                    }
                }
                return;
            }

            // Standard headroom slam at strikePos
            boolean started = handleStandardSlamAttack(null, new ServerboundAttackPacket(target.getId()),
                    target, strikePos, targetMin, targetMax, true);
            if (!started) {
                sendDirectAttackPacket(target.getId());
                if (shouldReturnAfter) {
                    beginRemoteReturn("headroom fallback normal hit");
                } else {
                    finishRemoteToOriginOrAbort(false);
                }
            }
        } finally {
            executingRemoteStrike = false;
            if (!isAnySequenceActive() && !pendingPostInstantSync) {
                FlightPauseCoordinator.setMaceActive(false);
            }
        }
    }

    private boolean executeRemoteVClipStrike(Vec3 strikePos, LivingEntity target, double targetMin, double targetMax) {
        if (target.hurtTime > 1) {
            logDebug("Skipped [FOV-VClip]: target %s in hurtTime=%d (avoids self fall damage).",
                    target.getName().getString(), target.hurtTime);
            return false;
        }
        double eyeDist = distanceFromEyeToEntityBox(strikePos, mc.player.getEyeHeight(), target);
        if (eyeDist > 3.60) {
            logDebug("Skipped [FOV-VClip]: reach %.2fm > 3.6m.", eyeDist);
            return false;
        }
        if (vclipSkipBlocking.get() && target.isBlocking()) {
            logDebug("Skipped [FOV-VClip]: target %s is blocking.", target.getName().getString());
            return false;
        }

        double effectiveMax = targetMax;
        // Jitter-proof Paper pacing: 9.5m/tick with 1 Rot + 1 Pos (2 pkts/tick) survives 2-tick coalescing:
        // 2 ticks = 4 pkts (<= 5) and (19.0m)^2 = 361 <= 400. With 0 Rot (1 pkt/tick), cap at 6.8m ((13.6m)^2 = 185 <= 200).
        int effectiveMaxPre = Math.min(2, Math.max(0, vclipPrePackets.get()));
        double maxHopPerTick = effectiveMaxPre >= 1 ? 9.5 : 6.8;
        double rise = findVClipRiseHeight(strikePos, targetMin, effectiveMax);
        if (rise < targetMin) {
            logDebug("Skipped [FOV-VClip]: no safe opening between %.1fm and %.1fm above strike spot.", targetMin, targetMax);
            return false;
        }

        Vec3 apex = new Vec3(strikePos.x, strikePos.y + rise, strikePos.z);
        lastSlamHeight = rise;
        cooldownRemaining = cooldownTicks.get();

        // Single-tick VClip: skip redundant post-smash micro-offset when returning immediately (keeps total move pkts <= 3)
        boolean send1TickOffset = useOffset.get() && !pendingReturnAfterStrike;
        int max1TickRot = send1TickOffset ? Math.min(1, effectiveMaxPre) : Math.min(2, effectiveMaxPre);
        double max1TickRise = Math.sqrt((max1TickRot + 1) * 90.0);
        boolean useMultiTick = vclipSplitTicks.get() || rise > max1TickRise;

        if (useMultiTick) {
            if (!startMultiTickVClip(target.getId(), strikePos, apex, rise, maxHopPerTick, effectiveMaxPre)) {
                return false;
            }
            logDebug("Triggered [FOV-VClip-Multi] rise=%.1fm (up=%d, down=%d, <=%.1fm/tick) -> %s",
                    rise, vclipUpQueue.size() + 1, vclipDownQueue.size(), maxHopPerTick, target.getName().getString());
            return true;
        }

        int preCount = Math.min(max1TickRot, computeVClipRotPackets(rise));
        int slotsBefore = PacketTpEngine.getRemainingTickMoveSlots();
        PacketTpEngine.suppressVanillaMoveThisTick();
        sendingInternal = true;
        try {
            float[] aim = computeAimAngles(strikePos, target);
            for (int i = 0; i < preCount; i++) {
                PacketTpEngine.sendLookOnly(mc, aim[0], aim[1], false);
            }
            PacketTpEngine.sendPosRot(mc, apex, aim[0], aim[1], false);
            PacketTpEngine.sendPosRot(mc, strikePos, aim[0], aim[1], false);
            mc.getConnection().send(new ServerboundAttackPacket(target.getId()));
            Vec3 finalPos = strikePos;
            if (send1TickOffset) {
                Vec3 offsetHome = findSafeMicroOffset(strikePos);
                PacketTpEngine.sendPosRot(mc, offsetHome, aim[0], aim[1], false);
                finalPos = offsetHome;
            }
            lastServerPos = finalPos;
            logDebugCritical("STRIKE [FOV-VClip-1Tick] %.1fm (rotPre=%d, slots=%d->%d) pos=%s -> %s",
                    rise, preCount, slotsBefore, PacketTpEngine.getRemainingTickMoveSlots(), fmtPos(strikePos),
                    target.getName().getString());
        } finally {
            sendingInternal = false;
        }

        if (pendingReturnAfterStrike) {
            pendingFallResetBeforeReturn = true;
            beginRemoteReturn("completed FOV VClip smash");
        } else {
            pendingPostInstantSync = true;
            remoteTargetId = -1;
        }
        return true;
    }

    private void beginRemoteReturn(String reason) {
        pendingReturnAfterStrike = false;
        Vec3 from = lastServerPos != null ? lastServerPos : mc.player.position();
        Vec3 livePos = mc.player.position();

        if (!returnToOrigin.get()) {
            if (lastServerPos != null && mc.player != null) {
                mc.player.setPos(lastServerPos.x, lastServerPos.y, lastServerPos.z);
                mc.player.setDeltaMovement(Vec3.ZERO);
                mc.player.resetFallDistance();
            }
            finishRemoteToOriginOrAbort(false);
            return;
        }
        if (from.distanceToSqr(livePos) < 0.36 && SafePathFinder.isPathCompletelyClear(mc, from, livePos)) {
            finishRemoteToOriginOrAbort(true);
            return;
        }

        double step = getSafeMultiPacketStep(approachStep.get(), approachPacketsPerTick.get());
        int rad = Math.max(24, (int) Math.ceil(from.distanceTo(livePos)) + 10);
        int nodes = Math.min(6000, Math.max(1200, rad * 45));
        List<Vec3> retPath = SafePathFinder.findOrthogonalHops(mc, from, livePos, step, rad, nodes, true);
        if (retPath.isEmpty() && savedOutboundHops.size() >= 2) {
            // Fallback: reverse the exact clear outbound hops back to origin (matching SpearKineticModule)
            List<Vec3> reversed = new ArrayList<>();
            for (int i = savedOutboundHops.size() - 2; i >= 0; i--) {
                reversed.add(savedOutboundHops.get(i));
            }
            Vec3 origAnchor = savedOutboundHops.get(0);
            if (origAnchor.distanceTo(livePos) > 0.6) {
                List<Vec3> tail = SafePathFinder.findOrthogonalHops(mc, origAnchor, livePos, step, 24, 800, true);
                reversed.addAll(tail);
            }
            retPath = reversed;
        }
        if (retPath.isEmpty()) {
            logDebug("FOV Return (%s): 3D A* return blocked, resyncing.", reason);
            finishRemoteToOriginOrAbort(true);
            return;
        }

        remoteHops.clear();
        for (Vec3 wp : retPath) remoteHops.addLast(wp);
        remotePhase = RemotePhase.RETURNING;
        remoteElapsedTicks = 0;
        logDebugCritical("RETURN (%s): %d hops from=%s -> live=%s (fallReset=%s)",
                reason, remoteHops.size(), fmtPos(from), fmtPos(livePos), pendingFallResetBeforeReturn);
    }

    private void finishRemoteToOriginOrAbort(boolean syncRealPos) {
        remoteHops.clear();
        savedOutboundHops.clear();
        remotePhase = RemotePhase.IDLE;
        remoteTargetId = -1;
        remoteElapsedTicks = 0;
        pendingReturnAfterStrike = false;
        if (syncRealPos) {
            sendRealPositionSync(lastServerPos);
        }
        lastServerPos = null;
        if (mc != null) {
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
        }
        FlightPauseCoordinator.setMaceActive(false);
    }

    private void sendDirectAttackPacket(int targetId) {
        if (mc == null || mc.getConnection() == null) return;
        boolean prev = sendingInternal;
        sendingInternal = true;
        try {
            Entity t = mc.level != null ? mc.level.getEntity(targetId) : null;
            if (t != null) {
                sendAimLookAt(lastServerPos != null ? lastServerPos : mc.player.position(), t, true);
            }
            mc.getConnection().send(new ServerboundAttackPacket(targetId));
        } finally {
            sendingInternal = prev;
        }
    }

    private LivingEntity findFovTarget(double range, boolean applyAutoFilter) {
        if (mc == null || mc.player == null || mc.level == null) return null;

        Vec3 eye = mc.player.getEyePosition();
        Vec3 look = mc.player.getLookAngle().normalize();
        Vec3 end = eye.add(look.scale(range));
        double fovDeg = Math.max(1.0, Math.min(90.0, targetFov.get()));
        double cosThreshold = Math.cos(Math.toRadians(fovDeg));
        double boxInflate = fovDeg <= 5.0 ? 0.08 : Math.min(0.45, fovDeg * 0.015);
        double searchInflate = Math.max(2.0, Math.min(range * Math.sin(Math.toRadians(fovDeg)) + 1.5, 24.0));
        AABB searchBox = mc.player.getBoundingBox().expandTowards(look.scale(range)).inflate(searchInflate);

        double rangeSq = range * range;
        LivingEntity best = null;
        double bestScore = Double.MAX_VALUE;

        for (Entity candidate : mc.level.getEntities(mc.player, searchBox,
                e -> isValidFovTarget(e, applyAutoFilter))) {
            if (!(candidate instanceof LivingEntity living)) continue;
            double distSq = mc.player.distanceToSqr(living);
            if (distSq > rangeSq) continue;
            double dist = Math.sqrt(distSq);

            AABB box = living.getBoundingBox();
            boolean exactRayHit = box.inflate(boxInflate).clip(eye, end).isPresent();
            Vec3 toCenter = box.getCenter().subtract(eye);
            double len = toCenter.length();
            if (len < 1e-4) continue;
            double cos = toCenter.dot(look) / len;

            if (!exactRayHit && cos < cosThreshold) continue;
            boolean hasLos = mc.player.hasLineOfSight(living);
            if (!hasLos && !throughWalls.get()) continue;

            double angleRad = Math.acos(Math.max(-1.0, Math.min(1.0, cos)));
            double score = exactRayHit ? (dist * 0.01) : (angleRad * 100.0 + dist * 0.25);
            if (!hasLos) score += 15.0;
            if (score < bestScore) {
                bestScore = score;
                best = living;
            }
        }
        return best;
    }

    private boolean isValidFovTarget(Entity entity, boolean applyAutoFilter) {
        if (!(entity instanceof LivingEntity living)) return false;
        if (living == mc.player || !living.isAlive() || living.isSpectator()) return false;
        if (ignoreFriends.get() && living instanceof Player p && Friends.get().isFriend(p)) return false;
        if (applyAutoFilter && !matchesAutoAttackEntityFilter(living)) return false;
        return true;
    }

    private boolean matchesAutoAttackEntityFilter(LivingEntity living) {
        if (living instanceof Player) {
            return targetPlayers.get();
        }
        if (living instanceof NeutralMob) {
            return targetNeutral.get();
        }
        if (living instanceof Enemy || living.getType().getCategory() == MobCategory.MONSTER) {
            return targetHostile.get();
        }
        return targetPassive.get();
    }

    /**
     * Picks a clear standing/air position within attack reach of {@code target}, preferring
     * solid-floor spots facing {@code origin}.
     */
    private Vec3 predictMaceTargetOffset(Entity target, double extraTicks) {
        if (!leadPrediction.get() || target == null) return Vec3.ZERO;
        Vec3 vel = velocityTracker.getTurnDampedVelocity(target);
        return TargetTrackingHelper.predictOffset(
                mc, target, vel, extraTicks, leadScale.get(), TargetTrackingHelper.DEFAULT_MAX_LEAD_DISP);
    }

    private Vec3 findBestStrikePosNear(Vec3 origin, Vec3 anchorPos, LivingEntity target) {
        Vec3 tPos = anchorPos != null ? anchorPos : target.position();
        Vec3 toOrigin = origin.subtract(tPos);
        Vec3 tgtVel = velocityTracker.getTurnDampedVelocity(target);
        double velHorizSq = tgtVel.x * tgtVel.x + tgtVel.z * tgtVel.z;
        double horizLen = Math.hypot(toOrigin.x, toOrigin.z);
        double dirX = horizLen > 1e-3 ? toOrigin.x / horizLen : 1.0;
        double dirZ = horizLen > 1e-3 ? toOrigin.z / horizLen : 0.0;
        if (velHorizSq > 0.0025) {
            // Bias approach angle toward the target's incoming velocity vector (0.8-1.2m intercept pocket)
            double vLen = Math.sqrt(velHorizSq);
            double vx = tgtVel.x / vLen;
            double vz = tgtVel.z / vLen;
            double bx = dirX * 0.45 + vx * 0.55;
            double bz = dirZ * 0.45 + vz * 0.55;
            double bLen = Math.hypot(bx, bz);
            if (bLen > 1e-3) {
                dirX = bx / bLen;
                dirZ = bz / bLen;
            }
        }

        // Adapt strike radius to target hitbox width (prefer outside hostile melee reach ~1.8m while staying within player attack reach)
        double halfW = Math.max(0.3, target.getBbWidth() * 0.5);
        double[] radii = {halfW + 2.15, halfW + 1.85, halfW + 2.4, halfW + 1.5, halfW + 1.0, halfW + 0.65};
        double[] angles = {0.0, 45.0, -45.0, 90.0, -90.0, 135.0, -135.0, 180.0};
        double baseFloorY = Math.floor(tPos.y);
        double[] yCandidates = Math.abs(tPos.y - baseFloorY) > 0.02
                ? new double[]{tPos.y, baseFloorY, baseFloorY + 1.0, baseFloorY - 1.0, baseFloorY + 2.0}
                : new double[]{baseFloorY, baseFloorY + 1.0, baseFloorY - 1.0, baseFloorY + 2.0};
        double reqHeadroom = vclipCeiling.get() ? 0.0 : minHeight.get();

        Vec3 solidNoHeadroomFallback = null;
        Vec3 airFallback = null;
        Vec3 shift = tPos.subtract(target.position());
        AABB predBox = target.getBoundingBox().move(shift);

        for (double r : radii) {
            for (double deg : angles) {
                double rad = Math.toRadians(deg);
                double cos = Math.cos(rad);
                double sin = Math.sin(rad);
                double rx = dirX * cos - dirZ * sin;
                double rz = dirX * sin + dirZ * cos;
                double cx = tPos.x + rx * r;
                double cz = tPos.z + rz * r;

                for (double cy : yCandidates) {
                    Vec3 cand = new Vec3(cx, cy, cz);
                    if (distanceFromEyeToBox(cand, mc.player.getEyeHeight(), predBox) > SERVER_ATTACK_REACH - 0.35) {
                        continue;
                    }
                    if (!PacketTpEngine.isPlayerBoxClear(mc, cx, cy, cz)) continue;
                    BlockPos feetPos = BlockPos.containing(cx, cy + 0.05, cz);
                    if (isHazardBlock(mc.level.getBlockState(feetPos))
                            || isHazardBlock(mc.level.getBlockState(feetPos.above()))) {
                        continue;
                    }
                    boolean hasHeadroom = reqHeadroom <= 0.0 || measureClearHeadroom(cand, reqHeadroom) >= reqHeadroom;
                    if (SafePathFinder.hasSolidFloor(mc.level, cand)) {
                        if (hasHeadroom) return cand;
                        if (solidNoHeadroomFallback == null) solidNoHeadroomFallback = cand;
                    } else if (airFallback == null && hasHeadroom) {
                        airFallback = cand;
                    }
                }
            }
        }
        return airFallback != null ? airFallback : solidNoHeadroomFallback;
    }

    // ==================== Standard & VClip Vertical Slam ====================

    private boolean handleStandardSlamAttack(PacketEvent.Send event, ServerboundAttackPacket attackPacket,
                                             LivingEntity target, Vec3 origin, double targetMin, double targetMax,
                                             boolean isRemote) {
        double safeHeight = getCachedClearHeadroom(origin, targetMax);
        if (safeHeight < targetMin) {
            logDebug("Skipped: headroom %.1fm < min %.1fm.", safeHeight, targetMin);
            return false;
        }

        double step = Math.min(9.6, Math.max(2.0, maxStep.get()));

        if (paperMultiTick.get() && !(isRemote && PacketTpEngine.getRemainingTickMoveSlots() >= 4)) {
            double safeMultiStep = getSafeMultiPacketStep(step, packetsPerTick.get());
            int hops = (int) Math.ceil(safeHeight / safeMultiStep);
            double actualStep = safeHeight / hops;
            lastSlamHeight = safeHeight;
            cooldownRemaining = cooldownTicks.get();
            if (event != null) event.cancel();
            pendingWaypoints.clear();
            for (int i = 1; i <= hops; i++) {
                pendingWaypoints.addLast(new Vec3(origin.x, origin.y + actualStep * i, origin.z));
            }
            for (int i = hops - 1; i >= 1; i--) {
                pendingWaypoints.addLast(new Vec3(origin.x, origin.y + actualStep * i, origin.z));
            }
            pendingWaypoints.addLast(new Vec3(origin.x, origin.y + 0.05, origin.z));
            pendingTargetId = attackPacket.entityId();
            lastServerPos = origin;
            holdElapsedTicks = 0;
            return true;
        }

        // Instant burst mode (single tick): strictly stay <= 5 move packets/tick (never trigger i > 5 reset!)
        int slots = PacketTpEngine.getRemainingTickMoveSlots();
        if (slots < 2) {
            logDebug("Skipped [Instant]: only %d move slot(s) left this tick.", slots);
            return false;
        }
        PacketTpEngine.suppressVanillaMoveThisTick();

        double instantCap;
        if (!isRemote && slots >= 5 && emptyPacketPad.get()) {
            instantCap = 17.0; // StatusOnly pad + h/2 + h + h/2 + 0 = 5 pkts (distSq <= 289 < 300)
        } else if (slots >= 4) {
            instantCap = Math.min(13.5, Math.max(9.5, step * 2.0)); // +h/2, +h, +h/2, 0 = 4 pkts (1-slot safety margin)
        } else {
            instantCap = Math.min(9.5, step); // +h, 0 = 2 pkts
        }
        double instantHeight = Math.min(safeHeight, instantCap);
        if (instantHeight < targetMin) {
            logDebug("Skipped [Instant]: clamped height %.1fm < min %.1fm.", instantHeight, targetMin);
            return false;
        }

        lastSlamHeight = instantHeight;
        cooldownRemaining = cooldownTicks.get();
        sendingInternal = true;
        try {
            if (instantHeight <= Math.min(9.5, step)) {
                PacketTpEngine.sendPos(mc, new Vec3(origin.x, origin.y + instantHeight, origin.z), false);
                float[] aim1 = computeAimAngles(origin, target);
                PacketTpEngine.sendPosRot(mc, origin, aim1[0], aim1[1], false);
            } else if (slots >= 5 && emptyPacketPad.get() && instantHeight > 13.6) {
                PacketTpEngine.sendStatusPad(mc, false);
                PacketTpEngine.sendPos(mc, new Vec3(origin.x, origin.y + instantHeight * 0.5, origin.z), false);
                PacketTpEngine.sendPos(mc, new Vec3(origin.x, origin.y + instantHeight, origin.z), false);
                PacketTpEngine.sendPos(mc, new Vec3(origin.x, origin.y + instantHeight * 0.5, origin.z), false);
                float[] aim2 = computeAimAngles(origin, target);
                PacketTpEngine.sendPosRot(mc, origin, aim2[0], aim2[1], false);
            } else {
                double half = instantHeight * 0.5;
                PacketTpEngine.sendPos(mc, new Vec3(origin.x, origin.y + half, origin.z), false);
                PacketTpEngine.sendPos(mc, new Vec3(origin.x, origin.y + instantHeight, origin.z), false);
                PacketTpEngine.sendPos(mc, new Vec3(origin.x, origin.y + half, origin.z), false);
                float[] aim3 = computeAimAngles(origin, target);
                PacketTpEngine.sendPosRot(mc, origin, aim3[0], aim3[1], false);
            }
            if (isRemote) {
                mc.getConnection().send(attackPacket);
            }
            lastServerPos = origin;
            logDebugCritical("STRIKE [Instant] %.1fm remote=%s pos=%s slotsBefore=%d slotsLeft=%d -> %s",
                    instantHeight, isRemote, fmtPos(origin), slots, PacketTpEngine.getRemainingTickMoveSlots(),
                    target.getName().getString());
        } finally {
            sendingInternal = false;
        }

        if (isRemote && pendingReturnAfterStrike) {
            pendingFallResetBeforeReturn = true;
            beginRemoteReturn("completed FOV Instant smash");
        } else {
            pendingPostInstantSync = true;
        }
        return true;
    }

    /**
     * Executes PaperDirect VClip ceiling-piercing mace smash with pre-hit safety guards
     * to prevent missed-hit self fall damage.
     */
    private void handleVClipAttack(PacketEvent.Send event, ServerboundAttackPacket attackPacket,
                                   LivingEntity target, Vec3 origin, double targetMin, double targetMax) {
        double eyeDist = distanceFromEyeToEntityBox(origin, mc.player.getEyeHeight(), target);
        if (eyeDist > SERVER_ATTACK_REACH) {
            logDebug("Skipped [VClip]: target reach %.2fm > %.1fm.", eyeDist, SERVER_ATTACK_REACH);
            return;
        }
        if (vclipSkipBlocking.get() && target.isBlocking()) {
            logDebug("Skipped [VClip]: target %s is blocking (avoiding self fall damage).", target.getName().getString());
            return;
        }

        double effectiveMax = targetMax;
        // Jitter-proof Paper pacing: 9.5m/tick with 1 Rot + 1 Pos (2 pkts/tick) survives 2-tick coalescing:
        // 2 ticks = 4 pkts (<= 5) and (19.0m)^2 = 361 <= 400. With 0 Rot (1 pkt/tick), cap at 6.8m ((13.6m)^2 = 185 <= 200).
        int effectiveMaxPre = Math.min(2, Math.max(0, vclipPrePackets.get()));
        double maxHopPerTick = effectiveMaxPre >= 1 ? 9.5 : 6.8;
        double rise = findVClipRiseHeight(origin, targetMin, effectiveMax);
        if (rise < targetMin) {
            logDebug("Skipped [VClip]: no safe 2-block opening found between %.1fm and %.1fm.", targetMin, targetMax);
            return;
        }

        int extraOffset = useOffset.get() ? 1 : 0;
        Vec3 apex = new Vec3(origin.x, origin.y + rise, origin.z);
        lastSlamHeight = rise;
        cooldownRemaining = cooldownTicks.get();

        int max1TickRot = useOffset.get() ? Math.min(2, effectiveMaxPre) : Math.min(3, effectiveMaxPre);
        double max1TickRise = Math.sqrt((max1TickRot + 1) * 90.0);
        boolean useMultiTick = vclipSplitTicks.get() || rise > max1TickRise;

        if (useMultiTick) {
            event.cancel();
            if (startMultiTickVClip(attackPacket.entityId(), origin, apex, rise, maxHopPerTick, effectiveMaxPre)) {
                logDebug("Triggered [VClip-Multi] rise=%.1fm (up=%d, down=%d, <=%.1fm/tick) -> %s",
                        rise, vclipUpQueue.size() + 1, vclipDownQueue.size(), maxHopPerTick, target.getName().getString());
            }
            return;
        }

        int preCount = Math.min(max1TickRot, computeVClipRotPackets(rise));
        // Single-Tick VClip: <=2-3 Rot pre-packets + UP + DOWN + Attack + optional micro-offset (total <= 5 move pkts)
        event.cancel();
        PacketTpEngine.suppressVanillaMoveThisTick();
        sendingInternal = true;
        try {
            float[] aim = computeAimAngles(origin, target);
            for (int i = 0; i < preCount; i++) {
                PacketTpEngine.sendLookOnly(mc, aim[0], aim[1], false);
            }
            PacketTpEngine.sendPosRot(mc, apex, aim[0], aim[1], false);
            PacketTpEngine.sendPosRot(mc, origin, aim[0], aim[1], false);
            mc.getConnection().send(new ServerboundAttackPacket(target.getId()));
            Vec3 finalPos = origin;
            if (useOffset.get()) {
                Vec3 offsetHome = findSafeMicroOffset(origin);
                PacketTpEngine.sendPosRot(mc, offsetHome, aim[0], aim[1], false);
                mc.player.setPos(offsetHome.x, offsetHome.y, offsetHome.z);
                finalPos = offsetHome;
            }
            lastServerPos = finalPos;
            pendingPostInstantSync = true;
            logDebug("Triggered [VClip-1Tick] %.1fm (rotPre=%d, total=%d) -> %s",
                    rise, preCount, preCount + 2 + extraOffset, target.getName().getString());
        } finally {
            sendingInternal = false;
        }
    }

    /**
     * Builds ceiling-piercing vertical waypoints from {@code start} to {@code end} with each hop {@code <= maxHop}.
     * Intermediate stops automatically nudge within +/-3.0m to land inside a clear 2-block air pocket (zero moved-wrongly).
     */
    private List<Vec3> buildVClipVerticalWaypoints(Vec3 start, Vec3 end, double maxHop) {
        List<Vec3> pts = new ArrayList<>();
        double totalDy = end.y - start.y;
        double absDy = Math.abs(totalDy);
        if (absDy < 0.05) {
            pts.add(end);
            return pts;
        }
        int steps = Math.max(1, (int) Math.ceil(absDy / Math.max(4.0, maxHop)));
        double prevY = start.y;
        for (int i = 1; i < steps; i++) {
            double idealY = start.y + totalDy * ((double) i / steps);
            double chosenY = idealY;
            if (!PacketTpEngine.isPlayerBoxClear(mc, start.x, idealY, start.z)) {
                boolean found = false;
                for (double off = 0.5; off <= 3.0; off += 0.5) {
                    double upCand = idealY + off;
                    if (Math.abs(upCand - prevY) <= maxHop && PacketTpEngine.isPlayerBoxClear(mc, start.x, upCand, start.z)) {
                        chosenY = upCand;
                        found = true;
                        break;
                    }
                    double dnCand = idealY - off;
                    if (Math.abs(dnCand - prevY) <= maxHop && PacketTpEngine.isPlayerBoxClear(mc, start.x, dnCand, start.z)) {
                        chosenY = dnCand;
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    // Skip unlandable solid core if next waypoint stays within maxHop
                    if (Math.abs(end.y - prevY) <= maxHop) break;
                }
            }
            pts.add(new Vec3(start.x, chosenY, start.z));
            prevY = chosenY;
        }
        pts.add(end);
        return pts;
    }

    /**
     * Starts a Paper-safe multi-tick VClip sequence: <= 4 Rot + 1 Pos = 5 move packets/tick (~20m/tick),
     * piercing solid ceilings while accumulating full fallDistance across downward ticks without hitting Paper's i > 5 reset.
     */
    private boolean startMultiTickVClip(int targetId, Vec3 origin, Vec3 apex, double rise,
                                        double maxHopPerTick, int maxRotPerTick) {
        clearPendingVClipState();
        double downHopMax = maxHopPerTick;
        List<Vec3> upPts = buildVClipVerticalWaypoints(origin, apex, maxHopPerTick);
        List<Vec3> downPts = buildVClipVerticalWaypoints(apex, origin, downHopMax);
        if (upPts.isEmpty() || downPts.isEmpty()) return false;

        vclipUpQueue.addAll(upPts);
        vclipDownQueue.addAll(downPts);

        // Immediately send Tick 1 (first UP hop)
        Vec3 firstUp = vclipUpQueue.pollFirst();
        if (firstUp == null) return false;
        double hopDist = Math.abs(firstUp.y - origin.y);
        int minJitterRot = (maxRotPerTick >= 1 && hopDist > 6.8) ? 1 : 0;
        int rotCount = Math.max(minJitterRot, Math.min(maxRotPerTick, computeVClipRotPackets(hopDist)));

        PacketTpEngine.suppressVanillaMoveThisTick();
        sendingInternal = true;
        try {
            float curYaw = mc.player.getYRot();
            float curPitch = mc.player.getXRot();
            for (int i = 0; i < rotCount; i++) {
                PacketTpEngine.sendLookOnly(mc, curYaw, curPitch, false);
            }
            PacketTpEngine.sendPos(mc, firstUp, false);
            lastServerPos = firstUp;
        } finally {
            sendingInternal = false;
        }

        pendingVClipDrop = true;
        pendingVClipTargetId = targetId;
        pendingVClipOrigin = origin;
        pendingVClipApex = apex;
        pendingVClipRise = rise;
        pendingVClipPreCount = maxRotPerTick;
        return true;
    }

    /**
     * Advances Multi-Tick VClip one safe <=20m hop per tick (strictly <= 5 move packets/tick):
     * climbs remaining UP hops to apex, then descends DOWN hops (accumulating fallDistance with onGround=false),
     * and on the final landing hop verifies target reach/blocking before sending the smash attack.
     */
    private void executePendingVClipDrop() {
        if (pendingVClipOrigin == null || pendingVClipApex == null || mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) {
            clearPendingVClipState();
            pendingReturnAfterStrike = false;
            return;
        }

        int maxRotPerTick = Math.min(2, Math.max(0, pendingVClipPreCount));
        Vec3 curPos = lastServerPos != null ? lastServerPos : pendingVClipOrigin;

        // Phase 1: remaining UP ceiling-piercing hops (1 hop/tick, <= 4 Rot + 1 Pos = 5 move pkts)
        if (!vclipUpQueue.isEmpty()) {
            Vec3 nextUp = vclipUpQueue.pollFirst();
            if (nextUp != null) {
                double hopDist = Math.abs(nextUp.y - curPos.y);
                int minJitterRot = (maxRotPerTick >= 1 && hopDist > 6.8) ? 1 : 0;
                int rotCount = Math.max(minJitterRot, Math.min(maxRotPerTick, computeVClipRotPackets(hopDist)));
                PacketTpEngine.suppressVanillaMoveThisTick();
                sendingInternal = true;
                try {
                    float curYaw = mc.player.getYRot();
                    float curPitch = mc.player.getXRot();
                    for (int i = 0; i < rotCount; i++) {
                        PacketTpEngine.sendLookOnly(mc, curYaw, curPitch, false);
                    }
                    PacketTpEngine.sendPos(mc, nextUp, false);
                    lastServerPos = nextUp;
                } finally {
                    sendingInternal = false;
                }
            }
            return;
        }

        // Phase 2: intermediate DOWN hops (accumulates full fallDistance with onGround=false, <= 3-5 move pkts/tick)
        // Gently steers XZ toward live target position so flying mobs (e.g. Wither) stay directly beneath us on landing.
        if (vclipDownQueue.size() > 1) {
            Vec3 nextDown = vclipDownQueue.pollFirst();
            if (nextDown != null) {
                Entity liveEnt = mc.level.getEntity(pendingVClipTargetId);
                if (liveEnt instanceof LivingEntity liveTgt && liveTgt.isAlive()) {
                    double dx = liveTgt.getX() - curPos.x;
                    double dz = liveTgt.getZ() - curPos.z;
                    double hDist = Math.hypot(dx, dz);
                    double maxStep3D = maxRotPerTick >= 1 ? 9.5 : 6.8;
                    double dy = nextDown.y - curPos.y;
                    double maxHorizAllowed = Math.sqrt(Math.max(0.0, maxStep3D * maxStep3D - dy * dy));
                    double nudge = Math.min(4.0, Math.min(hDist, maxHorizAllowed));
                    if (hDist > 0.25 && nudge > 0.1) {
                        Vec3 steered = new Vec3(
                                curPos.x + (dx / hDist) * nudge,
                                nextDown.y,
                                curPos.z + (dz / hDist) * nudge
                        );
                        if (PacketTpEngine.isPlayerBoxClear(mc, steered.x, steered.y, steered.z)) {
                            nextDown = steered;
                        }
                    }
                }
                double hopDist = curPos.distanceTo(nextDown);
                int minJitterRot = (maxRotPerTick >= 1 && hopDist > 6.8) ? 1 : 0;
                int rotCount = Math.max(minJitterRot, Math.min(maxRotPerTick, computeVClipRotPackets(hopDist)));
                PacketTpEngine.suppressVanillaMoveThisTick();
                sendingInternal = true;
                try {
                    float curYaw = mc.player.getYRot();
                    float curPitch = mc.player.getXRot();
                    for (int i = 0; i < rotCount; i++) {
                        PacketTpEngine.sendLookOnly(mc, curYaw, curPitch, false);
                    }
                    PacketTpEngine.sendPos(mc, nextDown, false);
                    lastServerPos = nextDown;
                } finally {
                    sendingInternal = false;
                }
            }
            return;
        }

        // Phase 3: final landing hop + smash attack
        int targetId = pendingVClipTargetId;
        Vec3 origin = pendingVClipOrigin;
        double rise = pendingVClipRise;
        boolean shouldReturn = pendingReturnAfterStrike;
        Vec3 finalLanding = vclipDownQueue.pollFirst();
        if (finalLanding == null) finalLanding = origin;
        clearPendingVClipState();

        if (!mc.player.getMainHandItem().is(Items.MACE)
                || mc.player.isInWater() || mc.player.isInLava()
                || mc.player.isFallFlying() || mc.player.isPassenger()) {
            logDebug("Aborted [VClip-Multi] drop: unsafe state or swapped off mace (avoided self fall damage).");
            if (shouldReturn) {
                beginRemoteReturn("vclip drop aborted: unsafe state");
            } else {
                pendingReturnAfterStrike = false;
                PacketTpEngine.restoreServerShiftIfNeeded(mc);
            }
            return;
        }

        Entity entity = mc.level.getEntity(targetId);
        if (!(entity instanceof LivingEntity target) || !target.isAlive()) {
            logDebug("Aborted [VClip-Multi] drop: target no longer alive (avoided self fall damage).");
            if (shouldReturn) {
                beginRemoteReturn("vclip drop aborted: target dead");
            } else {
                pendingReturnAfterStrike = false;
                PacketTpEngine.restoreServerShiftIfNeeded(mc);
            }
            return;
        }

        // Skip post-smash micro-offset when immediately returning (avoids 4th move packet triggering Paper i>5 setback back to finalLanding).
        // When staying in place with useOffset=true, cap finalRotMax=1 so (1 Rot + finalLanding + offsetHome) stays <= 3 move packets.
        boolean sendMicroOffset = useOffset.get() && !shouldReturn;
        int finalRotMax = Math.min(1, maxRotPerTick);
        double maxFinalJump = finalRotMax >= 1 ? 9.5 : 6.8;

        // Live target tracking on final landing hop (like SpearKinetic's refineFinalStrikeHop):
        // re-align landing spot to target's current position if it drifted during VClip ascent/descent.
        double origDist = distanceFromEyeToEntityBox(finalLanding, mc.player.getEyeHeight(), target);
        if (origDist > 2.6 || origDist > SERVER_ATTACK_REACH) {
            Vec3 liveSpot = findBestStrikePosNear(finalLanding, target.position(), target);
            if (liveSpot != null
                    && curPos.distanceTo(liveSpot) <= maxFinalJump
                    && distanceFromEyeToEntityBox(liveSpot, mc.player.getEyeHeight(), target) <= SERVER_ATTACK_REACH) {
                finalLanding = liveSpot;
            }
        }

        double dist = distanceFromEyeToEntityBox(finalLanding, mc.player.getEyeHeight(), target);
        if (dist > SERVER_ATTACK_REACH) {
            logDebug("Aborted [VClip-Multi] drop: target moved out of reach (%.2fm > %.1fm, avoided self fall damage).",
                    dist, SERVER_ATTACK_REACH);
            if (shouldReturn) {
                beginRemoteReturn("vclip drop aborted: out of reach");
            } else {
                pendingReturnAfterStrike = false;
                PacketTpEngine.restoreServerShiftIfNeeded(mc);
            }
            return;
        }

        if (vclipSkipBlocking.get() && target.isBlocking()) {
            logDebug("Aborted [VClip-Multi] drop: target raised shield (avoided self fall damage).");
            if (shouldReturn) {
                beginRemoteReturn("vclip drop aborted: blocking");
            } else {
                pendingReturnAfterStrike = false;
                PacketTpEngine.restoreServerShiftIfNeeded(mc);
            }
            return;
        }

        double finalHopDist = curPos.distanceTo(finalLanding);
        int minFinalJitterRot = (finalRotMax >= 1 && finalHopDist > 6.8) ? 1 : 0;
        int rotCount = Math.max(minFinalJitterRot, Math.min(finalRotMax, computeVClipRotPackets(finalHopDist)));

        PacketTpEngine.suppressVanillaMoveThisTick();
        sendingInternal = true;
        try {
            float[] aim = computeAimAngles(finalLanding, target);
            for (int i = 0; i < rotCount; i++) {
                PacketTpEngine.sendLookOnly(mc, aim[0], aim[1], false);
            }
            PacketTpEngine.sendPosRot(mc, finalLanding, aim[0], aim[1], false);
            mc.getConnection().send(new ServerboundAttackPacket(targetId));
            Vec3 finalPos = finalLanding;
            if (sendMicroOffset) {
                Vec3 offsetHome = findSafeMicroOffset(finalLanding);
                PacketTpEngine.sendPosRot(mc, offsetHome, aim[0], aim[1], false);
                mc.player.setPos(offsetHome.x, offsetHome.y, offsetHome.z);
                finalPos = offsetHome;
            }
            lastServerPos = finalPos;
            logDebug("Completed [VClip-Multi] drop %.1fm (finalRot=%d) -> %s", rise, rotCount, target.getName().getString());
        } finally {
            sendingInternal = false;
        }

        if (shouldReturn) {
            pendingFallResetBeforeReturn = true;
            beginRemoteReturn("completed FOV Multi-Tick VClip smash");
        } else {
            pendingPostInstantSync = true;
        }
    }

    /**
     * Scans top-down from {@code maxRise} to {@code minRise} to find the highest safe 2-block-tall
     * open pocket above {@code origin}, allowing solid ceilings/floors in between.
     */
    private Vec3 findSafeMicroOffset(Vec3 base) {
        double dx = offsetHorizontal.get();
        double dy = offsetY.get();
        Vec3[] candidates = new Vec3[] {
                base.add( dx, dy,  0.0),
                base.add(-dx, dy,  0.0),
                base.add(0.0, dy,   dx),
                base.add(0.0, dy,  -dx),
                base.add( dx, dy,   dx),
                base.add(-dx, dy,  -dx),
                base.add(-dx, dy,   dx),
                base.add( dx, dy,  -dx)
        };
        for (Vec3 cand : candidates) {
            if (PacketTpEngine.isPlayerBoxClear(mc, cand.x, cand.y, cand.z)) {
                return cand;
            }
        }
        Vec3 verticalOnly = base.add(0.0, dy, 0.0);
        if (PacketTpEngine.isPlayerBoxClear(mc, verticalOnly.x, verticalOnly.y, verticalOnly.z)) {
            return verticalOnly;
        }
        return base;
    }

    private double findVClipRiseHeight(Vec3 origin, double minRise, double maxRise) {
        double worldCeiling = (mc.level.getMaxY() - 2.0) - origin.y;
        double effectiveMax = Math.min(maxRise, worldCeiling);
        if (effectiveMax < minRise) return 0.0;

        for (double h = effectiveMax; h >= minRise - 1e-6; h -= PROBE_INCREMENT) {
            double checkH = Math.max(minRise, h);
            double targetY = origin.y + checkH;
            if (!PacketTpEngine.isPlayerBoxClear(mc, origin.x, targetY, origin.z)) {
                if (checkH <= minRise) break;
                continue;
            }
            BlockPos feetPos = BlockPos.containing(origin.x, targetY + 0.05, origin.z);
            if (isHazardBlock(mc.level.getBlockState(feetPos))
                    || isHazardBlock(mc.level.getBlockState(feetPos.above()))) {
                if (checkH <= minRise) break;
                continue;
            }
            return checkH;
        }
        return 0.0;
    }

    private static boolean isHazardBlock(BlockState state) {
        return state.is(Blocks.LAVA)
                || state.is(Blocks.FIRE)
                || state.is(Blocks.SOUL_FIRE)
                || state.is(Blocks.MAGMA_BLOCK)
                || state.is(Blocks.POWDER_SNOW)
                || state.is(Blocks.CACTUS)
                || state.is(Blocks.SWEET_BERRY_BUSH);
    }

    private void abortSequence(String reason, boolean resyncPosition) {
        abortSequence(reason, resyncPosition, false);
    }

    private void abortSequence(String reason, boolean resyncPosition, boolean allowDispatchAttack) {
        boolean hadPending = !pendingWaypoints.isEmpty() || pendingTargetId != -1;
        pendingWaypoints.clear();
        holdElapsedTicks = 0;
        if (pendingTargetId != -1) {
            if (allowDispatchAttack) {
                dispatchHeldAttackIfValid(reason);
            } else {
                pendingTargetId = -1;
                logDebug("Aborted held mace attack (%s): skipped 0-fall swing.", reason);
            }
        }
        if (hadPending && resyncPosition && mc != null && mc.player != null && mc.level != null && mc.getConnection() != null) {
            sendRealPositionSync(lastServerPos);
        }
        lastServerPos = null;
        if (mc != null) {
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
        }
    }

    private void dispatchHeldAttackAndResync(String reason) {
        dispatchHeldAttackIfValid(reason);
        if (pendingReturnAfterStrike) {
            pendingFallResetBeforeReturn = true;
            beginRemoteReturn("completed FOV Multi-Tick smash");
            return;
        }
        if (mc != null && mc.player != null && mc.level != null && mc.getConnection() != null) {
            sendRealPositionSync(lastServerPos);
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
        }
        lastServerPos = null;
        holdElapsedTicks = 0;
    }

    private void dispatchHeldAttackIfValid(String reason) {
        int targetId = pendingTargetId;
        pendingTargetId = -1;
        if (targetId == -1 || mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) return;

        Entity entity = mc.level.getEntity(targetId);
        if (!(entity instanceof LivingEntity target) || !target.isAlive()) {
            logDebug("Dropped held mace attack (%s): target %d no longer alive.", reason, targetId);
            return;
        }

        Vec3 serverCheckPos = lastServerPos != null ? lastServerPos : mc.player.position();
        double dist = distanceFromEyeToEntityBox(serverCheckPos, mc.player.getEyeHeight(), target);
        if (dist > SERVER_ATTACK_REACH) {
            logDebug("Dropped held mace attack (%s): server reach %.2fm > %.1fm.", reason, dist, SERVER_ATTACK_REACH);
            return;
        }

        boolean prev = sendingInternal;
        sendingInternal = true;
        try {
            mc.getConnection().send(new ServerboundAttackPacket(targetId));
            logDebug("Dispatched held mace attack (%s, %.1fm) -> %s", reason, lastSlamHeight, target.getName().getString());
        } finally {
            sendingInternal = prev;
        }
    }

    private void sendRealPositionSync(Vec3 fallbackAnchor) {
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) return;
        Vec3 realPos = mc.player.position();
        Vec3 syncPos = realPos;
        boolean syncGround = mc.player.onGround();

        if (fallbackAnchor != null) {
            boolean canDirectSnap = realPos.distanceToSqr(fallbackAnchor) <= 1.0
                    && SafePathFinder.isPathCompletelyClear(mc, fallbackAnchor, realPos);
            if (!canDirectSnap) {
                syncPos = fallbackAnchor;
                syncGround = SafePathFinder.hasSolidFloor(mc.level, fallbackAnchor);
            }
        }

        boolean prev = sendingInternal;
        sendingInternal = true;
        try {
            PacketTpEngine.sendPosRot(mc, syncPos, mc.player.getYRot(), mc.player.getXRot(), syncGround);
        } finally {
            sendingInternal = prev;
        }
    }

    private static boolean fitsTickBudget(Vec3 tickStartPos, Vec3 candidatePos, int totalPacketsThisTick) {
        if (tickStartPos == null || candidatePos == null) return true;
        int pkts = Math.max(1, Math.min(PacketTpEngine.HARD_MAX_MOVE_PKTS_PER_TICK, totalPacketsThisTick));
        return candidatePos.distanceToSqr(tickStartPos) <= 84.0 * pkts;
    }

    private float[] computeAimAngles(Vec3 fromFeetPos, Entity target) {
        Vec3 eye = fromFeetPos.add(0.0, mc.player.getEyeHeight(), 0.0);
        Vec3 targetCenter = target.getBoundingBox().getCenter();
        double dx = targetCenter.x - eye.x;
        double dy = targetCenter.y - eye.y;
        double dz = targetCenter.z - eye.z;
        double hDist = Math.hypot(dx, dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.max(1e-4, hDist)));
        return new float[]{yaw, pitch};
    }

    private boolean isPathSegmentsClear(Vec3 start, List<Vec3> hops, double maxStep) {
        Vec3 prev = start;
        for (Vec3 p : hops) {
            if (prev.distanceTo(p) > maxStep + 0.25) return false;
            if (!PacketTpEngine.isPlayerBoxClear(mc, p.x, p.y, p.z)) return false;
            if (!SafePathFinder.isPathCompletelyClear(mc, prev, p)) return false;
            prev = p;
        }
        return true;
    }

    private static double getSafeMultiPacketStep(double requestedStep, int pktsPerTick) {
        int pkts = Math.max(1, pktsPerTick);
        // Paper squared-distance budget per tick is 100 * pkts -> keep (pkts * step)^2 safely below 100 * pkts
        double paperSafeCap = Math.sqrt(92.0 * pkts) / pkts;
        return Math.max(1.5, Math.min(requestedStep, Math.min(9.4, paperSafeCap)));
    }

    private void sendAimLookAt(Vec3 fromFeetPos, Entity target, boolean onGround) {
        if (mc == null || mc.player == null || fromFeetPos == null || target == null) return;
        Vec3 eye = fromFeetPos.add(0.0, mc.player.getEyeHeight(), 0.0);
        Vec3 targetCenter = target.getBoundingBox().getCenter();
        double dx = targetCenter.x - eye.x;
        double dy = targetCenter.y - eye.y;
        double dz = targetCenter.z - eye.z;
        double hDist = Math.hypot(dx, dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.max(1e-4, hDist)));
        PacketTpEngine.sendLookOnly(mc, yaw, pitch, onGround);
    }

    private static double distanceFromEyeToEntityBox(Vec3 playerFeetPos, float eyeHeight, Entity target) {
        return distanceFromEyeToBox(playerFeetPos, eyeHeight, target.getBoundingBox());
    }

    private static double distanceFromEyeToBox(Vec3 playerFeetPos, float eyeHeight, AABB box) {
        double ex = playerFeetPos.x;
        double ey = playerFeetPos.y + eyeHeight;
        double ez = playerFeetPos.z;
        double cx = Math.max(box.minX, Math.min(ex, box.maxX));
        double cy = Math.max(box.minY, Math.min(ey, box.maxY));
        double cz = Math.max(box.minZ, Math.min(ez, box.maxZ));
        double dx = ex - cx;
        double dy = ey - cy;
        double dz = ez - cz;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private double getCachedClearHeadroom(Vec3 origin, double maxRise) {
        long gameTime = mc.level.getGameTime();
        if (gameTime == cachedHeadroomGameTime
                && !Double.isNaN(cachedHeadroomX)
                && Math.abs(origin.x - cachedHeadroomX) < 0.08
                && Math.abs(origin.y - cachedHeadroomY) < 0.08
                && Math.abs(origin.z - cachedHeadroomZ) < 0.08
                && maxRise <= cachedHeadroomMaxRise + 1e-4) {
            return Math.min(cachedHeadroomValue, maxRise);
        }
        double res = measureClearHeadroom(origin, maxRise);
        cachedHeadroomGameTime = gameTime;
        cachedHeadroomX = origin.x;
        cachedHeadroomY = origin.y;
        cachedHeadroomZ = origin.z;
        cachedHeadroomMaxRise = maxRise;
        cachedHeadroomValue = res;
        return res;
    }

    /**
     * Probes contiguous collision-free vertical clearance above {@code origin} up to {@code maxRise}.
     */
    private double measureClearHeadroom(Vec3 origin, double maxRise) {
        double clear = 0.0;
        double h = PROBE_INCREMENT;
        while (h <= maxRise + 1e-6) {
            double checkY = Math.min(h, maxRise);
            if (!PacketTpEngine.isPlayerBoxClear(mc, origin.x, origin.y + checkY, origin.z)) {
                break;
            }
            clear = checkY;
            if (checkY >= maxRise) break;
            h += PROBE_INCREMENT;
        }
        return clear;
    }

    /**
     * Exact Paper {@code moved too quickly!} Rot pre-packet count for a single vertical hop of {@code rise} blocks:
     * {@code rise^2 / (rotPre + 1) <= 94.0}.
     */
    private int computeVClipRotPackets(double rise) {
        if (rise <= 9.5) return 0;
        return Math.max(1, (int) Math.ceil((rise * rise) / 94.0) - 1);
    }

    /**
     * Computes the minimum mace rise height needed to one-shot {@code target} based on its live HP + absorption,
     * armor, toughness, Protection EPF, Resistance, and the attacker's Density/Breach/Smite/Bane/Strength/crit state.
     */
    private double computeAdaptiveRiseHeight(LivingEntity target, ItemStack weapon, double minRise, double maxCeiling) {
        if (target == null || mc == null || mc.player == null) return maxCeiling;
        double targetHp = Math.max(1.0, target.getHealth() + target.getAbsorptionAmount());
        // Safety buffer (+5% + 2.0 HP) for rounding and minor height variance
        double neededDmg = targetHp * 1.05 + 2.0;

        // 1. Target armor, toughness, and Protection EPF (combines synced attributes + worn gear)
        double[] gearStats = new double[2]; // [0] = armor, [1] = toughness
        int totalProtLevel = 0;
        int unknownEnchantedPieces = 0;
        EquipmentSlot[] armorSlots = {
                EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
        };
        for (EquipmentSlot slot : armorSlots) {
            ItemStack piece = target.getItemBySlot(slot);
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
                unknownEnchantedPieces++;
            }
        }
        double armor = Math.max(target.getArmorValue(), gearStats[0]);
        double toughness = Math.max(
                target.getAttributes().hasAttribute(Attributes.ARMOR_TOUGHNESS)
                        ? target.getAttributeValue(Attributes.ARMOR_TOUGHNESS) : 0.0,
                gearStats[1]
        );
        int epf = Math.min(20, totalProtLevel + unknownEnchantedPieces * 4);

        double resistanceMult = 1.0;
        MobEffectInstance res = target.getEffect(MobEffects.RESISTANCE);
        if (res != null) {
            resistanceMult = Math.max(0.0, 1.0 - 0.2 * (res.getAmplifier() + 1));
        }
        if (resistanceMult <= 0.01) return maxCeiling;

        // 2. Mace enchantments (Density, Breach, Smite, Bane of Arthropods) + Strength/Weakness + crit
        int densityLevel = 0;
        int breachLevel = 0;
        double flatEnchantBonus = 0.0;
        if (weapon != null && !weapon.isEmpty()) {
            ItemEnchantments wepEnchs = weapon.get(DataComponents.ENCHANTMENTS);
            if (wepEnchs != null) {
                boolean undead = target.is(EntityTypeTags.SENSITIVE_TO_SMITE)
                        || target.is(EntityTypeTags.UNDEAD);
                boolean arthropod = target.is(EntityTypeTags.SENSITIVE_TO_BANE_OF_ARTHROPODS)
                        || target.is(EntityTypeTags.ARTHROPOD);
                for (var entry : wepEnchs.entrySet()) {
                    int lvl = entry.getIntValue();
                    if (lvl <= 0) continue;
                    if (entry.getKey().is(Enchantments.DENSITY)) {
                        densityLevel = Math.max(densityLevel, lvl);
                    } else if (entry.getKey().is(Enchantments.BREACH)) {
                        breachLevel = Math.max(breachLevel, lvl);
                    } else if (undead && entry.getKey().is(Enchantments.SMITE)) {
                        flatEnchantBonus += 2.5 * lvl;
                    } else if (arthropod && entry.getKey().is(Enchantments.BANE_OF_ARTHROPODS)) {
                        flatEnchantBonus += 2.5 * lvl;
                    }
                }
            }
        }

        double potionBonus = 0.0;
        MobEffectInstance str = mc.player.getEffect(MobEffects.STRENGTH);
        if (str != null) potionBonus += 3.0 * (str.getAmplifier() + 1);
        MobEffectInstance weak = mc.player.getEffect(MobEffects.WEAKNESS);
        if (weak != null) potionBonus -= 4.0 * (weak.getAmplifier() + 1);

        double critMult = mc.player.isSprinting() ? 1.0 : 1.5;
        double armorEffectiveness = Math.max(0.0, 1.0 - 0.15 * breachLevel);
        double protMult = 1.0 - epf / 25.0;
        double toughnessDenom = 2.0 + toughness / 4.0;

        // Binary-search minimum rise height in [minRise, maxCeiling]
        double lo = minRise;
        double hi = maxCeiling;
        if (predictMaceDamage(hi, densityLevel, potionBonus, flatEnchantBonus, critMult,
                armor, toughnessDenom, armorEffectiveness, protMult, resistanceMult) < neededDmg) {
            return maxCeiling;
        }
        if (predictMaceDamage(lo, densityLevel, potionBonus, flatEnchantBonus, critMult,
                armor, toughnessDenom, armorEffectiveness, protMult, resistanceMult) >= neededDmg) {
            return lo;
        }
        for (int i = 0; i < 24; i++) {
            double mid = 0.5 * (lo + hi);
            double dmg = predictMaceDamage(mid, densityLevel, potionBonus, flatEnchantBonus, critMult,
                    armor, toughnessDenom, armorEffectiveness, protMult, resistanceMult);
            if (dmg >= neededDmg) {
                hi = mid;
            } else {
                lo = mid;
            }
        }
        // Round up to nearest 0.5 block (matches PROBE_INCREMENT) and clamp to [minRise, maxCeiling]
        double rounded = Math.ceil(hi * 2.0) / 2.0;
        return Math.max(minRise, Math.min(maxCeiling, rounded));
    }

    private double predictMaceDamage(double height, int densityLevel, double potionBonus, double flatEnchantBonus,
                                     double critMult, double armor, double toughnessDenom, double armorEffectiveness,
                                     double protMult, double resistanceMult) {
        double smashBonus;
        if (height <= 3.0) {
            smashBonus = 4.0 * height;
        } else if (height <= 8.0) {
            smashBonus = 12.0 + 2.0 * (height - 3.0);
        } else {
            smashBonus = 22.0 + (height - 8.0);
        }
        double densityBonus = 0.5 * densityLevel * height;
        double raw = Math.max(0.0, (6.0 + potionBonus + smashBonus + densityBonus) * critMult + flatEnchantBonus);
        double effectiveArmor = Math.max(armor / 5.0, armor - (4.0 * raw) / toughnessDenom);
        double armorReduction = (Math.min(20.0, effectiveArmor) / 25.0) * armorEffectiveness;
        double postArmor = raw * (1.0 - armorReduction);
        return postArmor * protMult * resistanceMult;
    }

    @Override
    public String getInfoString() {
        if (remotePhase == RemotePhase.APPROACHING) return "Approach";
        if (remotePhase == RemotePhase.RETURNING) return "Return";
        return lastSlamHeight > 0.0 ? String.format("%.1fm", lastSlamHeight) : null;
    }
}