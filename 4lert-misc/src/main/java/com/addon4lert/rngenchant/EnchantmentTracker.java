package com.addon4lert.rngenchant;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.EnchantmentScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.EnchantmentMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EnchantingTableBlock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class EnchantmentTracker {
    private static final int CRACK_DROP_COUNT = 10;
    private static final net.minecraft.world.entity.EquipmentSlot[] ARMOR_SLOTS = {
            net.minecraft.world.entity.EquipmentSlot.FEET,
            net.minecraft.world.entity.EquipmentSlot.LEGS,
            net.minecraft.world.entity.EquipmentSlot.CHEST,
            net.minecraft.world.entity.EquipmentSlot.HEAD
    };

    private static BlockPos lastTablePos = null;
    private static int lastBookshelves = 15;
    private static int bookshelfScanTick = 0;
    private static int[] lastCosts = new int[]{0, 0, 0};
    private static int[] lastClues = new int[]{-1, -1, -1};
    private static int[] lastLevels = new int[]{-1, -1, -1};
    private static boolean wasUnenchantedInSlot = false;
    private static Short lastServerSeedShort = null;

    private static boolean dropCrackActive = false;
    private static int dropCrackWarmupTicks = 0;
    private static int dropCrackThrownCount = 0;
    private static int dropCrackTimeoutTicks = 0;
    private static int dropCrackRawItemPackets = 0;
    private static int dropCrackRejectedPackets = 0;
    private static double dropCrackLastDistSq = -1.0;
    private static double dropCrackLastVy = 0.0;
    private static float crackYaw = 0.0F;
    private static float lastTrackedHealth = -1.0F;
    private static int lastTrackedExp = -1;
    private static int lastTrackedArmorHash = 0;
    private static int lastTrackedAllowedCount = -1;
    private static final List<ItemDropRngCracker.DropSample> capturedSamples = new ArrayList<>();

    private EnchantmentTracker() {
    }

    public static int getLastBookshelves() {
        return lastBookshelves;
    }

    public static boolean isDropCrackActive() {
        return dropCrackActive;
    }

    public static void startAutoDropCrack() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (mc.gui.screen() != null) {
            mc.player.closeContainer();
        }
        if (!hasAnyAllowedItemInInventory(mc.player.getInventory())) {
            EnchantmentState.sendChat("§c[RNG Tool] No whitelisted disposable items found in inventory (check rng-enchant settings).");
            return;
        }
        dropCrackActive = true;
        dropCrackWarmupTicks = 3;
        dropCrackThrownCount = 0;
        dropCrackTimeoutTicks = 120;
        dropCrackRawItemPackets = 0;
        dropCrackRejectedPackets = 0;
        dropCrackLastDistSq = -1.0;
        dropCrackLastVy = 0.0;
        capturedSamples.clear();
        mc.player.setXRot(90.0F);
        crackYaw = mc.player.getYRot();
        if (mc.getConnection() != null) {
            mc.getConnection().send(new ServerboundMovePlayerPacket.Rot(crackYaw, 90.0F, mc.player.onGround(), mc.player.horizontalCollision));
        }
        EnchantmentState.clearDesyncCauses();
        resetPlayerStateBaseline(mc);
        monitorDesyncTriggers(mc, true);
        EnchantmentState.sendChat("§b[RNG Tool] Dropping " + CRACK_DROP_COUNT + " whitelisted items to crack 48-bit player RNG (stand still)...");
    }

    public static void cancelDropCrack() {
        dropCrackActive = false;
        dropCrackThrownCount = 0;
        capturedSamples.clear();
    }

    public static void onRightClickBlock(Level level, BlockPos pos) {
        if (level == null || !level.isClientSide() || pos == null) {
            return;
        }
        if (level.getBlockState(pos).is(Blocks.ENCHANTING_TABLE)) {
            lastTablePos = pos.immutable();
            lastBookshelves = countBookshelves(level, lastTablePos);
        }
    }

    public static int countBookshelves(Level level, BlockPos tablePos) {
        if (level == null || tablePos == null) {
            return 15;
        }
        int count = 0;
        for (BlockPos offset : EnchantingTableBlock.BOOKSHELF_OFFSETS) {
            if (EnchantingTableBlock.isValidBookShelf(level, tablePos, offset)) {
                count++;
            }
        }
        return Math.min(count, 15);
    }

    private static int countAllowedItemsInInventory(Inventory inv) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (DropWhitelistConfig.isAllowedToDrop(stack)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    private static boolean hasAnyAllowedItemInInventory(Inventory inv) {
        return countAllowedItemsInInventory(inv) > 0;
    }

    /**
     * Drops 1 whitelisted item using ContainerInput.THROW directly on containerMenu.slots when possible.
     * Avoids hotbar swapping and inv.selected client/server desync (ghost blocks) across all containers.
     */
    private static boolean dropOneWhitelistedItem(Minecraft mc) {
        if (mc.player == null) {
            return false;
        }
        Inventory inv = mc.player.getInventory();
        if (mc.gameMode != null && mc.player.containerMenu != null && mc.player.containerMenu.getCarried().isEmpty()) {
            Slot chosen = null;
            for (Slot s : mc.player.containerMenu.slots) {
                if (s.container == inv && s.getContainerSlot() >= 0 && s.getContainerSlot() < 9
                        && DropWhitelistConfig.isAllowedToDrop(s.getItem())) {
                    chosen = s;
                    break;
                }
            }
            if (chosen == null) {
                for (Slot s : mc.player.containerMenu.slots) {
                    if (s.container == inv && s.getContainerSlot() >= 9 && s.getContainerSlot() < 36
                            && DropWhitelistConfig.isAllowedToDrop(s.getItem())) {
                        chosen = s;
                        break;
                    }
                }
            }
            if (chosen != null) {
                mc.gameMode.handleContainerInput(
                        mc.player.containerMenu.containerId,
                        chosen.index,
                        0,
                        ContainerInput.THROW,
                        mc.player
                );
                return true;
            }
        }
        if (ensureSafeThrowItemSelected(mc, inv) && mc.gameMode != null) {
            mc.gameMode.dropItem(mc.player, false);
            return true;
        }
        return false;
    }

    private static boolean ensureSafeThrowItemSelected(Minecraft mc, Inventory inv) {
        ItemStack current = inv.getSelectedItem();
        if (DropWhitelistConfig.isAllowedToDrop(current)) {
            return true;
        }
        for (int slot = 0; slot < 9; slot++) {
            if (DropWhitelistConfig.isAllowedToDrop(inv.getItem(slot))) {
                inv.setSelectedSlot(slot);
                if (mc.getConnection() != null) {
                    mc.getConnection().send(new ServerboundSetCarriedItemPacket(slot));
                }
                return true;
            }
        }
        // Works in ANY open container (InventoryScreen, Chest, Enchanting Table, etc.) by locating the player's backpack slot in containerMenu.slots!
        if (mc.player != null && mc.gameMode != null && mc.player.containerMenu != null) {
            for (Slot s : mc.player.containerMenu.slots) {
                if (s.container == inv && s.getContainerSlot() >= 9 && s.getContainerSlot() < 36
                        && DropWhitelistConfig.isAllowedToDrop(s.getItem())) {
                    int targetHotbar = findPreferredHotbarSwapSlot(inv);
                    mc.gameMode.handleContainerInput(
                            mc.player.containerMenu.containerId,
                            s.index,
                            targetHotbar,
                            ContainerInput.SWAP,
                            mc.player
                    );
                    inv.setSelectedSlot(targetHotbar);
                    if (mc.getConnection() != null) {
                        mc.getConnection().send(new ServerboundSetCarriedItemPacket(targetHotbar));
                    }
                    return DropWhitelistConfig.isAllowedToDrop(inv.getSelectedItem());
                }
            }
        }
        return false;
    }

    private static int findPreferredHotbarSwapSlot(Inventory inv) {
        for (int s = 0; s < 9; s++) {
            if (inv.getItem(s).isEmpty()) {
                return s;
            }
        }
        return inv.getSelectedSlot();
    }

    private static boolean isEnchantedResult(ItemStack stack) {
        return !stack.isEmpty() && (stack.isEnchanted() || stack.is(Items.ENCHANTED_BOOK));
    }

    public static void onServerEnchantmentSeedShort(short seedShort) {
        boolean isChange = lastServerSeedShort != null && lastServerSeedShort.shortValue() != seedShort;
        lastServerSeedShort = seedShort;
        EnchantmentState.onServerEnchantmentSeedShort(seedShort, isChange);
    }

    public static void onItemEntityPacket(double x, double y, double z, double vx, double vy, double vz) {
        if (!dropCrackActive) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return;
        }

        double dx = x - mc.player.getX();
        double dy = y - (mc.player.getEyeY() - 0.3);
        double dz = z - mc.player.getZ();
        double distSq = dx * dx + dy * dy + dz * dz;

        dropCrackRawItemPackets++;
        if (distSq <= 2.5 && Math.abs(vy - (-0.2)) < 0.18 && capturedSamples.size() < CRACK_DROP_COUNT) {
            capturedSamples.add(new ItemDropRngCracker.DropSample(vx, vy, vz, 90.0F, crackYaw));
            EnchantmentState.sendActionBar("§b[RNG Tool] Cracking samples: §e" + capturedSamples.size() + " / " + CRACK_DROP_COUNT);

            if (capturedSamples.size() == CRACK_DROP_COUNT) {
                finishDropCrack();
            }
        } else {
            dropCrackRejectedPackets++;
            dropCrackLastDistSq = distSq;
            dropCrackLastVy = vy;
        }
    }

    private static void finishDropCrack() {
        dropCrackActive = false;
        dropCrackThrownCount = 0;
        ItemDropRngCracker.DropSample[] samples = capturedSamples.toArray(new ItemDropRngCracker.DropSample[0]);
        capturedSamples.clear();

        long t0 = System.nanoTime();
        Long seedAfter = ItemDropRngCracker.crackSeedAfterDrops(samples);
        long ms = (System.nanoTime() - t0) / 1_000_000;

        if (seedAfter != null) {
            EnchantmentState.setKnownPlayerRngSeed(seedAfter);
            resetPlayerStateBaseline(Minecraft.getInstance());
            EnchantmentState.sendChat("§a§l[RNG Tool] Cracked in " + ms + "ms! 48-bit player RNG locked!");


            EnchantmentState.PendingAutoEnchant queued = EnchantmentState.consumePendingAutoEnchant();
            if (queued != null) {
                EnchantmentState.executeSearchAndRun(queued);
            } else {
                EnchantmentState.sendChat("§7You can now open an enchanting table to run RNG Enchant.");
            }
        } else {
            EnchantmentState.consumePendingAutoEnchant();
            String causes = EnchantmentState.formatDesyncCauses();
            if (!causes.isEmpty()) {
                EnchantmentState.sendChat("§c[RNG Tool] Auto-crack failed! Detected interference: §e" + causes + "§c. Resolve and retry.");
            } else {
                EnchantmentState.sendChat("§c[RNG Tool] Auto-crack did not converge (camera moved or item velocity modified). Stand still and retry.");
            }
        }
    }

    private static int computeArmorHash(Inventory inv) {
        int h = 1;
        for (int i = 0; i < 4; i++) {
            ItemStack st = inv.player.getItemBySlot(ARMOR_SLOTS[i]);
            h = 31 * h + (st.isEmpty() ? 0 : st.getItem().hashCode() * 17 + st.getDamageValue());
        }
        return h;
    }

    private static void resetPlayerStateBaseline(Minecraft mc) {
        if (mc == null || mc.player == null) {
            return;
        }
        lastTrackedHealth = mc.player.getHealth();
        lastTrackedExp = mc.player.totalExperience;
        lastTrackedArmorHash = computeArmorHash(mc.player.getInventory());
        lastTrackedAllowedCount = countAllowedItemsInInventory(mc.player.getInventory());
    }

    private static void reportTrigger(String cause, boolean warnNow) {
        if (EnchantmentState.recordDesyncCause(cause) && warnNow) {
            EnchantmentState.sendChat("§e[RNG Warning] Detected '" + cause + "' which may consume player RNG and cause desync!");
        }
    }

    private static void monitorDesyncTriggers(Minecraft mc, boolean warnNow) {
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }
        if (mc.level.isRainingAt(mc.player.blockPosition())) {
            reportTrigger("rain exposure", warnNow);
        }
        if (mc.player.isSprinting()) {
            reportTrigger("sprinting", warnNow);
        }
        if (mc.player.isInWater()) {
            reportTrigger("in water", warnNow);
        }
        if (mc.player.isInLava()) {
            reportTrigger("in lava", warnNow);
        }
        if (mc.player.isOnFire()) {
            reportTrigger("on fire", warnNow);
        }
        if (!mc.player.getActiveEffects().isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (MobEffectInstance eff : mc.player.getActiveEffects()) {
                if (sb.length() > 0) sb.append("/");
                sb.append(eff.getEffect().value().getDisplayName().getString());
            }
            reportTrigger("potion/beacon(" + sb + ")", warnNow);
        }
        if (mc.player.isUsingItem()) {
            reportTrigger("eating/using item", warnNow);
        }
        float hp = mc.player.getHealth();
        if (lastTrackedHealth >= 0.0F && Math.abs(hp - lastTrackedHealth) > 0.01F) {
            reportTrigger(hp < lastTrackedHealth ? "damage taken" : "natural regen", warnNow);
        }
        lastTrackedHealth = hp;

        int xp = mc.player.totalExperience;
        if (lastTrackedExp >= 0 && xp != lastTrackedExp) {
            reportTrigger("XP change", warnNow);
        }
        lastTrackedExp = xp;

        int armorHash = computeArmorHash(mc.player.getInventory());
        if (lastTrackedArmorHash != 0 && armorHash != lastTrackedArmorHash) {
            reportTrigger("armor/durability change", warnNow);
        }
        lastTrackedArmorHash = armorHash;

        int allowedNow = countAllowedItemsInInventory(mc.player.getInventory());
        if (EnchantmentState.hasPendingThrows() && lastTrackedAllowedCount >= 0 && allowedNow > lastTrackedAllowedCount) {
            reportTrigger("item pickup", false);
        }
        lastTrackedAllowedCount = allowedNow;
    }

    public static void onClientTick() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }

        // Track exact RNG-disturbing triggers while cracking, throwing, or holding a locked seed
        if (dropCrackActive || EnchantmentState.hasPendingThrows() || EnchantmentState.getKnownPlayerRngSeed() != null) {
            boolean warnNow = dropCrackActive || EnchantmentState.hasPendingThrows();
            monitorDesyncTriggers(mc, warnNow);
        }

        // Phase 1: Auto drop-crack state machine
        if (dropCrackActive) {
            mc.player.setXRot(90.0F);
            crackYaw = mc.player.getYRot();

            if (dropCrackTimeoutTicks-- <= 0) {
                int got = capturedSamples.size();
                int thrown = dropCrackThrownCount;
                int raw = dropCrackRawItemPackets;
                int rej = dropCrackRejectedPackets;
                String extra = rej > 0
                        ? String.format(", filtered %d(d2=%.2f,vy=%.3f)", rej, dropCrackLastDistSq, dropCrackLastVy)
                        : "";
                cancelDropCrack();
                EnchantmentState.consumePendingAutoEnchant();
                    EnchantmentState.sendChat("§c[RNG Tool] Auto-crack timed out (dropped " + thrown + ", packets " + raw + ", captured " + got + "/" + CRACK_DROP_COUNT + extra + "). Stand still and retry.");
                return;
            }

            if (dropCrackWarmupTicks > 0) {
                dropCrackWarmupTicks--;
                return;
            }

            // Burst-drop all 10 items via ContainerInput.THROW in a single tick so LivingEntity.tickEffects()
            // (potion/beacon particles) or any per-tick mod logic cannot consume player.random between drops!
            if (dropCrackThrownCount < CRACK_DROP_COUNT) {
                while (dropCrackThrownCount < CRACK_DROP_COUNT) {
                    if (!dropOneWhitelistedItem(mc)) {
                        cancelDropCrack();
                        EnchantmentState.consumePendingAutoEnchant();
                                    EnchantmentState.sendChat("§c[RNG Tool] Fewer than 10 whitelisted items available; stopped auto-crack.");
                        return;
                    }
                    dropCrackThrownCount++;
                }
            }
            return;
        }

        // Phase 2: Adaptive-speed batch auto-throws with inventory reserve protection
        if (EnchantmentState.hasPendingThrows()) {
            Inventory inv = mc.player.getInventory();
            int totalAllowed = countAllowedItemsInInventory(inv);
            int reserve = DropWhitelistConfig.getMinReserveCount();
            int droppable = Math.max(0, totalAllowed - reserve);

            if (droppable <= 0) {
                int remaining = EnchantmentState.getPendingThrows();
                int total = EnchantmentState.getTotalScheduledThrows();
                if (totalAllowed > 0) {
                    EnchantmentState.sendActionBar("§e[RNG Tool] Progress " + (total - remaining) + "/" + total
                            + " | Hit reserve floor (" + reserve + " kept), refill items to continue...");
                } else {
                    EnchantmentState.sendActionBar("§e[RNG Tool] Progress " + (total - remaining) + "/" + total
                            + " | No whitelisted items left; refill to continue (or run .rngenchant cancel)");
                }
                return;
            }

            int rate = DropWhitelistConfig.computeAdaptiveRate(droppable);
            int batch = Math.min(Math.min(rate, droppable), EnchantmentState.getPendingThrows());
            for (int i = 0; i < batch; i++) {
                if (!dropOneWhitelistedItem(mc)) {
                    if (countAllowedItemsInInventory(inv) > reserve) {
                        EnchantmentState.sendActionBar("§e[RNG Tool] Cannot pull inventory items in current screen; close screen to continue...");
                        return;
                    }
                    return;
                }
                EnchantmentState.onPlayerDropItem();
                int remaining = EnchantmentState.pollPendingThrow();
                if (remaining == 0) {
                    EnchantmentState.sendActionBar("§a[RNG Tool] Auto-drop complete!");
                    EnchantmentState.SearchResult plan = EnchantmentState.getActivePlan();
                    if (plan != null) {
                        EnchantmentState.sendChat("§a§l[RNG Enchant] Drops complete! Open the enchanting table:\n"
                                + "§71) Perform §e1 dummy enchant§7 (Lv.1 on any throwaway item)\n"
                                + "§72) Insert target item (bookshelves=" + plan.bookshelves() + ") and click §eSlot " + (plan.slotIndex() + 1) + " (Lv." + plan.cost() + ")§7!");
                    } else {
                        EnchantmentState.sendChat("§a[RNG Tool] Auto-drop complete!");
                    }
                    return;
                }
            }
            int remaining = EnchantmentState.getPendingThrows();
            int total = EnchantmentState.getTotalScheduledThrows();
            int leftDroppable = Math.max(0, countAllowedItemsInInventory(inv) - reserve);
            EnchantmentState.sendActionBar("§b[RNG Tool] Progress: §e" + (total - remaining) + "/" + total
                    + " §7| Rate: §a" + rate + "/tick §7| Left: " + leftDroppable + " (keep " + reserve + ")");
        }

        // Phase 3: Enchanting table observation & completion tracking
        if (mc.gui.screen() instanceof EnchantmentScreen screen) {
            EnchantmentMenu menu = screen.getMenu();
            if (lastTablePos != null && (++bookshelfScanTick >= 10)) {
                bookshelfScanTick = 0;
                lastBookshelves = countBookshelves(mc.level, lastTablePos);
            }
            ItemStack slotItem = menu.getSlot(0).getItem();

            boolean currentlyEnchanted = isEnchantedResult(slotItem);
            wasUnenchantedInSlot = !slotItem.isEmpty() && slotItem.isEnchantable() && !currentlyEnchanted;

            if (wasUnenchantedInSlot
                    && (menu.costs[0] > 0 || menu.costs[1] > 0 || menu.costs[2] > 0)) {
                boolean changed = !Arrays.equals(menu.costs, lastCosts)
                        || !Arrays.equals(menu.enchantClue, lastClues)
                        || !Arrays.equals(menu.levelClue, lastLevels);
                if (changed) {
                    lastCosts = menu.costs.clone();
                    lastClues = menu.enchantClue.clone();
                    lastLevels = menu.levelClue.clone();

                    if (EnchantmentState.isCrackingEnabled() && EnchantmentState.getKnownEnchantmentSeed() == null) {
                        Short seedLow16 = lastServerSeedShort;
                        EnchantmentState.submitObservation(
                                mc.level.registryAccess(),
                                slotItem.copy(),
                                lastBookshelves,
                                lastCosts,
                                lastClues,
                                lastLevels,
                                seedLow16
                        );
                    }
                }
            }
        } else {
            wasUnenchantedInSlot = false;
            Arrays.fill(lastCosts, 0);
            Arrays.fill(lastClues, -1);
            Arrays.fill(lastLevels, -1);
        }
    }
}
