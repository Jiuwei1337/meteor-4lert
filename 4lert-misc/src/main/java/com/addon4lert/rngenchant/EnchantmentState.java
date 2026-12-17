package com.addon4lert.rngenchant;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentInstance;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class EnchantmentState {
    private static final AtomicInteger WORKER_ID = new AtomicInteger(1);
    private static final AtomicLong STATE_GENERATION = new AtomicLong(0);
    private static final ExecutorService COORDINATOR_POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "rng-enchant-coordinator");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private static final ExecutorService CRACK_POOL = Executors.newFixedThreadPool(
            Math.max(2, Runtime.getRuntime().availableProcessors() - 1),
            r -> {
                Thread t = new Thread(r, "rng-enchant-worker-" + WORKER_ID.getAndIncrement());
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            }
    );

    private static volatile boolean crackingEnabled = true;
    private static volatile boolean crackingBusy = false;
    private static volatile boolean searchingBusy = false;

    private static volatile Integer knownEnchantmentSeed = null;
    private static volatile Integer previousEnchantmentSeed = null;
    private static volatile Long knownPlayerRngSeed = null;

    private static final List<Integer> candidates = new ArrayList<>();
    private static boolean hasInitialCandidates = false;

    private static int pendingThrows = 0;
    private static int totalScheduledThrows = 0;
    private static SearchResult activePlan = null;

    public record PendingAutoEnchant(ItemStack targetItem, List<TargetCondition> conditions,
                                     boolean exactMatch, int bookshelves, int maxThrows) {
    }

    private static PendingAutoEnchant pendingAutoEnchant = null;
    private static final Set<String> desyncCauses = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private EnchantmentState() {
    }

    public record TargetCondition(Identifier enchantmentId, int minLevel, Component displayName) {
    }

    public record SearchResult(int throwsNeeded, int slotIndex, int cost, int bookshelves,
                               List<EnchantmentInstance> enchantments) {
    }

    public static boolean isCrackingEnabled() {
        return crackingEnabled;
    }

    public static Integer getKnownEnchantmentSeed() {
        return knownEnchantmentSeed;
    }

    public static Long getKnownPlayerRngSeed() {
        return knownPlayerRngSeed;
    }

    public static void setKnownPlayerRngSeed(long seed) {
        knownPlayerRngSeed = seed;
        desyncCauses.clear();
    }

    public static void clearDesyncCauses() {
        desyncCauses.clear();
    }

    public static boolean recordDesyncCause(String cause) {
        return desyncCauses.add(cause);
    }

    public static String formatDesyncCauses() {
        if (desyncCauses.isEmpty()) {
            return "";
        }
        return String.join(", ", desyncCauses);
    }

    public static SearchResult getActivePlan() {
        return activePlan;
    }

    public static void setPendingAutoEnchant(PendingAutoEnchant req) {
        pendingAutoEnchant = req;
    }

    public static PendingAutoEnchant consumePendingAutoEnchant() {
        PendingAutoEnchant req = pendingAutoEnchant;
        pendingAutoEnchant = null;
        return req;
    }

    public static void reset() {
        STATE_GENERATION.incrementAndGet();
        knownEnchantmentSeed = null;
        previousEnchantmentSeed = null;
        knownPlayerRngSeed = null;
        synchronized (candidates) {
            candidates.clear();
            hasInitialCandidates = false;
        }
        pendingThrows = 0;
        totalScheduledThrows = 0;
        activePlan = null;
        pendingAutoEnchant = null;
        desyncCauses.clear();
        EnchantmentTracker.cancelDropCrack();
    }

    public static void resetCurrentEnchantSeedOnly() {
        STATE_GENERATION.incrementAndGet();
        if (knownEnchantmentSeed != null) {
            previousEnchantmentSeed = knownEnchantmentSeed;
        }
        knownEnchantmentSeed = null;
        synchronized (candidates) {
            candidates.clear();
            hasInitialCandidates = false;
        }
    }

    public static void startExecutionPlan(SearchResult plan) {
        activePlan = plan;
        totalScheduledThrows = plan.throwsNeeded();
        pendingThrows = plan.throwsNeeded();
    }

    public static int getPendingThrows() {
        return pendingThrows;
    }

    public static int getTotalScheduledThrows() {
        return totalScheduledThrows;
    }

    public static int pollPendingThrow() {
        if (pendingThrows > 0) {
            pendingThrows--;
            return pendingThrows;
        }
        return -1;
    }

    public static boolean hasPendingThrows() {
        return pendingThrows > 0;
    }

    public static void cancelThrows() {
        STATE_GENERATION.incrementAndGet();
        pendingThrows = 0;
        totalScheduledThrows = 0;
        pendingAutoEnchant = null;
    }

    public static void onPlayerDropItem() {
        if (knownPlayerRngSeed != null) {
            knownPlayerRngSeed = LcgMath.advance(knownPlayerRngSeed, 4);
        }
    }

    /**
     * Authoritative server-packet sync from ClientboundContainerSetDataPacket (id=3, lower 16 bits of enchantmentSeed).
     */
    public static void onServerEnchantmentSeedShort(short serverSeedShort, boolean isChangeWhileOpen) {
        if (knownPlayerRngSeed == null) {
            if (isChangeWhileOpen) {
                resetCurrentEnchantSeedOnly();
            }
            return;
        }
        // If current knownEnchantmentSeed already matches the server's lower 16 bits, nothing to advance
        if (knownEnchantmentSeed != null && (short) knownEnchantmentSeed.intValue() == serverSeedShort) {
            return;
        }
        // Check if advancing knownPlayerRngSeed by 1..32 steps matches the server's new enchantmentSeed
        long state = knownPlayerRngSeed;
        for (int step = 1; step <= 32; step++) {
            state = LcgMath.nextSeed(state);
            int candSeed = LcgMath.nextSignedInt(state);
            if ((short) candSeed == serverSeedShort) {
                knownPlayerRngSeed = state;
                knownEnchantmentSeed = candSeed;
                if (activePlan != null) {
                    sendChat("§a[RNG Enchant] Dummy enchant complete! New seed: §e" + knownEnchantmentSeed
                            + "§a. Insert target item and click §eSlot " + (activePlan.slotIndex() + 1) + " (Lv." + activePlan.cost() + ")§a!");
                    activePlan = null;
                } else if (step == 1) {
                    sendChat("§a[RNG Enchant] Enchant complete; synced next seed: §e" + knownEnchantmentSeed);
                } else {
                    sendChat("§a[RNG Enchant] Auto-corrected +" + (step - 1) + " step offset; synced seed: §e" + knownEnchantmentSeed);
                }
                return;
            }
        }
        // If it changed while open and didn't match within 32 steps, seed genuinely desynced
        if (isChangeWhileOpen) {
            knownPlayerRngSeed = null;
            knownEnchantmentSeed = null;
            activePlan = null;
            String causes = formatDesyncCauses();
            desyncCauses.clear();
            if (!causes.isEmpty()) {
                sendChat("§c[RNG Enchant] Seed desynced! Detected cause: §e" + causes + "§c (cleared old seed; fix cause and click Start).");
            } else {
                sendChat("§c[RNG Enchant] Seed desynced with no vanilla cause detected. Another mod or worn gear/curio likely consumed player RNG.");
            }
        }
    }

    public static void submitObservation(RegistryAccess registryAccess,
                                         ItemStack stackCopy,
                                         int bookshelves,
                                         int[] costs,
                                         int[] clues,
                                         int[] levels,
                                         Short serverSeedLow16) {
        if (!crackingEnabled || crackingBusy || knownEnchantmentSeed != null) {
            return;
        }
        if (costs[0] <= 0 && costs[1] <= 0 && costs[2] <= 0) {
            return;
        }

        crackingBusy = true;
        final long gen = STATE_GENERATION.get();
        final int c0 = costs[0], c1 = costs[1], c2 = costs[2];
        final int[] cluesCopy = clues.clone();
        final int[] levelsCopy = levels.clone();
        final int[] costsCopy = costs.clone();

        if (!hasInitialCandidates) {
            CompletableFuture.runAsync(() -> {
                try {
                    EnchantmentSimulator.PreparedTable prepared = EnchantmentSimulator.prepareForItem(registryAccess, stackCopy);
                    List<Integer> found = (serverSeedLow16 != null)
                            ? scanWithLow16(prepared, stackCopy, bookshelves, costsCopy, cluesCopy, levelsCopy, serverSeedLow16, gen)
                            : scanFull32Bit(prepared, stackCopy, bookshelves, costsCopy, cluesCopy, levelsCopy, gen);
                    if (gen != STATE_GENERATION.get()) return;
                    synchronized (candidates) {
                        candidates.clear();
                        candidates.addAll(found);
                        hasInitialCandidates = true;
                    }
                    evaluateCandidates();
                } finally {
                    crackingBusy = false;
                }
            }, COORDINATOR_POOL);
        } else {
            CompletableFuture.runAsync(() -> {
                try {
                    List<Integer> snapshot;
                    synchronized (candidates) {
                        snapshot = new ArrayList<>(candidates);
                    }
                    EnchantmentSimulator.PreparedTable prepared = EnchantmentSimulator.prepareForItem(registryAccess, stackCopy);
                    EnchantmentSimulator.SearchContext ctx = prepared.createSearchContext();
                    List<Integer> filtered = new ArrayList<>();
                    for (int seed : snapshot) {
                        if (gen != STATE_GENERATION.get()) return;
                        if (LcgMath.matchesCosts(seed, bookshelves, c0, c1, c2)
                                && EnchantmentSimulator.matchesCluesFast(prepared, stackCopy, seed, bookshelves, costsCopy, cluesCopy, levelsCopy, ctx)) {
                            filtered.add(seed);
                        }
                    }
                    if (gen != STATE_GENERATION.get()) return;
                    synchronized (candidates) {
                        if (hasInitialCandidates) {
                            candidates.clear();
                            candidates.addAll(filtered);
                        }
                    }
                    evaluateCandidates();
                } finally {
                    crackingBusy = false;
                }
            }, COORDINATOR_POOL);
        }
    }

    private static List<Integer> scanWithLow16(EnchantmentSimulator.PreparedTable prepared,
                                               ItemStack stack,
                                               int bookshelves,
                                               int[] costs,
                                               int[] clues,
                                               int[] levels,
                                               short low16,
                                               long gen) {
        List<Integer> found = new ArrayList<>();
        EnchantmentSimulator.SearchContext ctx = prepared.createSearchContext();
        int lowBits = low16 & 0xFFFF;
        for (int high = 0; high < 65536; high++) {
            if ((high & 0x3FF) == 0 && gen != STATE_GENERATION.get()) {
                return found;
            }
            int seed = (high << 16) | lowBits;
            if (LcgMath.matchesCosts(seed, bookshelves, costs[0], costs[1], costs[2])) {
                if (EnchantmentSimulator.matchesCluesFast(prepared, stack, seed, bookshelves, costs, clues, levels, ctx)) {
                    found.add(seed);
                }
            }
        }
        return found;
    }

    private static List<Integer> scanFull32Bit(EnchantmentSimulator.PreparedTable prepared,
                                               ItemStack stack,
                                               int bookshelves,
                                               int[] costs,
                                               int[] clues,
                                               int[] levels,
                                               long gen) {
        int threads = Math.max(2, Runtime.getRuntime().availableProcessors() - 1);
        long total = 1L << 32;
        long chunk = total / threads;
        List<CompletableFuture<List<Integer>>> futures = new ArrayList<>(threads);

        for (int t = 0; t < threads; t++) {
            final long start = (long) Integer.MIN_VALUE + t * chunk;
            final long end = (t == threads - 1) ? ((long) Integer.MAX_VALUE + 1L) : (start + chunk);
            futures.add(CompletableFuture.supplyAsync(() -> {
                List<Integer> local = new ArrayList<>();
                EnchantmentSimulator.SearchContext ctx = prepared.createSearchContext();
                for (long v = start; v < end; v++) {
                    if ((v & 0xFFFFL) == 0L && gen != STATE_GENERATION.get()) {
                        return local;
                    }
                    int seed = (int) v;
                    if (LcgMath.matchesCosts(seed, bookshelves, costs[0], costs[1], costs[2])) {
                        if (EnchantmentSimulator.matchesCluesFast(prepared, stack, seed, bookshelves, costs, clues, levels, ctx)) {
                            local.add(seed);
                        }
                    }
                }
                return local;
            }, CRACK_POOL));
        }

        List<Integer> merged = new ArrayList<>();
        for (CompletableFuture<List<Integer>> f : futures) {
            merged.addAll(f.join());
        }
        return merged;
    }

    private static void evaluateCandidates() {
        int size;
        int soleSeed = 0;
        synchronized (candidates) {
            size = candidates.size();
            if (size == 1) {
                soleSeed = candidates.get(0);
            }
        }

        if (size == 0) {
            synchronized (candidates) {
                hasInitialCandidates = false;
            }
        } else if (size == 1) {
            knownEnchantmentSeed = soleSeed;
            synchronized (candidates) {
                candidates.clear();
                hasInitialCandidates = false;
            }
            sendChat("§a[RNG Enchant] Cracked enchantment seed: §e" + soleSeed);
            if (previousEnchantmentSeed != null && knownPlayerRngSeed == null) {
                tryCrackPlayerRngSeed(previousEnchantmentSeed, soleSeed);
            }
        }
    }

    private static void tryCrackPlayerRngSeed(int seed1, int seed2) {
        List<Long> matches = new ArrayList<>();
        long upper = ((long) seed1) << 16;
        for (int low = 0; low < 65536; low++) {
            long s1 = (upper | low) & LcgMath.MASK;
            long s2 = LcgMath.nextSeed(s1);
            if (LcgMath.nextSignedInt(s2) == seed2) {
                matches.add(s2);
            }
        }
        if (matches.size() == 1) {
            knownPlayerRngSeed = matches.get(0);
            sendChat("§a§l[RNG Enchant] 48-bit player RNG seed locked!");
        }
    }

    /**
     * Multi-threaded search across 0..maxThrows, returning the minimum-throw match.
     */
    public static SearchResult searchConditionsParallel(RegistryAccess registryAccess,
                                                        ItemStack stack,
                                                        List<TargetCondition> conditions,
                                                        boolean exactMatch,
                                                        int bookshelves,
                                                        int maxThrows) {
        if (knownPlayerRngSeed == null || conditions.isEmpty() || stack.isEmpty() || !stack.isEnchantable()) {
            return null;
        }
        final long baseState = knownPlayerRngSeed;
        final long gen = STATE_GENERATION.get();
        final int condCount = conditions.size();
        @SuppressWarnings("unchecked")
        final Holder<Enchantment>[] resolvedHolders = (Holder<Enchantment>[]) new Holder<?>[condCount];
        final Identifier[] condIds = new Identifier[condCount];
        final int[] condMinLevels = new int[condCount];
        Registry<Enchantment> reg = registryAccess.lookupOrThrow(Registries.ENCHANTMENT);
        for (int i = 0; i < condCount; i++) {
            TargetCondition c = conditions.get(i);
            condIds[i] = c.enchantmentId();
            condMinLevels[i] = c.minLevel();
            resolvedHolders[i] = reg.get(ResourceKey.create(Registries.ENCHANTMENT, c.enchantmentId())).orElse(null);
        }

        final EnchantmentSimulator.PreparedTable prepared = EnchantmentSimulator.prepareForItem(registryAccess, stack);
        if (prepared.isEmpty()) {
            return null;
        }
        final boolean isBook = stack.is(net.minecraft.world.item.Items.BOOK);
        final int threads = Math.max(2, Runtime.getRuntime().availableProcessors() - 1);
        final long[] strideStep = LcgMath.computeStep(4L * threads);
        final long strideMult = strideStep[0];
        final long strideAdd = strideStep[1];
        final AtomicInteger bestThrows = new AtomicInteger(Integer.MAX_VALUE);

        // Interleaved/strided parallel search: all threads cooperate on the lowest throw counts first
        // and stop immediately once the global minimum throw count is proven.
        List<CompletableFuture<SearchResult>> futures = new ArrayList<>(threads);
        for (int t = 0; t < threads; t++) {
            if (t > maxThrows) {
                break;
            }
            final int startOffset = t;
            final ItemStack stackCopy = stack.copy();
            futures.add(CompletableFuture.supplyAsync(() -> {
                long state = LcgMath.advance(baseState, (long) startOffset * 4L);
                EnchantmentSimulator.SearchContext ctx = prepared.createSearchContext();
                java.util.function.Predicate<List<EnchantmentInstance>> matcher =
                        list -> matchesAllConditionsFast(list, resolvedHolders, condIds, condMinLevels, exactMatch);
                for (int throwsCount = startOffset; throwsCount <= maxThrows; throwsCount += threads) {
                    if (throwsCount >= bestThrows.get() || gen != STATE_GENERATION.get()) {
                        return null;
                    }
                    long afterDummyEnchant = LcgMath.nextSeed(state);
                    int nextEnchantSeed = LcgMath.nextSignedInt(afterDummyEnchant);

                    EnchantmentSimulator.SlotPrediction pred = EnchantmentSimulator.findFirstMatchingSlot(
                            prepared, stackCopy, isBook, nextEnchantSeed, bookshelves, ctx, matcher
                    );
                    if (pred != null) {
                        bestThrows.accumulateAndGet(throwsCount, Math::min);
                        return new SearchResult(throwsCount, pred.slotIndex(), pred.cost(), bookshelves, pred.enchantments());
                    }
                    state = (state * strideMult + strideAdd) & LcgMath.MASK;
                }
                return null;
            }, CRACK_POOL));
        }

        SearchResult best = null;
        for (CompletableFuture<SearchResult> f : futures) {
            SearchResult r = f.join();
            if (r != null && (best == null || r.throwsNeeded() < best.throwsNeeded())) {
                best = r;
            }
        }
        return best;
    }

    private static boolean matchesAllConditionsFast(List<EnchantmentInstance> actual,
                                                    Holder<Enchantment>[] resolvedHolders,
                                                    Identifier[] condIds,
                                                    int[] condMinLevels,
                                                    boolean exactMatch) {
        int reqCount = condIds.length;
        int actCount = actual.size();
        if (exactMatch ? (actCount != reqCount) : (actCount < reqCount)) {
            return false;
        }
        for (int i = 0; i < reqCount; i++) {
            Holder<Enchantment> targetHolder = resolvedHolders[i];
            int minLvl = condMinLevels[i];
            boolean ok = false;
            for (int j = 0; j < actCount; j++) {
                EnchantmentInstance inst = actual.get(j);
                if (inst.level() < minLvl) continue;
                if (targetHolder != null) {
                    if (inst.enchantment().equals(targetHolder)) {
                        ok = true;
                        break;
                    }
                } else {
                    Identifier id = inst.enchantment().unwrapKey().map(ResourceKey::identifier).orElse(null);
                    if (condIds[i].equals(id)) {
                        ok = true;
                        break;
                    }
                }
            }
            if (!ok) return false;
        }
        return true;
    }

    public static void executeSearchAndRun(PendingAutoEnchant req) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (searchingBusy) {
            sendChat("§e[RNG Enchant] Background search already running, please wait...");
            return;
        }
        searchingBusy = true;
        final long gen = STATE_GENERATION.get();
        RegistryAccess registryAccess = mc.level.registryAccess();
        sendChat("§b[RNG Enchant] Searching for optimal drop plan (up to " + req.maxThrows() + " drops)...");

        CompletableFuture.runAsync(() -> {
            try {
                SearchResult result = searchConditionsParallel(
                        registryAccess,
                        req.targetItem(),
                        req.conditions(),
                        req.exactMatch(),
                        req.bookshelves(),
                        req.maxThrows()
                );
                if (gen != STATE_GENERATION.get()) return;
                mc.execute(() -> {
                    if (mc.player == null || gen != STATE_GENERATION.get()) {
                        return;
                    }
                    if (result == null) {
                        sendChat("§c[RNG Enchant] No valid combination found within 0-" + req.maxThrows() + " drops. Check vanilla table limits or relax conditions.");
                        return;
                    }
                    startExecutionPlan(result);
                    if (showHints) {
                        if (result.throwsNeeded() == 0) {
                            mc.player.sendSystemMessage(Component.literal(
                                    "§a§l[RNG Enchant] Zero drops needed!\n"
                                            + "§7Perform §e1 dummy enchant§7, then insert target item and pick §eSlot " + (result.slotIndex() + 1) + " (Lv." + result.cost() + ")§7 for:\n"
                                            + "§f   "
                            ).append(formatEnchantmentList(result.enchantments())));
                        } else {
                            mc.player.sendSystemMessage(Component.literal(
                                    "§a§l[RNG Enchant] Plan found! Auto-dropping §e" + result.throwsNeeded() + " §a§litems...\n"
                                            + "§7Expected result (1 dummy enchant then §eSlot " + (result.slotIndex() + 1) + " Lv." + result.cost() + "§7):\n"
                                            + "§f   "
                            ).append(formatEnchantmentList(result.enchantments())));
                        }
                    }
                });
            } finally {
                searchingBusy = false;
            }
        }, COORDINATOR_POOL);
    }

    public static volatile boolean showHints = true;

    public static void sendChat(String msg) {
        if (!showHints) return;
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendSystemMessage(Component.literal(msg));
            }
        });
    }

    public static void sendActionBar(String msg) {
        if (!showHints) return;
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendOverlayMessage(Component.literal(msg));
            }
        });
    }

    public static Component formatEnchantmentList(List<EnchantmentInstance> list) {
        if (list.isEmpty()) {
            return Component.literal("None").withStyle(ChatFormatting.GRAY);
        }
        var root = Component.empty();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                root.append(Component.literal(", ").withStyle(ChatFormatting.GRAY));
            }
            EnchantmentInstance inst = list.get(i);
            root.append(Enchantment.getFullname(inst.enchantment(), inst.level()));
        }
        return root;
    }
}
