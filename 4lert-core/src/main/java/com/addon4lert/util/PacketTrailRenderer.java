package com.addon4lert.util;

import com.mojang.blaze3d.vertex.PoseStack;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

/**
 * Global 3D wireframe + cached static translucent local player-model visualizer for every movement packet
 * sent by 4lert modules (SpearKinetic, MaceSlam, TpPickup, EndermanDodge, PrinterHelper, etc.).
 */
public final class PacketTrailRenderer {
    public static volatile boolean enabled = false;
    public static volatile int durationMs = 900;
    public static volatile double minPlayerDistance = 2.0;
    public static volatile boolean renderPlayerModel = true;
    public static volatile float modelAlpha = 0.55f;
    public static volatile boolean modelFade = true;

    private static final int MAX_STEPS = 96;
    private static final long CHAIN_BREAK_MS = 450L;

    // Reused mutable Color instances to eliminate per-frame allocations inside onRender3D
    private static final Color POSROT_LINE = new Color(255, 55, 130, 235);
    private static final Color POSROT_SIDE = new Color(255, 55, 130, 64);
    private static final Color RETURN_LINE = new Color(80, 255, 150, 235);
    private static final Color RETURN_SIDE = new Color(80, 255, 150, 42);
    private static final Color OUT_LINE = new Color(0, 210, 255, 235);
    private static final Color OUT_SIDE = new Color(0, 210, 255, 42);

    private static final Deque<Step> steps = new ArrayDeque<>();
    private static Vec3 lastRecordedPos = null;
    private static long lastRecordMs = 0L;
    private static boolean submittingGhosts = false;
    private static int currentGhostAlphaByte = 255;

    private PacketTrailRenderer() {
    }

    public static boolean isRenderingGhost() {
        return submittingGhosts;
    }

    public static int getCurrentGhostAlphaByte() {
        return currentGhostAlphaByte;
    }

    public static synchronized void clear() {
        steps.clear();
        lastRecordedPos = null;
        lastRecordMs = 0L;
    }

    public static synchronized void recordStep(Minecraft mc, Vec3 dest, boolean isPosRot) {
        float yRot = (mc != null && mc.player != null) ? mc.player.getYRot() : 0.0f;
        float xRot = (mc != null && mc.player != null) ? mc.player.getXRot() : 0.0f;
        recordStep(mc, dest, isPosRot, yRot, xRot);
    }

    public static synchronized void recordStep(Minecraft mc, Vec3 dest, boolean isPosRot, float yRot, float xRot) {
        if (!enabled || dest == null || mc == null || mc.player == null) return;
        long now = System.currentTimeMillis();
        Vec3 localPos = mc.player.position();
        Vec3 from = (lastRecordedPos != null && (now - lastRecordMs) <= CHAIN_BREAK_MS)
                ? lastRecordedPos
                : localPos;

        if (from.distanceToSqr(dest) < 0.01) {
            lastRecordedPos = dest;
            lastRecordMs = now;
            return;
        }

        boolean isReturning = !isPosRot
                && dest.distanceToSqr(localPos) + 0.25 < from.distanceToSqr(localPos);

        boolean crouching = mc.player.isCrouching();
        boolean usingItem = mc.player.isUsingItem();
        float ticksUsing = usingItem ? mc.player.getTicksUsingItem() : 0.0f;
        boolean fallFlying = mc.player.isFallFlying();

        Step step = new Step(from, dest, now, isPosRot, isReturning, yRot, xRot, crouching, usingItem, ticksUsing, fallFlying);
        if (renderPlayerModel && mc.isSameThread() && mc.getEntityRenderDispatcher() != null) {
            step.cachedState = captureFrozenGhostState(mc.getEntityRenderDispatcher(), mc, step);
        }
        steps.addLast(step);
        while (steps.size() > MAX_STEPS) {
            steps.pollFirst();
        }
        lastRecordedPos = dest;
        lastRecordMs = now;
    }

    /**
     * Submits cached, completely frozen, translucent local-player models inside the 3D trail boxes,
     * fading out in exact frame-for-frame sync with the wireframe boxes.
     */
    private static EntityRenderState captureFrozenGhostState(EntityRenderDispatcher dispatcher, Minecraft mc, Step s) {
        if (dispatcher == null || mc == null || mc.player == null || s == null) return null;
        try {
            EntityRenderState state = dispatcher.extractEntity(mc.player, 1.0f);
            if (state == null) return null;
            state.x = s.to.x;
            state.y = s.to.y;
            state.z = s.to.z;
            state.nameTag = null;
            state.shadowRadius = 0.0f;
            state.shadowPieces.clear();
            state.isInvisible = false;
            state.displayFireAnimation = false;
            state.ageInTicks = 0.0f;
            if (state instanceof AvatarRenderState avatar) {
                // Freeze exact packet rotation & pose at send-time so live movement/swings/item-swaps NEVER move old ghosts
                avatar.bodyRot = s.yRot;
                avatar.yRot = 0.0f;
                avatar.xRot = s.xRot;
                avatar.walkAnimationPos = 0.0f;
                avatar.walkAnimationSpeed = 0.0f;
                avatar.speedValue = 1.0f;
                avatar.swingAnimation = 0.0f;
                avatar.currentSwing = null;
                avatar.capeFlap = 0.0f;
                avatar.capeLean = 0.0f;
                avatar.capeLean2 = 0.0f;
                avatar.swimAmount = 0.0f;
                avatar.isVisuallySwimming = false;
                avatar.isCrouching = s.crouching;
                avatar.isFallFlying = s.fallFlying;
                avatar.fallFlyingTimeInTicks = s.fallFlying ? 20.0f : 0.0f;
                avatar.shouldApplyFlyingYRot = false;
                avatar.flyingYRot = 0.0f;
                avatar.elytraRotX = 0.0f;
                avatar.elytraRotY = 0.0f;
                avatar.elytraRotZ = 0.0f;
                avatar.isUsingItem = s.usingItem;
                avatar.ticksUsingItem = s.ticksUsing;
                if (avatar.headEquipment != null && !avatar.headEquipment.isEmpty()) avatar.headEquipment = avatar.headEquipment.copy();
                if (avatar.chestEquipment != null && !avatar.chestEquipment.isEmpty()) avatar.chestEquipment = avatar.chestEquipment.copy();
                if (avatar.legsEquipment != null && !avatar.legsEquipment.isEmpty()) avatar.legsEquipment = avatar.legsEquipment.copy();
                if (avatar.feetEquipment != null && !avatar.feetEquipment.isEmpty()) avatar.feetEquipment = avatar.feetEquipment.copy();
                if (avatar.rightHandItemStack != null && !avatar.rightHandItemStack.isEmpty()) avatar.rightHandItemStack = avatar.rightHandItemStack.copy();
                if (avatar.leftHandItemStack != null && !avatar.leftHandItemStack.isEmpty()) avatar.leftHandItemStack = avatar.leftHandItemStack.copy();
                avatar.arrowCount = 0;
                avatar.stingerCount = 0;
            }
            return state;
        } catch (Throwable t) {
            DiagnosticLog.debugOnce("PacketTrailRenderer:capture", "Failed to capture frozen ghost state", t);
            return null;
        }
    }

    public static void submitGhostModels(EntityRenderDispatcher dispatcher, PoseStack poseStack,
                                         LevelRenderState levelRenderState, SubmitNodeCollector collector) {
        if (!enabled || !renderPlayerModel || submittingGhosts) return;
        if (dispatcher == null || poseStack == null || levelRenderState == null
                || levelRenderState.cameraRenderState == null || collector == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.level == null) return;

        long now = System.currentTimeMillis();
        double ttl = Math.max(150.0, durationMs);
        Vec3 livePos = mc.player.position();
        Vec3 camPos = levelRenderState.cameraRenderState.pos;
        if (camPos == null) return;
        double minDist = Math.max(0.0, minPlayerDistance);
        double minDistSq = minDist * minDist;

        List<Step> snapshot;
        synchronized (PacketTrailRenderer.class) {
            if (steps.isEmpty()) return;
            snapshot = new ArrayList<>(steps.size());
            for (Step s : steps) {
                long age = now - s.createdMs;
                if (age >= ttl) continue;
                double frac = Math.max(0.0, Math.min(1.0, 1.0 - (age / ttl)));
                int lineAlpha = (int) Math.round(235 * frac);
                if (lineAlpha < 8) continue; // Exact same cutoff as onRender3D so boxes & models vanish together
                if (s.to.distanceToSqr(livePos) >= minDistSq) {
                    snapshot.add(s);
                }
            }
        }
        if (snapshot.isEmpty()) return;

        float baseAlpha = Math.max(0.05f, Math.min(1.0f, modelAlpha));
        boolean fade = modelFade;

        submittingGhosts = true;
        try {
            for (Step s : snapshot) {
                long age = now - s.createdMs;
                double frac = Math.max(0.0, Math.min(1.0, 1.0 - (age / ttl)));
                float effAlpha = fade ? (float) (baseAlpha * frac) : baseAlpha;
                int alphaByte = Math.max(10, Math.min(255, Math.round(effAlpha * 255.0f)));
                currentGhostAlphaByte = alphaByte;

                // Use the frozen EntityRenderState captured at exact packet-send time (fallback only if recorded off-thread)
                EntityRenderState state = s.cachedState;
                if (state == null) {
                    state = captureFrozenGhostState(dispatcher, mc, s);
                    if (state == null) continue;
                    s.cachedState = state;
                }
                state.distanceToCameraSq = s.to.distanceToSqr(camPos);

                dispatcher.submit(
                        state,
                        levelRenderState.cameraRenderState,
                        s.to.x - camPos.x,
                        s.to.y - camPos.y,
                        s.to.z - camPos.z,
                        poseStack,
                        collector
                );
            }
        } catch (Throwable t) {
            DiagnosticLog.debugOnce("PacketTrailRenderer:catch-1", "Handled exception in PacketTrailRenderer", t);
        } finally {
            submittingGhosts = false;
            currentGhostAlphaByte = 255;
        }
    }

    @EventHandler
    public static void onRender3D(Render3DEvent event) {
        if (!enabled) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.level == null) return;

        long now = System.currentTimeMillis();
        double ttl = Math.max(150.0, durationMs);
        Vec3 livePos = mc.player.position();
        double minDist = Math.max(0.0, minPlayerDistance);
        double minDistSq = minDist * minDist;

        synchronized (PacketTrailRenderer.class) {
            if (steps.isEmpty()) return;
            Iterator<Step> it = steps.iterator();
            while (it.hasNext()) {
                Step s = it.next();
                long age = now - s.createdMs;
                if (age >= ttl) {
                    it.remove();
                    continue;
                }
                double frac = Math.max(0.0, Math.min(1.0, 1.0 - (age / ttl)));
                int lineAlpha = (int) Math.round(235 * frac);
                int sideAlpha = (int) Math.round(42 * frac);
                if (lineAlpha < 8) continue;

                Color lc;
                Color sc;
                if (s.isPosRot) {
                    lc = POSROT_LINE;
                    sc = POSROT_SIDE;
                    lc.a = lineAlpha;
                    sc.a = Math.min(255, sideAlpha + 22);
                } else if (s.isReturning) {
                    lc = RETURN_LINE;
                    sc = RETURN_SIDE;
                    lc.a = lineAlpha;
                    sc.a = sideAlpha;
                } else {
                    lc = OUT_LINE;
                    sc = OUT_SIDE;
                    lc.a = lineAlpha;
                    sc.a = sideAlpha;
                }

                // Hide lines, boxes & models closer than minPlayerDistance to player's own position
                if (s.to.distanceToSqr(livePos) >= minDistSq) {
                    if (s.from.distanceToSqr(livePos) >= minDistSq) {
                        event.renderer.line(
                                s.from.x, s.from.y + 0.9, s.from.z,
                                s.to.x, s.to.y + 0.9, s.to.z,
                                lc
                        );
                    }
                    event.renderer.box(
                            s.to.x - 0.3, s.to.y, s.to.z - 0.3,
                            s.to.x + 0.3, s.to.y + 1.8, s.to.z + 0.3,
                            sc, lc, ShapeMode.Both, 0
                    );
                }
            }
        }
    }

    private static final class Step {
        final Vec3 from;
        final Vec3 to;
        final long createdMs;
        final boolean isPosRot;
        final boolean isReturning;
        final float yRot;
        final float xRot;
        final boolean crouching;
        final boolean usingItem;
        final float ticksUsing;
        final boolean fallFlying;
        EntityRenderState cachedState;

        Step(Vec3 from, Vec3 to, long createdMs, boolean isPosRot, boolean isReturning,
             float yRot, float xRot, boolean crouching, boolean usingItem, float ticksUsing, boolean fallFlying) {
            this.from = from;
            this.to = to;
            this.createdMs = createdMs;
            this.isPosRot = isPosRot;
            this.isReturning = isReturning;
            this.yRot = yRot;
            this.xRot = xRot;
            this.crouching = crouching;
            this.usingItem = usingItem;
            this.ticksUsing = ticksUsing;
            this.fallFlying = fallFlying;
        }
    }
}
