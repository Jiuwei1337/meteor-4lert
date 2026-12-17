package com.addon4lert.util;

import com.addon4lert.modules.AntiSetbackModule;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * Handles silent anti-setback absorption and next-tick recovery on pure Paper servers,
 * plus login/respawn/pearl grace discrimination so legitimate teleports never trip TP penalties.
 */
public final class AntiSetbackController {
    private static final long WINDOW_MS = 1200L;

    private static final Deque<List<Vec3>> PENDING_RECOVER_BATCHES = new ArrayDeque<>();
    private static Vec3 pendingServerPos = null;
    private static volatile Vec3 lastObservedSetbackServerPos = null;
    private static volatile boolean suppressVanillaMoveActive = false;
    private static long windowStartMs = 0L;
    private static int windowSetbackCount = 0;
    private static int absorbedCount = 0;

    private AntiSetbackController() {}

    public static void reset() {
        PENDING_RECOVER_BATCHES.clear();
        pendingServerPos = null;
        lastObservedSetbackServerPos = null;
        suppressVanillaMoveActive = false;
        windowStartMs = 0L;
        windowSetbackCount = 0;
        absorbedCount = 0;
    }

    public static boolean shouldSuppressVanillaMove() {
        return suppressVanillaMoveActive || !PENDING_RECOVER_BATCHES.isEmpty();
    }

    public static Vec3 getLastObservedSetbackServerPos() {
        return lastObservedSetbackServerPos;
    }

    public static boolean hasPendingRecovery() {
        return !PENDING_RECOVER_BATCHES.isEmpty();
    }

    public static int getAbsorbedCount() {
        return absorbedCount;
    }

    /**
     * Invoked on main client thread at handleMovePlayer start (after PacketUtils.ensureRunningOnSameThread).
     *
     * @return {@code true} if the setback was silently swallowed and vanilla handleMovePlayer should be cancelled.
     */
    public static boolean onIncomingPositionPacket(Minecraft mc, ClientboundPlayerPositionPacket packet) {
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null || packet == null) {
            return false;
        }
        LocalPlayer player = mc.player;
        PositionMoveRotation abs = PositionMoveRotation.calculateAbsolute(
                PositionMoveRotation.of(player), packet.change(), packet.relatives());
        Vec3 srvPos = abs.position();
        Vec3 livePos = player.position();
        double distToLocal = livePos.distanceTo(srvPos);

        Vec3 lastTp = PacketTpEngine.getLastTpTargetPos();
        double distToLastTp = lastTp != null ? lastTp.distanceTo(srvPos) : distToLocal;

        if (PacketTpEngine.isInAnyTeleportGrace() || (distToLocal > 48.0 && distToLastTp > 48.0)) {
            PENDING_RECOVER_BATCHES.clear();
            pendingServerPos = null;
            suppressVanillaMoveActive = false;
            PacketTpEngine.notifySetback(mc, 0L, false);
            return false;
        }

        AntiSetbackModule mod = AntiSetbackModule.getInstance();
        if (mod != null && mod.isActive() && mod.isSilentReTp()
                && !player.isPassenger() && !player.isSleeping() && player.isAlive()) {
            long now = System.currentTimeMillis();
            if (now - windowStartMs > WINDOW_MS) {
                windowStartMs = now;
                windowSetbackCount = 0;
            }
            windowSetbackCount++;

            if (distToLocal >= 0.04
                    && distToLocal <= mod.getMaxRecoverDistance()
                    && windowSetbackCount <= mod.getMaxRetriesPerWindow()
                    && PacketTpEngine.isPlayerBoxClear(mc, livePos.x, livePos.y, livePos.z)) {
                int rad = Math.max(24, (int) Math.ceil(distToLocal) + 8);
                List<Vec3> path = SafePathFinder.findPath(mc, srvPos, livePos, rad, 2500);
                if (path != null && !path.isEmpty()) {
                    List<List<Vec3>> batches = SafePathFinder.buildTickBatches(
                            srvPos, path, PacketTpEngine.SAFE_RECOVER_PKTS, PacketTpEngine.SAFE_RECOVER_STEP);
                    if (!batches.isEmpty()) {
                        float safePitch = Math.max(-90.0f, Math.min(90.0f, abs.xRot()));
                        mc.getConnection().send(new ServerboundAcceptTeleportationPacket(
                                packet.id(), srvPos.x, srvPos.y, srvPos.z, abs.yRot(), safePitch));
                        PacketTpEngine.notifySetback(mc, 0L, false);

                        PENDING_RECOVER_BATCHES.clear();
                        PENDING_RECOVER_BATCHES.addAll(batches);
                        pendingServerPos = srvPos;
                        suppressVanillaMoveActive = true;
                        absorbedCount++;
                        mod.logDebugMsg("[AntiSetback] Swallowed %.2fm setback (%d/%d), queued %d tick(s) recovery.",
                                distToLocal, windowSetbackCount, mod.getMaxRetriesPerWindow(), batches.size());
                        return true;
                    }
                }
            } else if (windowSetbackCount > mod.getMaxRetriesPerWindow()) {
                mod.logDebugMsg("[AntiSetback] Circuit breaker tripped (%d/%d); yielding to real setback.",
                        windowSetbackCount, mod.getMaxRetriesPerWindow());
            }
        }

        PENDING_RECOVER_BATCHES.clear();
        pendingServerPos = null;
        suppressVanillaMoveActive = false;
        lastObservedSetbackServerPos = srvPos;
        PacketTpEngine.notifySetback(mc, PacketTpEngine.DEFAULT_SETBACK_BACKOFF_MS, true);
        return false;
    }

    public static void onClientTickEnd(Minecraft mc) {
        if (PENDING_RECOVER_BATCHES.isEmpty()) {
            suppressVanillaMoveActive = false;
            return;
        }
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) {
            reset();
            return;
        }
        PacketTpEngine.suppressVanillaMoveThisTick();

        AntiSetbackModule mod = AntiSetbackModule.getInstance();
        Vec3 livePos = mc.player.position();
        if (mod != null && mod.isEmptyPacketPad()
                && pendingServerPos != null
                && PacketTpEngine.sendPaddedSingleHop(mc, pendingServerPos, livePos, mc.player.onGround(), true, false)) {
            PENDING_RECOVER_BATCHES.clear();
            pendingServerPos = null;
            suppressVanillaMoveActive = false;
            return;
        }

        List<Vec3> batch = PENDING_RECOVER_BATCHES.pollFirst();
        if (batch == null || batch.isEmpty()) {
            pendingServerPos = null;
            suppressVanillaMoveActive = !PENDING_RECOVER_BATCHES.isEmpty();
            return;
        }
        boolean isFinal = PENDING_RECOVER_BATCHES.isEmpty();
        if (isFinal) {
            Vec3 plannedLast = batch.get(batch.size() - 1);
            if (plannedLast.distanceToSqr(livePos) > 0.0025 && plannedLast.distanceTo(livePos) <= 4.5
                    && SafePathFinder.isPathCompletelyClear(mc, plannedLast, livePos)
                    && batch.size() < PacketTpEngine.SAFE_RECOVER_PKTS) {
                batch = new java.util.ArrayList<>(batch);
                batch.add(livePos);
            }
        }
        Vec3 sent = PacketTpEngine.sendBatch(mc, batch, false, isFinal, mc.player.onGround());
        pendingServerPos = isFinal ? null : sent;
        if (isFinal) {
            suppressVanillaMoveActive = false;
        }
    }
}