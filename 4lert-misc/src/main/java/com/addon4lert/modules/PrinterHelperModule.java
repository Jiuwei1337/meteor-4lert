package com.addon4lert.modules;


import com.addon4lert.util.DiagnosticLog;
import com.addon4lert.Addon4lert;
import com.addon4lert.baritone.BaritoneBridge;
import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.util.PacketTpEngine;
import com.addon4lert.util.SafePathFinder;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Companion module for Litematica + litematica-printer (supports Print, Mine, Fill, Fluid, Cover, Bedrock):
 * - SafeTP: collision-free cross-tick segmented teleport (4 packets/tick, up to 50m) with mid-air hover.
 * - AutoCruise: drives Baritone #goto layer-by-layer to target clusters.
 */
public class PrinterHelperModule extends Module {
    public enum HelperMode {
        SafeTP,
        AutoCruise
    }

    public enum MaterialFilter {
        HeldItem,
        Inventory,
        Any
    }

    private record SelectionBounds(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        boolean contains(int x, int y, int z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }
    }

    private record PrinterModes(boolean enabled, boolean print, boolean mine, boolean fill,
                                boolean fluid, boolean cover, boolean bedrock) {
        boolean anyActive() {
            return enabled && (print || mine || fill || fluid || cover || bedrock);
        }
    }

    private static final int MAX_PACKETS_PER_TICK = 4;
    private static final double MAX_STEP_PER_PACKET = 4.85;
    private static final int RETRY_PACKETS_PER_TICK = 2;
    private static final double RETRY_STEP_PER_PACKET = 4.5;
    private static final Color TARGET_BOX_COLOR = new Color(56, 189, 248, 220);
    private static final Color STAND_BOX_COLOR = new Color(74, 222, 128, 180);

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgTp = settings.createGroup("Safe TP Options");
    private final SettingGroup sgCruise = settings.createGroup("Auto Cruise Options");

    private final Setting<HelperMode> mode = sgGeneral.add(new EnumSetting.Builder<HelperMode>()
            .name("mode")
            .description("SafeTP: collision-free segmented teleport; AutoCruise: Baritone walk/path to targets.")
            .defaultValue(HelperMode.SafeTP)
            .build());

    private final Setting<MaterialFilter> materialFilter = sgGeneral.add(new EnumSetting.Builder<MaterialFilter>()
            .name("material-filter")
            .description("Applies to Print/Fill/Cover (automatically bypassed for Mine/Fluid/Bedrock).")
            .defaultValue(MaterialFilter.HeldItem)
            .build());

    private final Setting<Boolean> requirePrinterOn = sgGeneral.add(new BoolSetting.Builder()
            .name("require-printer-on")
            .description("Only work when litematica-printer WORK_SWITCH and at least one mode is enabled.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> showHints = sgGeneral.add(new BoolSetting.Builder()
            .name("show-hints")
            .description("Show chat and actionbar status messages.")
            .defaultValue(true)
            .build());

    private final Setting<Double> tpRange = sgTp.add(new DoubleSetting.Builder()
            .name("tp-range")
            .description("Max teleport scan radius (cross-tick 4 packets/tick, up to 50m).")
            .defaultValue(24.0)
            .range(4.0, 50.0)
            .sliderRange(4.0, 50.0)
            .visible(() -> mode.get() == HelperMode.SafeTP)
            .build());

    private final Setting<Integer> stayTicks = sgTp.add(new IntSetting.Builder()
            .name("stay-ticks")
            .description("Ticks to stay at each cluster so litematica-printer can finish acting.")
            .defaultValue(6)
            .range(2, 40)
            .sliderRange(2, 30)
            .visible(() -> mode.get() == HelperMode.SafeTP)
            .build());

    private final Setting<Boolean> returnToOrigin = sgTp.add(new BoolSetting.Builder()
            .name("return-to-origin")
            .description("Teleport back to your starting position after each cluster.")
            .defaultValue(false)
            .visible(() -> mode.get() == HelperMode.SafeTP)
            .build());

    private final Setting<Boolean> allowMidAir = sgTp.add(new BoolSetting.Builder()
            .name("allow-mid-air")
            .description("Allow SafeTP to hover in mid-air without needing a solid floor.")
            .defaultValue(true)
            .visible(() -> mode.get() == HelperMode.SafeTP)
            .build());

    private final Setting<Boolean> hoverInAir = sgTp.add(new BoolSetting.Builder()
            .name("hover-in-air")
            .description("Freeze gravity while hovering in mid-air (with gentle anti-kick drop for vanilla servers).")
            .defaultValue(true)
            .visible(() -> mode.get() == HelperMode.SafeTP && allowMidAir.get())
            .build());

    private final Setting<Integer> cruiseRange = sgCruise.add(new IntSetting.Builder()
            .name("cruise-range")
            .description("Horizontal scan radius for AutoCruise (uses Baritone #goto).")
            .defaultValue(28)
            .range(8, 64)
            .sliderRange(8, 64)
            .visible(() -> mode.get() == HelperMode.AutoCruise)
            .build());

    // Soft-dependency reflection handles for Litematica & litematica-printer v2
    private static boolean litematicaResolved = false;
    private static Method getSchematicWorldMethod = null;
    private static Method getSelectionManagerMethod = null;
    private static Method getCurrentSelectionMethod = null;
    private static Method getAllSubRegionBoxesMethod = null;
    private static Method boxGetPos1Method = null;
    private static Method boxGetPos2Method = null;

    private static boolean printerConfigResolved = false;
    private static boolean printerV2Detected = false;
    private static Object optWorkSwitch = null;
    private static Object optWorkMode = null;
    private static Object optWorkModeType = null;
    private static Object optPrint = null;
    private static Object optMine = null;
    private static Object optFill = null;
    private static Object optFluid = null;
    private static Object optCover = null;
    private static Object optBedrock = null;
    private static Method getBooleanValueMethod = null;
    private static Method getOptionListValueMethod = null;

    private Vec3 originPos = null;
    private BlockPos currentTargetBlock = null;
    private BlockPos currentStandPos = null;
    private Vec3 hoverLockPos = null;
    private int hoverTicks = 0;
    private int waitTicks = 0;
    private boolean atRemoteCluster = false;
    private long lastCruiseCmdMs = 0L;
    private int inRangeStuckTicks = 0;
    private final Deque<List<Vec3>> tpBatches = new ArrayDeque<>();
    private Vec3 tpExpectedDest = null;
    private int tpVerifyTicks = 0;
    private boolean tpRetried = false;
    private final Long2LongOpenHashMap skippedBlocks = new Long2LongOpenHashMap();

    public PrinterHelperModule() {
        super(Addon4lert.CATEGORY_MISC, "printer-helper", "Works with Litematica + litematica-printer (Print/Mine/Fill/Fluid/Cover/Bedrock): SafeTP up to 50m w/ hover or AutoCruise.");
    }

    private void sendChat(String msg) {
        if (showHints.get() && mc != null && mc.player != null) {
            mc.player.sendSystemMessage(Component.literal(msg));
        }
    }

    private void sendActionBar(String msg) {
        if (showHints.get() && mc != null && mc.player != null) {
            mc.player.sendOverlayMessage(Component.literal(msg));
        }
    }

    private static void resolveLitematicaIfNeeded() {
        if (litematicaResolved) return;
        litematicaResolved = true;
        try {
            Class<?> handler = Class.forName("fi.dy.masa.litematica.world.SchematicWorldHandler");
            getSchematicWorldMethod = handler.getMethod("getSchematicWorld");
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("PrinterHelperModule:catch-1", "Handled exception in PrinterHelperModule", t);
        }
        try {
            Class<?> dm = Class.forName("fi.dy.masa.litematica.data.DataManager");
            getSelectionManagerMethod = dm.getMethod("getSelectionManager");
            Class<?> sm = Class.forName("fi.dy.masa.litematica.selection.SelectionManager");
            getCurrentSelectionMethod = sm.getMethod("getCurrentSelection");
            Class<?> as = Class.forName("fi.dy.masa.litematica.selection.AreaSelection");
            getAllSubRegionBoxesMethod = as.getMethod("getAllSubRegionBoxes");
            Class<?> boxCls = Class.forName("fi.dy.masa.litematica.selection.Box");
            boxGetPos1Method = boxCls.getMethod("getPos1");
            boxGetPos2Method = boxCls.getMethod("getPos2");
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("PrinterHelperModule:catch-2", "Handled exception in PrinterHelperModule", t);
        }
    }

    private static Level getSchematicWorld() {
        resolveLitematicaIfNeeded();
        if (getSchematicWorldMethod == null) return null;
        try {
            Object w = getSchematicWorldMethod.invoke(null);
            return (w instanceof Level lvl) ? lvl : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<SelectionBounds> getSelectionBoxes() {
        resolveLitematicaIfNeeded();
        if (getSelectionManagerMethod == null || getCurrentSelectionMethod == null || getAllSubRegionBoxesMethod == null) {
            return List.of();
        }
        try {
            Object sm = getSelectionManagerMethod.invoke(null);
            if (sm == null) return List.of();
            Object sel = getCurrentSelectionMethod.invoke(sm);
            if (sel == null) return List.of();
            Object rawList = getAllSubRegionBoxesMethod.invoke(sel);
            if (!(rawList instanceof List<?> boxes) || boxes.isEmpty()) return List.of();
            List<SelectionBounds> out = new ArrayList<>(boxes.size());
            for (Object box : boxes) {
                if (box == null) continue;
                BlockPos p1 = (BlockPos) boxGetPos1Method.invoke(box);
                BlockPos p2 = (BlockPos) boxGetPos2Method.invoke(box);
                if (p1 != null && p2 != null) {
                    out.add(new SelectionBounds(
                            Math.min(p1.getX(), p2.getX()), Math.min(p1.getY(), p2.getY()), Math.min(p1.getZ(), p2.getZ()),
                            Math.max(p1.getX(), p2.getX()), Math.max(p1.getY(), p2.getY()), Math.max(p1.getZ(), p2.getZ())
                    ));
                }
            }
            return out;
        } catch (Throwable ignored) {
            return List.of();
        }
    }

    private static void resolvePrinterConfigIfNeeded() {
        if (printerConfigResolved) return;
        printerConfigResolved = true;
        try {
            Class<?> coreCls = Class.forName("me.aleksilassila.litematica.printer.config.Configs$Core");
            optWorkSwitch = coreCls.getField("WORK_SWITCH").get(null);
            optWorkMode = coreCls.getField("WORK_MODE").get(null);
            optWorkModeType = coreCls.getField("WORK_MODE_TYPE").get(null);
            optPrint = coreCls.getField("PRINT").get(null);
            optMine = coreCls.getField("MINE").get(null);
            optFill = coreCls.getField("FILL").get(null);
            optFluid = coreCls.getField("FLUID").get(null);
            optCover = coreCls.getField("COVER").get(null);
            try {
                Class<?> hotkeysCls = Class.forName("me.aleksilassila.litematica.printer.config.Configs$Hotkeys");
                optBedrock = hotkeysCls.getField("BEDROCK").get(null);
            } catch (Throwable t) {
                DiagnosticLog.warnOnce("PrinterHelperModule:catch-3", "Handled exception in PrinterHelperModule", t);
            }
            getBooleanValueMethod = optWorkSwitch.getClass().getMethod("getBooleanValue");
            getOptionListValueMethod = optWorkMode.getClass().getMethod("getOptionListValue");
            printerV2Detected = true;
            return;
        } catch (Throwable ignored) {
            printerV2Detected = false;
        }

    }

    private static boolean readBool(Object opt) {
        if (opt == null || getBooleanValueMethod == null) return false;
        try {
            return Boolean.TRUE.equals(getBooleanValueMethod.invoke(opt));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static PrinterModes queryPrinterModes() {
        resolvePrinterConfigIfNeeded();
        if (printerV2Detected) {
            boolean enabled = readBool(optWorkSwitch);
            if (!enabled) return new PrinterModes(false, false, false, false, false, false, false);
            try {
                Object wm = getOptionListValueMethod.invoke(optWorkMode);
                String wmName = wm instanceof Enum<?> e ? e.name() : String.valueOf(wm);
                if ("SINGLE".equalsIgnoreCase(wmName)) {
                    Object type = getOptionListValueMethod.invoke(optWorkModeType);
                    String tName = type instanceof Enum<?> e ? e.name() : String.valueOf(type);
                    return new PrinterModes(
                            true,
                            "PRINTER".equalsIgnoreCase(tName),
                            "MINE".equalsIgnoreCase(tName),
                            "FILL".equalsIgnoreCase(tName),
                            "FLUID".equalsIgnoreCase(tName),
                            "COVER".equalsIgnoreCase(tName),
                            "BEDROCK".equalsIgnoreCase(tName)
                    );
                } else {
                    return new PrinterModes(
                            true,
                            readBool(optPrint),
                            readBool(optMine),
                            readBool(optFill),
                            readBool(optFluid),
                            readBool(optCover),
                            readBool(optBedrock)
                    );
                }
            } catch (Throwable ignored) {
                return new PrinterModes(true, true, false, false, false, false, false);
            }
        }
        // Printer mod not detected: default to Print mode
        return new PrinterModes(true, true, false, false, false, false, false);
    }

    private final BlockPos.MutableBlockPos workBelowPos = new BlockPos.MutableBlockPos();
    private long activeSetbackSeq = 0L;
    private final Runnable setbackListener = this::onUnifiedSetback;

    private void onUnifiedSetback() {
        if (!isActive()) return;
        tpBatches.clear();
        tpVerifyTicks = 0;
        tpExpectedDest = null;
        tpRetried = false;
        hoverLockPos = null;
        hoverTicks = 0;
        if (mc != null) {
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
        }
    }

    @Override
    public void onActivate() {
        if (mc == null || mc.player == null || mc.level == null) {
            toggle();
            return;
        }
        if (getSchematicWorld() == null && getSelectionBoxes().isEmpty()) {
            sendChat("§c[PrinterHelper] No loaded Litematica schematic or area selection detected!");
            toggle();
            return;
        }
        originPos = mc.player.position();
        currentTargetBlock = null;
        currentStandPos = null;
        hoverLockPos = null;
        hoverTicks = 0;
        waitTicks = 0;
        atRemoteCluster = false;
        lastCruiseCmdMs = 0L;
        inRangeStuckTicks = 0;
        tpBatches.clear();
        skippedBlocks.clear();
        activeSetbackSeq = PacketTpEngine.getSetbackSequence();
        PacketTpEngine.registerSetbackListener(setbackListener);
        sendChat("§a[PrinterHelper] Started (" + mode.get().name() + ") — compatible with Print/Mine/Fill/Fluid/Cover/Bedrock!");
    }

    @Override
    public void onDeactivate() {
        PacketTpEngine.unregisterSetbackListener(setbackListener);
        if (mode.get() == HelperMode.SafeTP && returnToOrigin.get() && atRemoteCluster && originPos != null && mc != null && mc.player != null) {
            activeSetbackSeq = PacketTpEngine.getSetbackSequence();
            if (!tryRotPaddedHop(mc.player.position(), originPos, true)) {
                int maxRad = Math.max(24, Mth.ceil(tpRange.get()));
                List<Vec3> path = SafePathFinder.findPath(mc, mc.player.position(), originPos, maxRad, Math.min(4000, maxRad * 80));
                if (path != null) {
                    List<List<Vec3>> batches = SafePathFinder.buildTickBatches(mc.player.position(), path, MAX_PACKETS_PER_TICK, MAX_STEP_PER_PACKET);
                    if (!batches.isEmpty()) sendBatch(batches.get(0));
                }
            }
        }
        if (mode.get() == HelperMode.AutoCruise) {
            BaritoneTimerBridge.cancelBaritoneAndRestoreBreak();
        }
        if (mc != null) {
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
        }
        currentTargetBlock = null;
        currentStandPos = null;
        hoverLockPos = null;
        hoverTicks = 0;
        atRemoteCluster = false;
        tpBatches.clear();
    }

    private boolean tryRotPaddedHop(Vec3 from, Vec3 dest, boolean finalPosRot) {
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) return false;
        if (mc.player.isPassenger() || from == null || dest == null) return false;
        boolean ground = SafePathFinder.hasSolidFloor(mc.level, dest);
        return PacketTpEngine.sendPaddedSingleHop(
                mc, from, dest, ground, finalPosRot, true,
                PacketTpEngine.HARD_MAX_MOVE_PKTS_PER_TICK - 1, activeSetbackSeq);
    }

    private boolean sendBatch(List<Vec3> batch) {
        if (mc.player == null || mc.level == null || mc.getConnection() == null) return false;
        Vec3 sent = PacketTpEngine.sendBatchGuarded(mc, batch, true, false, false, activeSetbackSeq);
        if (sent == null) {
            tpBatches.clear();
            PacketTpEngine.restoreServerShiftIfNeeded(mc);
            return false;
        }
        return true;
    }

    private void applyMidAirHoverIfNeeded() {
        if (!allowMidAir.get() || !hoverInAir.get() || hoverLockPos == null || mc.player == null || mc.level == null) {
            hoverTicks = 0;
            return;
        }
        if (mc.player.getAbilities().flying || mc.player.onGround()) {
            hoverTicks = 0;
            return;
        }
        hoverTicks++;
        // Drop -0.05 every 30 ticks (~1.5s, well under vanilla's 80-tick allow-flight kick) without duplicate move packets
        double y = hoverLockPos.y;
        if (hoverTicks >= 30) {
            hoverTicks = 0;
            Vec3 dropped = new Vec3(hoverLockPos.x, y - 0.05, hoverLockPos.z);
            if (SafePathFinder.isPathCompletelyClear(mc, hoverLockPos, dropped)) {
                y = dropped.y;
                hoverLockPos = dropped;
            }
        }
        mc.player.setPos(hoverLockPos.x, y, hoverLockPos.z);
        mc.player.setDeltaMovement(Vec3.ZERO);
    }

    private boolean isSafeStandPos(BlockPos pos) {
        return SafePathFinder.isSafeAirCell(mc.level, pos);
    }

    private BlockPos findStandPosNear(BlockPos target, boolean requireFloor) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        Vec3 cur = mc.player.position();
        int tx = target.getX(), ty = target.getY(), tz = target.getZ();
        double tcx = tx + 0.5, tcy = ty + 0.5, tcz = tz + 0.5;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int dy = -2; dy <= 2; dy++) {
            int py = ty + dy;
            double rdy = (py + 1.62) - tcy;
            double rdySq = rdy * rdy;
            if (rdySq > 16.0) continue;
            double cdy = py - cur.y;
            double cdySq = cdy * cdy;
            if (cdySq >= bestDistSq) continue;
            for (int dx = -3; dx <= 3; dx++) {
                int px = tx + dx;
                double rdx = (px + 0.5) - tcx;
                double rdxDySq = rdx * rdx + rdySq;
                if (rdxDySq > 16.0) continue;
                double cdx = (px + 0.5) - cur.x;
                double cdxDySq = cdx * cdx + cdySq;
                if (cdxDySq >= bestDistSq) continue;
                for (int dz = -3; dz <= 3; dz++) {
                    if (dx == 0 && dz == 0 && (dy == 0 || dy == -1)) continue;
                    int pz = tz + dz;
                    double rdz = (pz + 0.5) - tcz;
                    if (rdxDySq + rdz * rdz > 16.0) continue;
                    double cdz = (pz + 0.5) - cur.z;
                    double dSq = cdxDySq + cdz * cdz;
                    if (dSq >= bestDistSq) continue;
                    if (Double.isNaN(SafePathFinder.getStandableY(mc.level, px, py, pz, requireFloor, cursor))) continue;
                    bestDistSq = dSq;
                    best = new BlockPos(px, py, pz);
                }
            }
        }
        return best;
    }

    private Set<Item> buildInventoryItemSet() {
        Set<Item> set = new HashSet<>(40);
        ItemStack off = mc.player.getOffhandItem();
        if (!off.isEmpty()) set.add(off.getItem());
        int size = mc.player.getInventory().getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack st = mc.player.getInventory().getItem(i);
            if (!st.isEmpty()) set.add(st.getItem());
        }
        return set;
    }

    private static boolean inAnyBox(List<SelectionBounds> boxes, int x, int y, int z) {
        for (int i = 0; i < boxes.size(); i++) {
            if (boxes.get(i).contains(x, y, z)) return true;
        }
        return false;
    }

    private boolean matchesActiveWorkMode(Level schemWorld, List<SelectionBounds> selBoxes, PrinterModes modes,
                                          BlockPos.MutableBlockPos mpos, MaterialFilter filter,
                                          boolean instabuild, Item heldItem, Set<Item> invItems) {
        return matchesActiveWorkMode(schemWorld, selBoxes, modes, mpos, workBelowPos,
                null, filter, instabuild, heldItem, invItems);
    }

    private boolean matchesActiveWorkMode(Level schemWorld, List<SelectionBounds> selBoxes, PrinterModes modes,
                                          BlockPos.MutableBlockPos mpos, BlockPos.MutableBlockPos belowPos,
                                          LevelChunk cachedWorldChunk, MaterialFilter filter,
                                          boolean instabuild, Item heldItem, Set<Item> invItems) {
        boolean inSelection = !selBoxes.isEmpty() && inAnyBox(selBoxes, mpos.getX(), mpos.getY(), mpos.getZ());
        boolean canPrint = modes.print() && schemWorld != null;
        boolean canSchemMine = modes.mine() && selBoxes.isEmpty() && schemWorld != null;
        if (!inSelection && !canPrint && !canSchemMine) {
            return false;
        }

        // Fast path for pure Print mode: skip 95%+ empty schematic air cells before touching the real world
        if (canPrint && !inSelection && !canSchemMine) {
            BlockState wanted = schemWorld.getBlockState(mpos);
            if (wanted.isAir()) return false;
            if (!passesMaterialFilter(wanted, filter, instabuild, heldItem, invItems)) return false;
            BlockState actual = cachedWorldChunk != null ? cachedWorldChunk.getBlockState(mpos) : mc.level.getBlockState(mpos);
            return actual.getBlock() != wanted.getBlock() && (actual.isAir() || actual.canBeReplaced());
        }

        BlockState actual = cachedWorldChunk != null ? cachedWorldChunk.getBlockState(mpos) : mc.level.getBlockState(mpos);

        // 1. Print mode (schematic missing blocks)
        if (canPrint) {
            BlockState wanted = schemWorld.getBlockState(mpos);
            if (!wanted.isAir() && actual.getBlock() != wanted.getBlock()
                    && (actual.isAir() || actual.canBeReplaced())) {
                if (passesMaterialFilter(wanted, filter, instabuild, heldItem, invItems)) {
                    return true;
                }
            }
        }

        // 2. Bedrock breaking mode
        if (modes.bedrock() && inSelection && actual.is(Blocks.BEDROCK)) {
            return true;
        }

        // 3. Fluid clearing mode
        if (modes.fluid() && inSelection && !actual.getFluidState().isEmpty()) {
            return true;
        }

        // 4. Mine / Excavate mode (no block material filter required)
        if (modes.mine()) {
            boolean mineCandidate = inSelection
                    || (canSchemMine && !actual.isAir() && schemWorld.getBlockState(mpos).isAir());
            if (mineCandidate && !actual.isAir() && !(actual.getBlock() instanceof LiquidBlock)
                    && actual.getDestroySpeed(mc.level, mpos) >= 0.0F) {
                return true;
            }
        }

        // 5. Fill mode (air/replaceable inside selection)
        if (modes.fill() && inSelection && (actual.isAir() || actual.canBeReplaced())) {
            if (filter == MaterialFilter.Any || instabuild || heldItem != null || (invItems != null && !invItems.isEmpty())) {
                return true;
            }
        }

        // 6. Cover (spawn-proofing) mode
        if (modes.cover() && inSelection && (actual.isAir() || actual.canBeReplaced())) {
            belowPos.set(mpos.getX(), mpos.getY() - 1, mpos.getZ());
            BlockState belowSt = cachedWorldChunk != null ? cachedWorldChunk.getBlockState(belowPos) : mc.level.getBlockState(belowPos);
            if (belowSt.isFaceSturdy(mc.level, belowPos, Direction.UP)) {
                return true;
            }
        }

        return false;
    }

    private boolean passesMaterialFilter(BlockState wanted, MaterialFilter filter,
                                         boolean instabuild, Item heldItem, Set<Item> invItems) {
        if (filter == MaterialFilter.Any) return true;
        Item item = wanted.getBlock().asItem();
        if (item == Items.AIR) return false;
        if (filter == MaterialFilter.HeldItem) return item == heldItem;
        return instabuild || (invItems != null && invItems.contains(item));
    }

    private BlockPos findNextTargetBlock(Level schemWorld, List<SelectionBounds> selBoxes,
                                         PrinterModes modes, int radiusXZ, int radiusY) {
        long nowMs = System.currentTimeMillis();
        if (!skippedBlocks.isEmpty()) {
            skippedBlocks.long2LongEntrySet().removeIf(e -> e.getLongValue() <= nowMs);
        }

        MaterialFilter filter = materialFilter.get();
        boolean instabuild = mc.player.getAbilities().instabuild;
        Item heldItem = null;
        Set<Item> invItems = null;
        if (filter == MaterialFilter.HeldItem) {
            ItemStack main = mc.player.getMainHandItem();
            ItemStack chosen = !main.isEmpty() ? main : mc.player.getOffhandItem();
            if (!chosen.isEmpty()) heldItem = chosen.getItem();
        } else if (filter == MaterialFilter.Inventory && !instabuild) {
            invItems = buildInventoryItemSet();
        }

        BlockPos center = mc.player.blockPosition();
        int minX = center.getX() - radiusXZ;
        int maxX = center.getX() + radiusXZ;
        int minY = Math.max(mc.level.getMinY(), center.getY() - radiusY);
        int maxY = Math.min(mc.level.getMaxY() - 1, center.getY() + radiusY);
        int minZ = center.getZ() - radiusXZ;
        int maxZ = center.getZ() + radiusXZ;

        // Selection-only modes: clamp scan bounds to the union of SelectionBounds intersected with radius
        if (!modes.print() && !selBoxes.isEmpty()) {
            int sMinX = Integer.MAX_VALUE, sMinY = Integer.MAX_VALUE, sMinZ = Integer.MAX_VALUE;
            int sMaxX = Integer.MIN_VALUE, sMaxY = Integer.MIN_VALUE, sMaxZ = Integer.MIN_VALUE;
            for (SelectionBounds b : selBoxes) {
                if (b.minX() < sMinX) sMinX = b.minX();
                if (b.minY() < sMinY) sMinY = b.minY();
                if (b.minZ() < sMinZ) sMinZ = b.minZ();
                if (b.maxX() > sMaxX) sMaxX = b.maxX();
                if (b.maxY() > sMaxY) sMaxY = b.maxY();
                if (b.maxZ() > sMaxZ) sMaxZ = b.maxZ();
            }
            minX = Math.max(minX, sMinX);
            maxX = Math.min(maxX, sMaxX);
            minY = Math.max(minY, sMinY);
            maxY = Math.min(maxY, sMaxY);
            minZ = Math.max(minZ, sMinZ);
            maxZ = Math.min(maxZ, sMaxZ);
            if (minX > maxX || minY > maxY || minZ > maxZ) return null;
        }

        // Mine/Bedrock scans top-down so overhead blocks are cleared safely; Print/Fill/Cover/Fluid scans bottom-up
        boolean topDown = modes.mine() && !modes.print() && !modes.fill();

        BlockPos best = null;
        int bestDistSq = Integer.MAX_VALUE;
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos belowPos = new BlockPos.MutableBlockPos();
        boolean hasSkipped = !skippedBlocks.isEmpty();

        int yStart = topDown ? maxY : minY;
        int yEnd = topDown ? minY : maxY;
        int yStep = topDown ? -1 : 1;

        int cachedChunkX = Integer.MIN_VALUE;
        int cachedChunkZ = Integer.MIN_VALUE;
        LevelChunk cachedChunk = null;

        for (int y = yStart; topDown ? (y >= yEnd) : (y <= yEnd); y += yStep) {
            int dy = y - center.getY();
            int dySq = dy * dy;
            for (int x = minX; x <= maxX; x++) {
                int dx = x - center.getX();
                int dxDySq = dx * dx + dySq;
                if (best != null && dxDySq >= bestDistSq) continue;
                int cx = x >> 4;
                for (int z = minZ; z <= maxZ; z++) {
                    int dz = z - center.getZ();
                    int dSq = dxDySq + dz * dz;
                    if (dSq >= bestDistSq) continue;
                    int cz = z >> 4;
                    if (cx != cachedChunkX || cz != cachedChunkZ) {
                        cachedChunkX = cx;
                        cachedChunkZ = cz;
                        cachedChunk = mc.level.getChunkSource().getChunkNow(cx, cz);
                    }
                    if (cachedChunk == null) {
                        // Skip the rest of this unloaded 16-block chunk slice in Z
                        z = ((cz + 1) << 4) - 1;
                        continue;
                    }
                    if (hasSkipped && nowMs < skippedBlocks.get(BlockPos.asLong(x, y, z))) continue;
                    mpos.set(x, y, z);
                    if (!matchesActiveWorkMode(schemWorld, selBoxes, modes, mpos, belowPos, cachedChunk,
                            filter, instabuild, heldItem, invItems)) {
                        continue;
                    }
                    bestDistSq = dSq;
                    best = mpos.immutable();
                }
            }
            if (best != null) break;
        }
        return best;
    }

    @EventHandler
    private void onTickPre(TickEvent.Pre event) {
        if (!tpBatches.isEmpty()) {
            PacketTpEngine.suppressVanillaMoveThisTick();
        }
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null) {
            toggle();
            return;
        }
        Level schemWorld = getSchematicWorld();
        List<SelectionBounds> selBoxes = getSelectionBoxes();
        if (schemWorld == null && selBoxes.isEmpty()) {
            sendChat("§e[PrinterHelper] Schematic & selection unloaded, stopping.");
            toggle();
            return;
        }

        PrinterModes modes = queryPrinterModes();
        if (requirePrinterOn.get() && !modes.anyActive()) {
            currentTargetBlock = null;
            currentStandPos = null;
            hoverLockPos = null;
            tpBatches.clear();
            return;
        }
        if (!modes.anyActive()) {
            // If requirePrinterOn is OFF and printer has no active mode, default to Print
            modes = new PrinterModes(true, true, false, false, false, false, false);
        }

        if (mode.get() == HelperMode.SafeTP) {
            tickSafeTp(schemWorld, selBoxes, modes);
        } else {
            tickAutoCruise(schemWorld, selBoxes, modes);
        }
    }

    private void tickSafeTp(Level schemWorld, List<SelectionBounds> selBoxes, PrinterModes modes) {
        if (PacketTpEngine.isInSetbackBackoff()) {
            tpBatches.clear();
            return;
        }
        // 1. Drain any active multi-tick collision-free teleport queue first
        if (!tpBatches.isEmpty()) {
            if (!sendBatch(tpBatches.pollFirst())) return;
            if (tpBatches.isEmpty()) {
                tpVerifyTicks = 2;
            }
            return;
        }

        // 1b. Verify arrival for 2 ticks after TP finishes; auto-retry slower if server rubberbanded us
        if (tpVerifyTicks > 0) {
            tpVerifyTicks--;
            applyMidAirHoverIfNeeded();
            if (tpVerifyTicks > 0) return;
            if (tpExpectedDest != null && mc.player.position().distanceToSqr(tpExpectedDest) > 1.5) {
                if (!tpRetried) {
                    tpRetried = true;
                    int retryRad = Math.max(24, Mth.ceil(tpRange.get()));
                    List<Vec3> retryPath = SafePathFinder.findPath(mc, mc.player.position(), tpExpectedDest, retryRad, Math.min(4000, retryRad * 80));
                    if (retryPath != null && !retryPath.isEmpty()) {
                        List<List<Vec3>> retryBatches = SafePathFinder.buildTickBatches(mc.player.position(), retryPath, RETRY_PACKETS_PER_TICK, RETRY_STEP_PER_PACKET);
                        if (!retryBatches.isEmpty()) {
                            activeSetbackSeq = PacketTpEngine.getSetbackSequence();
                            tpBatches.addAll(retryBatches);
                            sendBatch(tpBatches.pollFirst());
                            if (tpBatches.isEmpty()) tpVerifyTicks = 2;
                            return;
                        }
                    }
                }
            }
            tpExpectedDest = null;
            tpRetried = false;
            hoverLockPos = mc.player.position();
            waitTicks = stayTicks.get();
            return;
        }

        // 2. Stay & hover at current cluster
        if (waitTicks > 0) {
            applyMidAirHoverIfNeeded();
            waitTicks--;
            return;
        }

        if (returnToOrigin.get() && atRemoteCluster && originPos != null) {
            activeSetbackSeq = PacketTpEngine.getSetbackSequence();
            if (tryRotPaddedHop(mc.player.position(), originPos, true)) {
                atRemoteCluster = false;
                hoverLockPos = null;
                waitTicks = 2;
                return;
            }
            int retRad = Math.max(24, Mth.ceil(tpRange.get()));
            List<Vec3> path = SafePathFinder.findPath(mc, mc.player.position(), originPos, retRad, Math.min(4000, retRad * 80));
            if (path != null && !path.isEmpty()) {
                tpBatches.addAll(SafePathFinder.buildTickBatches(mc.player.position(), path, MAX_PACKETS_PER_TICK, MAX_STEP_PER_PACKET));
                atRemoteCluster = false;
                hoverLockPos = null;
                if (!tpBatches.isEmpty()) sendBatch(tpBatches.pollFirst());
                waitTicks = 2;
                return;
            }
            atRemoteCluster = false;
        }

        int r = Mth.floor(tpRange.get());
        BlockPos target = findNextTargetBlock(schemWorld, selBoxes, modes, r, Math.min(r, 24));
        if (target == null) {
            currentTargetBlock = null;
            currentStandPos = null;
            applyMidAirHoverIfNeeded();
            sendActionBar("§a[PrinterHelper] No remaining targets in range!");
            waitTicks = 10;
            return;
        }

        currentTargetBlock = target;
        double dist = mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(target));
        if (dist <= 4.2) {
            hoverLockPos = mc.player.position();
            applyMidAirHoverIfNeeded();
            waitTicks = stayTicks.get();
            sendActionBar("§b[PrinterHelper] Working near (" + target.getX() + ", " + target.getY() + ", " + target.getZ() + ")");
            return;
        }

        BlockPos stand = findStandPosNear(target, !allowMidAir.get() && !mc.player.getAbilities().flying);
        if (stand == null && allowMidAir.get()) {
            stand = findStandPosNear(target, false);
        }
        if (stand == null) {
            skippedBlocks.put(target.asLong(), System.currentTimeMillis() + 6000L);
            waitTicks = 3;
            return;
        }

        double standY = SafePathFinder.getStandableY(mc.level, stand, false);
        Vec3 dest = new Vec3(stand.getX() + 0.5, Double.isNaN(standY) ? stand.getY() : standY, stand.getZ() + 0.5);
        activeSetbackSeq = PacketTpEngine.getSetbackSequence();
        if (tryRotPaddedHop(mc.player.position(), dest, false)) {
            currentStandPos = stand;
            tpExpectedDest = dest;
            tpRetried = false;
            atRemoteCluster = true;
            tpVerifyTicks = 2;
            sendActionBar("§b[PrinterHelper] Rot-TP -> (" + stand.getX() + ", " + stand.getY() + ", " + stand.getZ() + ")");
            return;
        }
        int pathRad = Math.max(24, r);
        List<Vec3> path = SafePathFinder.findPath(mc, mc.player.position(), dest, pathRad, Math.min(4000, pathRad * 80));
        if (path == null || path.isEmpty()) {
            skippedBlocks.put(target.asLong(), System.currentTimeMillis() + 6000L);
            waitTicks = 3;
            return;
        }

        currentStandPos = stand;
        List<List<Vec3>> batches = SafePathFinder.buildTickBatches(mc.player.position(), path, MAX_PACKETS_PER_TICK, MAX_STEP_PER_PACKET);
        if (batches.isEmpty()) return;

        activeSetbackSeq = PacketTpEngine.getSetbackSequence();
        tpBatches.addAll(batches);
        tpExpectedDest = dest;
        tpRetried = false;
        atRemoteCluster = true;
        sendBatch(tpBatches.pollFirst());
        if (tpBatches.isEmpty()) {
            tpVerifyTicks = 2;
        }
        sendActionBar("§b[PrinterHelper] SafeTP -> (" + stand.getX() + ", " + stand.getY() + ", " + stand.getZ() + ")");
    }

    private void tickAutoCruise(Level schemWorld, List<SelectionBounds> selBoxes, PrinterModes modes) {
        long nowMs = System.currentTimeMillis();
        if (currentTargetBlock != null) {
            BlockPos.MutableBlockPos mpos = currentTargetBlock.mutable();
            MaterialFilter filter = materialFilter.get();
            boolean instabuild = mc.player.getAbilities().instabuild;
            Item heldItem = !mc.player.getMainHandItem().isEmpty() ? mc.player.getMainHandItem().getItem()
                    : (!mc.player.getOffhandItem().isEmpty() ? mc.player.getOffhandItem().getItem() : null);
            Set<Item> invItems = (filter == MaterialFilter.Inventory && !instabuild) ? buildInventoryItemSet() : null;

            if (!matchesActiveWorkMode(schemWorld, selBoxes, modes, mpos, filter, instabuild, heldItem, invItems)) {
                currentTargetBlock = null;
                inRangeStuckTicks = 0;
            } else if (mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(currentTargetBlock)) <= 4.2) {
                inRangeStuckTicks++;
                if (inRangeStuckTicks > 40) {
                    skippedBlocks.put(currentTargetBlock.asLong(), nowMs + 8000L);
                    currentTargetBlock = null;
                    inRangeStuckTicks = 0;
                } else {
                    sendActionBar("§a[PrinterHelper] In range, waiting for litematica-printer...");
                    return;
                }
            } else if (BaritoneTimerBridge.isBaritonePathingNow() && (nowMs - lastCruiseCmdMs) < 5000L) {
                return;
            }
        }

        if ((nowMs - lastCruiseCmdMs) < 1000L) return;

        int r = cruiseRange.get();
        BlockPos target = findNextTargetBlock(schemWorld, selBoxes, modes, r, 16);
        if (target == null) {
            currentTargetBlock = null;
            currentStandPos = null;
            inRangeStuckTicks = 0;
            sendActionBar("§a[PrinterHelper] AutoCruise complete in range!");
            lastCruiseCmdMs = nowMs;
            return;
        }

        currentTargetBlock = target;
        inRangeStuckTicks = 0;
        if (mc.player.getEyePosition().distanceTo(Vec3.atCenterOf(target)) <= 4.2) {
            return;
        }

        BlockPos stand = findStandPosNear(target, true);
        if (stand == null) stand = findStandPosNear(target, false);
        if (stand == null) stand = target;

        currentStandPos = stand;
        BaritoneBridge.execute("goto " + stand.getX() + " " + stand.getY() + " " + stand.getZ());
        lastCruiseCmdMs = nowMs;
        sendActionBar("§b[PrinterHelper] AutoCruise -> (" + stand.getX() + ", " + stand.getY() + ", " + stand.getZ() + ")");
    }

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        if (currentTargetBlock != null) {
            event.renderer.box(currentTargetBlock, TARGET_BOX_COLOR, TARGET_BOX_COLOR, ShapeMode.Lines, 0);
        }
        if (currentStandPos != null) {
            event.renderer.box(currentStandPos, STAND_BOX_COLOR, STAND_BOX_COLOR, ShapeMode.Lines, 0);
        }
    }
}