package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Ultra-fast, zero-ghost-block focused 2-plot auto-farmer:
 * - Locks onto only the nearest N farmland/crop plots (default 2) so total PPS stays well under server limits.
 * - Sends raw server packets (START_DESTROY_BLOCK / ServerboundUseItemOnPacket) with zero client-side fake placement,
 *   completely eliminating ghost blocks.
 * - Uses exact Farmland top height (0.9375) and aggressive age-scaled bonemeal bursts (up to 3/plot/tick).
 */
public class AutoFarmerModule extends Module {
    private static final double FARMLAND_TOP_Y = 0.9375;
    private static final Item[] ALL_SEEDS = {
            Items.CARROT,
            Items.POTATO,
            Items.WHEAT_SEEDS,
            Items.BEETROOT_SEEDS
    };

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Integer> maxPlots = sgGeneral.add(new IntSetting.Builder()
            .name("max-plots")
            .description("Max farmland plots to farm simultaneously (2 = fastest & safest under packet limits).")
            .defaultValue(2)
            .range(1, 8)
            .sliderRange(1, 6)
            .build());

    private final Setting<Double> range = sgGeneral.add(new DoubleSetting.Builder()
            .name("range")
            .description("Reach radius around you to select plots.")
            .defaultValue(4.5)
            .range(1.0, 6.0)
            .sliderRange(2.0, 5.5)
            .build());

    private final Setting<Integer> bonemealPerPlot = sgGeneral.add(new IntSetting.Builder()
            .name("bonemeal-per-plot")
            .description("Max bone meal packets per growing plot per tick (3 = grows age 0->7 in ~1-2 ticks).")
            .defaultValue(3)
            .range(1, 4)
            .sliderRange(1, 4)
            .build());

    private final Setting<Integer> replantDelayTicks = sgGeneral.add(new IntSetting.Builder()
            .name("replant-delay-ticks")
            .description("Ticks to wait after breaking before replanting (0 = instant same-tick, 1 = safest on higher ping).")
            .defaultValue(0)
            .range(0, 3)
            .sliderRange(0, 3)
            .build());

    private final Setting<Boolean> autoHarvest = sgGeneral.add(new BoolSetting.Builder()
            .name("auto-harvest")
            .description("Automatically break mature crops on active plots.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> autoReplant = sgGeneral.add(new BoolSetting.Builder()
            .name("auto-replant")
            .description("Automatically replant empty farmland on active plots.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> autoBonemeal = sgGeneral.add(new BoolSetting.Builder()
            .name("auto-bonemeal")
            .description("Automatically apply bone meal to growing crops on active plots.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> autoRefill = sgGeneral.add(new BoolSetting.Builder()
            .name("auto-refill")
            .description("Automatically switch hotbar slots and pull fresh stacks of bone meal / seeds from inventory.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> carrotsOnly = sgGeneral.add(new BoolSetting.Builder()
            .name("carrots-only")
            .description("Only farm Carrots (disable to farm wheat, potatoes, carrots, and beetroots).")
            .defaultValue(true)
            .build());

    private final Map<BlockPos, Item> rememberedSeeds = new HashMap<>();
    private final Map<BlockPos, Integer> breakCooldowns = new HashMap<>();
    private final Map<BlockPos, Integer> plantCooldowns = new HashMap<>();
    private int lastSyncedSlot = -1;
    private boolean outOfBoneMeal = false;

    public AutoFarmerModule() {
        super(Addon4lert.CATEGORY_MISC, "auto-farmer",
                "Zero-ghost-block ultra-fast 2-plot auto harvest, replant, and bone meal farmer.");
    }

    @Override
    public void onActivate() {
        outOfBoneMeal = false;
        lastSyncedSlot = -1;
        rememberedSeeds.clear();
        breakCooldowns.clear();
        plantCooldowns.clear();
    }

    @Override
    public void onDeactivate() {
        lastSyncedSlot = -1;
        rememberedSeeds.clear();
        breakCooldowns.clear();
        plantCooldowns.clear();
    }

    private static void tickMap(Map<BlockPos, Integer> map) {
        if (map.isEmpty()) return;
        Iterator<Map.Entry<BlockPos, Integer>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<BlockPos, Integer> e = it.next();
            int next = e.getValue() - 1;
            if (next <= 0) it.remove();
            else e.setValue(next);
        }
    }

    private void syncSlotIfNeeded(int slot) {
        if (mc == null || mc.player == null || mc.getConnection() == null) return;
        if (mc.player.getInventory().getSelectedSlot() != slot) {
            mc.player.getInventory().setSelectedSlot(slot);
        }
        if (lastSyncedSlot != slot) {
            mc.getConnection().send(new ServerboundSetCarriedItemPacket(slot));
            lastSyncedSlot = slot;
        }
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null || mc.gameMode == null || mc.getConnection() == null) return;
        if (mc.player.containerMenu != mc.player.inventoryMenu) return;

        // Track current real selected slot at start of tick
        lastSyncedSlot = mc.player.getInventory().getSelectedSlot();
        tickMap(breakCooldowns);
        tickMap(plantCooldowns);

        double r = range.get();
        double rSq = r * r;
        int rCeil = Mth.ceil(r);
        int plotLimit = maxPlots.get();
        int maxBmPerPlot = bonemealPerPlot.get();
        int repDelay = replantDelayTicks.get();
        boolean onlyCarrots = carrotsOnly.get();
        boolean doHarvest = autoHarvest.get();
        boolean doReplant = autoReplant.get();
        boolean doBonemeal = autoBonemeal.get();

        Vec3 eye = mc.player.getEyePosition();
        int px = Mth.floor(eye.x);
        int py = Mth.floor(eye.y);
        int pz = Mth.floor(eye.z);

        // Find all valid farmland plots within range, sorted closest-first, and take only the nearest `plotLimit` (default 2)
        List<BlockPos> candidatePlots = new ArrayList<>();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos belowCursor = new BlockPos.MutableBlockPos();

        for (int dy = -rCeil; dy <= rCeil; dy++) {
            int y = py + dy;
            for (int dx = -rCeil; dx <= rCeil; dx++) {
                int x = px + dx;
                for (int dz = -rCeil; dz <= rCeil; dz++) {
                    int z = pz + dz;
                    double ddx = (x + 0.5) - eye.x;
                    double ddy = (y + 0.25) - eye.y;
                    double ddz = (z + 0.5) - eye.z;
                    if (ddx * ddx + ddy * ddy + ddz * ddz > rSq) continue;

                    belowCursor.set(x, y - 1, z);
                    if (!mc.level.getBlockState(belowCursor).is(Blocks.FARMLAND)) continue;

                    cursor.set(x, y, z);
                    BlockState state = mc.level.getBlockState(cursor);
                    if (state.isAir()) {
                        if (doReplant) candidatePlots.add(cursor.immutable());
                    } else if (state.getBlock() instanceof CropBlock) {
                        if (!onlyCarrots || state.getBlock() == Blocks.CARROTS) {
                            candidatePlots.add(cursor.immutable());
                        }
                    }
                }
            }
        }

        if (candidatePlots.isEmpty()) return;

        candidatePlots.sort(Comparator.comparingDouble(p ->
                eye.distanceToSqr(p.getX() + 0.5, p.getY() + 0.25, p.getZ() + 0.5)));

        int activeCount = Math.min(plotLimit, candidatePlots.size());
        List<BlockPos> toHarvest = new ArrayList<>(activeCount);
        List<BlockPos> toReplant = new ArrayList<>(activeCount);
        List<BlockPos> toBonemeal = new ArrayList<>(activeCount);

        for (int i = 0; i < activeCount; i++) {
            BlockPos pos = candidatePlots.get(i);
            BlockState st = mc.level.getBlockState(pos);
            if (st.getBlock() instanceof CropBlock crop) {
                if (crop.isMaxAge(st)) {
                    if (doHarvest && !breakCooldowns.containsKey(pos)) {
                        toHarvest.add(pos);
                    }
                } else if (doBonemeal) {
                    toBonemeal.add(pos);
                }
            } else if (st.isAir() && doReplant && !breakCooldowns.containsKey(pos) && !plantCooldowns.containsKey(pos)) {
                toReplant.add(pos);
            }
        }

        // Phase 1: Harvest mature plots via raw START_DESTROY_BLOCK packet (zero ghost blocks, 1 packet/plot)
        for (BlockPos pos : toHarvest) {
            BlockState st = mc.level.getBlockState(pos);
            Item seed = seedForCropBlock(st.getBlock());
            if (seed != null) {
                if (rememberedSeeds.size() > 64) rememberedSeeds.clear();
                rememberedSeeds.put(pos, seed);
            }
            mc.getConnection().send(new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, pos, Direction.UP));
            if (repDelay > 0) {
                breakCooldowns.put(pos, repDelay);
            } else if (doReplant) {
                toReplant.add(pos);
            }
        }

        // Phase 2: Replant empty plots via raw ServerboundUseItemOnPacket (ZERO client fake-placement -> ZERO ghost blocks!)
        if (!toReplant.isEmpty()) {
            for (BlockPos plantPos : toReplant) {
                BlockPos soilPos = plantPos.below();
                Item desiredSeed = onlyCarrots ? Items.CARROT : rememberedSeeds.get(plantPos);
                InteractionHand seedHand = ensureSeedHand(desiredSeed, onlyCarrots);
                if (seedHand == null) break;

                Vec3 hitVec = new Vec3(soilPos.getX() + 0.5, soilPos.getY() + FARMLAND_TOP_Y, soilPos.getZ() + 0.5);
                BlockHitResult hit = new BlockHitResult(hitVec, Direction.UP, soilPos, false);
                mc.getConnection().send(new ServerboundUseItemOnPacket(seedHand, hit, 0));
                // Wait 1 tick for server BlockUpdate before retrying the same empty tile
                plantCooldowns.put(plantPos, 1);
            }
        }

        // Phase 3: Bonemeal growing plots via raw ServerboundUseItemOnPacket (up to bonemealPerPlot clicks/plot/tick)
        if (!toBonemeal.isEmpty()) {
            InteractionHand bmHand = ensureItemHand(Items.BONE_MEAL);
            if (bmHand == null) {
                outOfBoneMeal = true;
                return;
            }
            outOfBoneMeal = false;

            for (BlockPos targetPos : toBonemeal) {
                BlockState state = mc.level.getBlockState(targetPos);
                if (!(state.getBlock() instanceof CropBlock crop) || crop.isMaxAge(state)) continue;

                int age = crop.getAge(state);
                int desiredClicks = (age <= 2) ? maxBmPerPlot : (age <= 4 ? Math.min(2, maxBmPerPlot) : 1);
                Vec3 hitVec = new Vec3(targetPos.getX() + 0.5, targetPos.getY() + 0.2, targetPos.getZ() + 0.5);
                BlockHitResult hit = new BlockHitResult(hitVec, Direction.UP, targetPos, false);

                for (int c = 0; c < desiredClicks; c++) {
                    if (!isHoldingItem(bmHand, Items.BONE_MEAL)) {
                        bmHand = ensureItemHand(Items.BONE_MEAL);
                        if (bmHand == null) {
                            outOfBoneMeal = true;
                            return;
                        }
                    }
                    mc.getConnection().send(new ServerboundUseItemOnPacket(bmHand, hit, 0));
                }
            }
        } else if (doBonemeal) {
            outOfBoneMeal = !hasItemAnywhere(Items.BONE_MEAL);
        } else {
            outOfBoneMeal = false;
        }
    }

    private static Item seedForCropBlock(Block block) {
        if (block == Blocks.CARROTS) return Items.CARROT;
        if (block == Blocks.POTATOES) return Items.POTATO;
        if (block == Blocks.WHEAT) return Items.WHEAT_SEEDS;
        if (block == Blocks.BEETROOTS) return Items.BEETROOT_SEEDS;
        return null;
    }

    private boolean isHoldingItem(InteractionHand hand, Item item) {
        ItemStack stack = mc.player.getItemInHand(hand);
        return !stack.isEmpty() && stack.is(item);
    }

    private boolean hasItemAnywhere(Item item) {
        if (isHoldingItem(InteractionHand.MAIN_HAND, item) || isHoldingItem(InteractionHand.OFF_HAND, item)) {
            return true;
        }
        var inv = mc.player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.is(item)) return true;
        }
        return false;
    }

    private InteractionHand ensureSeedHand(Item preferredSeed, boolean onlyCarrots) {
        if (onlyCarrots) {
            return ensureItemHand(Items.CARROT);
        }
        if (preferredSeed != null) {
            InteractionHand h = ensureItemHand(preferredSeed);
            if (h != null) return h;
        }
        for (Item seed : ALL_SEEDS) {
            if (isHoldingItem(InteractionHand.MAIN_HAND, seed)) return InteractionHand.MAIN_HAND;
            if (isHoldingItem(InteractionHand.OFF_HAND, seed)) return InteractionHand.OFF_HAND;
        }
        for (Item seed : ALL_SEEDS) {
            InteractionHand h = ensureItemHand(seed);
            if (h != null) return h;
        }
        return null;
    }

    private InteractionHand ensureItemHand(Item item) {
        if (isHoldingItem(InteractionHand.MAIN_HAND, item)) {
            syncSlotIfNeeded(mc.player.getInventory().getSelectedSlot());
            return InteractionHand.MAIN_HAND;
        }
        if (isHoldingItem(InteractionHand.OFF_HAND, item)) {
            return InteractionHand.OFF_HAND;
        }
        if (!autoRefill.get()) return null;

        var inv = mc.player.getInventory();
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.is(item)) {
                syncSlotIfNeeded(i);
                return InteractionHand.MAIN_HAND;
            }
        }

        if (!mc.player.inventoryMenu.getCarried().isEmpty()) return null;
        int selectedHotbar = inv.getSelectedSlot();
        for (int menuSlot = 9; menuSlot <= 35; menuSlot++) {
            ItemStack st = mc.player.inventoryMenu.getSlot(menuSlot).getItem();
            if (!st.isEmpty() && st.is(item)) {
                mc.gameMode.handleContainerInput(0, menuSlot, selectedHotbar, ContainerInput.SWAP, mc.player);
                syncSlotIfNeeded(selectedHotbar);
                return InteractionHand.MAIN_HAND;
            }
        }

        return null;
    }

    @Override
    public String getInfoString() {
        if (autoBonemeal.get() && outOfBoneMeal) return "No BM";
        return maxPlots.get() + "P";
    }
}
