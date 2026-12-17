package com.addon4lert.dodge;

import com.addon4lert.modules.MaceSlamModule;
import com.addon4lert.modules.SpearKineticModule;
import com.addon4lert.util.PacketTpEngine;
import com.addon4lert.util.PacketTrailRenderer;
import com.addon4lert.util.SafePathFinder;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.Settings;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile;
import net.minecraft.world.entity.projectile.hurtingprojectile.LargeFireball;
import net.minecraft.world.entity.projectile.hurtingprojectile.WitherSkull;
import net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.AbstractWindCharge;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class EndermanDodgeEngine {
    private final Minecraft mc = Minecraft.getInstance();

    public enum BlinkActionMode {
        Queue,
        Peek,
        None
    }

    private final Setting<Boolean> enabled;
    private final Setting<Boolean> pauseWhileSpear;
    private final Setting<Boolean> silentBlink;
    private final Setting<BlinkActionMode> blinkActionMode;
    private final Setting<Double> dodgeDistance;
    private final Setting<Boolean> playSound;
    private final Setting<Boolean> showHints;
    private final Setting<Boolean> dodgeExplosions;
    private final Setting<Double> explosionRadius;
    private final Setting<Double> creeperThreshold;
    private final Setting<Integer> creeperExtraDelay;
    private final Setting<Integer> tntFuseTrigger;
    private final Setting<Boolean> explosionReturn;
    private final Setting<Integer> explosionReturnDelay;
    private final Setting<Boolean> dodgeProjectiles;
    private final Setting<Integer> projectilePredictTicks;
    private final Setting<Boolean> ignoreOwnProjectiles;
    private final Setting<Boolean> projectileReturn;
    private final Setting<Integer> projectileReturnDelay;

    public EndermanDodgeEngine(Settings settings) {
        SettingGroup sgGeneral = settings.createGroup("Enderman");
        SettingGroup sgExplosion = sgGeneral;
        SettingGroup sgProjectile = sgGeneral;

        this.enabled = sgGeneral.add(new BoolSetting.Builder()
                .name("enderman")
                .description("Zero-rubberband Enderman dodge with Silent Blink, motion prediction & BFS gap escape.")
                .defaultValue(true)
                .onChanged(v -> {
                    if (!v) onDeactivate();
                })
                .build());
        this.pauseWhileSpear = sgGeneral.add(new BoolSetting.Builder()
                .name("pause-while-spear")
                .description("Temporarily pause new Enderman dodges while holding right-click with a spear to avoid packet conflicts with Spear Kinetic.")
                .defaultValue(true)
                .visible(enabled::get)
                .build());
        this.silentBlink = sgGeneral.add(new BoolSetting.Builder()
                .name("silent-blink")
                .description("Server-side packet blink only: your local camera never moves (100% exact origin return).")
                .defaultValue(true)
                .build());
        this.blinkActionMode = sgGeneral.add(new EnumSetting.Builder<BlinkActionMode>()
                .name("blink-action-mode")
                .description("How attack, mining, block/item use packets are handled during Silent Blink: Queue (hold & flush on return, safest), Peek (instant origin strike & re-blink), or None.")
                .defaultValue(BlinkActionMode.Queue)
                .visible(silentBlink::get)
                .build());
        this.dodgeDistance = sgGeneral.add(new DoubleSetting.Builder()
                .name("dodge-distance")
                .description("Preferred single-hop teleport distance (<= 8.2m; multi-hop BFS automatically slips through gaps if boxed in).")
                .defaultValue(8.0)
                .range(3.0, 8.5)
                .sliderRange(3.0, 8.5)
                .build());
        this.playSound = sgGeneral.add(new BoolSetting.Builder()
                .name("play-sound")
                .description("Play the Enderman teleport sound once per dodge.")
                .defaultValue(true)
                .build());
        this.showHints = sgGeneral.add(new BoolSetting.Builder()
                .name("show-hints")
                .description("Show actionbar hint when teleport-dodging.")
                .defaultValue(false)
                .build());
        this.dodgeExplosions = sgExplosion.add(new BoolSetting.Builder()
                .name("dodge-explosions")
                .description("Blink away before a Creeper or TNT detonates.")
                .defaultValue(true)
                .build());
        this.explosionRadius = sgExplosion.add(new DoubleSetting.Builder()
                .name("explosion-radius")
                .description("Danger radius for Creepers and TNT (10.0+ recommended for edge & charged Creeper safety).")
                .defaultValue(10.0)
                .range(3.0, 16.0)
                .sliderRange(4.0, 16.0)
                .visible(dodgeExplosions::get)
                .build());
        this.creeperThreshold = sgExplosion.add(new DoubleSetting.Builder()
                .name("creeper-swell-trigger")
                .description("Creeper swell ratio to trigger dodge (0.82 = ultra-safe even with lag; 0.90 = late trigger).")
                .defaultValue(0.82)
                .range(0.40, 1.00)
                .sliderRange(0.50, 1.00)
                .visible(dodgeExplosions::get)
                .build());
        this.creeperExtraDelay = sgExplosion.add(new IntSetting.Builder()
                .name("creeper-delay-ticks")
                .description("Extra ticks to wait after reaching swell trigger (0 = safest).")
                .defaultValue(0)
                .range(0, 3)
                .sliderRange(0, 3)
                .visible(dodgeExplosions::get)
                .build());
        this.tntFuseTrigger = sgExplosion.add(new IntSetting.Builder()
                .name("tnt-fuse-trigger")
                .description("TNT remaining fuse ticks to blink at (8 = very safe).")
                .defaultValue(8)
                .range(1, 25)
                .sliderRange(1, 20)
                .visible(dodgeExplosions::get)
                .build());
        this.explosionReturn = sgExplosion.add(new BoolSetting.Builder()
                .name("explosion-return")
                .description("Return to your original position after all nearby explosions finish.")
                .defaultValue(true)
                .visible(dodgeExplosions::get)
                .build());
        this.explosionReturnDelay = sgExplosion.add(new IntSetting.Builder()
                .name("explosion-return-delay")
                .description("Extra ticks to wait after explosions finish before returning.")
                .defaultValue(1)
                .range(0, 20)
                .sliderRange(0, 20)
                .visible(() -> dodgeExplosions.get() && explosionReturn.get())
                .build());
        this.dodgeProjectiles = sgProjectile.add(new BoolSetting.Builder()
                .name("dodge-projectiles")
                .description("Blink away from incoming arrows, tridents, Blaze/Ghast fireballs, Wither skulls, etc.")
                .defaultValue(true)
                .build());
        this.projectilePredictTicks = sgProjectile.add(new IntSetting.Builder()
                .name("projectile-predict-ticks")
                .description("Ticks ahead to predict both projectile and player motion (5 recommended for sprinting/fireballs).")
                .defaultValue(5)
                .range(1, 8)
                .sliderRange(1, 8)
                .visible(dodgeProjectiles::get)
                .build());
        this.ignoreOwnProjectiles = sgProjectile.add(new BoolSetting.Builder()
                .name("ignore-own-projectiles")
                .description("Do not dodge projectiles shot by yourself.")
                .defaultValue(true)
                .visible(dodgeProjectiles::get)
                .build());
        this.projectileReturn = sgProjectile.add(new BoolSetting.Builder()
                .name("projectile-return")
                .description("Return to your original position after incoming projectiles pass.")
                .defaultValue(true)
                .visible(dodgeProjectiles::get)
                .build());
        this.projectileReturnDelay = sgProjectile.add(new IntSetting.Builder()
                .name("projectile-return-delay")
                .description("Ticks to wait before returning after dodging a projectile.")
                .defaultValue(4)
                .range(0, 20)
                .sliderRange(0, 20)
                .visible(() -> dodgeProjectiles.get() && projectileReturn.get())
                .build());
    }

    public boolean isEnabled() {
        return enabled.get();
    }

    public boolean isBusy() {
        return silentBlinkPos != null || !pendingReturnBatches.isEmpty();
    }

    private Vec3 pendingReturnPos = null;
    private Vec3 silentBlinkPos = null;
    private List<Vec3> blinkOutboundWaypoints = null;
    private boolean silentBlinkOnGround = false;
    private int silentAirTicks = 0;
    private int pendingReturnTicks = 0;
    private int waitingExplosionMaxTicks = 0;
    private boolean sendingInternalPacket = false;
    private static final int MAX_QUEUED_BLINK_ACTIONS = 64;
    private final Deque<Packet<?>> queuedBlinkActions = new ArrayDeque<>();
    private int peekCooldownTicks = 0;
    private boolean sentMovePacketThisTick = false;
    private final Deque<List<Vec3>> pendingReturnBatches = new ArrayDeque<>();
    private static final double[] SIDESTEP_ANGLES = {0.0, Math.PI, 0.5, -0.5, Math.PI + 0.5, Math.PI - 0.5};
    private static final double[] DODGE_ANGLE_OFFSETS = {0, 0.45, -0.45, 0.9, -0.9, 1.4, -1.4, Math.PI, 2.2, -2.2};
    private static final double[] FALLBACK_BFS_OFFSETS = {0, Math.PI, 1.57, -1.57, 0.78, -0.78};
    private static final int[] DODGE_Y_OFFSETS = {0, -1, 1, -2, 2, -3, 3};

    private final Map<UUID, Long> dodgedProjectiles = new HashMap<>();
    private final Map<UUID, Integer> creeperSwellTicks = new HashMap<>();
    private final Runnable setbackListener = this::onUnifiedSetback;
    private long activeSetbackSeq = 0L;

    private void onUnifiedSetback() {
        clearPendingState();
        if (mc != null) {
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
        }
    }

    public void onActivate() {
        clearPendingState();
        dodgedProjectiles.clear();
        creeperSwellTicks.clear();
        PacketTpEngine.registerSetbackListener(setbackListener);
    }

    public void onDeactivate() {
        PacketTpEngine.unregisterSetbackListener(setbackListener);
        if (silentBlinkPos != null && mc != null && mc.player != null) {
            Vec3 fromBlink = silentBlinkPos;
            Vec3 origin = pendingReturnPos;
            silentBlinkPos = null;
            returnFromSilentBlink(fromBlink, origin, mc.player.position());
            flushQueuedBlinkActions();
        }
        clearPendingState();
        if (mc != null) {
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
        }
        dodgedProjectiles.clear();
        creeperSwellTicks.clear();
    }

    public void onGameLeft() {
        clearPendingState();
        dodgedProjectiles.clear();
        creeperSwellTicks.clear();
    }

    private void clearPendingState() {
        pendingReturnPos = null;
        silentBlinkPos = null;
        blinkOutboundWaypoints = null;
        silentAirTicks = 0;
        pendingReturnTicks = 0;
        waitingExplosionMaxTicks = 0;
        peekCooldownTicks = 0;
        sentMovePacketThisTick = false;
        pendingReturnBatches.clear();
        queuedBlinkActions.clear();
    }

    private void sendInternalPosRot(Vec3 pos, float yRot, float xRot, boolean onGround) {
        sendingInternalPacket = true;
        try {
            PacketTpEngine.sendPosRot(mc, pos, yRot, xRot, onGround);
        } finally {
            sendingInternalPacket = false;
        }
    }

    private void flushQueuedBlinkActions() {
        if (queuedBlinkActions.isEmpty()) return;
        if (mc == null || mc.getConnection() == null || mc.player == null || !mc.player.isAlive()) {
            queuedBlinkActions.clear();
            return;
        }
        sendingInternalPacket = true;
        try {
            Packet<?> pkt;
            while ((pkt = queuedBlinkActions.pollFirst()) != null) {
                mc.getConnection().send(pkt);
            }
        } finally {
            sendingInternalPacket = false;
        }
    }

    private static boolean isBlinkActionPacket(Packet<?> packet) {
        return packet instanceof ServerboundAttackPacket
                || packet instanceof ServerboundInteractPacket
                || packet instanceof ServerboundPlayerActionPacket
                || packet instanceof ServerboundUseItemOnPacket
                || packet instanceof ServerboundUseItemPacket
                || packet instanceof ServerboundPunchPacket;
    }

    private void sendSilentBlinkKeepAlive() {
        if (silentBlinkPos == null || sentMovePacketThisTick) return;
        if (!silentBlinkOnGround) {
            silentAirTicks++;
            // Vanilla resets aboveGroundTickCount when dy <= -0.03125; drop 0.04m every 25 ticks (~1.25s) to prevent flying kicks
            if (silentAirTicks >= 25) {
                silentAirTicks = 0;
                Vec3 dropped = new Vec3(silentBlinkPos.x, silentBlinkPos.y - 0.04, silentBlinkPos.z);
                if (SafePathFinder.isPathCompletelyClear(mc, silentBlinkPos, dropped)) {
                    silentBlinkPos = dropped;
                    silentBlinkOnGround = SafePathFinder.hasSolidFloor(mc.level, dropped);
                }
            }
        } else {
            silentAirTicks = 0;
        }
        sendInternalPos(silentBlinkPos, silentBlinkOnGround);
        sentMovePacketThisTick = true;
    }

    private void sendInternalPos(Vec3 pos, boolean onGround) {
        sendingInternalPacket = true;
        try {
            PacketTpEngine.sendPos(mc, pos, onGround);
        } finally {
            sendingInternalPacket = false;
        }
    }

    private boolean sendBatchPackets(List<Vec3> pkts, boolean isFinalBatch, boolean finalOnGround) {
        if (pkts == null || pkts.isEmpty()) return true;
        sendingInternalPacket = true;
        Vec3 sent;
        try {
            sent = PacketTpEngine.sendBatchGuarded(mc, pkts, false, isFinalBatch, finalOnGround, activeSetbackSeq);
        } finally {
            sendingInternalPacket = false;
        }
        if (sent == null) {
            return false;
        }
        sentMovePacketThisTick = true;
        return true;
    }

    private boolean sendRotPaddedSingleHop(Vec3 from, Vec3 to, boolean finalOnGround, boolean finalPosRot) {
        if (mc == null || mc.player == null || mc.player.isPassenger() || from == null || to == null) return false;
        sendingInternalPacket = true;
        try {
            boolean ok = PacketTpEngine.sendPaddedSingleHop(
                    mc, from, to, finalOnGround, finalPosRot, false,
                    PacketTpEngine.HARD_MAX_MOVE_PKTS_PER_TICK - 1, activeSetbackSeq);
            if (ok) {
                sentMovePacketThisTick = true;
            }
            return ok;
        } finally {
            sendingInternalPacket = false;
        }
    }

    private void sendPathInOneTick(Vec3 from, List<Vec3> waypoints, boolean finalOnGround) {
        if (waypoints != null && !waypoints.isEmpty()) {
            Vec3 dest = waypoints.get(waypoints.size() - 1);
            if (sendRotPaddedSingleHop(from, dest, finalOnGround, false)) {
                return;
            }
        }
        List<List<Vec3>> batches = SafePathFinder.buildTickBatches(from, waypoints, PacketTpEngine.SAFE_BURST_PKTS, PacketTpEngine.SAFE_BURST_STEP);
        if (!batches.isEmpty()) sendBatchPackets(batches.get(0), false, finalOnGround);
    }

    /** Returns from Silent Blink via unified {@link PacketTpEngine} without exceeding per-tick packet/distance limits. */
    private boolean returnFromSilentBlink(Vec3 fromBlink, Vec3 origin, Vec3 currentLocalPos) {
        boolean finalGround = mc.player.onGround();
        if (fromBlink.distanceTo(currentLocalPos) <= PacketTpEngine.SAFE_BURST_STEP
                && SafePathFinder.isPathCompletelyClear(mc, fromBlink, currentLocalPos)) {
            sendInternalPosRot(currentLocalPos, mc.player.getYRot(), mc.player.getXRot(), finalGround);
            sentMovePacketThisTick = true;
            return true;
        }
        if (sendRotPaddedSingleHop(fromBlink, currentLocalPos, finalGround, true)) {
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
            return true;
        }
        List<Vec3> route = PacketTpEngine.planReturnRoute(mc, fromBlink, origin, blinkOutboundWaypoints, currentLocalPos, 18, 1200);
        if (route.isEmpty()) route = List.of(currentLocalPos);
        List<List<Vec3>> batches = SafePathFinder.buildTickBatches(fromBlink, route, PacketTpEngine.SAFE_BURST_PKTS, PacketTpEngine.SAFE_BURST_STEP);
        if (batches.isEmpty()) {
            sendInternalPosRot(currentLocalPos, mc.player.getYRot(), mc.player.getXRot(), finalGround);
            sentMovePacketThisTick = true;
            return true;
        }
        if (batches.size() == 1) {
            sendBatchPackets(batches.get(0), true, finalGround);
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
            return true;
        }
        List<Vec3> firstBatch = batches.get(0);
        if (!sendBatchPackets(firstBatch, false, finalGround)) {
            return true;
        }
        Vec3 lastOfFirst = firstBatch.get(firstBatch.size() - 1);
        silentBlinkPos = lastOfFirst;
        silentBlinkOnGround = SafePathFinder.hasSolidFloor(mc.level, lastOfFirst);
        pendingReturnBatches.clear();
        for (int i = 1; i < batches.size(); i++) pendingReturnBatches.addLast(batches.get(i));
        return false;
    }

    public void onPacketSend(PacketEvent.Send event) {
        if (!enabled.get()) return;
        if (sendingInternalPacket || silentBlinkPos == null) return;
        if (MaceSlamModule.isSequenceActiveStatic() || SpearKineticModule.isSequenceActiveStatic()) return;
        if (event.packet instanceof ServerboundMovePlayerPacket) {
            if (PacketTpEngine.isTeleportConfirmMovePacket(event.packet)) return;
            event.cancel();
            return;
        }
        BlinkActionMode mode = blinkActionMode.get();
        if (mode == BlinkActionMode.None || !isBlinkActionPacket(event.packet)) {
            return;
        }

        // While multi-tick return batches are actively stepping back, queue actions until we arrive
        if (!pendingReturnBatches.isEmpty()) {
            event.cancel();
            if (queuedBlinkActions.size() < MAX_QUEUED_BLINK_ACTIONS) {
                queuedBlinkActions.addLast(event.packet);
            }
            return;
        }

        if (mode == BlinkActionMode.Peek && event.packet instanceof ServerboundPunchPacket) {
            // Swing packets are visual only; do not queue them in Peek mode
            event.cancel();
            return;
        }

        if (mode == BlinkActionMode.Peek
                && peekCooldownTicks <= 0
                && mc != null && mc.player != null && mc.getConnection() != null) {
            Vec3 localPos = mc.player.position();
            double dist = silentBlinkPos.distanceTo(localPos);
            boolean clear = SafePathFinder.isPathCompletelyClear(mc, silentBlinkPos, localPos);
            if (clear && dist <= 14.5) {
                float peekYaw = Rotations.rotating ? (float) Rotations.serverYaw : mc.player.getYRot();
                float peekPitch = Rotations.rotating ? (float) Rotations.serverPitch : mc.player.getXRot();
                boolean localGround = mc.player.onGround();
                boolean needMidHop = dist > 7.4;
                Vec3 mid = needMidHop ? silentBlinkPos.lerp(localPos, 0.5) : null;
                boolean midGround = needMidHop && SafePathFinder.hasSolidFloor(mc.level, mid);

                event.cancel();
                sendingInternalPacket = true;
                try {
                    if (needMidHop) {
                        PacketTpEngine.sendPos(mc, mid, midGround);
                    }
                    PacketTpEngine.sendPosRot(mc, localPos, peekYaw, peekPitch, localGround);
                    mc.getConnection().send(event.packet);
                    if (event.packet instanceof ServerboundAttackPacket) {
                        mc.getConnection().send(ServerboundPunchPacket.INSTANCE);
                    }
                    if (needMidHop) {
                        PacketTpEngine.sendPos(mc, mid, midGround);
                    }
                    PacketTpEngine.sendPos(mc, silentBlinkPos, silentBlinkOnGround);
                } finally {
                    sendingInternalPacket = false;
                }
                sentMovePacketThisTick = true;
                peekCooldownTicks = 1;
                return;
            }
        }

        // Queue mode (or Peek fallback when blocked/throttled)
        event.cancel();
        if (queuedBlinkActions.size() < MAX_QUEUED_BLINK_ACTIONS) {
            queuedBlinkActions.addLast(event.packet);
        }
    }

    private boolean isAnyExplosionDangerousAt(Vec3 checkPos) {
        if (!dodgeExplosions.get() || mc.level == null) return false;
        double r = explosionRadius.get();
        AABB box = new AABB(
                checkPos.x - r, checkPos.y - r, checkPos.z - r,
                checkPos.x + r, checkPos.y + r, checkPos.z + r
        );
        for (Creeper c : mc.level.getEntitiesOfClass(Creeper.class, box, Entity::isAlive)) {
            if (c.getSwelling(1.0F) > 0.01F || c.getSwellDir() > 0 || c.isIgnited()) {
                return true;
            }
        }
        int tntTrig = tntFuseTrigger.get() + 4;
        for (PrimedTnt tnt : mc.level.getEntitiesOfClass(PrimedTnt.class, box, Entity::isAlive)) {
            if (tnt.getFuse() <= tntTrig) {
                return true;
            }
        }
        return false;
    }

    private void trySidestepSilentBlinkFromProjectiles(long nowMs) {
        if (silentBlinkPos == null || mc.level == null) return;
        int predTicks = projectilePredictTicks.get();
        double scanRange = Math.max(12.0, predTicks * 4.0 + 6.0);
        AABB scanBox = new AABB(
                silentBlinkPos.x - scanRange, silentBlinkPos.y - scanRange, silentBlinkPos.z - scanRange,
                silentBlinkPos.x + scanRange, silentBlinkPos.y + scanRange, silentBlinkPos.z + scanRange
        );
        AABB blinkBox = mc.player.getBoundingBox().move(silentBlinkPos.subtract(mc.player.position()));

        for (Projectile proj : mc.level.getEntitiesOfClass(Projectile.class, scanBox, Entity::isAlive)) {
            if (dodgedProjectiles.containsKey(proj.getUUID())) continue;
            if (ignoreOwnProjectiles.get() && proj.getOwner() == mc.player) continue;

            Vec3 threatDir = predictProjectileHit(proj, blinkBox, Vec3.ZERO, predTicks);
            if (threatDir == null) continue;

            // Sidestep perpendicular to the incoming arrow/fireball from silentBlinkPos
            double perpAngle = Math.atan2(threatDir.z, threatDir.x) + Math.PI / 2.0;
            for (double off : SIDESTEP_ANGLES) {
                double ang = perpAngle + off;
                Vec3 cand = new Vec3(
                        silentBlinkPos.x + Math.cos(ang) * 5.0,
                        silentBlinkPos.y,
                        silentBlinkPos.z + Math.sin(ang) * 5.0
                );
                if (!isSafeStandPos(BlockPos.containing(cand), false)) continue;
                if (!SafePathFinder.isPathCompletelyClear(mc, silentBlinkPos, cand)) continue;
                if (isAnyExplosionDangerousAt(cand)) continue;

                boolean ground = SafePathFinder.hasSolidFloor(mc.level, cand);
                sendInternalPos(cand, ground);
                sentMovePacketThisTick = true;
                silentBlinkPos = cand;
                silentBlinkOnGround = ground;
                if (blinkOutboundWaypoints != null) {
                    List<Vec3> updated = new java.util.ArrayList<>(blinkOutboundWaypoints);
                    updated.add(cand);
                    blinkOutboundWaypoints = updated;
                }
                dodgedProjectiles.put(proj.getUUID(), nowMs);
                if (playSound.get()) {
                    mc.player.playSound(SoundEvents.ENDERMAN_TELEPORT, 0.75F, 1.15F);
                }
                return;
            }
        }
    }

    private boolean isAnyProjectileThreatening(Vec3 checkPos, Vec3 playerVel, int predTicks) {
        if (!dodgeProjectiles.get() || mc.level == null) return false;
        double scanRange = Math.max(12.0, predTicks * 4.0 + 6.0);
        AABB scanBox = new AABB(
                checkPos.x - scanRange, checkPos.y - scanRange, checkPos.z - scanRange,
                checkPos.x + scanRange, checkPos.y + scanRange, checkPos.z + scanRange
        );
        List<Projectile> nearby = mc.level.getEntitiesOfClass(Projectile.class, scanBox, Entity::isAlive);
        return isAnyProjectileThreatening(checkPos, playerVel, predTicks, nearby);
    }

    private boolean isAnyProjectileThreatening(Vec3 checkPos, Vec3 playerVel, int predTicks, List<Projectile> nearbyProjectiles) {
        if (nearbyProjectiles == null || nearbyProjectiles.isEmpty() || mc.player == null) return false;
        boolean ignoreOwn = ignoreOwnProjectiles.get();
        AABB basePlayerBox = mc.player.getBoundingBox().move(checkPos.subtract(mc.player.position()));
        for (Projectile proj : nearbyProjectiles) {
            if (ignoreOwn && proj.getOwner() == mc.player) continue;
            if (predictProjectileHit(proj, basePlayerBox, playerVel, predTicks) != null) {
                return true;
            }
        }
        return false;
    }

    private Vec3 getPlayerMotion() {
        Vec3 delta = mc.player.position().subtract(mc.player.xo, mc.player.yo, mc.player.zo);
        Vec3 vel = mc.player.getDeltaMovement();
        return delta.lengthSqr() > vel.lengthSqr() ? delta : vel;
    }

    private boolean isExplosiveProjectile(Projectile proj) {
        return proj instanceof LargeFireball
                || proj instanceof WitherSkull
                || proj instanceof AbstractWindCharge;
    }

    /**
     * Predicts if {@code proj} will collide with or splash-damage the moving player hitbox
     * within {@code predTicks}. Returns the normalized threat direction if imminent, else null.
     */
    private Vec3 predictProjectileHit(Projectile proj, AABB basePlayerBox, Vec3 playerVel, int predTicks) {
        Vec3 pPos = proj.position();
        Vec3 vel = proj.getDeltaMovement();
        double velLenSq = vel.lengthSqr();
        if (velLenSq < 0.0025) {
            vel = pPos.subtract(proj.xo, proj.yo, proj.zo);
            velLenSq = vel.lengthSqr();
        }

        double inflate = isExplosiveProjectile(proj) ? 2.5 : (0.9 + Math.max(proj.getBbWidth(), proj.getBbHeight()) * 0.5);

        // Ignore arrows/tridents already stuck in the ground or motionless
        if (proj instanceof AbstractArrow && (proj.onGround() || velLenSq < 0.0025)) {
            return null;
        }
        // Close-range freshly spawned fireball/skull (tick 0-3 before client velocity syncs)
        if (velLenSq < 0.0025) {
            if (proj instanceof AbstractHurtingProjectile && proj.tickCount <= 3) {
                double distSq = basePlayerBox.distanceToSqr(pPos);
                if (distSq <= 4.5 * 4.5) {
                    Vec3 dir = basePlayerBox.getCenter().subtract(pPos);
                    return dir.lengthSqr() > 1.0E-5 ? dir.normalize() : new Vec3(0, 0, 1);
                }
            }
            return null;
        }

        Vec3 toPlayer = basePlayerBox.getCenter().subtract(pPos);
        if (toPlayer.dot(vel) <= -0.5 && basePlayerBox.distanceToSqr(pPos) > (inflate + 1.5) * (inflate + 1.5)) {
            return null;
        }

        AABB baseInflated = basePlayerBox.inflate(inflate);
        boolean playerMoving = playerVel.lengthSqr() > 1.0E-6;
        AABB boxNow = baseInflated;
        Vec3 simPos = pPos;
        double svx = vel.x, svy = vel.y, svz = vel.z;
        boolean hasGravity = !proj.isNoGravity();
        for (int t = 0; t < predTicks; t++) {
            Vec3 nextPos = new Vec3(simPos.x + svx, simPos.y + svy, simPos.z + svz);
            AABB sweptPlayer;
            if (playerMoving) {
                AABB boxNext = baseInflated.move(playerVel.x * (t + 1), playerVel.y * (t + 1), playerVel.z * (t + 1));
                sweptPlayer = boxNow.minmax(boxNext);
                boxNow = boxNext;
            } else {
                sweptPlayer = baseInflated;
            }

            if (sweptPlayer.contains(simPos) || sweptPlayer.contains(nextPos)
                    || sweptPlayer.clip(simPos, nextPos).isPresent()) {
                return vel.normalize();
            }
            simPos = nextPos;
            if (hasGravity) {
                svy -= 0.05;
            }
        }
        return null;
    }

    public void onTickPre(TickEvent.Pre event) {
        if (!enabled.get()) return;
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) return;
        if (!mc.player.isAlive() || mc.player.isSpectator()) {
            clearPendingState();
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
            return;
        }
        if (PacketTpEngine.isInSetbackBackoff()) {
            if (isBusy()) {
                clearPendingState();
                PacketTpEngine.restoreServerShiftIfNeeded(mc);
            }
            return;
        }

        long nowMs = System.currentTimeMillis();
        pruneExpiredProjectiles(nowMs);

        Vec3 playerVel = getPlayerMotion();
        sentMovePacketThisTick = false;
        if (peekCooldownTicks > 0) {
            peekCooldownTicks--;
        }

        // Yield completely while MaceSlam or SpearKinetic owns the server-side packet position
        if (MaceSlamModule.isSequenceActiveStatic() || SpearKineticModule.isSequenceActiveStatic()) return;

        // 0. Finish any in-flight multi-tick silent return batches smoothly
        if (tickPendingReturnBatches()) return;

        // 1. Handle active dodge return with multi-threat re-checks (both return spot AND silentBlinkPos!)
        if (tickActiveDodgeReturn(nowMs, playerVel)) return;

        // Pause new dodges while holding right-click with a spear (active returns above still finish cleanly)
        if (isPausedForKineticWeapon()) return;

        // 2. Check imminent explosions (Creeper & PrimedTnt)
        if (dodgeExplosions.get() && scanAndDodgeExplosions()) return;

        // 3. Check incoming projectiles (including Blaze/Ghast fireballs, arrows, tridents, moving player)
        if (dodgeProjectiles.get()) {
            scanAndDodgeProjectiles(nowMs, playerVel);
        }
    }

    private void pruneExpiredProjectiles(long nowMs) {
        if (dodgedProjectiles.isEmpty()) return;
        Iterator<Map.Entry<UUID, Long>> it = dodgedProjectiles.entrySet().iterator();
        while (it.hasNext()) {
            if ((nowMs - it.next().getValue()) > 2500L) it.remove();
        }
    }

    private void flushQueuedBlinkActions(List<Packet<?>> actionsToFlush) {
        if (actionsToFlush == null || mc.getConnection() == null || !mc.player.isAlive()) return;
        sendingInternalPacket = true;
        try {
            for (Packet<?> pkt : actionsToFlush) {
                mc.getConnection().send(pkt);
            }
        } finally {
            sendingInternalPacket = false;
        }
    }

    private boolean tickPendingReturnBatches() {
        if (pendingReturnBatches.isEmpty()) return false;
        List<Vec3> nextBatch = pendingReturnBatches.pollFirst();
        boolean isFinal = pendingReturnBatches.isEmpty();
        if (isFinal) {
            // Ensure final waypoint lands cleanly on player's live local position if within reach
            Vec3 livePos = mc.player.position();
            Vec3 prevPos = (nextBatch.size() > 1) ? nextBatch.get(nextBatch.size() - 2) : silentBlinkPos;
            if (prevPos != null && prevPos.distanceTo(livePos) <= 7.4
                    && SafePathFinder.isPathCompletelyClear(mc, prevPos, livePos)) {
                List<Vec3> adjusted = new java.util.ArrayList<>(nextBatch);
                adjusted.set(adjusted.size() - 1, livePos);
                sendBatchPackets(adjusted, true, mc.player.onGround());
            } else {
                sendBatchPackets(nextBatch, true, mc.player.onGround());
            }
            List<Packet<?>> actionsToFlush = queuedBlinkActions.isEmpty() ? null : new java.util.ArrayList<>(queuedBlinkActions);
            clearPendingState();
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
            flushQueuedBlinkActions(actionsToFlush);
        } else {
            if (!sendBatchPackets(nextBatch, false, false)) {
                clearPendingState();
                PacketTpEngine.restoreServerShiftIfNeeded(mc);
                return true;
            }
            Vec3 last = nextBatch.get(nextBatch.size() - 1);
            silentBlinkPos = last;
            silentBlinkOnGround = SafePathFinder.hasSolidFloor(mc.level, last);
        }
        return true;
    }

    private boolean tickActiveDodgeReturn(long nowMs, Vec3 playerVel) {
        if (pendingReturnPos == null) return false;

        // If an enemy (e.g. Skeleton) aims at our server-side silentBlinkPos while we wait, sidestep in mid-air!
        if (silentBlinkPos != null && dodgeProjectiles.get()) {
            trySidestepSilentBlinkFromProjectiles(nowMs);
        }

        Vec3 retTarget = (silentBlinkPos != null) ? mc.player.position() : pendingReturnPos;
        boolean explosionStillActive = waitingExplosionMaxTicks > 0 && isAnyExplosionDangerousAt(retTarget);
        if (explosionStillActive) {
            waitingExplosionMaxTicks--;
            sendSilentBlinkKeepAlive();
            return true;
        }

        // Hold off returning if ANY projectile is currently flying through our return position (use >= 4 tick lookahead)
        int returnLookahead = Math.max(4, projectilePredictTicks.get());
        if (waitingExplosionMaxTicks > 0
                && isAnyProjectileThreatening(retTarget, playerVel, returnLookahead)) {
            waitingExplosionMaxTicks--;
            sendSilentBlinkKeepAlive();
            return true;
        }

        if (pendingReturnTicks > 0) {
            pendingReturnTicks--;
            sendSilentBlinkKeepAlive();
            return true;
        }

        Vec3 fromBlink = silentBlinkPos;
        Vec3 orig = pendingReturnPos;
        boolean wasSilent = (fromBlink != null);
        List<Vec3> savedWp = blinkOutboundWaypoints;
        List<Packet<?>> actionsToFlush = queuedBlinkActions.isEmpty() ? null : new java.util.ArrayList<>(queuedBlinkActions);
        clearPendingState();

        if (wasSilent) {
            blinkOutboundWaypoints = savedWp;
            boolean finishedNow = returnFromSilentBlink(fromBlink, orig, mc.player.position());
            blinkOutboundWaypoints = null;
            if (!finishedNow) {
                // Multi-tick step-back in progress: re-queue actions to flush on final arrival
                if (actionsToFlush != null) {
                    queuedBlinkActions.addAll(actionsToFlush);
                }
            } else {
                flushQueuedBlinkActions(actionsToFlush);
            }
        } else if (mc.player.position().distanceTo(orig) <= 8.5
                && SafePathFinder.isPathCompletelyClear(mc, mc.player.position(), orig)) {
            boolean hasFloor = SafePathFinder.hasSolidFloor(mc.level, orig);
            sendInternalPos(orig, hasFloor);
            mc.player.setPos(orig.x, orig.y, orig.z);
            mc.player.setDeltaMovement(Vec3.ZERO);
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
        }
        return true;
    }

    private boolean isPausedForKineticWeapon() {
        if (MaceSlamModule.isSequenceActiveStatic() || SpearKineticModule.isSequenceActiveStatic()) return true;
        if (!pauseWhileSpear.get() || !mc.player.isUsingItem()) return false;
        ItemStack useStack = mc.player.getUseItem();
        return !useStack.isEmpty() && useStack.get(DataComponents.KINETIC_WEAPON) != null;
    }

    private boolean scanAndDodgeExplosions() {
        double r = explosionRadius.get();
        double swellTrig = creeperThreshold.get();
        int tntTrig = tntFuseTrigger.get();
        AABB box = mc.player.getBoundingBox().inflate(r);

        int extraDelay = creeperExtraDelay.get();
        Set<UUID> seenCreepers = creeperSwellTicks.isEmpty() ? null : new HashSet<>();
        for (Creeper creeper : mc.level.getEntitiesOfClass(Creeper.class, box, Entity::isAlive)) {
            UUID cid = creeper.getUUID();
            if (seenCreepers != null) seenCreepers.add(cid);
            float sw = creeper.getSwelling(1.0F);
            boolean reached = (creeper.getSwellDir() > 0 && sw >= swellTrig)
                    || (creeper.isIgnited() && sw >= Math.max(0.55, swellTrig - 0.10));
            if (reached) {
                int cnt = creeperSwellTicks.getOrDefault(cid, 0) + 1;
                creeperSwellTicks.put(cid, cnt);
                if (cnt > extraDelay) {
                    creeperSwellTicks.remove(cid);
                    if (tryDodgeFrom(creeper.position(), null, "Creeper",
                            explosionReturn.get(), explosionReturnDelay.get(), cid)) {
                        return true;
                    }
                }
            } else {
                creeperSwellTicks.remove(cid);
            }
        }
        if (seenCreepers != null && !creeperSwellTicks.isEmpty()) {
            creeperSwellTicks.keySet().retainAll(seenCreepers);
        }

        for (PrimedTnt tnt : mc.level.getEntitiesOfClass(PrimedTnt.class, box, Entity::isAlive)) {
            if (tnt.getFuse() <= tntTrig) {
                if (tryDodgeFrom(tnt.position(), null, "TNT",
                        explosionReturn.get(), explosionReturnDelay.get(), tnt.getUUID())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void scanAndDodgeProjectiles(long nowMs, Vec3 playerVel) {
        int predTicks = projectilePredictTicks.get();
        double scanRange = Math.max(12.0, predTicks * 4.0 + 6.0);
        AABB scanBox = mc.player.getBoundingBox().inflate(scanRange);
        AABB basePlayerBox = mc.player.getBoundingBox();

        for (Projectile proj : mc.level.getEntitiesOfClass(Projectile.class, scanBox, Entity::isAlive)) {
            if (dodgedProjectiles.containsKey(proj.getUUID())) continue;
            if (ignoreOwnProjectiles.get() && proj.getOwner() == mc.player) continue;

            Vec3 threatDir = predictProjectileHit(proj, basePlayerBox, playerVel, predTicks);
            if (threatDir != null) {
                if (tryDodgeFrom(proj.position(), threatDir, "Projectile",
                        projectileReturn.get(), projectileReturnDelay.get(), null)) {
                    dodgedProjectiles.put(proj.getUUID(), nowMs);
                    return;
                }
            }
        }
    }

    private record DodgePlan(Vec3 spot, List<Vec3> waypoints) {}

    private boolean tryDodgeFrom(Vec3 dangerPos, Vec3 projectileDir, String label,
                                 boolean shouldReturn, int retDelay, UUID explosionUuid) {
        Vec3 origin = mc.player.position();
        boolean floating = mc.player.getAbilities().flying || !mc.player.onGround();
        boolean useSilent = silentBlink.get() && shouldReturn;

        DodgePlan plan = findSafeDodgePlan(dangerPos, projectileDir, floating || useSilent, useSilent);
        if (plan == null) return false;

        activeSetbackSeq = PacketTpEngine.getSetbackSequence();
        Vec3 safeSpot = plan.spot();
        boolean spotHasFloor = SafePathFinder.hasSolidFloor(mc.level, safeSpot);
        if (plan.waypoints().size() <= 1) {
            if (!sendRotPaddedSingleHop(origin, safeSpot, spotHasFloor, false)) {
                sendInternalPos(safeSpot, spotHasFloor);
                sentMovePacketThisTick = true;
            }
        } else {
            sendPathInOneTick(origin, plan.waypoints(), spotHasFloor);
        }

        if (useSilent) {
            silentBlinkPos = safeSpot;
            blinkOutboundWaypoints = plan.waypoints();
            silentBlinkOnGround = spotHasFloor;
            pendingReturnPos = origin;
            pendingReturnTicks = retDelay;
            waitingExplosionMaxTicks = explosionUuid != null ? 65 : 25;
        } else {
            mc.player.setPos(safeSpot.x, safeSpot.y, safeSpot.z);
            mc.player.setDeltaMovement(Vec3.ZERO);
            if (shouldReturn) {
                pendingReturnPos = origin;
                pendingReturnTicks = retDelay;
                waitingExplosionMaxTicks = explosionUuid != null ? 65 : 25;
            }
        }

        if (playSound.get()) {
            mc.player.playSound(SoundEvents.ENDERMAN_TELEPORT, 0.85F, 1.0F);
        }
        if (showHints.get()) {
            mc.player.sendOverlayMessage(Component.literal("§d[EndermanDodge] §fDodged §e" + label + "§f!"));
        }
        return true;
    }

    private DodgePlan findSafeDodgePlan(Vec3 dangerPos, Vec3 projectileDir, boolean allowMidAir, boolean preferVerticalUp) {
        Vec3 playerPos = mc.player.position();
        double baseDist = Math.min(7.4, dodgeDistance.get());

        // Pre-fetch nearby projectiles once for all candidate checks in this dodge search
        List<Projectile> nearbyProjectiles = null;
        if (projectileDir != null && dodgeProjectiles.get() && mc.level != null) {
            double projScan = baseDist + 18.0;
            AABB projBox = new AABB(
                    playerPos.x - projScan, playerPos.y - projScan, playerPos.z - projScan,
                    playerPos.x + projScan, playerPos.y + projScan, playerPos.z + projScan
            );
            nearbyProjectiles = mc.level.getEntitiesOfClass(Projectile.class, projBox, Entity::isAlive);
        }

        // NOTE: Horizontal / low-Y dodge is preferred FIRST so returning to origin never drops > 3m (zero fall damage!).

        double baseAngle;
        if (projectileDir != null) {
            baseAngle = Math.atan2(projectileDir.z, projectileDir.x) + Math.PI / 2.0;
        } else {
            Vec3 away = playerPos.subtract(dangerPos);
            baseAngle = away.horizontalDistanceSqr() > 1.0E-4
                    ? Math.atan2(away.z, away.x)
                    : 0.0;
        }

        double curDangerDist = playerPos.distanceTo(dangerPos);
        double[] radii = {baseDist, Math.max(3.5, baseDist - 2.0), 4.0};
        int basePlayerY = Mth.floor(playerPos.y);
        BlockPos.MutableBlockPos cand = new BlockPos.MutableBlockPos();

        // Pass 0/1: Fast direct straight-line candidates (skip duplicate pass when mid-air is already allowed)
        int maxPasses = allowMidAir ? 1 : 2;
        for (int pass = 0; pass < maxPasses; pass++) {
            boolean requireFloor = (pass == 0) && !allowMidAir;
            Vec3 bestSpot = null;
            double bestScore = -Double.MAX_VALUE;

            for (double r : radii) {
                for (double off : DODGE_ANGLE_OFFSETS) {
                    double ang = baseAngle + off;
                    int tx = Mth.floor(playerPos.x + Math.cos(ang) * r);
                    int tz = Mth.floor(playerPos.z + Math.sin(ang) * r);
                    double hdx = (tx + 0.5) - playerPos.x;
                    double hdz = (tz + 0.5) - playerPos.z;
                    double horizDistSq = hdx * hdx + hdz * hdz;
                    if (horizDistSq > 56.25) continue;

                    for (int yOff : DODGE_Y_OFFSETS) {
                        int cy = basePlayerY + yOff;
                        double minDy = Math.max(0.0, Math.abs(cy + 0.3 - playerPos.y) - 0.35);
                        if (horizDistSq + minDy * minDy > 56.25) continue;
                        double standY = SafePathFinder.getStandableY(mc.level, tx, cy, tz, requireFloor, cand);
                        if (Double.isNaN(standY)) continue;

                        double dy = standY - playerPos.y;
                        if (horizDistSq + dy * dy > 56.25) continue;
                        Vec3 candVec = new Vec3(tx + 0.5, standY, tz + 0.5);

                        double dangerDist = candVec.distanceTo(dangerPos);
                        if (projectileDir == null && dangerDist <= curDangerDist + 1.5) continue;

                        double score = dangerDist;
                        if (projectileDir != null) {
                            Vec3 fromProj = candVec.subtract(dangerPos);
                            double projAlong = fromProj.dot(projectileDir);
                            double perpDist = fromProj.subtract(projectileDir.scale(projAlong)).length();
                            if (perpDist < 2.0) continue;
                            score = perpDist * 2.0 - Math.abs(yOff) * 0.5;
                        } else {
                            score -= Math.abs(yOff) * 0.5;
                            if (yOff > 2) score -= 6.0; // Strongly avoid >2m height gain to prevent fall damage on return
                        }
                        if (score <= bestScore) continue;

                        if (!SafePathFinder.isPathCompletelyClear(mc, playerPos, candVec)) continue;
                        if (projectileDir != null && isAnyProjectileThreatening(candVec, Vec3.ZERO, 3, nearbyProjectiles)) continue;

                        bestScore = score;
                        bestSpot = candVec;
                    }
                }
                if (bestSpot != null) return new DodgePlan(bestSpot, List.of(bestSpot));
            }
        }

        // Fallback for semi-boxed spaces: use short 3D BFS to slip out through a nearby gap (<= 3 hops in 1 tick)
        for (double off : FALLBACK_BFS_OFFSETS) {
            double ang = baseAngle + off;
            int tx = Mth.floor(playerPos.x + Math.cos(ang) * 7.0);
            int tz = Mth.floor(playerPos.z + Math.sin(ang) * 7.0);
            double standY = SafePathFinder.getStandableY(mc.level, tx, basePlayerY, tz, false, cand);
            if (Double.isNaN(standY)) continue;
            Vec3 candVec = new Vec3(tx + 0.5, standY, tz + 0.5);
            if (projectileDir == null && candVec.distanceTo(dangerPos) <= curDangerDist + 1.5) continue;
            List<Vec3> path = SafePathFinder.findPath(mc, playerPos, candVec, 10, 600);
            if (path != null && !path.isEmpty() && path.size() <= 3) {
                List<List<Vec3>> batches = SafePathFinder.buildTickBatches(playerPos, path, 4, 7.4);
                if (batches.size() == 1) {
                    return new DodgePlan(candVec, path);
                }
            }
        }
        // Last-resort vertical dodge if completely boxed in horizontally
        if (preferVerticalUp) {
            double[] upHeights = {2.5, 4.0, baseDist};
            for (double h : upHeights) {
                Vec3 upSpot = new Vec3(playerPos.x, playerPos.y + h, playerPos.z);
                BlockPos upBlock = BlockPos.containing(upSpot);
                if (isSafeStandPos(upBlock, false) && SafePathFinder.isPathCompletelyClear(mc, playerPos, upSpot)) {
                    if (projectileDir != null) {
                        Vec3 fromProj = upSpot.subtract(dangerPos);
                        double projAlong = fromProj.dot(projectileDir);
                        double perpDist = fromProj.subtract(projectileDir.scale(projAlong)).length();
                        if (perpDist >= 2.2 && !isAnyProjectileThreatening(upSpot, Vec3.ZERO, 3, nearbyProjectiles)) {
                            return new DodgePlan(upSpot, List.of(upSpot));
                        }
                    } else if (upSpot.distanceTo(dangerPos) > playerPos.distanceTo(dangerPos) + 1.5) {
                        return new DodgePlan(upSpot, List.of(upSpot));
                    }
                }
            }
        }
        return null;
    }

    private boolean isSafeStandPos(BlockPos pos, boolean requireFloor) {
        if (pos.getY() <= mc.level.getMinY() + 1 || pos.getY() >= mc.level.getMaxY() - 2) return false;
        BlockPos abovePos = pos.above();
        BlockPos belowPos = pos.below();
        BlockState feet = mc.level.getBlockState(pos);
        BlockState head = mc.level.getBlockState(abovePos);
        BlockState below = mc.level.getBlockState(belowPos);

        if (!feet.getCollisionShape(mc.level, pos).isEmpty()) return false;
        if (!head.getCollisionShape(mc.level, abovePos).isEmpty()) return false;
        if (requireFloor && below.getCollisionShape(mc.level, belowPos).isEmpty()) return false;

        if (feet.getFluidState().is(FluidTags.LAVA) || head.getFluidState().is(FluidTags.LAVA) || below.getFluidState().is(FluidTags.LAVA)) {
            return false;
        }
        if (feet.is(Blocks.FIRE) || feet.is(Blocks.SOUL_FIRE) || below.is(Blocks.MAGMA_BLOCK) || below.is(Blocks.CACTUS)) {
            return false;
        }
        return true;
    }
}