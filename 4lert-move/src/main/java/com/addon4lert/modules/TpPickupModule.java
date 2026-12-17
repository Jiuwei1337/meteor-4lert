package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.util.PacketTpEngine;
import com.addon4lert.util.SafePathFinder;
import com.addon4lert.util.WarehouseSorterCompat;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.ItemListSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.combat.KillAura;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ProjectileWeaponItem;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Collision-free teleport pickup for dropped ItemEntities (Silent Blink, 3D A* wall routing,
 * combat & flight safety, diagnostic logging, item whitelist/blacklist, and automatic return to origin).
 */
public class TpPickupModule extends Module {
    public enum TriggerMode {
        Auto,
        HoldKey
    }

    public enum FilterMode {
        All,
        Whitelist,
        Blacklist
    }

    private static final int MAX_SWEEP_ITEMS = 16;
    private static final int MIN_BFS_RADIUS = 36;
    private static final long DEBUG_LOG_INTERVAL_MS = 1500L;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgCombat = settings.createGroup("Combat Safety");
    private final SettingGroup sgFilter = settings.createGroup("Item Filter");

    private final Setting<TriggerMode> triggerMode = sgGeneral.add(new EnumSetting.Builder<TriggerMode>()
            .name("trigger-mode")
            .description("Auto: pick up continuously while enabled; HoldKey: only pick up while Hold Key is held, and smoothly return to origin on release without rubberbanding.")
            .defaultValue(TriggerMode.Auto)
            .build());

    private final Setting<Keybind> holdKey = sgGeneral.add(new KeybindSetting.Builder()
            .name("hold-key")
            .description("Hold this key to pick up items (keep the module enabled instead of using Meteor's toggleOnBindRelease).")
            .defaultValue(Keybind.none())
            .visible(() -> triggerMode.get() == TriggerMode.HoldKey)
            .build());

    private final Setting<Boolean> abortOnRelease = sgGeneral.add(new BoolSetting.Builder()
            .name("abort-on-release")
            .description("Immediately turn back to origin when releasing Hold Key (off = finish picking up the current item before returning).")
            .defaultValue(true)
            .visible(() -> triggerMode.get() == TriggerMode.HoldKey)
            .build());

    private final Setting<Boolean> silentBlink = sgGeneral.add(new BoolSetting.Builder()
            .name("silent-blink")
            .description("Server-side packet teleport only (requires Return To Origin): your local camera never moves.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> returnToOrigin = sgGeneral.add(new BoolSetting.Builder()
            .name("return-to-origin")
            .description("Teleport right back to your original position after picking up the item.")
            .defaultValue(true)
            .build());

    private final Setting<Double> range = sgGeneral.add(new DoubleSetting.Builder()
            .name("range")
            .description("Max teleport pickup distance (up to 50m with dynamic 3D A* radius).")
            .defaultValue(20.0)
            .range(3.0, 50.0)
            .sliderRange(4.0, 50.0)
            .build());

    private final Setting<Double> minDistance = sgGeneral.add(new DoubleSetting.Builder()
            .name("min-distance")
            .description("Ignore items already closer than this distance (1.2m avoids the 1.3-2.0m vanilla pickup blind spot).")
            .defaultValue(1.2)
            .range(0.0, 6.0)
            .sliderRange(0.0, 6.0)
            .build());

    private final Setting<Double> fov = sgGeneral.add(new DoubleSetting.Builder()
            .name("fov")
            .description("Maximum angle (degrees) from your crosshair to pick up dropped items (180 = 360-degree all around).")
            .defaultValue(35.0)
            .range(1.0, 180.0)
            .sliderRange(5.0, 180.0)
            .build());

    private final Setting<Boolean> throughWalls = sgGeneral.add(new BoolSetting.Builder()
            .name("through-walls")
            .description("Route around walls and openings via 3D A* pathfinding.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> sweepAll = sgGeneral.add(new BoolSetting.Builder()
            .name("sweep-all")
            .description("Chain directly through all nearby dropped items in one fast burst before returning.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> rotStackFastHop = sgGeneral.add(new BoolSetting.Builder()
            .name("rot-stack-fast-hop")
            .description("Compress straight collision-free pickup/return legs into 1-tick Rot-padded single hops (zero ClientTickEnd overhead).")
            .defaultValue(true)
            .build());

    private final Setting<Integer> packetsPerTick = sgGeneral.add(new IntSetting.Builder()
            .name("packets-per-tick")
            .description("Movement packets sent per tick (4 = Paper 19.4m/tick optimal; 1-2 = conservative; 5 = max).")
            .defaultValue(PacketTpEngine.SAFE_CRUISE_PKTS)
            .range(1, 5)
            .sliderRange(1, 5)
            .build());

    private final Setting<Integer> dwellTicks = sgGeneral.add(new IntSetting.Builder()
            .name("dwell-ticks")
            .description("Ticks to stay at each item position so the server registers the pickup before chaining/returning.")
            .defaultValue(1)
            .range(0, 10)
            .sliderRange(0, 6)
            .build());

    private final Setting<Integer> autoDelay = sgGeneral.add(new IntSetting.Builder()
            .name("auto-delay")
            .description("Cooldown ticks between pickups.")
            .defaultValue(8)
            .range(0, 60)
            .sliderRange(0, 40)
            .build());

    private final Setting<Integer> retryDelayMs = sgGeneral.add(new IntSetting.Builder()
            .name("retry-delay-ms")
            .description("Fast retry delay (ms) to re-pick an item if it remained on the ground after an attempt.")
            .defaultValue(300)
            .range(100, 3000)
            .sliderRange(150, 1500)
            .build());

    private final Setting<Boolean> skipIfInventoryFull = sgGeneral.add(new BoolSetting.Builder()
            .name("skip-if-inventory-full")
            .description("Skip dropped items that cannot fit into your inventory.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> notifyInventoryFull = sgGeneral.add(new BoolSetting.Builder()
            .name("notify-inventory-full")
            .description("Show a chat and actionbar warning when dropped items are skipped because your inventory is full.")
            .defaultValue(true)
            .visible(skipIfInventoryFull::get)
            .build());

    private final Setting<Boolean> pauseWhileFlying = sgGeneral.add(new BoolSetting.Builder()
            .name("pause-while-flying")
            .description("Pause TP pickup while Elytra gliding or riding to prevent mid-air rubberbands.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> noFall = sgGeneral.add(new BoolSetting.Builder()
            .name("no-fall")
            .description("Clamp downward hops to <= 2.9 blocks and send onGround=true (non-Elytra) so high-to-low pickups take zero fall damage.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> showHints = sgGeneral.add(new BoolSetting.Builder()
            .name("show-hints")
            .description("Show actionbar feedback when picking up items.")
            .defaultValue(false)
            .build());

    private final Setting<Boolean> debugLog = sgGeneral.add(new BoolSetting.Builder()
            .name("debug-log")
            .description("Print throttled chat diagnostics explaining why nearby dropped items were skipped or paused.")
            .defaultValue(false)
            .build());

    // --- Combat Safety ---
    private final Setting<Boolean> pauseInCombat = sgCombat.add(new BoolSetting.Builder()
            .name("pause-in-combat")
            .description("Pause TP pickup while fighting mobs (attacking, taking damage, aiming/blocking, or KillAura targeting).")
            .defaultValue(true)
            .build());

    private final Setting<Double> combatCooldown = sgCombat.add(new DoubleSetting.Builder()
            .name("combat-cooldown")
            .description("Seconds to wait after combat activity before resuming TP pickup.")
            .defaultValue(1.2)
            .range(0.2, 10.0)
            .sliderRange(0.5, 6.0)
            .visible(pauseInCombat::get)
            .build());

    private final Setting<Boolean> avoidHostiles = sgCombat.add(new BoolSetting.Builder()
            .name("avoid-hostiles")
            .description("Avoid teleporting while hostile mobs are right next to you or the dropped item.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> hostileLineOfSight = sgCombat.add(new BoolSetting.Builder()
            .name("hostile-line-of-sight")
            .description("Ignore hostile mobs blocked behind walls or under floors (prevents cave/farm false positives).")
            .defaultValue(true)
            .visible(avoidHostiles::get)
            .build());

    private final Setting<Double> hostilePlayerRadius = sgCombat.add(new DoubleSetting.Builder()
            .name("hostile-player-radius")
            .description("Pause TP pickup while a visible hostile mob is within this distance of you (0 = disabled).")
            .defaultValue(4.5)
            .range(0.0, 20.0)
            .sliderRange(0.0, 12.0)
            .visible(avoidHostiles::get)
            .build());

    private final Setting<Double> hostileItemRadius = sgCombat.add(new DoubleSetting.Builder()
            .name("hostile-item-radius")
            .description("Skip dropped items that have a hostile mob within this distance of the item (0 = disabled).")
            .defaultValue(3.5)
            .range(0.0, 16.0)
            .sliderRange(0.0, 10.0)
            .visible(avoidHostiles::get)
            .build());

    // --- Item Filter ---
    private final Setting<FilterMode> filterMode = sgFilter.add(new EnumSetting.Builder<FilterMode>()
            .name("filter-mode")
            .description("All: pick up any item; Whitelist: only listed items; Blacklist: ignore listed items.")
            .defaultValue(FilterMode.All)
            .build());

    private final Setting<List<Item>> filterItems = sgFilter.add(new ItemListSetting.Builder()
            .name("items")
            .description("Items used by Whitelist or Blacklist mode.")
            .visible(() -> filterMode.get() != FilterMode.All)
            .build());

    private final Deque<List<Vec3>> outboundBatches = new ArrayDeque<>();
    private final Deque<List<Vec3>> returnBatches = new ArrayDeque<>();
    private final Map<UUID, Long> recentFailedItems = new HashMap<>();
    private final Map<UUID, Integer> itemRetryCounts = new HashMap<>();
    private boolean fastRetryPending = false;

    private List<Vec3> savedOutboundWaypoints = null;
    private List<Vec3> sentOutboundWaypoints = null;
    private UUID pendingItemUuid = null;
    private int pendingItemEntityId = -1;
    private String pendingItemName = null;
    private Vec3 savedOrigin = null;
    private Vec3 serverPos = null;
    private boolean silentActive = false;
    private boolean sendingInternalPacket = false;
    private int dwellRemaining = 0;
    private int autoCooldown = 0;
    private int sweepPickedCount = 0;
    private int returnSyncRetries = 0;

    private long combatUntilMs = 0L;
    private long lastDebugLogMs = 0L;
    private long lastInvFullNotifyMs = 0L;
    private boolean invFullNotified = false;
    private String pauseReason = null;
    private long activeSetbackSeq = 0L;
    private int dynamicPktPenalty = 0;
    private int cleanPickupStreak = 0;
    private KillAura cachedKillAura = null;
    private final Runnable setbackListener = this::onUnifiedSetback;

    private void onUnifiedSetback() {
        if (!isActive()) return;
        clearState();
        cleanPickupStreak = 0;
        dynamicPktPenalty = Math.min(Math.max(0, packetsPerTick.get() - 1), dynamicPktPenalty + 1);
        autoCooldown = Math.max(autoCooldown, 10);
    }

    private int getEffectivePacketsPerTick() {
        return Math.max(1, packetsPerTick.get() - dynamicPktPenalty);
    }

    public TpPickupModule() {
        super(Addon4lert.CATEGORY_MOVE, "tp-pickup",
                "Zero-rubberband collision-free teleport to dropped items (Silent Blink, 3D wall BFS, combat & flight safety, item filter).");
    }

    private void sendHint(String msg) {
        if (showHints.get() && mc != null && mc.player != null) {
            mc.player.sendOverlayMessage(Component.literal(msg));
        }
    }

    private void logDebug(long nowMs, String msg) {
        if (!debugLog.get()) return;
        if (nowMs - lastDebugLogMs < DEBUG_LOG_INTERVAL_MS) return;
        lastDebugLogMs = nowMs;
        info(msg);
    }

    private double getAdaptiveStepPerPacket() {
        int k = getEffectivePacketsPerTick();
        boolean elytra = mc != null && mc.player != null && mc.player.isFallFlying();
        double cap = elytra ? 16.5 : 9.4;
        return Math.min(cap, Math.sqrt((elytra ? 285.0 : 94.0) / k));
    }

    private boolean isSequenceActive() {
        return silentActive
                || !outboundBatches.isEmpty()
                || !returnBatches.isEmpty()
                || dwellRemaining > 0;
    }

    private void clearState() {
        PacketTpEngine.restoreServerShiftIfNeeded(mc);
        outboundBatches.clear();
        returnBatches.clear();
        savedOutboundWaypoints = null;
        sentOutboundWaypoints = null;
        pendingItemUuid = null;
        pendingItemEntityId = -1;
        pendingItemName = null;
        savedOrigin = null;
        serverPos = null;
        silentActive = false;
        dwellRemaining = 0;
        sweepPickedCount = 0;
        returnSyncRetries = 0;
    }

    private void markCombatActivity(long nowMs) {
        long until = nowMs + Math.round(combatCooldown.get() * 1000.0);
        if (until > combatUntilMs) {
            combatUntilMs = until;
        }
    }

    private void updateCombatState(long nowMs) {
        if (!pauseInCombat.get() || mc == null || mc.player == null) return;

        if (mc.player.hurtTime > 0) {
            markCombatActivity(nowMs);
        }

        if (mc.player.isUsingItem()) {
            Item useItem = mc.player.getUseItem().getItem();
            if (useItem instanceof ProjectileWeaponItem
                    || useItem instanceof TridentItem
                    || useItem instanceof ShieldItem) {
                markCombatActivity(nowMs);
            }
        }

        KillAura ka = cachedKillAura;
        if (ka == null) {
            Modules modules = Modules.get();
            if (modules != null) {
                ka = modules.get(KillAura.class);
                cachedKillAura = ka;
            }
        }
        if (ka != null && ka.isActive() && ka.getTarget() != null) {
            markCombatActivity(nowMs);
        }
    }

    private boolean isCombatPaused(long nowMs) {
        return pauseInCombat.get() && nowMs < combatUntilMs;
    }

    private boolean isHoldKeyActive() {
        if (triggerMode.get() != TriggerMode.HoldKey) return true;
        Keybind kb = holdKey.get();
        if (kb == null || !kb.isSet()) return false;
        if (mc == null || mc.gui.screen() != null) return false;
        return kb.isPressed();
    }

    private void abortAndBeginReturn(long nowMs) {
        outboundBatches.clear();
        dwellRemaining = 0;
        pendingItemUuid = null;
        pendingItemEntityId = -1;
        pendingItemName = null;

        if (returnToOrigin.get() && savedOrigin != null) {
            Vec3 curSrv = serverPos != null ? serverPos : mc.player.position();
            Vec3 retGoal = silentActive ? mc.player.position() : savedOrigin;
            if (curSrv.distanceToSqr(retGoal) <= 0.01) {
                clearState();
                return;
            }
            if (tryRotPaddedHop(curSrv, retGoal, !silentActive, true)) {
                PacketTpEngine.restoreServerShiftIfNeeded(mc);
                clearState();
                return;
            }
            int retRad = computeBfsRadius(curSrv, retGoal);
            List<Vec3> fallbackTrail = (sentOutboundWaypoints != null && !sentOutboundWaypoints.isEmpty())
                    ? sentOutboundWaypoints
                    : null;
            List<Vec3> revWaypoints = PacketTpEngine.planReturnRoute(
                    mc, curSrv, savedOrigin, fallbackTrail, retGoal, retRad, computeBfsNodes(retRad));
            if (!revWaypoints.isEmpty()) {
                returnBatches.addAll(SafePathFinder.buildTickBatches(
                        curSrv, revWaypoints, getEffectivePacketsPerTick(), getAdaptiveStepPerPacket(), isNoFallActive()));
                if (!returnBatches.isEmpty()) {
                    tickReturnBatches();
                    return;
                }
            }
        }

        clearState();
    }

    private boolean isFlightPaused() {
        if (!pauseWhileFlying.get() || mc == null || mc.player == null) return false;
        return mc.player.isFallFlying() || mc.player.isPassenger();
    }

    private boolean isHostileThreat(Entity e) {
        if (e == null || !e.isAlive() || e == mc.player) return false;
        if (e instanceof Enderman enderman) {
            return enderman.isCreepy() || enderman.isAggressive();
        }
        if (e instanceof ZombifiedPiglin zombifiedPiglin) {
            return zombifiedPiglin.isAggressive();
        }
        if (e instanceof Enemy) {
            return true;
        }
        if (e instanceof Mob mob && mob instanceof NeutralMob) {
            return mob.isAggressive();
        }
        return false;
    }

    private boolean hasHostileNearPlayer() {
        if (!avoidHostiles.get() || mc == null || mc.player == null || mc.level == null) return false;
        double r = hostilePlayerRadius.get();
        if (r <= 0.0) return false;
        double rSq = r * r;
        boolean requireLos = hostileLineOfSight.get();
        AABB box = mc.player.getBoundingBox().inflate(r);
        for (LivingEntity e : mc.level.getEntitiesOfClass(LivingEntity.class, box, this::isHostileThreat)) {
            if (mc.player.distanceToSqr(e) > rSq) continue;
            if (requireLos && !mc.player.hasLineOfSight(e)) continue;
            return true;
        }
        return false;
    }

    private List<LivingEntity> collectHostilesForItemCheck(double searchRadius) {
        if (!avoidHostiles.get() || mc == null || mc.player == null || mc.level == null) {
            return Collections.emptyList();
        }
        double itemR = hostileItemRadius.get();
        if (itemR <= 0.0) return Collections.emptyList();
        AABB box = mc.player.getBoundingBox().inflate(searchRadius + itemR);
        return mc.level.getEntitiesOfClass(LivingEntity.class, box, this::isHostileThreat);
    }

    private boolean isItemNearHostile(ItemEntity itemEntity, Vec3 itemPos, List<LivingEntity> hostiles, double radiusSq, boolean requireLos) {
        if (hostiles.isEmpty() || radiusSq <= 0.0) return false;
        for (int i = 0, n = hostiles.size(); i < n; i++) {
            LivingEntity mob = hostiles.get(i);
            if (mob.distanceToSqr(itemPos) > radiusSq) continue;
            if (requireLos && !mob.hasLineOfSight(itemEntity)) continue;
            return true;
        }
        return false;
    }

    private boolean isNoFallActive() {
        return noFall.get() && (mc == null || mc.player == null || !mc.player.isFallFlying());
    }

    private void sendPosPacket(Vec3 dest, boolean updateLocal) {
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) return;
        sendingInternalPacket = true;
        try {
            if (isNoFallActive()) {
                PacketTpEngine.sendPos(mc, dest, true);
            } else {
                PacketTpEngine.sendPosAutoGround(mc, dest);
            }
            if (updateLocal) {
                mc.player.setPos(dest.x, dest.y, dest.z);
                mc.player.setDeltaMovement(Vec3.ZERO);
                if (isNoFallActive()) {
                    mc.player.setOnGround(true);
                    mc.player.resetFallDistance();
                }
            }
            serverPos = dest;
        } finally {
            sendingInternalPacket = false;
        }
    }

    private boolean tryRotPaddedHop(Vec3 from, Vec3 to, boolean updateLocal, boolean finalPosRot) {
        if (!rotStackFastHop.get() || mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) {
            return false;
        }
        if (mc.player.isPassenger() || from == null || to == null) return false;
        boolean ground = isNoFallActive() || SafePathFinder.hasSolidFloor(mc.level, to);
        sendingInternalPacket = true;
        try {
            boolean ok = PacketTpEngine.sendPaddedSingleHop(
                    mc, from, to, ground, finalPosRot, updateLocal,
                    PacketTpEngine.HARD_MAX_MOVE_PKTS_PER_TICK - 1, activeSetbackSeq);
            if (ok) {
                serverPos = to;
            }
            return ok;
        } finally {
            sendingInternalPacket = false;
        }
    }

    private boolean sendBatchPackets(List<Vec3> batch, boolean updateLocal) {
        sendingInternalPacket = true;
        try {
            Vec3 sent = PacketTpEngine.sendBatchGuarded(mc, batch, updateLocal, false, false, activeSetbackSeq, isNoFallActive());
            if (sent == null) return false;
            serverPos = sent;
            return true;
        } finally {
            sendingInternalPacket = false;
        }
    }

    @Override
    public void onActivate() {
        clearState();
        recentFailedItems.clear();
        itemRetryCounts.clear();
        fastRetryPending = false;
        autoCooldown = 0;
        combatUntilMs = 0L;
        lastDebugLogMs = 0L;
        lastInvFullNotifyMs = 0L;
        invFullNotified = false;
        pauseReason = null;
        dynamicPktPenalty = 0;
        cleanPickupStreak = 0;
        PacketTpEngine.registerSetbackListener(setbackListener);
    }

    @Override
    public void onDeactivate() {
        PacketTpEngine.unregisterSetbackListener(setbackListener);
        if (silentActive && serverPos != null && mc != null && mc.player != null && mc.level != null) {
            Vec3 localPos = mc.player.position();
            if (serverPos.distanceTo(localPos) <= 6.0 && SafePathFinder.isPathCompletelyClear(mc, serverPos, localPos)) {
                if (PacketTpEngine.getRemainingTickMoveSlots() > 0) {
                    sendPosPacket(localPos, false);
                }
            } else {
                int rad = computeBfsRadius(serverPos, localPos);
                List<Vec3> back = SafePathFinder.findPath(mc, serverPos, localPos, rad, computeBfsNodes(rad));
                if (back != null && !back.isEmpty()) {
                    List<List<Vec3>> batches = SafePathFinder.buildTickBatches(
                            serverPos, back, getEffectivePacketsPerTick(), getAdaptiveStepPerPacket(), isNoFallActive());
                    if (!batches.isEmpty()) {
                        List<Vec3> first = batches.get(0);
                        int slots = PacketTpEngine.getRemainingTickMoveSlots();
                        for (int i = 0; i < first.size() && i < slots; i++) {
                            sendPosPacket(first.get(i), false);
                        }
                    }
                }
            }
        }
        clearState();
        recentFailedItems.clear();
        itemRetryCounts.clear();
        fastRetryPending = false;
        combatUntilMs = 0L;
        pauseReason = null;
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        clearState();
        recentFailedItems.clear();
        itemRetryCounts.clear();
        fastRetryPending = false;
        combatUntilMs = 0L;
        pauseReason = null;
    }

    @EventHandler
    private void onPacketSend(PacketEvent.Send event) {
        if (pauseInCombat.get() && event.packet instanceof ServerboundAttackPacket attackPkt) {
            if (mc == null || mc.level == null) {
                markCombatActivity(System.currentTimeMillis());
            } else {
                Entity attacked = mc.level.getEntity(attackPkt.entityId());
                if (attacked instanceof LivingEntity) {
                    markCombatActivity(System.currentTimeMillis());
                }
            }
        }

        if (sendingInternalPacket || PacketTpEngine.isSendingInternalShift()
                || PacketTpEngine.isSendingInternalSprint() || !isSequenceActive()) return;
        if (event.packet instanceof ServerboundPlayerCommandPacket cmd
                && cmd.getAction() == ServerboundPlayerCommandPacket.Action.START_SPRINTING) {
            event.cancel();
            return;
        }
        if (event.packet instanceof ServerboundPlayerInputPacket inputPkt && inputPkt.input().shift()) {
            event.cancel();
            return;
        }
        if (event.packet instanceof ServerboundMovePlayerPacket) {
            if (PacketTpEngine.isTeleportConfirmMovePacket(event.packet)) return;
            // Suppress vanilla movement packets while our step-by-step TP sequence is controlling server position
            event.cancel();
        }
    }

    @EventHandler
    private void onTickPre(TickEvent.Pre event) {
        if (isSequenceActive()) {
            PacketTpEngine.suppressVanillaMoveThisTick();
        }
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) {
            clearState();
            if (fastRetryPending) {
                autoCooldown = Math.min(autoCooldown, 2);
                fastRetryPending = false;
            }
            return;
        }

        long nowMs = System.currentTimeMillis();
        updateCombatState(nowMs);

        if (PacketTpEngine.isInSetbackBackoff()) {
            if (isSequenceActive()) clearState();
            pauseReason = "Setback";
            return;
        }

        if (WarehouseSorterCompat.isSorterActive()) {
            if (isSequenceActive()) clearState();
            pauseReason = "Warehouse";
            return;
        }

        boolean holdActive = isHoldKeyActive();

        if (!outboundBatches.isEmpty()) {
            if (!holdActive && abortOnRelease.get()) {
                abortAndBeginReturn(nowMs);
                return;
            }
            tickOutboundBatches(nowMs);
            return;
        }

        if (dwellRemaining > 0) {
            if (!holdActive && abortOnRelease.get()) {
                abortAndBeginReturn(nowMs);
                return;
            }
            tickDwellAtItem(nowMs);
            return;
        }

        if (!returnBatches.isEmpty()) {
            tickReturnBatches();
            return;
        }

        if (!holdActive) {
            pauseReason = "Hold";
            if (autoCooldown > 0) {
                autoCooldown--;
            }
            return;
        }

        if (checkSafetyPauseGates(nowMs)) return;
        pauseReason = null;

        if (autoCooldown > 0) {
            autoCooldown--;
            return;
        }
        autoCooldown = startPickupSequence(nowMs) ? autoDelay.get() : 4;
    }

    private void tickOutboundBatches(long nowMs) {
        List<Vec3> batch = outboundBatches.pollFirst();
        if (!sendBatchPackets(batch, !silentActive)) {
            clearState();
            return;
        }
        if (sentOutboundWaypoints != null) {
            sentOutboundWaypoints.addAll(batch);
        }
        if (!outboundBatches.isEmpty()) return;

        // Arrived at the item! Only notify immediately if the item already vanished; otherwise dwell first
        if (!isCombatPaused(nowMs) && !isFlightPaused()) {
            ItemEntity target = findPendingItem();
            if (target != null && target.isAlive()) {
                dwellRemaining = Math.max(1, dwellTicks.get());
                return;
            }
        }
        if (pendingItemName != null) {
            sendHint("§a[TP Pickup] Picked up §e" + pendingItemName);
        }
        beginReturnOrFinish(nowMs);
    }

    private void tickDwellAtItem(long nowMs) {
        if (isCombatPaused(nowMs) || isFlightPaused()) {
            dwellRemaining = 0;
            beginReturnOrFinish(nowMs);
            return;
        }
        ItemEntity target = findPendingItem();
        if (target == null || !target.isAlive()) {
            if (pendingItemName != null) {
                sendHint("§a[TP Pickup] Picked up §e" + pendingItemName);
            }
            dwellRemaining = 0;
            beginReturnOrFinish(nowMs);
            return;
        }

        Vec3 curSrv = serverPos != null ? serverPos : mc.player.position();
        Vec3 itemPos = target.position();
        if (curSrv.distanceToSqr(itemPos) > 0.45 * 0.45) {
            Vec3 adj = findSafePickupSpot(target, curSrv);
            if (adj != null && adj.distanceTo(curSrv) <= getAdaptiveStepPerPacket()
                    && SafePathFinder.isPathCompletelyClear(mc, curSrv, adj)) {
                sendPosPacket(adj, !silentActive);
            } else if (silentActive) {
                sendPosPacket(curSrv, false);
            }
        } else if (silentActive) {
            sendPosPacket(curSrv, false);
        }

        dwellRemaining--;
        if (dwellRemaining <= 0) {
            beginReturnOrFinish(nowMs);
        }
    }

    private void tickReturnBatches() {
        List<Vec3> batch = returnBatches.pollFirst();
        if (!sendBatchPackets(batch, !silentActive)) {
            clearState();
            return;
        }
        if (!returnBatches.isEmpty()) return;

        // If player kept moving during Silent Blink return, bridge the final gap to live player pos to avoid rubberband
        if (silentActive && serverPos != null && returnSyncRetries < 4) {
            Vec3 livePos = mc.player.position();
            double gapSq = serverPos.distanceToSqr(livePos);
            if (gapSq > 0.36) {
                returnSyncRetries++;
                if (gapSq <= getAdaptiveStepPerPacket() * getAdaptiveStepPerPacket()
                        && SafePathFinder.isPathCompletelyClear(mc, serverPos, livePos)) {
                    // Defer final sync hop to next tick so we never exceed this tick's firstGoodPos packet budget
                    if (isNoFallActive() && livePos.y < serverPos.y - SafePathFinder.NO_FALL_MAX_DOWN_STEP) {
                        returnBatches.addAll(SafePathFinder.buildTickBatches(serverPos, List.of(livePos), getEffectivePacketsPerTick(), getAdaptiveStepPerPacket(), true));
                    } else {
                        returnBatches.addLast(List.of(livePos));
                    }
                    return;
                } else {
                    int rad = computeBfsRadius(serverPos, livePos);
                    List<Vec3> bridge = SafePathFinder.findPath(mc, serverPos, livePos, rad, computeBfsNodes(rad));
                    if (bridge != null && !bridge.isEmpty()) {
                        returnBatches.addAll(SafePathFinder.buildTickBatches(serverPos, bridge, getEffectivePacketsPerTick(), getAdaptiveStepPerPacket(), isNoFallActive()));
                        if (!returnBatches.isEmpty()) return;
                    }
                }
            }
        }

        clearState();
        if (fastRetryPending) {
            autoCooldown = Math.min(autoCooldown, 2);
            fastRetryPending = false;
        }
    }

    private boolean checkSafetyPauseGates(long nowMs) {
        if (isFlightPaused()) {
            pauseReason = "Flying";
            logDebug(nowMs, "Paused: player is flying/riding.");
            return true;
        }
        if (isCombatPaused(nowMs)) {
            pauseReason = "Combat";
            if (debugLog.get()) {
                logDebug(nowMs, "Paused: in combat cooldown (" + String.format("%.1fs", (combatUntilMs - nowMs) / 1000.0) + " left).");
            }
            return true;
        }
        if (hasHostileNearPlayer()) {
            pauseReason = "Hostiles";
            logDebug(nowMs, "Paused: hostile mob within " + hostilePlayerRadius.get() + " blocks of player.");
            return true;
        }
        return false;
    }

    private void beginReturnOrFinish(long nowMs) {
        // If item is still alive right after dwell, schedule fast retry (up to 3 times) before backing off to 2.5s
        ItemEntity stillThere = findPendingItem();
        if (stillThere != null && stillThere.isAlive() && pendingItemUuid != null) {
            int fails = itemRetryCounts.merge(pendingItemUuid, 1, Integer::sum);
            if (fails <= 3) {
                recentFailedItems.put(pendingItemUuid, nowMs + (long) retryDelayMs.get());
                fastRetryPending = true;
            } else {
                recentFailedItems.put(pendingItemUuid, nowMs + 2500L);
            }
        } else if (pendingItemUuid != null) {
            itemRetryCounts.remove(pendingItemUuid);
        }
        pendingItemUuid = null;
        pendingItemEntityId = -1;
        pendingItemName = null;

        // Sweep-all: chain straight to the next nearest dropped item (only if still safe & not flying/in combat!)
        if (sweepAll.get() && isHoldKeyActive() && sweepPickedCount < MAX_SWEEP_ITEMS
                && !isFlightPaused() && !isCombatPaused(nowMs) && !hasHostileNearPlayer()) {
            Vec3 curSrv = serverPos != null ? serverPos : mc.player.position();
            ItemEntity nextItem = findTargetItemFrom(curSrv, false, nowMs);
            if (nextItem != null) {
                Vec3 nextSpot = findSafePickupSpot(nextItem, curSrv);
                if (nextSpot != null) {
                    if (tryRotPaddedHop(curSrv, nextSpot, !silentActive, false)) {
                        pendingItemUuid = nextItem.getUUID();
                        pendingItemEntityId = nextItem.getId();
                        pendingItemName = nextItem.getItem().getHoverName().getString();
                        sweepPickedCount++;
                        cleanPickupStreak++;
                        if (cleanPickupStreak >= 3 && dynamicPktPenalty > 0) { dynamicPktPenalty--; cleanPickupStreak = 0; }
                        if (savedOutboundWaypoints == null) {
                            savedOutboundWaypoints = new ArrayList<>();
                        }
                        savedOutboundWaypoints.add(nextSpot);
                        if (sentOutboundWaypoints != null) {
                            sentOutboundWaypoints.add(nextSpot);
                        }
                        dwellRemaining = Math.max(1, dwellTicks.get());
                        return;
                    }
                    int legRad = computeBfsRadius(curSrv, nextSpot);
                    List<Vec3> leg = SafePathFinder.findPath(mc, curSrv, nextSpot, legRad, computeBfsNodes(legRad));
                    if (leg != null && !leg.isEmpty()) {
                        List<List<Vec3>> legBatches = SafePathFinder.buildTickBatches(curSrv, leg, getEffectivePacketsPerTick(), getAdaptiveStepPerPacket(), isNoFallActive());
                        if (!legBatches.isEmpty()) {
                            pendingItemUuid = nextItem.getUUID();
                            pendingItemEntityId = nextItem.getId();
                            pendingItemName = nextItem.getItem().getHoverName().getString();
                            sweepPickedCount++;
                            cleanPickupStreak++;
                            if (cleanPickupStreak >= 3 && dynamicPktPenalty > 0) { dynamicPktPenalty--; cleanPickupStreak = 0; }
                            if (savedOutboundWaypoints == null) {
                                savedOutboundWaypoints = new ArrayList<>();
                            }
                            savedOutboundWaypoints.addAll(leg);
                            outboundBatches.addAll(legBatches);
                            return;
                        }
                    }
                }
                recentFailedItems.put(nextItem.getUUID(), nowMs + 2500L);
            }
        }

        if (returnToOrigin.get() && savedOrigin != null) {
            Vec3 curSrv = serverPos != null ? serverPos : mc.player.position();
            Vec3 retGoal = silentActive ? mc.player.position() : savedOrigin;
            if (tryRotPaddedHop(curSrv, retGoal, !silentActive, true)) {
                PacketTpEngine.restoreServerShiftIfNeeded(mc);
                clearState();
                if (fastRetryPending) {
                    autoCooldown = Math.min(autoCooldown, 2);
                    fastRetryPending = false;
                }
                return;
            }
            int retRad = computeBfsRadius(curSrv, retGoal);
            List<Vec3> revWaypoints = PacketTpEngine.planReturnRoute(
                    mc, curSrv, savedOrigin, savedOutboundWaypoints, retGoal, retRad, computeBfsNodes(retRad));
            if (!revWaypoints.isEmpty()) {
                returnBatches.addAll(SafePathFinder.buildTickBatches(curSrv, revWaypoints, getEffectivePacketsPerTick(), getAdaptiveStepPerPacket(), isNoFallActive()));
                if (!returnBatches.isEmpty()) return;
            }
        }

        clearState();
        if (fastRetryPending) {
            autoCooldown = Math.min(autoCooldown, 2);
            fastRetryPending = false;
        }
    }

    private boolean startPickupSequence(long nowMs) {
        activeSetbackSeq = PacketTpEngine.getSetbackSequence();
        if (!outboundBatches.isEmpty() || !returnBatches.isEmpty() || dwellRemaining > 0) return false;
        Vec3 origin = mc.player.position();
        List<ItemEntity> candidates = findTargetItemsFrom(origin, true, nowMs);
        if (candidates.isEmpty()) {
            return false;
        }

        int tries = Math.min(6, candidates.size());
        for (int i = 0; i < tries; i++) {
            ItemEntity target = candidates.get(i);
            Vec3 standPos = findSafePickupSpot(target, origin);
            if (standPos == null) {
                recentFailedItems.put(target.getUUID(), nowMs + 2000L);
                logDebug(nowMs, "Skipped " + target.getItem().getHoverName().getString() + ": no safe standable spot near item.");
                continue;
            }

            boolean willSilent = silentBlink.get() && returnToOrigin.get();
            if (tryRotPaddedHop(origin, standPos, !willSilent, false)) {
                savedOrigin = origin;
                savedOutboundWaypoints = new ArrayList<>(List.of(standPos));
                sentOutboundWaypoints = new ArrayList<>(List.of(standPos));
                pendingItemUuid = target.getUUID();
                pendingItemEntityId = target.getId();
                pendingItemName = target.getItem().getHoverName().getString();
                sweepPickedCount = 1;
                returnSyncRetries = 0;
                silentActive = willSilent;
                dwellRemaining = Math.max(1, dwellTicks.get());
                return true;
            }

            int outRad = computeBfsRadius(origin, standPos);
            List<Vec3> waypoints = SafePathFinder.findPath(mc, origin, standPos, outRad, computeBfsNodes(outRad));
            if (waypoints == null || waypoints.isEmpty()) {
                recentFailedItems.put(target.getUUID(), nowMs + 2000L);
                logDebug(nowMs, "Skipped " + target.getItem().getHoverName().getString() + ": no collision-free path found.");
                continue;
            }

            List<List<Vec3>> batches = SafePathFinder.buildTickBatches(origin, waypoints, getEffectivePacketsPerTick(), getAdaptiveStepPerPacket(), isNoFallActive());
            if (batches.isEmpty()) continue;

            savedOrigin = origin;
            serverPos = origin;
            savedOutboundWaypoints = new ArrayList<>(waypoints);
            sentOutboundWaypoints = new ArrayList<>();
            pendingItemUuid = target.getUUID();
            pendingItemEntityId = target.getId();
            pendingItemName = target.getItem().getHoverName().getString();
            sweepPickedCount = 1;
            returnSyncRetries = 0;
            silentActive = silentBlink.get() && returnToOrigin.get();
            outboundBatches.addAll(batches);
            return true;
        }
        return false;
    }

    private static int computeBfsRadius(Vec3 from, Vec3 to) {
        double dist = (from != null && to != null) ? from.distanceTo(to) : 28.0;
        return Math.max(MIN_BFS_RADIUS, (int) Math.ceil(dist) + 14);
    }

    private static int computeBfsNodes(int radius) {
        return Math.min(8000, Math.max(2000, radius * 75));
    }

    private ItemEntity findPendingItem() {
        if (mc == null || mc.level == null || mc.player == null) return null;
        if (pendingItemEntityId >= 0) {
            Entity e = mc.level.getEntity(pendingItemEntityId);
            if (e instanceof ItemEntity item && (pendingItemUuid == null || pendingItemUuid.equals(item.getUUID()))) {
                return item;
            }
        }
        return findItemByUuid(pendingItemUuid);
    }

    private ItemEntity findItemByUuid(UUID id) {
        if (id == null || mc.level == null || mc.player == null) return null;
        AABB box = mc.player.getBoundingBox().inflate(range.get() + 12.0);
        for (ItemEntity e : mc.level.getEntitiesOfClass(ItemEntity.class, box, ent -> id.equals(ent.getUUID()))) {
            return e;
        }
        return null;
    }

    private ItemEntity findTargetItemFrom(Vec3 anchorPos, boolean enforceMinDistance, long nowMs) {
        List<ItemEntity> list = findTargetItemsFrom(anchorPos, enforceMinDistance, nowMs);
        return list.isEmpty() ? null : list.get(0);
    }

    private List<ItemEntity> findTargetItemsFrom(Vec3 anchorPos, boolean enforceMinDistance, long nowMs) {
        if (!recentFailedItems.isEmpty()) {
            recentFailedItems.values().removeIf(until -> until <= nowMs);
        }
        if (itemRetryCounts.size() > 64) {
            itemRetryCounts.clear();
        }

        double maxR = range.get();
        double maxRSq = maxR * maxR;
        double minR = minDistance.get();
        double minRSq = minR * minR;
        boolean allowWalls = throughWalls.get();
        boolean checkInv = skipIfInventoryFull.get();
        FilterMode mode = filterMode.get();
        List<Item> items = (mode != FilterMode.All) ? filterItems.get() : null;

        double itemHostileR = avoidHostiles.get() ? hostileItemRadius.get() : 0.0;
        double itemHostileRSq = itemHostileR * itemHostileR;
        boolean requireLos = hostileLineOfSight.get();
        List<LivingEntity> hostiles = itemHostileR > 0.0 ? collectHostilesForItemCheck(maxR) : Collections.emptyList();

        AABB box = mc.player.getBoundingBox().inflate(maxR);
        List<ItemEntity> valid = new ArrayList<>();

        double fovDeg = Math.max(1.0, Math.min(180.0, fov.get()));
        boolean useFov = fovDeg < 179.5;
        double cosThreshold = useFov ? Math.cos(Math.toRadians(fovDeg)) : -1.0;
        Vec3 eyePos = mc.player.getEyePosition();
        Vec3 lookDir = mc.player.getLookAngle().normalize();

        int seen = 0;
        int skipDelay = 0, skipFailed = 0, skipTooClose = 0, skipFov = 0, skipFilter = 0, skipInv = 0, skipWall = 0, skipHostile = 0;

        for (ItemEntity itemEntity : mc.level.getEntitiesOfClass(ItemEntity.class, box, Entity::isAlive)) {
            double originDistSq = mc.player.distanceToSqr(itemEntity);
            if (originDistSq > maxRSq) continue;
            seen++;

            if (itemEntity.hasPickUpDelay()) { skipDelay++; continue; }
            if (recentFailedItems.containsKey(itemEntity.getUUID())) { skipFailed++; continue; }
            if (enforceMinDistance && originDistSq < minRSq) { skipTooClose++; continue; }

            if (useFov) {
                Vec3 toItem = itemEntity.getBoundingBox().getCenter().subtract(eyePos);
                double len = toItem.length();
                if (len > 1e-4 && (toItem.dot(lookDir) / len) < cosThreshold) {
                    skipFov++;
                    continue;
                }
            }

            ItemStack stack = itemEntity.getItem();
            if (stack.isEmpty()) continue;

            if (mode == FilterMode.Whitelist && (items == null || !items.contains(stack.getItem()))) { skipFilter++; continue; }
            if (mode == FilterMode.Blacklist && items != null && items.contains(stack.getItem())) { skipFilter++; continue; }
            if (checkInv && !canFitInInventory(stack)) { skipInv++; continue; }
            if (!allowWalls && !mc.player.hasLineOfSight(itemEntity)) { skipWall++; continue; }
            Vec3 itemPos = itemEntity.position();
            if (isItemNearHostile(itemEntity, itemPos, hostiles, itemHostileRSq, requireLos)) { skipHostile++; continue; }

            valid.add(itemEntity);
        }

        if (valid.size() > 1) {
            if (useFov && enforceMinDistance) {
                valid.sort(Comparator.comparingDouble(e -> {
                    Vec3 toItem = e.getBoundingBox().getCenter().subtract(eyePos);
                    double len = toItem.length();
                    double cos = len > 1e-4 ? Math.max(-1.0, Math.min(1.0, toItem.dot(lookDir) / len)) : 1.0;
                    double angleDeg = Math.toDegrees(Math.acos(cos));
                    return angleDeg * 2.0 + Math.sqrt(anchorPos.distanceToSqr(e.position())) * 0.35;
                }));
            } else {
                valid.sort(Comparator.comparingDouble(e -> anchorPos.distanceToSqr(e.position())));
            }
        }

        if (valid.isEmpty() && skipInv > 0 && enforceMinDistance && notifyInventoryFull.get()) {
            if (!invFullNotified || (nowMs - lastInvFullNotifyMs) >= 8000L) {
                invFullNotified = true;
                lastInvFullNotifyMs = nowMs;
                mc.player.sendOverlayMessage(
                        Component.literal("§e[TpPickup] Inventory full — skipped " + skipInv + " item(s)."));
                warning("Inventory full — skipped %d item(s).", skipInv);
            }
        } else if (!valid.isEmpty() || (enforceMinDistance && skipInv == 0)) {
            invFullNotified = false;
        }

        if (valid.isEmpty() && seen > 0 && enforceMinDistance) {
            logDebug(nowMs, "Found " + seen + " item(s) in range, all skipped ("
                    + "tooClose=" + skipTooClose + " fov=" + skipFov
                    + ", hostile=" + skipHostile
                    + ", filter=" + skipFilter
                    + ", invFull=" + skipInv
                    + ", wall=" + skipWall
                    + ", cooldown=" + skipFailed
                    + ", delay=" + skipDelay + ").");
        }
        return valid;
    }

    private boolean canFitInInventory(ItemStack stack) {
        if (mc == null || mc.player == null) return true;
        var inv = mc.player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack slot = inv.getItem(i);
            if (slot.isEmpty()) return true;
            if (ItemStack.isSameItemSameComponents(slot, stack) && slot.getCount() < slot.getMaxStackSize()) {
                return true;
            }
        }
        return false;
    }

    private boolean isPlayerBoxClear(double x, double y, double z) {
        return PacketTpEngine.isPlayerBoxClear(mc, x, y, z);
    }

    private Vec3 findSafePickupSpot(ItemEntity target, Vec3 fromPos) {
        Vec3 pos = target.position();
        BlockPos base = target.blockPosition();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        // Fast path: check exact item XZ (including items resting on Farmland 0.9375 / Soul Sand 0.875 / Dirt Path)
        if (isPlayerBoxClear(pos.x, pos.y, pos.z)) {
            return new Vec3(pos.x, pos.y, pos.z);
        }
        double directY = SafePathFinder.getStandableY(mc.level, base.getX(), base.getY(), base.getZ(), false, cursor);
        if (Double.isNaN(directY) && (pos.y - base.getY()) > 0.6) {
            directY = SafePathFinder.getStandableY(mc.level, base.getX(), base.getY() + 1, base.getZ(), false, cursor);
        }
        if (!Double.isNaN(directY) && Math.abs(directY - pos.y) <= 1.25) {
            if (isPlayerBoxClear(pos.x, directY, pos.z)) {
                return new Vec3(pos.x, directY, pos.z);
            }
            return new Vec3(base.getX() + 0.5, directY, base.getZ() + 0.5);
        }

        int bx = base.getX(), by = base.getY(), bz = base.getZ();
        Vec3 best = null;
        double bestDistSq = Double.MAX_VALUE;

        for (int dy = -1; dy <= 1; dy++) {
            int cy = by + dy;
            for (int dx = -1; dx <= 1; dx++) {
                int cx = bx + dx;
                double sx = cx + 0.5;
                for (int dz = -1; dz <= 1; dz++) {
                    int cz = bz + dz;
                    double sz = cz + 0.5;
                    cursor.set(cx, cy, cz);
                    double standY = SafePathFinder.getStandableY(mc.level, cx, cy, cz, false, cursor);
                    if (Double.isNaN(standY)) continue;

                    double itemDx = sx - pos.x;
                    double itemDy = standY - pos.y;
                    double itemDz = sz - pos.z;
                    if (itemDx * itemDx + itemDy * itemDy + itemDz * itemDz > 1.5 * 1.5) continue;

                    double hopSq = fromPos.distanceToSqr(sx, standY, sz);
                    if (hopSq < bestDistSq) {
                        bestDistSq = hopSq;
                        best = new Vec3(sx, standY, sz);
                    }
                }
            }
        }
        return best;
    }

    @Override
    public String getInfoString() {
        if (!returnBatches.isEmpty()) {
            return "Returning";
        }
        if (isSequenceActive()) {
            return "Picking";
        }
        if (pauseReason != null) {
            return pauseReason;
        }
        return triggerMode.get() == TriggerMode.HoldKey ? "Hold" : "Auto";
    }
}