package com.addon4lert.rngenchant;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantable;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.EnchantmentInstance;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

public final class EnchantmentSimulator {
    private EnchantmentSimulator() {
    }

    public record SlotPrediction(int slotIndex, int cost, List<EnchantmentInstance> enchantments,
                                 int clueId, int clueLevel) {
    }

    public record ObtainableEnchantment(Holder<Enchantment> holder, int minLevel, int maxLevel) {
    }

    /**
     * Precomputed per-item lookup tables for zero-stream, near-zero-allocation enchantment simulation.
     * Exact RNG consumption and selection order match MC 26.3 {@link EnchantmentHelper#selectEnchantment}.
     */
    public static final class PreparedTable {
        private final Registry<Enchantment> registry;
        private final List<Holder<Enchantment>> eligible;
        private final int enchantmentValue;
        private final boolean isBook;
        private final EnchantmentInstance[][] availableByPower;
        private final int[][] weightsByPower;
        private final int[][] eligIdxByPower;
        private final int[] totalWeightByPower;
        private final int maxAvailCount;
        private final long[] incompatibleMask; // non-null iff eligible.size() <= 64

        PreparedTable(Registry<Enchantment> registry,
                      List<Holder<Enchantment>> eligible,
                      int enchantmentValue,
                      boolean isBook,
                      EnchantmentInstance[][] availableByPower,
                      int[][] weightsByPower,
                      int[][] eligIdxByPower,
                      int[] totalWeightByPower,
                      int maxAvailCount,
                      long[] incompatibleMask) {
            this.registry = registry;
            this.eligible = eligible;
            this.enchantmentValue = enchantmentValue;
            this.isBook = isBook;
            this.availableByPower = availableByPower;
            this.weightsByPower = weightsByPower;
            this.eligIdxByPower = eligIdxByPower;
            this.totalWeightByPower = totalWeightByPower;
            this.maxAvailCount = maxAvailCount;
            this.incompatibleMask = incompatibleMask;
        }

        public Registry<Enchantment> registry() {
            return registry;
        }

        public List<Holder<Enchantment>> eligible() {
            return eligible;
        }

        public boolean isEmpty() {
            return eligible.isEmpty() || enchantmentValue <= 0;
        }

        public SearchContext createSearchContext() {
            return new SearchContext(Math.max(8, maxAvailCount));
        }
    }

    /**
     * Per-thread reusable scratch buffers and {@link RandomSource} to avoid per-seed allocations
     * during multi-threaded RNG searches and 32-bit seed cracking.
     */
    public static final class SearchContext {
        final RandomSource rng = RandomSource.create(0L);
        final int[] costsBuf = new int[3];
        final ArrayList<EnchantmentInstance> outList = new ArrayList<>(8);
        final EnchantmentInstance[] scratchInst;
        final int[] scratchWeight;
        final int[] scratchEligIdx;

        SearchContext(int maxPool) {
            this.scratchInst = new EnchantmentInstance[maxPool];
            this.scratchWeight = new int[maxPool];
            this.scratchEligIdx = new int[maxPool];
        }
    }

    public static PreparedTable prepareForItem(RegistryAccess registryAccess, ItemStack stack) {
        if (stack.isEmpty() || !stack.isEnchantable()) {
            return emptyTable(null);
        }
        Enchantable enchantable = stack.get(DataComponents.ENCHANTABLE);
        int enchVal = enchantable != null ? enchantable.value() : 0;
        if (enchVal <= 0) {
            return emptyTable(null);
        }
        Registry<Enchantment> registry = registryAccess.lookupOrThrow(Registries.ENCHANTMENT);
        Optional<HolderSet.Named<Enchantment>> tagOpt = registry.get(EnchantmentTags.IN_ENCHANTING_TABLE);
        if (tagOpt.isEmpty()) {
            return emptyTable(registry);
        }
        boolean isBook = stack.is(Items.BOOK);
        List<Holder<Enchantment>> eligible = new ArrayList<>();
        for (Holder<Enchantment> holder : tagOpt.get()) {
            if (isBook || holder.value().isPrimaryItem(stack)) {
                eligible.add(holder);
            }
        }
        if (eligible.isEmpty()) {
            return emptyTable(registry);
        }

        int eligCount = eligible.size();
        Map<Enchantment, Integer> enchToIndex = new IdentityHashMap<>(eligCount * 2);
        for (int i = 0; i < eligCount; i++) {
            enchToIndex.put(eligible.get(i).value(), i);
        }

        long[] incompatMask = null;
        if (eligCount <= 64) {
            incompatMask = new long[eligCount];
            for (int i = 0; i < eligCount; i++) {
                Holder<Enchantment> hi = eligible.get(i);
                long mask = 0L;
                for (int j = 0; j < eligCount; j++) {
                    if (!Enchantment.areCompatible(hi, eligible.get(j))) {
                        mask |= (1L << j);
                    }
                }
                incompatMask[i] = mask;
            }
        }

        // Precompute exact getAvailableEnchantmentResults for every reachable modified power
        int maxPower = Math.max(64, getMaxReachablePower(stack, 15) + 8);
        EnchantmentInstance[][] availByPower = new EnchantmentInstance[maxPower + 1][];
        int[][] weightsByPower = new int[maxPower + 1][];
        int[][] idxByPower = new int[maxPower + 1][];
        int[] totalWeightByPower = new int[maxPower + 1];
        int maxAvailCount = 0;

        for (int p = 0; p <= maxPower; p++) {
            List<EnchantmentInstance> list = EnchantmentHelper.getAvailableEnchantmentResults(p, stack, eligible.stream());
            int len = list.size();
            if (len > maxAvailCount) {
                maxAvailCount = len;
            }
            EnchantmentInstance[] arr = new EnchantmentInstance[len];
            int[] weights = new int[len];
            int[] idxs = new int[len];
            int sum = 0;
            for (int i = 0; i < len; i++) {
                EnchantmentInstance inst = list.get(i);
                arr[i] = inst;
                int w = inst.weight();
                weights[i] = w;
                sum += w;
                Integer idx = enchToIndex.get(inst.enchantment().value());
                idxs[i] = idx != null ? idx : -1;
            }
            availByPower[p] = arr;
            weightsByPower[p] = weights;
            idxByPower[p] = idxs;
            totalWeightByPower[p] = sum;
        }

        return new PreparedTable(
                registry, eligible, enchVal, isBook,
                availByPower, weightsByPower, idxByPower, totalWeightByPower,
                maxAvailCount, incompatMask
        );
    }

    private static PreparedTable emptyTable(Registry<Enchantment> registry) {
        return new PreparedTable(registry, List.of(), 0, false,
                new EnchantmentInstance[0][], new int[0][], new int[0][], new int[0], 0, null);
    }

    private static void selectEnchantmentFast(RandomSource rng,
                                              PreparedTable prepared,
                                              ItemStack stack,
                                              int cost,
                                              SearchContext ctx) {
        ArrayList<EnchantmentInstance> out = ctx.outList;
        out.clear();
        int enchVal = prepared.enchantmentValue;
        if (enchVal <= 0) {
            return;
        }
        int bound = enchVal / 4 + 1;
        int level = cost + 1 + rng.nextInt(bound) + rng.nextInt(bound);
        float f = (rng.nextFloat() + rng.nextFloat() - 1.0F) * 0.15F;
        level = Mth.clamp(Math.round((float) level + (float) level * f), 1, Integer.MAX_VALUE);

        if (level >= prepared.availableByPower.length) {
            out.addAll(EnchantmentHelper.selectEnchantment(rng, stack, cost, prepared.eligible.stream()));
            return;
        }

        EnchantmentInstance[] avail = prepared.availableByPower[level];
        int n = avail.length;
        if (n == 0) {
            return;
        }

        int[] weights = prepared.weightsByPower[level];
        int[] idxs = prepared.eligIdxByPower[level];
        int totalWeight = prepared.totalWeightByPower[level];
        int chosenEligIdx = -1;
        if (totalWeight > 0) {
            int r = rng.nextInt(totalWeight);
            for (int i = 0; i < n; i++) {
                r -= weights[i];
                if (r < 0) {
                    out.add(avail[i]);
                    chosenEligIdx = idxs[i];
                    break;
                }
            }
        }

        if (rng.nextInt(50) > level) {
            return;
        }

        EnchantmentInstance[] pool = ctx.scratchInst;
        int[] poolW = ctx.scratchWeight;
        int[] poolIdx = ctx.scratchEligIdx;
        int poolLen = 0;
        int poolTotalW = 0;
        long[] incompatMask = prepared.incompatibleMask;

        if (!out.isEmpty()) {
            if (incompatMask != null && chosenEligIdx >= 0) {
                long badMask = incompatMask[chosenEligIdx];
                for (int i = 0; i < n; i++) {
                    int ei = idxs[i];
                    if (ei < 0 || (badMask & (1L << ei)) == 0L) {
                        pool[poolLen] = avail[i];
                        int w = weights[i];
                        poolW[poolLen] = w;
                        poolIdx[poolLen] = ei;
                        poolTotalW += w;
                        poolLen++;
                    }
                }
            } else {
                Holder<Enchantment> lastHolder = out.get(out.size() - 1).enchantment();
                for (int i = 0; i < n; i++) {
                    if (Enchantment.areCompatible(lastHolder, avail[i].enchantment())) {
                        pool[poolLen] = avail[i];
                        int w = weights[i];
                        poolW[poolLen] = w;
                        poolIdx[poolLen] = idxs[i];
                        poolTotalW += w;
                        poolLen++;
                    }
                }
            }
        } else {
            System.arraycopy(avail, 0, pool, 0, n);
            System.arraycopy(weights, 0, poolW, 0, n);
            System.arraycopy(idxs, 0, poolIdx, 0, n);
            poolLen = n;
            poolTotalW = totalWeight;
        }

        while (poolLen > 0) {
            chosenEligIdx = -1;
            if (poolTotalW > 0) {
                int r = rng.nextInt(poolTotalW);
                for (int i = 0; i < poolLen; i++) {
                    r -= poolW[i];
                    if (r < 0) {
                        out.add(pool[i]);
                        chosenEligIdx = poolIdx[i];
                        break;
                    }
                }
            }
            level /= 2;
            if (rng.nextInt(50) > level) {
                break;
            }
            if (!out.isEmpty()) {
                int newLen = 0;
                int newTotalW = 0;
                if (incompatMask != null && chosenEligIdx >= 0) {
                    long badMask = incompatMask[chosenEligIdx];
                    for (int i = 0; i < poolLen; i++) {
                        int ei = poolIdx[i];
                        if (ei < 0 || (badMask & (1L << ei)) == 0L) {
                            pool[newLen] = pool[i];
                            int w = poolW[i];
                            poolW[newLen] = w;
                            poolIdx[newLen] = ei;
                            newTotalW += w;
                            newLen++;
                        }
                    }
                } else {
                    Holder<Enchantment> lastHolder = out.get(out.size() - 1).enchantment();
                    for (int i = 0; i < poolLen; i++) {
                        if (Enchantment.areCompatible(lastHolder, pool[i].enchantment())) {
                            pool[newLen] = pool[i];
                            int w = poolW[i];
                            poolW[newLen] = w;
                            poolIdx[newLen] = poolIdx[i];
                            newTotalW += w;
                            newLen++;
                        }
                    }
                }
                poolLen = newLen;
                poolTotalW = newTotalW;
            }
        }
    }

    public static List<SlotPrediction> simulateAllSlotsFast(PreparedTable prepared,
                                                            ItemStack stack,
                                                            int enchantmentSeed,
                                                            int bookshelves,
                                                            boolean computeClues) {
        List<SlotPrediction> result = new ArrayList<>(3);
        if (prepared == null || prepared.isEmpty() || stack.isEmpty() || !stack.isEnchantable()) {
            return result;
        }
        SearchContext ctx = prepared.createSearchContext();
        RandomSource rng = ctx.rng;
        rng.setSeed(enchantmentSeed);
        int[] costs = ctx.costsBuf;
        for (int slot = 0; slot < 3; slot++) {
            int cost = EnchantmentHelper.getEnchantmentCost(rng, slot, bookshelves, stack);
            costs[slot] = (cost < slot + 1) ? 0 : cost;
        }

        for (int slot = 0; slot < 3; slot++) {
            int cost = costs[slot];
            if (cost <= 0) {
                result.add(new SlotPrediction(slot, 0, List.of(), -1, -1));
                continue;
            }
            rng.setSeed((long) (enchantmentSeed + slot));
            selectEnchantmentFast(rng, prepared, stack, cost, ctx);
            ArrayList<EnchantmentInstance> list = ctx.outList;
            if (prepared.isBook && list.size() > 1) {
                list.remove(rng.nextInt(list.size()));
            }
            int clueId = -1;
            int clueLevel = -1;
            if (computeClues && !list.isEmpty()) {
                EnchantmentInstance clue = list.get(rng.nextInt(list.size()));
                clueId = prepared.registry().getId(clue.enchantment().value());
                clueLevel = clue.level();
            }
            result.add(new SlotPrediction(slot, cost, List.copyOf(list), clueId, clueLevel));
        }
        return result;
    }

    /**
     * Allocation-minimized search helper: evaluates slots 0..2 inline with a caller-owned
     * {@link SearchContext} and returns the first matching {@link SlotPrediction}, or {@code null}.
     */
    public static SlotPrediction findFirstMatchingSlot(PreparedTable prepared,
                                                       ItemStack stack,
                                                       boolean isBook,
                                                       int enchantmentSeed,
                                                       int bookshelves,
                                                       SearchContext ctx,
                                                       Predicate<List<EnchantmentInstance>> matcher) {
        if (prepared == null || prepared.isEmpty() || stack.isEmpty() || !stack.isEnchantable()) {
            return null;
        }
        RandomSource rng = ctx.rng;
        int[] costsBuf = ctx.costsBuf;
        rng.setSeed(enchantmentSeed);
        for (int slot = 0; slot < 3; slot++) {
            int cost = EnchantmentHelper.getEnchantmentCost(rng, slot, bookshelves, stack);
            costsBuf[slot] = (cost < slot + 1) ? 0 : cost;
        }
        for (int slot = 0; slot < 3; slot++) {
            int cost = costsBuf[slot];
            if (cost <= 0) {
                continue;
            }
            rng.setSeed((long) (enchantmentSeed + slot));
            selectEnchantmentFast(rng, prepared, stack, cost, ctx);
            ArrayList<EnchantmentInstance> list = ctx.outList;
            if (isBook && list.size() > 1) {
                list.remove(rng.nextInt(list.size()));
            }
            if (matcher.test(list)) {
                return new SlotPrediction(slot, cost, List.copyOf(list), -1, -1);
            }
        }
        return null;
    }

    public static SlotPrediction findFirstMatchingSlot(PreparedTable prepared,
                                                       ItemStack stack,
                                                       boolean isBook,
                                                       int enchantmentSeed,
                                                       int bookshelves,
                                                       int[] costsBuf,
                                                       Predicate<List<EnchantmentInstance>> matcher) {
        if (prepared == null || prepared.isEmpty()) {
            return null;
        }
        return findFirstMatchingSlot(prepared, stack, isBook, enchantmentSeed, bookshelves,
                prepared.createSearchContext(), matcher);
    }

    public static int getMaxReachablePower(ItemStack stack, int bookshelves) {
        Enchantable ench = stack.get(DataComponents.ENCHANTABLE);
        int enchVal = ench != null ? ench.value() : 0;
        if (enchVal <= 0) {
            return 0;
        }
        int bs = Mth.clamp(bookshelves, 0, 15);
        int maxBaseCost = Math.max(7 + (bs >> 1) + bs, bs * 2);
        int maxPreFloat = maxBaseCost + 1 + 2 * (enchVal / 4);
        return Math.round(maxPreFloat * 1.15F);
    }

    public static List<ObtainableEnchantment> getObtainableTableEnchantments(RegistryAccess registryAccess,
                                                                             ItemStack stack,
                                                                             int bookshelves) {
        Registry<Enchantment> registry = registryAccess.lookupOrThrow(Registries.ENCHANTMENT);
        Optional<HolderSet.Named<Enchantment>> tagOpt = registry.get(EnchantmentTags.IN_ENCHANTING_TABLE);
        if (tagOpt.isEmpty()) {
            return List.of();
        }

        List<ObtainableEnchantment> result = new ArrayList<>();
        boolean hasItem = !stack.isEmpty() && stack.isEnchantable();
        int maxPower = hasItem ? getMaxReachablePower(stack, bookshelves) : 45;

        for (Holder<Enchantment> holder : tagOpt.get()) {
            if (hasItem && !holder.value().isPrimaryItem(stack)) {
                continue;
            }
            Enchantment ench = holder.value();
            int minLvl = Integer.MAX_VALUE;
            int maxLvl = 0;

            if (!hasItem) {
                minLvl = ench.getMinLevel();
                maxLvl = ench.getMaxLevel();
            } else {
                for (int lvl = ench.getMinLevel(); lvl <= ench.getMaxLevel(); lvl++) {
                    int low = Math.max(1, ench.getMinCost(lvl));
                    int high = Math.min(maxPower, ench.getMaxCost(lvl));
                    if (low <= high) {
                        minLvl = Math.min(minLvl, lvl);
                        maxLvl = Math.max(maxLvl, lvl);
                    }
                }
            }

            if (maxLvl >= minLvl) {
                result.add(new ObtainableEnchantment(holder, minLvl, maxLvl));
            }
        }
        return result;
    }

    public static List<SlotPrediction> simulateAllSlots(RegistryAccess registryAccess,
                                                        ItemStack stack,
                                                        int enchantmentSeed,
                                                        int bookshelves) {
        PreparedTable prepared = prepareForItem(registryAccess, stack);
        return simulateAllSlotsFast(prepared, stack, enchantmentSeed, bookshelves, true);
    }

    public static boolean matchesCluesFast(PreparedTable prepared,
                                           ItemStack stack,
                                           int enchantmentSeed,
                                           int bookshelves,
                                           int[] targetCosts,
                                           int[] targetClues,
                                           int[] targetLevels) {
        if (prepared == null || prepared.isEmpty()) {
            return false;
        }
        return matchesCluesFast(prepared, stack, enchantmentSeed, bookshelves, targetCosts, targetClues, targetLevels,
                prepared.createSearchContext());
    }

    public static boolean matchesCluesFast(PreparedTable prepared,
                                           ItemStack stack,
                                           int enchantmentSeed,
                                           int bookshelves,
                                           int[] targetCosts,
                                           int[] targetClues,
                                           int[] targetLevels,
                                           SearchContext ctx) {
        if (prepared == null || prepared.isEmpty() || stack.isEmpty() || !stack.isEnchantable()) {
            return false;
        }
        RandomSource rng = ctx.rng;
        rng.setSeed(enchantmentSeed);
        for (int slot = 0; slot < 3; slot++) {
            int cost = EnchantmentHelper.getEnchantmentCost(rng, slot, bookshelves, stack);
            if (cost < slot + 1) cost = 0;
            if (cost != targetCosts[slot]) {
                return false;
            }
        }
        for (int slot = 0; slot < 3; slot++) {
            int cost = targetCosts[slot];
            if (cost <= 0) continue;
            rng.setSeed((long) (enchantmentSeed + slot));
            selectEnchantmentFast(rng, prepared, stack, cost, ctx);
            ArrayList<EnchantmentInstance> list = ctx.outList;
            if (prepared.isBook && list.size() > 1) {
                list.remove(rng.nextInt(list.size()));
            }
            int clueId = -1;
            int clueLevel = -1;
            if (!list.isEmpty()) {
                EnchantmentInstance clue = list.get(rng.nextInt(list.size()));
                clueId = prepared.registry().getId(clue.enchantment().value());
                clueLevel = clue.level();
            }
            if (clueId != targetClues[slot] || clueLevel != targetLevels[slot]) {
                return false;
            }
        }
        return true;
    }
}
