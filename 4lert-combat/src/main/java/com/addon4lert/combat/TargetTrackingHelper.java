package com.addon4lert.combat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/**
 * Shared velocity lead prediction and mid-flight drift tracking utilities
 * used by both {@code SpearKineticModule} and {@code MaceSlamModule}.
 */
public final class TargetTrackingHelper {
    public static final double DEFAULT_MAX_LEAD_TICKS = 6.0;
    public static final double DEFAULT_MAX_LEAD_DISP = 6.5;
    public static final double MAX_VALID_VEL_PER_TICK = 2.5;
    public static final double TELEPORT_SPIKE_SQR = 20.25; // 4.5 blocks/tick

    private TargetTrackingHelper() {}

    /**
     * Estimates one-way network latency in 50ms Minecraft ticks (clamped to 0.25..3.0 ticks).
     */
    public static double getOneWayPingTicks(Minecraft mc) {
        if (mc == null || mc.player == null || mc.getConnection() == null) return 0.5;
        PlayerInfo info = mc.getConnection().getPlayerInfo(mc.player.getUUID());
        if (info == null) return 0.5;
        int rttMs = info.getLatency();
        if (rttMs <= 0) return 0.35;
        return Math.max(0.25, Math.min(3.0, rttMs / 100.0));
    }

    /**
     * Clamps a per-tick velocity vector to a physically plausible maximum speed.
     */
    public static Vec3 clampVelocity(Vec3 vel) {
        if (vel == null) return Vec3.ZERO;
        double lenSq = vel.lengthSqr();
        if (lenSq <= MAX_VALID_VEL_PER_TICK * MAX_VALID_VEL_PER_TICK) return vel;
        return vel.scale(MAX_VALID_VEL_PER_TICK / Math.sqrt(lenSq));
    }

    /**
     * Computes instantaneous per-tick target velocity from position delta (ignoring teleport spikes).
     */
    public static Vec3 estimateInstantVelocity(Entity target) {
        if (target == null) return Vec3.ZERO;
        Vec3 delta = target.position().subtract(target.xo, target.yo, target.zo);
        if (delta.lengthSqr() < 1e-6) {
            delta = target.getDeltaMovement();
        }
        if (delta.lengthSqr() > TELEPORT_SPIKE_SQR) return Vec3.ZERO;
        return clampVelocity(delta);
    }

    /**
     * Extrapolates target displacement for {@code extraTicks + oneWayPing} scaled by {@code leadScale}.
     */
    public static Vec3 predictOffset(Minecraft mc, Entity target, Vec3 velocity,
                                     double extraTicks, double leadScale, double maxDisp) {
        if (target == null || velocity == null || leadScale <= 0.01) return Vec3.ZERO;
        if (velocity.lengthSqr() < 1e-5) return Vec3.ZERO;

        double leadTicks = Math.min(DEFAULT_MAX_LEAD_TICKS,
                Math.max(0.0, (extraTicks + getOneWayPingTicks(mc)) * leadScale));
        Vec3 offset = velocity.scale(leadTicks);
        if (offset.lengthSqr() > maxDisp * maxDisp) {
            offset = offset.scale(maxDisp / offset.length());
        }
        return offset;
    }

    /**
     * Returns true when a target abruptly reversed direction (cos < 0.25) or sharply decelerated (< 45% speed),
     * indicating linear lead should be halved to avoid overshooting into empty air.
     */
    public static boolean isSharpTurnOrDecel(Vec3 prevVel, Vec3 curVel) {
        if (prevVel == null || curVel == null) return false;
        double prevSq = prevVel.lengthSqr();
        double curSq = curVel.lengthSqr();
        if (prevSq < 1e-4) return false;
        if (curSq < prevSq * 0.20) return true; // speed dropped below ~45%
        double dot = prevVel.dot(curVel);
        double cos = dot / Math.sqrt(prevSq * curSq);
        return cos < 0.25; // > ~75 degree turn or reversal
    }

    /**
     * Scales the mid-flight repath drift threshold down as remaining hops decrease,
     * keeping long-range flight smooth while catching last-second dodges (~1.0-1.2m) at 2-3 hops out.
     */
    public static double adaptiveDriftThreshold(double baseDrift, int remainingHops) {
        double base = Math.max(1.0, baseDrift);
        if (remainingHops <= 2) {
            return Math.max(1.0, Math.min(base, base * 0.45));
        }
        if (remainingHops == 3) {
            return Math.max(1.15, Math.min(base, base * 0.58));
        }
        if (remainingHops == 4) {
            return Math.max(1.35, Math.min(base, base * 0.78));
        }
        return base;
    }

    /**
     * Checks whether a flying/moving target has drifted far enough from the planned endpoint
     * to justify a mid-flight 6-neighbor 3D A* re-route.
     */
    public static boolean shouldMidFlightRepath(Vec3 plannedAnchor, Vec3 predictedTargetPos,
                                                double driftThreshold, int repathCount, int maxRepaths) {
        if (plannedAnchor == null || predictedTargetPos == null) return false;
        if (repathCount >= maxRepaths) return false;
        double thresh = Math.max(0.8, driftThreshold);
        return plannedAnchor.distanceToSqr(predictedTargetPos) >= thresh * thresh;
    }

    /**
     * Lightweight per-entity exponential moving average velocity smoother with sharp-turn/decel damping.
     */
    public static final class VelocityTracker {
        private int entityId = -1;
        private Vec3 lastPos = null;
        private Vec3 smoothVel = Vec3.ZERO;
        private int turnDampTicks = 0;

        public void reset() {
            entityId = -1;
            lastPos = null;
            smoothVel = Vec3.ZERO;
            turnDampTicks = 0;
        }

        public void update(Entity target) {
            if (target == null || !target.isAlive()) {
                reset();
                return;
            }
            Vec3 cur = target.position();
            if (target.getId() != entityId || lastPos == null) {
                entityId = target.getId();
                lastPos = cur;
                smoothVel = estimateInstantVelocity(target);
                turnDampTicks = 0;
                return;
            }
            Vec3 step = cur.subtract(lastPos);
            lastPos = cur;
            if (step.lengthSqr() > TELEPORT_SPIKE_SQR) {
                smoothVel = Vec3.ZERO;
                turnDampTicks = 2;
                return;
            }
            Vec3 clamped = clampVelocity(step);
            if (isSharpTurnOrDecel(smoothVel, clamped)) {
                turnDampTicks = 2;
            } else if (turnDampTicks > 0) {
                turnDampTicks--;
            }
            // Fast-response EMA (0.65 new + 0.35 old) so sudden Bat/Wither turns converge within 1-2 ticks
            smoothVel = smoothVel.scale(0.35).add(clamped.scale(0.65));
        }

        public Vec3 getVelocity(Entity target) {
            if (target == null) return Vec3.ZERO;
            if (target.getId() == entityId && lastPos != null) {
                return smoothVel;
            }
            return estimateInstantVelocity(target);
        }

        public Vec3 getTurnDampedVelocity(Entity target) {
            Vec3 v = getVelocity(target);
            if (target != null && target.getId() == entityId && turnDampTicks > 0) {
                return v.scale(0.5);
            }
            return v;
        }
    }
}
