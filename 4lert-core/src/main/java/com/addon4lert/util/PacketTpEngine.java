package com.addon4lert.util;

import com.addon4lert.packetlimit.PacketLimiterController;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.orbit.EventHandler;
import meteordevelopment.orbit.EventPriority;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified Packet-TP & Silent-Blink Engine for 4lert.
 *
 * Maintainer guideline:
 * All packet teleportation, Silent Blink, multi-hop rubberband-safe batching, and return-route
 * logic MUST delegate to this class and {@link SafePathFinder}. Do not duplicate packet-TP
 * loops or return-path planners inside individual modules.
 */
public final class PacketTpEngine {
    private static final Logger LOGGER = LoggerFactory.getLogger("4lert-packettp");

    public static final int SAFE_CRUISE_PKTS = 2;
    public static final int SAFE_RECOVER_PKTS = 2;
    public static final double SAFE_RECOVER_STEP = 5.5;
    public static final int SAFE_BURST_PKTS = 4;
    public static final double SAFE_PAPER_QUAD_STEP = 4.85;
    public static final double SAFE_BURST_STEP = 7.4;
    public static final int HARD_MAX_MOVE_PKTS_PER_TICK = 5;
    public static final long DEFAULT_SETBACK_BACKOFF_MS = 250L;
    private static final long SHIFT_AUTO_RESTORE_IDLE_MS = 250L;
    private static final long START_MONO_NS = System.nanoTime();

    private static volatile boolean serverShiftSuppressed = false;
    private static volatile long serverShiftSuppressedAtMs = 0L;
    private static volatile boolean serverSprintSuppressed = false;
    private static volatile long serverSprintSuppressedAtMs = 0L;
    private static volatile long lastTpPacketMonoMs = 0L;
    private static volatile boolean sendingInternalShift = false;
    private static volatile boolean sendingInternalSprint = false;
    private static volatile boolean sendingInternalMove = false;
    private static volatile int movePacketsSentThisTick = 0;
    private static volatile boolean awaitingTeleportConfirmPosRot = false;

    private static volatile long loginGraceUntilMonoMs = 0L;
    private static volatile long teleportItemGraceUntilMonoMs = 0L;
    private static volatile Vec3 lastTpTargetPos = null;

    private static volatile long lastSetbackMonoMs = 0L;
    private static volatile long setbackBackoffUntilMs = 0L;
    private static final AtomicLong SETBACK_SEQ = new AtomicLong(0L);
    private static final CopyOnWriteArrayList<Runnable> SETBACK_LISTENERS = new CopyOnWriteArrayList<>();

    private PacketTpEngine() {}

    private static long nowMonoMs() {
        return (System.nanoTime() - START_MONO_NS) / 1_000_000L;
    }

    public static void registerSetbackListener(Runnable listener) {
        if (listener != null) {
            SETBACK_LISTENERS.addIfAbsent(listener);
        }
    }

    public static void unregisterSetbackListener(Runnable listener) {
        if (listener != null) {
            SETBACK_LISTENERS.remove(listener);
        }
    }

    /**
     * Global setback entry point triggered on ClientboundPlayerPositionPacket.
     * Clears queued packet-limiter actions, invalidates cached paths, resets shift suppression,
     * advances setbackSequence, and notifies all active TP consumers to abort stale waypoints.
     */
    public static void notifySetback(Minecraft mc, long backoffMs) {
        notifySetback(mc, backoffMs, true);
    }

    /**
     * Thread-safe global setback entry point triggered on ClientboundPlayerPositionPacket.
     * Atomically bumps setbackSequence immediately on the caller thread, then dispatches
     * listener cleanups onto the main client thread to avoid cross-thread ArrayDeque corruption.
     */
    public static void notifySetback(Minecraft mc, long backoffMs, boolean penalize) {
        long now = nowMonoMs();
        if (penalize) {
            lastSetbackMonoMs = now;
            long duration = Math.max(0L, backoffMs);
            long until = now + duration;
            if (until > setbackBackoffUntilMs) {
                setbackBackoffUntilMs = until;
            }
            PacketLimiterController.onSetback();
        }
        SETBACK_SEQ.incrementAndGet();
        serverShiftSuppressed = false;
        serverShiftSuppressedAtMs = 0L;
        serverSprintSuppressed = false;
        serverSprintSuppressedAtMs = 0L;
        SafePathFinder.invalidateCache();

        Runnable dispatchListeners = () -> {
            for (Runnable listener : SETBACK_LISTENERS) {
                try {
                    listener.run();
                } catch (Throwable t) {
                    LOGGER.debug("Setback listener error", t);
                }
            }
        };
        if (mc != null && !mc.isSameThread()) {
            mc.execute(dispatchListeners);
        } else {
            dispatchListeners.run();
        }
    }

    public static void onClientTickStart() {
        movePacketsSentThisTick = 0;
        awaitingTeleportConfirmPosRot = false;
    }

    /**
     * Retained as a no-op for API compatibility.
     * Global ServerboundMovePlayerPacket cancellation was removed in v1.41 because it can
     * cancel Paper 26.3 teleport-confirmation PosRot packets and conflict with other mods.
     */
    public static void suppressVanillaMoveThisTick() {
        // Intentionally no-op: never globally cancel vanilla movement packets.
    }

    /**
     * Returns true when this packet is vanilla's mandatory PosRot confirmation immediately
     * following ServerboundAcceptTeleportationPacket. Modules MUST never cancel it on Paper 26.3.
     */
    public static boolean isTeleportConfirmMovePacket(Packet<?> packet) {
        return awaitingTeleportConfirmPosRot && packet instanceof ServerboundMovePlayerPacket.PosRot;
    }

    public static int getRemainingTickMoveSlots() {
        return Math.max(0, HARD_MAX_MOVE_PKTS_PER_TICK - movePacketsSentThisTick);
    }

    public static boolean isSendingInternalMove() {
        return sendingInternalMove;
    }

    public static Vec3 getLastTpTargetPos() {
        return lastTpTargetPos;
    }

    public static void markLoginOrRespawnGrace(long durationMs) {
        long until = nowMonoMs() + Math.max(0L, durationMs);
        if (until > loginGraceUntilMonoMs) {
            loginGraceUntilMonoMs = until;
        }
    }

    public static void markTeleportItemGrace(long durationMs) {
        long until = nowMonoMs() + Math.max(0L, durationMs);
        if (until > teleportItemGraceUntilMonoMs) {
            teleportItemGraceUntilMonoMs = until;
        }
    }

    public static boolean isInLoginGrace() {
        return nowMonoMs() < loginGraceUntilMonoMs;
    }

    public static boolean isInTeleportItemGrace() {
        return nowMonoMs() < teleportItemGraceUntilMonoMs;
    }

    public static boolean isInAnyTeleportGrace() {
        long now = nowMonoMs();
        return now < loginGraceUntilMonoMs || now < teleportItemGraceUntilMonoMs;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    private static void onPacketSendPre(PacketEvent.Send event) {
        if (event.packet instanceof ServerboundAcceptTeleportationPacket) {
            // MC 26.3 embeds confirm coordinates directly in ServerboundAcceptTeleportationPacket
            // instead of sending a follow-up ServerboundMovePlayerPacket.PosRot.
            awaitingTeleportConfirmPosRot = false;
            return;
        }
        if (AntiSetbackController.shouldSuppressVanillaMove()) {
            if (!sendingInternalMove && event.packet instanceof ServerboundMovePlayerPacket) {
                event.cancel();
                return;
            }
            if (!sendingInternalSprint && event.packet instanceof ServerboundPlayerCommandPacket cmd
                    && cmd.getAction() == ServerboundPlayerCommandPacket.Action.START_SPRINTING) {
                event.cancel();
                return;
            }
            if (!sendingInternalShift && event.packet instanceof ServerboundPlayerInputPacket inputPkt
                    && inputPkt.input().shift()) {
                event.cancel();
                return;
            }
        }
        if (event.packet instanceof ServerboundUseItemPacket usePkt) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.player != null) {
                ItemStack stack = mc.player.getItemInHand(usePkt.hand());
                if (!stack.isEmpty() && (stack.is(Items.ENDER_PEARL) || stack.is(Items.CHORUS_FRUIT))) {
                    markTeleportItemGrace(2200L);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    private static void onPacketSendPost(PacketEvent.Send event) {
        if (event.isCancelled()) return;
        if (event.packet instanceof ServerboundMovePlayerPacket) {
            if (awaitingTeleportConfirmPosRot && event.packet instanceof ServerboundMovePlayerPacket.PosRot) {
                awaitingTeleportConfirmPosRot = false;
            }
            movePacketsSentThisTick++;
        }
    }

    public static boolean isInSetbackBackoff() {
        return nowMonoMs() < setbackBackoffUntilMs;
    }

    public static long getSetbackRemainingMs() {
        long rem = setbackBackoffUntilMs - nowMonoMs();
        return rem > 0L ? rem : 0L;
    }

    public static long getSetbackSequence() {
        return SETBACK_SEQ.get();
    }

    public static long getLastSetbackMonoMs() {
        return lastSetbackMonoMs;
    }

    public static void resetState() {
        serverShiftSuppressed = false;
        serverShiftSuppressedAtMs = 0L;
        serverSprintSuppressed = false;
        serverSprintSuppressedAtMs = 0L;
        lastTpPacketMonoMs = 0L;
        lastSetbackMonoMs = 0L;
        setbackBackoffUntilMs = 0L;
        movePacketsSentThisTick = 0;
        awaitingTeleportConfirmPosRot = false;
        loginGraceUntilMonoMs = 0L;
        teleportItemGraceUntilMonoMs = 0L;
        lastTpTargetPos = null;
        SETBACK_SEQ.incrementAndGet();
        SafePathFinder.invalidateCache();
    }

    /**
     * Ensures server-side sneak state is restored automatically if a caller forgets
     * to invoke {@link #restoreServerShiftIfNeeded(Minecraft)} after finishing a TP sequence.
     */
    public static void tickEndMaintenance(Minecraft mc) {
        if (!serverShiftSuppressed && !serverSprintSuppressed) return;
        long now = nowMonoMs();
        if (now - lastTpPacketMonoMs >= SHIFT_AUTO_RESTORE_IDLE_MS) {
            restoreServerShiftIfNeeded(mc);
            restoreServerSprintIfNeeded(mc);
        }
    }

    public static boolean isSendingInternalShift() {
        return sendingInternalShift;
    }

    public static boolean isServerShiftSuppressed() {
        return serverShiftSuppressed;
    }

    public static boolean isSendingInternalSprint() {
        return sendingInternalSprint;
    }

    public static boolean isServerSprintSuppressed() {
        return serverSprintSuppressed;
    }

    /**
     * Suppresses server-side sprinting during packet-TP hops so ServerPlayer.checkMovementStatistics
     * scores horizontal onGround movement as WALK_ONE_CM (0.0 exhaustion) instead of SPRINT_ONE_CM (0.1/block).
     */
    public static void ensureServerUnsprinted(Minecraft mc) {
        if (mc == null || mc.player == null || mc.getConnection() == null) return;
        long now = nowMonoMs();
        lastTpPacketMonoMs = now;
        if (serverSprintSuppressed && (now - serverSprintSuppressedAtMs) < 1000L) return;
        Input last = mc.player.getLastSentInput();
        boolean sprinting = mc.player.isSprinting() || (last != null && last.sprint());
        if (!sprinting) return;
        boolean prev = sendingInternalSprint;
        sendingInternalSprint = true;
        try {
            mc.getConnection().send(new ServerboundPlayerCommandPacket(
                    mc.player, ServerboundPlayerCommandPacket.Action.STOP_SPRINTING));
            serverSprintSuppressed = true;
            serverSprintSuppressedAtMs = now;
        } finally {
            sendingInternalSprint = prev;
        }
    }

    /** Restores server-side sprinting after a packet-TP sequence completes if the local player is still sprinting. */
    public static void restoreServerSprintIfNeeded(Minecraft mc) {
        if (!serverSprintSuppressed) return;
        serverSprintSuppressed = false;
        serverSprintSuppressedAtMs = 0L;
        if (mc == null || mc.player == null || mc.getConnection() == null) return;
        if (!mc.player.isSprinting()) return;
        boolean prev = sendingInternalSprint;
        sendingInternalSprint = true;
        try {
            mc.getConnection().send(new ServerboundPlayerCommandPacket(
                    mc.player, ServerboundPlayerCommandPacket.Action.START_SPRINTING));
        } finally {
            sendingInternalSprint = prev;
        }
    }

    /**
     * Ensures server-side isShiftKeyDown() is false before sending packet-TP movement
     * so vanilla Player.maybeBackOffFromEdge never clamps ledge hops into "moved wrongly!".
     */
    public static void ensureServerUnsneaked(Minecraft mc) {
        if (mc == null || mc.player == null || mc.getConnection() == null) return;
        long now = nowMonoMs();
        lastTpPacketMonoMs = now;
        if (serverShiftSuppressed && (now - serverShiftSuppressedAtMs) < 1000L) return;
        Input last = mc.player.getLastSentInput();
        Input unsneaked = last != null
                ? new Input(last.forward(), last.backward(), last.left(), last.right(), last.jump(), false, last.sprint())
                : Input.EMPTY;
        boolean prev = sendingInternalShift;
        sendingInternalShift = true;
        try {
            mc.getConnection().send(new ServerboundPlayerInputPacket(unsneaked));
            serverShiftSuppressed = true;
            serverShiftSuppressedAtMs = now;
        } finally {
            sendingInternalShift = prev;
        }
    }

    /** Restores server-side shift state after a packet-TP sequence completes if the local player is still sneaking. */
    public static void restoreServerShiftIfNeeded(Minecraft mc) {
        restoreServerSprintIfNeeded(mc);
        if (!serverShiftSuppressed) return;
        serverShiftSuppressed = false;
        serverShiftSuppressedAtMs = 0L;
        serverSprintSuppressed = false;
        serverSprintSuppressedAtMs = 0L;
        if (mc == null || mc.player == null || mc.getConnection() == null) return;
        Input last = mc.player.getLastSentInput();
        boolean wantShift = mc.player.isShiftKeyDown() || (last != null && last.shift());
        if (!wantShift) return;
        Input restored = last != null
                ? new Input(last.forward(), last.backward(), last.left(), last.right(), last.jump(), true, last.sprint())
                : new Input(false, false, false, false, false, true, false);
        boolean prev = sendingInternalShift;
        sendingInternalShift = true;
        try {
            mc.getConnection().send(new ServerboundPlayerInputPacket(restored));
        } finally {
            sendingInternalShift = prev;
        }
    }

    /** Checks whether a full 0.6 x 1.8 player bounding box fits cleanly at (x, y, z). */
    public static boolean isPlayerBoxClear(Minecraft mc, double x, double y, double z) {
        if (mc == null || mc.level == null) return false;
        // Use a small horizontal clearance margin (±0.32 vs player ±0.30) to avoid moved-wrongly edge clips
        AABB box = new AABB(x - 0.32, y + 0.01, z - 0.32, x + 0.32, y + 1.81, z + 0.32);
        return mc.level.noCollision(box);
    }

    /** Sends a single ServerboundMovePlayerPacket.StatusOnly pad packet inside internal move guard. */
    public static void sendStatusPad(Minecraft mc, boolean onGround) {
        if (mc == null || mc.getConnection() == null) return;
        boolean prev = sendingInternalMove;
        sendingInternalMove = true;
        try {
            mc.getConnection().send(new ServerboundMovePlayerPacket.StatusOnly(onGround, false));
        } finally {
            sendingInternalMove = prev;
        }
    }

    /** Sends an exact ServerboundMovePlayerPacket.PosRot confirm packet (without unsneak/trail side-effects). */
    public static void sendRawConfirmPosRot(Minecraft mc, Vec3 pos, float yRot, float xRot) {
        if (mc == null || mc.getConnection() == null || pos == null) return;
        boolean prev = sendingInternalMove;
        sendingInternalMove = true;
        try {
            mc.getConnection().send(new ServerboundMovePlayerPacket.PosRot(pos.x, pos.y, pos.z, yRot, xRot, false, false));
        } finally {
            sendingInternalMove = prev;
        }
    }

    /**
     * Computes how many stationary Rot pre-packets are needed before a single move packet
     * so Paper's cumulative distance threshold (100*N normal, 300*N elytra; conservative 94/285)
     * covers {@code distSq} without tripping moved-too-quickly or PacketLimiter budgets.
     *
     * @return {@code 0..maxPads} if affordable, or {@code -1} if unsafe/over budget.
     */
    public static int computeRotPadCount(Minecraft mc, double distSq, int maxPads) {
        if (mc == null || mc.player == null || maxPads < 0) return -1;
        if (mc.player.isPassenger()) return -1;
        boolean elytra = mc.player.isFallFlying();
        double mult = elytra ? 285.0 : 94.0;
        int totalNeeded = Math.max(1, (int) Math.ceil(distSq / mult));
        int pads = totalNeeded - 1;
        int hardCappedMaxPads = Math.min(2, maxPads);
        if (pads > hardCappedMaxPads) return -1;
        int availSlots = getRemainingTickMoveSlots();
        if (totalNeeded > availSlots || totalNeeded > HARD_MAX_MOVE_PKTS_PER_TICK) {
            return -1;
        }
        if (PacketLimiterController.getAvailableBurstBudget(4) < totalNeeded) {
            return -1;
        }
        return pads;
    }

    /**
     * Sends {@code pads} stationary Rot packets with clamped pitch and real onGround state.
     * Rot packets have {@code hasPosition() == false}, so MC 26.3 tick-end framing does not
     * inject extra ClientTickEnd packets between them.
     */
    public static boolean sendRotPrePads(Minecraft mc, int pads, boolean onGround) {
        if (pads <= 0) return true;
        if (mc == null || mc.player == null || mc.getConnection() == null) return false;
        if (mc.player.isPassenger() || isInAnyTeleportGrace() || isInSetbackBackoff()) return false;
        float yaw = mc.player.getYRot();
        float safePitch = Math.max(-90.0f, Math.min(90.0f, mc.player.getXRot()));
        for (int i = 0; i < pads; i++) {
            sendLookOnly(mc, yaw, safePitch, onGround);
        }
        return true;
    }

    /**
     * Pre-pads an upcoming vanilla Pos/PosRot packet (from {@code LocalPlayer.sendPosition}) with
     * stationary Rot packets when the single-tick delta exceeds Paper's moved-too-quickly threshold
     * along a collision-free straight line.
     *
     * @return {@code true} if the move is safe as-is or was successfully Rot-padded; {@code false}
     *         if the caller should fall back to velocity clamping or multi-hop routing.
     */
    public static boolean padUpcomingVanillaMoveIfNeeded(Minecraft mc, Vec3 from, Vec3 to, int maxPads) {
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null
                || from == null || to == null) {
            return false;
        }
        if (mc.player.isPassenger() || isInAnyTeleportGrace() || isInSetbackBackoff()
                || AntiSetbackController.shouldSuppressVanillaMove()) {
            return false;
        }
        double distSq = from.distanceToSqr(to);
        double mult = mc.player.isFallFlying() ? 285.0 : 94.0;
        if (distSq <= mult) return true;
        if (distSq >= 10000.0) return false;
        if (!SafePathFinder.isPathCompletelyClear(mc, from, to)) return false;
        int pads = computeRotPadCount(mc, distSq, maxPads);
        if (pads <= 0) return pads == 0;
        return sendRotPrePads(mc, pads, mc.player.onGround());
    }

    /**
     * Uses stationary Rot packets (zero ClientTickEnd framing overhead on MC 26.3) to stack
     * Paper's cumulative movement multiplier (up to 4 Rot pads + 1 real Pos/PosRot hop)
     * when straight-line collision-free.
     */
    public static boolean sendPaddedSingleHop(Minecraft mc, Vec3 from, Vec3 to, boolean onGround,
                                              boolean finalPosRot, boolean updateLocal) {
        return sendPaddedSingleHop(mc, from, to, onGround, finalPosRot, updateLocal,
                HARD_MAX_MOVE_PKTS_PER_TICK - 1, -1L);
    }

    public static boolean sendPaddedSingleHop(Minecraft mc, Vec3 from, Vec3 to, boolean onGround,
                                              boolean finalPosRot, boolean updateLocal,
                                              int maxPads, long expectedSetbackSeq) {
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null
                || from == null || to == null) {
            return false;
        }
        if (mc.player.isPassenger() || isInAnyTeleportGrace()) {
            return false;
        }
        if (expectedSetbackSeq >= 0L && (SETBACK_SEQ.get() != expectedSetbackSeq || isInSetbackBackoff())) {
            return false;
        }
        if (!SafePathFinder.isPathCompletelyClear(mc, from, to)) {
            return false;
        }
        int pads = computeRotPadCount(mc, from.distanceToSqr(to), maxPads);
        if (pads < 0) {
            return false;
        }
        float yaw = mc.player.getYRot();
        float safePitch = Math.max(-90.0f, Math.min(90.0f, mc.player.getXRot()));
        for (int i = 0; i < pads; i++) {
            sendLookOnly(mc, yaw, safePitch, onGround);
        }
        if (expectedSetbackSeq >= 0L && SETBACK_SEQ.get() != expectedSetbackSeq) {
            return false;
        }
        if (finalPosRot) {
            sendPosRot(mc, to, yaw, safePitch, onGround);
        } else {
            sendPos(mc, to, onGround);
        }
        if (updateLocal) {
            mc.player.setPos(to.x, to.y, to.z);
            mc.player.setDeltaMovement(Vec3.ZERO);
            mc.player.setOnGround(onGround);
            mc.player.resetFallDistance();
        }
        return true;
    }

    /** Sends a single ServerboundMovePlayerPacket.Pos with explicit onGround. */
    public static void sendPos(Minecraft mc, Vec3 pos, boolean onGround) {
        if (mc == null || mc.getConnection() == null || pos == null) return;
        ensureServerUnsneaked(mc);
        ensureServerUnsprinted(mc);
        lastTpPacketMonoMs = nowMonoMs();
        lastTpTargetPos = pos;
        boolean prev = sendingInternalMove;
        sendingInternalMove = true;
        try {
            mc.getConnection().send(new ServerboundMovePlayerPacket.Pos(pos.x, pos.y, pos.z, onGround, false));
            PacketTrailRenderer.recordStep(mc, pos, false);
        } finally {
            sendingInternalMove = prev;
        }
    }

    /** Sends a single ServerboundMovePlayerPacket.Pos with automatic slab/farmland-aware onGround check. */
    public static void sendPosAutoGround(Minecraft mc, Vec3 pos) {
        if (mc == null || mc.level == null || pos == null) return;
        sendPos(mc, pos, SafePathFinder.hasSolidFloor(mc.level, pos));
    }

    /** Sends a stationary ServerboundMovePlayerPacket.Rot packet (updates server yRot/xRot -> yHeadRot with zero movement). */
    public static void sendLookOnly(Minecraft mc, float yRot, float xRot, boolean onGround) {
        if (mc == null || mc.getConnection() == null) return;
        lastTpPacketMonoMs = nowMonoMs();
        boolean prev = sendingInternalMove;
        sendingInternalMove = true;
        try {
            mc.getConnection().send(new ServerboundMovePlayerPacket.Rot(yRot, xRot, onGround, false));
        } finally {
            sendingInternalMove = prev;
        }
    }

    /** Sends a single ServerboundMovePlayerPacket.PosRot. */
    public static void sendPosRot(Minecraft mc, Vec3 pos, float yRot, float xRot, boolean onGround) {
        sendPosRot(mc, pos, yRot, xRot, onGround, true);
    }

    /** Sends a single ServerboundMovePlayerPacket.PosRot with configurable trail highlight and exact recorded rotation. */
    public static void sendPosRot(Minecraft mc, Vec3 pos, float yRot, float xRot, boolean onGround, boolean markAsStrike) {
        if (mc == null || mc.getConnection() == null || pos == null) return;
        ensureServerUnsneaked(mc);
        ensureServerUnsprinted(mc);
        lastTpPacketMonoMs = nowMonoMs();
        lastTpTargetPos = pos;
        boolean prev = sendingInternalMove;
        sendingInternalMove = true;
        try {
            mc.getConnection().send(new ServerboundMovePlayerPacket.PosRot(pos.x, pos.y, pos.z, yRot, xRot, onGround, false));
            PacketTrailRenderer.recordStep(mc, pos, markAsStrike, yRot, xRot);
        } finally {
            sendingInternalMove = prev;
        }
    }

    /**
     * Sends one tick-batch of TP waypoints cleanly while guarding against vanilla's >5 packets/tick cliff.
     */
    public static Vec3 sendBatch(Minecraft mc, List<Vec3> batch, boolean updateLocal,
                                 boolean finalPosRot, boolean finalOnGround) {
        if (batch == null || batch.isEmpty() || mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) {
            return null;
        }
        int sendLimit = Math.min(batch.size(), getRemainingTickMoveSlots());
        if (sendLimit <= 0) return null;
        int lastIdx = sendLimit - 1;
        for (int i = 0; i <= lastIdx; i++) {
            Vec3 p = batch.get(i);
            if (finalPosRot && i == batch.size() - 1) {
                sendPosRot(mc, p, mc.player.getYRot(), mc.player.getXRot(), finalOnGround);
            } else {
                sendPosAutoGround(mc, p);
            }
        }
        Vec3 last = batch.get(lastIdx);
        if (updateLocal) {
            boolean lastGround = (finalPosRot && lastIdx == batch.size() - 1)
                    ? finalOnGround
                    : SafePathFinder.hasSolidFloor(mc.level, last);
            mc.player.setPos(last.x, last.y, last.z);
            mc.player.setDeltaMovement(Vec3.ZERO);
            mc.player.setOnGround(lastGround);
            mc.player.resetFallDistance();
        }
        return last;
    }

    /**
     * Sends one tick-batch of TP waypoints only if no setback occurred since {@code expectedSetbackSeq}.
     */
    public static Vec3 sendBatchGuarded(Minecraft mc, List<Vec3> batch, boolean updateLocal,
                                        boolean finalPosRot, boolean finalOnGround, long expectedSetbackSeq) {
        return sendBatchGuarded(mc, batch, updateLocal, finalPosRot, finalOnGround, expectedSetbackSeq, false);
    }

    public static Vec3 sendBatchGuarded(Minecraft mc, List<Vec3> batch, boolean updateLocal,
                                        boolean finalPosRot, boolean finalOnGround, long expectedSetbackSeq,
                                        boolean noFallOnGround) {
        if (SETBACK_SEQ.get() != expectedSetbackSeq || isInSetbackBackoff()) {
            return null;
        }
        if (batch == null || batch.isEmpty() || mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) {
            return null;
        }
        boolean forceGround = noFallOnGround && !mc.player.isFallFlying();
        int sendLimit = Math.min(batch.size(), getRemainingTickMoveSlots());
        if (sendLimit <= 0) return null;
        int lastIdx = sendLimit - 1;
        for (int i = 0; i <= lastIdx; i++) {
            if (SETBACK_SEQ.get() != expectedSetbackSeq) {
                return null;
            }
            Vec3 p = batch.get(i);
            if (finalPosRot && i == batch.size() - 1) {
                sendPosRot(mc, p, mc.player.getYRot(), mc.player.getXRot(), finalOnGround || forceGround);
            } else if (forceGround) {
                sendPos(mc, p, true);
            } else {
                sendPosAutoGround(mc, p);
            }
        }
        Vec3 last = batch.get(lastIdx);
        if (updateLocal) {
            boolean lastGround = forceGround || ((finalPosRot && lastIdx == batch.size() - 1)
                    ? finalOnGround
                    : SafePathFinder.hasSolidFloor(mc.level, last));
            mc.player.setPos(last.x, last.y, last.z);
            mc.player.setDeltaMovement(Vec3.ZERO);
            mc.player.setOnGround(lastGround);
            mc.player.resetFallDistance();
        }
        return last;
    }

    /**
     * Plans a collision-free return route from {@code fromPos} back to {@code liveGoal},
     * preferring: (1) direct clear straight line -> (2) reversed outbound waypoints + tail bridge -> (3) 3D A* fallback.
     */
    public static List<Vec3> planReturnRoute(Minecraft mc, Vec3 fromPos, Vec3 savedOrigin,
                                             List<Vec3> outboundWaypoints, Vec3 liveGoal,
                                             int maxRadius, int maxNodes) {
        if (mc == null || fromPos == null || liveGoal == null) return List.of();

        // Direct orthogonal 3D A* straight back to live client position (no detour via stale savedOrigin)
        List<Vec3> direct = SafePathFinder.findPath(mc, fromPos, liveGoal, maxRadius, maxNodes);
        if (direct != null && !direct.isEmpty()) {
            return direct;
        }
        // Fallback: reverse outbound waypoints + orthogonal tail if direct A* exceeded node budget
        if (savedOrigin != null && outboundWaypoints != null && !outboundWaypoints.isEmpty()) {
            List<Vec3> reversed = SafePathFinder.reversePath(savedOrigin, outboundWaypoints);
            if (savedOrigin.distanceToSqr(liveGoal) <= 0.0025) {
                return reversed;
            }
            List<Vec3> tail = SafePathFinder.findPath(mc, savedOrigin, liveGoal, maxRadius, Math.min(1200, maxNodes));
            if (tail != null && !tail.isEmpty()) {
                reversed.addAll(tail);
                return reversed;
            }
        }
        return List.of();
    }
}