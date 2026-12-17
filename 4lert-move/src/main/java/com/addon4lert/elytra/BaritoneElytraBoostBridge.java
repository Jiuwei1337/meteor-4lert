package com.addon4lert.elytra;


import com.addon4lert.util.DiagnosticLog;
import com.addon4lert.baritone.BaritoneBridge;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.movement.ElytraBoost;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

/**
 * Bridges Baritone's #elytra pathfinding (IElytraProcess) directly to Meteor Client's ElytraBoost:
 * - Zero-firework takeoff & cruise boosting with ElytraBoost firework-duration auto-boosted to 255.
 * - Eliminates Baritone's "no fireworks" & "almost out of elytra durability or fireworks" spam/lag.
 * - Immediately cancels active 255-duration boost fireworks on LANDING / destination approach.
 * - Detects stuck landings (>6s circling) and automatically re-targets a nearby open 3x3 solid landing spot.
 */
public final class BaritoneElytraBoostBridge {
    private static boolean baritoneResolved = false;
    private static boolean baritoneAvailable = false;
    private static Method getProviderMethod;
    private static Method getPrimaryBaritoneMethod;
    private static Method getElytraProcessMethod;
    private static Method elytraIsActiveMethod;
    private static Method elytraDestinationMethod;

    // Reflection handles for silencing Baritone ElytraBehavior's internal firework attempts & reading State
    private static boolean behaviorFieldsResolved = false;
    private static Field elytraProcessBehaviorField;
    private static Field elytraBehaviorCooldownField;
    private static Field elytraProcessStateField;

    private static boolean boostFieldsResolved = false;
    private static Method elytraBoostMethod;
    private static Field elytraBoostFireworksField;

    private static final class RuntimeState {
        int jumpCooldownTicks = 0;
        long lastDeployMs = 0L;
        long lastBoostMs = 0L;
        int settingsVerifyTicks = 0;
        int landingStuckTicks = 0;
        long lastLandingRetargetMs = 0L;
        Vec3 circleAnchorPos = null;
        int circleAnchorTicks = 0;
        int groundedLandingTicks = 0;
        boolean boostedByBridge = false;
        volatile boolean bridgeEnabledFlag = false;

        boolean baritoneSettingsPatched = false;
        boolean savedAllowEmergencyLand = true;
        int savedMinFireworks = 5;
        double savedFireworkSpeed = 1.2;
        boolean savedConserveFireworks = true;

        boolean fireworkDurationPatched = false;
        Integer savedFireworkDuration = null;

        void resetFlightCounters() {
            jumpCooldownTicks = 0;
            lastDeployMs = 0L;
            lastBoostMs = 0L;
            settingsVerifyTicks = 0;
            landingStuckTicks = 0;
            groundedLandingTicks = 0;
            lastLandingRetargetMs = 0L;
            circleAnchorPos = null;
            circleAnchorTicks = 0;
        }
    }

    private static final RuntimeState STATE = new RuntimeState();

    public static boolean isBridgeEnabled() {
        return STATE.bridgeEnabledFlag;
    }

    public static void setBridgeEnabled(boolean enabled) {
        STATE.bridgeEnabledFlag = enabled;
    }

    private BaritoneElytraBoostBridge() {}

    public static void reset() {
        STATE.jumpCooldownTicks = 0;
        STATE.lastDeployMs = 0L;
        STATE.lastBoostMs = 0L;
        STATE.settingsVerifyTicks = 0;
        STATE.landingStuckTicks = 0;
        STATE.groundedLandingTicks = 0;
        STATE.lastLandingRetargetMs = 0L;
        STATE.circleAnchorPos = null;
        STATE.circleAnchorTicks = 0;
        if (STATE.boostedByBridge) {
            cancelActiveBoostFireworks(Minecraft.getInstance());
            STATE.boostedByBridge = false;
        }
        restoreBaritoneSettingsIfNeeded();
        restoreFireworkDurationIfNeeded();
    }

    public static void ensureZeroFireworkBaritoneSettings() {
        if (!BaritoneBridge.isBaritoneLoaded()) return;
        if (!STATE.baritoneSettingsPatched) {
            STATE.savedAllowEmergencyLand = BaritoneBridge.getBooleanSetting("elytraAllowEmergencyLand", true);
            STATE.savedMinFireworks = BaritoneBridge.getIntSetting("elytraMinFireworksBeforeLanding", 5);
            STATE.savedFireworkSpeed = BaritoneBridge.getDoubleSetting("elytraFireworkSpeed", 1.2);
            STATE.savedConserveFireworks = BaritoneBridge.getBooleanSetting("elytraConserveFireworks", true);
            STATE.baritoneSettingsPatched = true;
            STATE.settingsVerifyTicks = 0;
            applyZeroFireworkBaritoneSettings();
            return;
        }
        if (++STATE.settingsVerifyTicks >= 40) {
            STATE.settingsVerifyTicks = 0;
            applyZeroFireworkBaritoneSettings();
        }
    }

    private static void applyZeroFireworkBaritoneSettings() {
        if (BaritoneBridge.getBooleanSetting("elytraAllowEmergencyLand", true)) {
            BaritoneBridge.setBooleanSettingInMemory("elytraAllowEmergencyLand", false);
        }
        // Baritone checks (fireworkCount <= elytraMinFireworksBeforeLanding), so -1 ensures 0 fireworks NEVER triggers warning!
        if (BaritoneBridge.getIntSetting("elytraMinFireworksBeforeLanding", 5) >= 0) {
            BaritoneBridge.setIntSettingInMemory("elytraMinFireworksBeforeLanding", -1);
        }
        // Setting elytraFireworkSpeed to 0.0 prevents Baritone's normal firework speed trigger completely.
        if (BaritoneBridge.getDoubleSetting("elytraFireworkSpeed", 1.2) > 0.0) {
            BaritoneBridge.setDoubleSettingInMemory("elytraFireworkSpeed", 0.0);
        }
        // Prevent Baritone from pitching down to conserve fireworks (causes slow dive into Nether lava)
        if (BaritoneBridge.getBooleanSetting("elytraConserveFireworks", true)) {
            BaritoneBridge.setBooleanSettingInMemory("elytraConserveFireworks", false);
        }
    }

    public static void restoreBaritoneSettingsIfNeeded() {
        if (!STATE.baritoneSettingsPatched) return;
        STATE.baritoneSettingsPatched = false;
        STATE.settingsVerifyTicks = 0;
        if (BaritoneBridge.isBaritoneLoaded()) {
            BaritoneBridge.setBooleanSettingInMemory("elytraAllowEmergencyLand", STATE.savedAllowEmergencyLand);
            BaritoneBridge.setIntSettingInMemory("elytraMinFireworksBeforeLanding", STATE.savedMinFireworks);
            BaritoneBridge.setDoubleSettingInMemory("elytraFireworkSpeed", STATE.savedFireworkSpeed);
            BaritoneBridge.setBooleanSettingInMemory("elytraConserveFireworks", STATE.savedConserveFireworks);
        }
    }

    @SuppressWarnings("unchecked")
    private static void ensureMaxFireworkDuration() {
        Modules modules = Modules.get();
        if (modules == null) return;
        ElytraBoost eb = modules.get(ElytraBoost.class);
        if (eb == null) return;
        Setting<Integer> duration = (Setting<Integer>) eb.settings.get("firework-duration");
        if (duration == null) return;
        if (!STATE.fireworkDurationPatched) {
            STATE.savedFireworkDuration = duration.get();
            STATE.fireworkDurationPatched = true;
        }
        if (!Integer.valueOf(255).equals(duration.get())) {
            duration.set(255);
        }
    }

    @SuppressWarnings("unchecked")
    private static void restoreFireworkDurationIfNeeded() {
        if (!STATE.fireworkDurationPatched) return;
        STATE.fireworkDurationPatched = false;
        Integer prev = STATE.savedFireworkDuration;
        STATE.savedFireworkDuration = null;
        if (prev == null) return;
        Modules modules = Modules.get();
        if (modules == null) return;
        ElytraBoost eb = modules.get(ElytraBoost.class);
        if (eb == null) return;
        Setting<Integer> duration = (Setting<Integer>) eb.settings.get("firework-duration");
        if (duration != null) {
            duration.set(prev);
        }
    }

    private static void resolveBehaviorAndStateFields(Object elytraProcess) {
        if (behaviorFieldsResolved || elytraProcess == null) return;
        behaviorFieldsResolved = true;
        try {
            Class<?> behaviorCls = Class.forName("baritone.process.elytra.ElytraBehavior");
            for (Field f : elytraProcess.getClass().getDeclaredFields()) {
                if (behaviorCls.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    elytraProcessBehaviorField = f;
                } else if (f.getType().isEnum() && f.getType().getName().contains("ElytraProcess$State")) {
                    f.setAccessible(true);
                    elytraProcessStateField = f;
                }
            }
            if (elytraProcessBehaviorField != null) {
                for (Field f : behaviorCls.getDeclaredFields()) {
                    if ("a".equals(f.getName()) && f.getType() == int.class) {
                        f.setAccessible(true);
                        elytraBehaviorCooldownField = f;
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneElytraBoostBridge:catch-1", "Handled exception in BaritoneElytraBoostBridge", t);
        }
    }

    private static void suppressBaritoneFireworkAttempt(Object elytraProcess) {
        resolveBehaviorAndStateFields(elytraProcess);
        if (elytraProcessBehaviorField == null || elytraBehaviorCooldownField == null) return;
        try {
            Object behavior = elytraProcessBehaviorField.get(elytraProcess);
            if (behavior != null) {
                int cur = elytraBehaviorCooldownField.getInt(behavior);
                if (cur < 10) {
                    elytraBehaviorCooldownField.setInt(behavior, 20);
                }
            }
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneElytraBoostBridge:catch-2", "Handled exception in BaritoneElytraBoostBridge", t);
        }
    }

    private static boolean isBaritoneLandingState(Object elytraProcess) {
        resolveBehaviorAndStateFields(elytraProcess);
        if (elytraProcessStateField == null || elytraProcess == null) return false;
        try {
            Object state = elytraProcessStateField.get(elytraProcess);
            if (state instanceof Enum<?> e) {
                return "LANDING".equals(e.name()) || "f".equals(e.name());
            }
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneElytraBoostBridge:catch-3", "Handled exception in BaritoneElytraBoostBridge", t);
        }
        return false;
    }

    private static void resolveBoostHandles() {
        if (boostFieldsResolved) return;
        boostFieldsResolved = true;
        try {
            Method m = ElytraBoost.class.getDeclaredMethod("boost");
            m.setAccessible(true);
            elytraBoostMethod = m;
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneElytraBoostBridge:catch-4", "Handled exception in BaritoneElytraBoostBridge", t);
        }
        try {
            Field f = ElytraBoost.class.getDeclaredField("fireworks");
            f.setAccessible(true);
            elytraBoostFireworksField = f;
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneElytraBoostBridge:catch-5", "Handled exception in BaritoneElytraBoostBridge", t);
        }
    }

    /**
     * Immediately cancels any active client-side ElytraBoost firework rockets (crucial when
     * firework-duration is 255 so Baritone can decelerate and land cleanly).
     */
    @SuppressWarnings("unchecked")
    private static void cancelActiveBoostFireworks(Minecraft mc) {
        resolveBoostHandles();
        Modules modules = Modules.get();
        if (modules != null && elytraBoostFireworksField != null) {
            ElytraBoost eb = modules.get(ElytraBoost.class);
            if (eb != null) {
                try {
                    Object obj = elytraBoostFireworksField.get(eb);
                    if (obj instanceof Set<?> set && !set.isEmpty()) {
                        for (Object item : set) {
                            if (item instanceof FireworkRocketEntity fw) {
                                fw.discard();
                                if (mc != null && mc.level != null) {
                                    mc.level.removeEntity(fw.getId(), Entity.RemovalReason.DISCARDED);
                                }
                            }
                        }
                        set.clear();
                    }
                } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneElytraBoostBridge:catch-6", "Handled exception in BaritoneElytraBoostBridge", t);
        }
            }
        }
        if (mc != null && mc.player != null && mc.level != null) {
            AABB nearBox = mc.player.getBoundingBox().inflate(6.0);
            for (FireworkRocketEntity fw : mc.level.getEntitiesOfClass(FireworkRocketEntity.class, nearBox, Entity::isAlive)) {
                fw.discard();
                mc.level.removeEntity(fw.getId(), Entity.RemovalReason.DISCARDED);
            }
        }
    }

    private static BlockPos findCleanLandingSpot(Level level, BlockPos center) {
        if (level == null || center == null) return null;
        boolean hasCeiling = level.dimensionType().hasCeiling();
        int minY = level.getMinY() + 2;
        int maxY = hasCeiling ? Math.min(122, level.getMaxY() - 5) : (level.getMaxY() - 5);
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;

        for (int r = 6; r <= 40; r += 4) {
            for (int dx = -r; dx <= r; dx += 4) {
                for (int dz = -r; dz <= r; dz += 4) {
                    if (Math.abs(dx) != r && Math.abs(dz) != r) continue;
                    int x = center.getX() + dx;
                    int z = center.getZ() + dz;
                    if (!level.hasChunk(x >> 4, z >> 4)) continue;

                    int foundY = -1;
                    if (hasCeiling) {
                        // In Nether/ceilinged dimensions, scan below the ceiling around player height instead of Heightmap (which hits y=128 bedrock roof!)
                        int scanTop = Math.min(maxY, center.getY() + 14);
                        int scanBot = Math.max(minY, center.getY() - 28);
                        for (int y = scanTop; y >= scanBot; y--) {
                            if (isOpenLandingPad(level, x, y, z)) {
                                foundY = y;
                                break;
                            }
                        }
                    } else {
                        int surfY = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
                        if (surfY > minY && surfY < maxY && isOpenLandingPad(level, x, surfY, z)) {
                            foundY = surfY;
                        }
                    }

                    if (foundY != -1) {
                        double dSq = (double) dx * dx + (double) dz * dz;
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = new BlockPos(x, foundY, z);
                        }
                    }
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    private static boolean isOpenLandingPad(Level level, int x, int surfY, int z) {
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (int ox = -1; ox <= 1; ox++) {
            for (int oz = -1; oz <= 1; oz++) {
                p.set(x + ox, surfY - 1, z + oz);
                BlockState floor = level.getBlockState(p);
                if (floor.getCollisionShape(level, p).isEmpty()) return false;
                if (!floor.getFluidState().isEmpty()) return false;
                if (floor.is(Blocks.MAGMA_BLOCK) || floor.is(Blocks.CACTUS) || floor.is(Blocks.FIRE)
                        || floor.is(Blocks.CAMPFIRE) || floor.is(Blocks.SOUL_CAMPFIRE)) {
                    return false;
                }
                for (int oy = 0; oy <= 3; oy++) {
                    p.set(x + ox, surfY + oy, z + oz);
                    BlockState air = level.getBlockState(p);
                    if (!air.getCollisionShape(level, p).isEmpty()) return false;
                    if (air.getFluidState().is(FluidTags.LAVA) || air.getFluidState().is(FluidTags.WATER)) return false;
                }
            }
        }
        return true;
    }

    private static void resolveBaritoneIfNeeded() {
        if (baritoneResolved) return;
        baritoneResolved = true;
        try {
            Class<?> apiClass = Class.forName("baritone.api.BaritoneAPI");
            getProviderMethod = apiClass.getMethod("getProvider");
            Class<?> providerClass = Class.forName("baritone.api.IBaritoneProvider");
            getPrimaryBaritoneMethod = providerClass.getMethod("getPrimaryBaritone");
            Class<?> baritoneClass = Class.forName("baritone.api.IBaritone");
            getElytraProcessMethod = baritoneClass.getMethod("getElytraProcess");
            Class<?> elytraProcClass = Class.forName("baritone.api.process.IElytraProcess");
            elytraIsActiveMethod = elytraProcClass.getMethod("isActive");
            elytraDestinationMethod = elytraProcClass.getMethod("currentDestination");
            baritoneAvailable = true;
        } catch (Throwable ignored) {
            baritoneAvailable = false;
        }
    }

    private static Object getElytraProcess() {
        resolveBaritoneIfNeeded();
        if (!baritoneAvailable) return null;
        try {
            Object provider = getProviderMethod.invoke(null);
            if (provider == null) return null;
            Object baritone = getPrimaryBaritoneMethod.invoke(provider);
            if (baritone == null) return null;
            return getElytraProcessMethod.invoke(baritone);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isBaritoneElytraActive() {
        Object proc = getElytraProcess();
        if (proc == null || elytraIsActiveMethod == null) return false;
        try {
            return Boolean.TRUE.equals(elytraIsActiveMethod.invoke(proc));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isBaritoneElytraLandingOrNearDest(Minecraft mc) {
        Object proc = getElytraProcess();
        if (proc == null) return false;
        if (isBaritoneLandingState(proc)) return true;
        if (mc != null && mc.player != null) {
            BlockPos dest = getCurrentDestination(proc);
            if (dest != null) {
                double dx = (dest.getX() + 0.5) - mc.player.getX();
                double dz = (dest.getZ() + 0.5) - mc.player.getZ();
                return (dx * dx + dz * dz) <= 24.0 * 24.0;
            }
        }
        return false;
    }

    private static BlockPos getCurrentDestination(Object proc) {
        if (proc == null || elytraDestinationMethod == null) return null;
        try {
            Object res = elytraDestinationMethod.invoke(proc);
            if (res instanceof BlockPos bp) return bp;
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneElytraBoostBridge:catch-7", "Handled exception in BaritoneElytraBoostBridge", t);
        }
        return null;
    }

    public static boolean triggerElytraBoost(boolean autoEnableModule) {
        Modules modules = Modules.get();
        if (modules == null) return false;
        ElytraBoost eb = modules.get(ElytraBoost.class);
        if (eb == null) return false;
        if (!eb.isActive()) {
            if (!autoEnableModule) return false;
            eb.toggle();
            if (!eb.isActive()) return false;
        }
        resolveBoostHandles();
        try {
            if (elytraBoostMethod != null) {
                elytraBoostMethod.invoke(eb);
                return true;
            }
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneElytraBoostBridge:catch-8", "Handled exception in BaritoneElytraBoostBridge", t);
        }
        return false;
    }

    public static void onClientTick(boolean enabled, boolean autoTakeoff, double cooldownSec, double minSpeed) {
        STATE.bridgeEnabledFlag = enabled;
        if (!enabled) {
            handleDisabledTick();
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) {
            reset();
            return;
        }
        if (STATE.jumpCooldownTicks > 0) {
            STATE.jumpCooldownTicks--;
        }

        Object proc = getElytraProcess();
        if (proc == null) {
            restoreFireworkDurationIfNeeded();
            STATE.landingStuckTicks = 0;
            return;
        }
        boolean active;
        try {
            active = Boolean.TRUE.equals(elytraIsActiveMethod.invoke(proc));
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("baritone-elytra:isActive", "Failed to query Baritone IElytraProcess.isActive()", t);
            return;
        }
        ensureZeroFireworkBaritoneSettings();

        if (!active) {
            handleInactiveElytraProcess(mc);
            return;
        }

        suppressBaritoneFireworkAttempt(proc);
        ensureMaxFireworkDuration();

        if (!hasUsableElytraEquipped(mc)) {
            if (STATE.boostedByBridge) {
                cancelActiveBoostFireworks(mc);
                STATE.boostedByBridge = false;
            }
            return;
        }

        long nowMs = System.currentTimeMillis();
        if (handleLandingOrNearDest(mc, proc, nowMs)) return;
        STATE.landingStuckTicks = 0;

        if (checkStuckCirclingRetarget(mc, nowMs)) return;

        if (!mc.player.isFallFlying()) {
            handleAutoTakeoff(mc, autoTakeoff, nowMs);
            return;
        }

        if (handleNetherLavaGuard(mc, nowMs)) return;

        handleCruiseBoost(mc, nowMs, cooldownSec, minSpeed);
    }

    private static void handleDisabledTick() {
        if (STATE.boostedByBridge) {
            cancelActiveBoostFireworks(Minecraft.getInstance());
            STATE.boostedByBridge = false;
        }
        restoreBaritoneSettingsIfNeeded();
        restoreFireworkDurationIfNeeded();
        STATE.landingStuckTicks = 0;
    }

    private static void handleInactiveElytraProcess(Minecraft mc) {
        if (STATE.boostedByBridge || !mc.player.isFallFlying()) {
            cancelActiveBoostFireworks(mc);
            STATE.boostedByBridge = false;
        }
        restoreFireworkDurationIfNeeded();
        STATE.landingStuckTicks = 0;
        STATE.circleAnchorPos = null;
        STATE.circleAnchorTicks = 0;
    }

    private static boolean hasUsableElytraEquipped(Minecraft mc) {
        ItemStack chest = mc.player.getItemBySlot(EquipmentSlot.CHEST);
        return !chest.isEmpty() && chest.is(Items.ELYTRA) && (chest.getMaxDamage() - chest.getDamageValue()) > 1;
    }

    private static boolean handleLandingOrNearDest(Minecraft mc, Object proc, long nowMs) {
        boolean landingState = isBaritoneLandingState(proc);
        BlockPos dest = getCurrentDestination(proc);
        boolean nearDest = false;
        if (dest != null) {
            double dx = (dest.getX() + 0.5) - mc.player.getX();
            double dz = (dest.getZ() + 0.5) - mc.player.getZ();
            nearDest = (dx * dx + dz * dz) <= 24.0 * 24.0;
        }
        if (!landingState && !nearDest) return false;

        cancelActiveBoostFireworks(mc);
        if (landingState && mc.player.isFallFlying()) {
            STATE.landingStuckTicks++;
            if (STATE.landingStuckTicks >= 120 && (nowMs - STATE.lastLandingRetargetMs) >= 8000L) {
                STATE.landingStuckTicks = 0;
                STATE.lastLandingRetargetMs = nowMs;
                BlockPos pad = findCleanLandingSpot(mc.level, dest != null ? dest : mc.player.blockPosition());
                if (pad != null) {
                    BaritoneBridge.execute("goal " + pad.getX() + " " + pad.getY() + " " + pad.getZ());
                    BaritoneBridge.execute("elytra");
                }
            }
        } else {
            STATE.landingStuckTicks = 0;
            if (mc.player.onGround() && !mc.player.isFallFlying()) {
                if (++STATE.groundedLandingTicks >= 40) {
                    STATE.groundedLandingTicks = 0;
                    BaritoneBridge.execute("stop");
                }
            } else {
                STATE.groundedLandingTicks = 0;
            }
        }
        return true;
    }

    private static boolean checkStuckCirclingRetarget(Minecraft mc, long nowMs) {
        if (!mc.player.isFallFlying()) {
            STATE.circleAnchorPos = null;
            STATE.circleAnchorTicks = 0;
            return false;
        }
        Vec3 curPos = mc.player.position();
        if (STATE.circleAnchorPos == null || curPos.horizontalDistanceSqr() < 0 || curPos.distanceToSqr(STATE.circleAnchorPos) > 14.0 * 14.0) {
            STATE.circleAnchorPos = curPos;
            STATE.circleAnchorTicks = 0;
            return false;
        }
        if (++STATE.circleAnchorTicks >= 120 && (nowMs - STATE.lastLandingRetargetMs) >= 8000L) {
            STATE.circleAnchorTicks = 0;
            STATE.circleAnchorPos = curPos;
            STATE.lastLandingRetargetMs = nowMs;
            cancelActiveBoostFireworks(mc);
            BlockPos pad = findCleanLandingSpot(mc.level, mc.player.blockPosition());
            if (pad != null) {
                BaritoneBridge.execute("goal " + pad.getX() + " " + pad.getY() + " " + pad.getZ());
                BaritoneBridge.execute("elytra");
                return true;
            }
        }
        return false;
    }

    private static void handleAutoTakeoff(Minecraft mc, boolean autoTakeoff, long nowMs) {
        if (STATE.boostedByBridge) {
            cancelActiveBoostFireworks(mc);
            STATE.boostedByBridge = false;
        }
        if (!autoTakeoff || mc.player.isInWater() || mc.player.isInLava() || mc.player.getAbilities().flying) {
            return;
        }
        if (mc.player.onGround()) {
            if (STATE.jumpCooldownTicks <= 0) {
                mc.player.jumpFromGround();
                STATE.jumpCooldownTicks = 10;
            }
        } else if (mc.player.getDeltaMovement().y < 0.08 && nowMs - STATE.lastDeployMs >= 250L) {
            mc.getConnection().send(new ServerboundPlayerCommandPacket(
                    mc.player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING
            ));
            STATE.lastDeployMs = nowMs;
        }
    }

    private static boolean handleNetherLavaGuard(Minecraft mc, long nowMs) {
        if (!mc.level.dimensionType().hasCeiling() || mc.player.getY() >= 42.0) return false;
        if (mc.player.getXRot() > -22.0F) {
            mc.player.setXRot(-25.0F);
        }
        if (nowMs - STATE.lastBoostMs >= 350L) {
            AABB nearBox = mc.player.getBoundingBox().inflate(3.5);
            if (mc.level.getEntitiesOfClass(FireworkRocketEntity.class, nearBox, Entity::isAlive).isEmpty()) {
                if (triggerElytraBoost(true)) {
                    STATE.boostedByBridge = true;
                    STATE.lastBoostMs = nowMs;
                }
            }
        }
        return true;
    }

    private static void handleCruiseBoost(Minecraft mc, long nowMs, double cooldownSec, double minSpeed) {
        long cooldownMs = Math.max(250L, Math.round(cooldownSec * 1000.0));
        if (nowMs - STATE.lastBoostMs < cooldownMs) return;

        AABB nearBox = mc.player.getBoundingBox().inflate(3.5);
        if (!mc.level.getEntitiesOfClass(FireworkRocketEntity.class, nearBox, Entity::isAlive).isEmpty()) {
            return;
        }

        Vec3 vel = mc.player.getDeltaMovement();
        if (vel.length() < minSpeed || vel.y < -0.25) {
            if (triggerElytraBoost(true)) {
                STATE.boostedByBridge = true;
                STATE.lastBoostMs = nowMs;
            }
        }
    }
}
