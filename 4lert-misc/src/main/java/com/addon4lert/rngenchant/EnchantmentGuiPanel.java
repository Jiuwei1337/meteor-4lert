package com.addon4lert.rngenchant;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.EnchantmentScreen;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentInstance;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class EnchantmentGuiPanel {
    private static final int RIGHT_PANEL_WIDTH = 166;
    private static final int LIST_ROW_HEIGHT = 10;
    private static final long CONFIRM_WINDOW_MS = 3000L;
    private static final int MAX_CONDITIONS = 6;
    private static final int DEFAULT_MAX_THROWS = 100000;

    private static final int TEXT_WHITE = 0xFFFFFFFF;
    private static final int BORDER_SUBTLE = 0x88FFFFFF;
    private static final int LIST_SELECTED_BG = 0x553B82F6;

    private static int selectedEnchantIndex = 0;
    private static int selectedMinLevel = 1;
    private static int targetBookshelves = 15;
    private static boolean exactMatch = DropWhitelistConfig.isExactMatch();
    private static final List<EnchantmentState.TargetCondition> targetConditions = new ArrayList<>();
    private static int selectedConditionIndex = -1;
    private static List<EnchantmentSimulator.ObtainableEnchantment> availableEnchantments = List.of();
    private static ItemStack lastPickerItem = ItemStack.EMPTY;
    private static int lastPickerBookshelves = -1;
    private static ItemStack lastPredItem = ItemStack.EMPTY;
    private static Integer lastPredSeed = null;
    private static int lastPredBookshelves = -1;
    private static List<EnchantmentSimulator.SlotPrediction> cachedPreds = List.of();
    private static List<String> cachedLeftLines = List.of();
    private static int cachedLeftPanelWidth = 0;
    private static Integer cachedLeftSeed = null;
    private static boolean cachedLeftPlayerLocked = false;
    private static int cachedLeftBookshelves = -1;
    private static boolean cachedLeftEnchantable = false;
    private static boolean cachedLeftDesynced = false;
    private static List<EnchantmentSimulator.SlotPrediction> cachedLeftPredRef = null;

    private static long confirmClearUntil = 0L;
    private static long confirmResetUntil = 0L;

    private static int activePresetSlot = 0;
    private static boolean liveEditSelectedLevel = false;
    private static final List<Button> panelButtons = new ArrayList<>();
    private static final Button[] slotButtons = new Button[DropWhitelistConfig.ENCHANT_SLOT_COUNT];
    private static Button exactButton;
    private static Button clearButton;
    private static Button resetButton;

    private EnchantmentGuiPanel() {
    }

    public static void syncExactMatchFromConfig() {
        exactMatch = DropWhitelistConfig.isExactMatch();
        if (exactButton != null) {
            exactButton.setMessage(getExactLabel());
        }
    }

    public static void onScreenInitPost(Screen rawScreen) {
        if (!(rawScreen instanceof EnchantmentScreen screen)) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }

        panelButtons.clear();
        confirmClearUntil = 0L;
        confirmResetUntil = 0L;
        exactMatch = DropWhitelistConfig.isExactMatch();
        targetBookshelves = EnchantmentTracker.getLastBookshelves();
        lastPredSeed = null;
        cachedLeftLines = List.of();
        cachedLeftPredRef = null;
        refreshAvailableEnchantments(mc, screen.getMenu().getSlot(0).getItem());

        int panelX = getRightPanelX(screen);
        int panelY = getRightPanelY(screen);

        // Row 0: 5 Custom Save Slots (1 2 3 4 5) + Save button
        int slotW = 22;
        int gap = 2;
        int px = panelX + 6;
        for (int i = 0; i < DropWhitelistConfig.ENCHANT_SLOT_COUNT; i++) {
            final int slotIdx = i;
            Button sb = Button.builder(getSlotButtonLabel(slotIdx), btn -> {
                if (mc.hasShiftDown()) {
                    activePresetSlot = slotIdx;
                    saveToSlot(slotIdx);
                } else {
                    activePresetSlot = slotIdx;
                    loadFromSlot(mc, screen, slotIdx);
                }
                refreshSlotButtonLabels();
            }).bounds(px + i * (slotW + gap), panelY + 18, slotW, 16).build();
            slotButtons[i] = sb;
            panelButtons.add(sb);
        }
        panelButtons.add(Button.builder(Component.literal("Save"), btn -> {
            saveToSlot(activePresetSlot);
            refreshSlotButtonLabels();
        }).bounds(px + 120, panelY + 18, 34, 16).build());

        // Row 1: Prev / Next Enchantment
        panelButtons.add(Button.builder(Component.literal("◀"), btn -> {
            if (!availableEnchantments.isEmpty()) {
                liveEditSelectedLevel = false;
                selectedEnchantIndex = (selectedEnchantIndex - 1 + availableEnchantments.size()) % availableEnchantments.size();
                clampSelectedLevel();
            }
        }).bounds(panelX + 6, panelY + 38, 20, 18).build());

        panelButtons.add(Button.builder(Component.literal("▶"), btn -> {
            if (!availableEnchantments.isEmpty()) {
                liveEditSelectedLevel = false;
                selectedEnchantIndex = (selectedEnchantIndex + 1) % availableEnchantments.size();
                clampSelectedLevel();
            }
        }).bounds(panelX + RIGHT_PANEL_WIDTH - 26, panelY + 38, 20, 18).build());

        // Row 2: Level - / + buttons (directly modifies selected condition's target level when selected) + Add
        panelButtons.add(Button.builder(Component.literal("-"), btn -> {
            if (selectedMinLevel > 1) {
                int candidate = selectedMinLevel - 1;
                if (liveEditSelectedLevel && selectedConditionIndex >= 0 && selectedConditionIndex < targetConditions.size()) {
                    if (applyLevelToSelectedCondition(mc, screen, candidate)) {
                        selectedMinLevel = candidate;
                    }
                } else {
                    selectedMinLevel = candidate;
                }
            }
        }).bounds(panelX + 6, panelY + 59, 18, 18).build());

        panelButtons.add(Button.builder(Component.literal("+"), btn -> {
            int max = getActiveMaxLevel(mc);
            if (selectedMinLevel < max) {
                int candidate = selectedMinLevel + 1;
                if (liveEditSelectedLevel && selectedConditionIndex >= 0 && selectedConditionIndex < targetConditions.size()) {
                    if (applyLevelToSelectedCondition(mc, screen, candidate)) {
                        selectedMinLevel = candidate;
                    }
                } else {
                    selectedMinLevel = candidate;
                }
            }
        }).bounds(panelX + 68, panelY + 59, 18, 18).build());

        panelButtons.add(Button.builder(Component.literal("+ Add"), btn -> {
            addCurrentSelection(mc, screen);
            liveEditSelectedLevel = selectedConditionIndex >= 0;
        }).bounds(panelX + 90, panelY + 59, 70, 18).build());

        // Row 3: Exact match toggle (bookshelves auto-detected from table, default 15)
        exactButton = Button.builder(getExactLabel(), btn -> {
            exactMatch = !exactMatch;
            DropWhitelistConfig.setExactMatch(exactMatch);
            btn.setMessage(getExactLabel());
        }).bounds(panelX + 6, panelY + 80, RIGHT_PANEL_WIDTH - 12, 18).build();
        panelButtons.add(exactButton);

        // Row 4: Delete Selected | Clear (2-step) | Reset (2-step)
        panelButtons.add(Button.builder(Component.literal("Remove"), btn -> deleteSelectedCondition())
                .bounds(panelX + 6, panelY + 166, 50, 18).build());

        clearButton = Button.builder(Component.literal("Clear"), btn -> {
            long now = System.currentTimeMillis();
            if (now <= confirmClearUntil) {
                targetConditions.clear();
                selectedConditionIndex = -1;
                liveEditSelectedLevel = false;
                confirmClearUntil = 0L;
                btn.setMessage(Component.literal("Clear"));
            } else {
                confirmClearUntil = now + CONFIRM_WINDOW_MS;
                btn.setMessage(Component.literal("§cConfirm?"));
            }
        }).bounds(panelX + 59, panelY + 166, 49, 18).build();
        panelButtons.add(clearButton);

        resetButton = Button.builder(Component.literal("Reset"), btn -> {
            long now = System.currentTimeMillis();
            if (now <= confirmResetUntil) {
                EnchantmentState.reset();
                confirmResetUntil = 0L;
                btn.setMessage(Component.literal("Reset"));
                EnchantmentState.sendChat("§e[RNG Enchant] Reset enchantment seed and player RNG state.");
            } else {
                confirmResetUntil = now + CONFIRM_WINDOW_MS;
                btn.setMessage(Component.literal("§cConfirm?"));
            }
        }).bounds(panelX + 111, panelY + 166, 49, 18).build();
        panelButtons.add(resetButton);

        // Row 5: Start button
        panelButtons.add(Button.builder(Component.literal("▶ Start RNG"), btn -> handleStartClick(mc, screen))
                .bounds(panelX + 6, panelY + 188, RIGHT_PANEL_WIDTH - 12, 20).build());
    }

    private static Component getSlotButtonLabel(int index) {
        String num = String.valueOf(index + 1);
        if (index == activePresetSlot) {
            return Component.literal("§e§l" + num);
        }
        return Component.literal(DropWhitelistConfig.hasEnchantSlotData(index) ? ("§a" + num) : ("§7" + num));
    }

    private static void refreshSlotButtonLabels() {
        for (int i = 0; i < slotButtons.length; i++) {
            if (slotButtons[i] != null) {
                slotButtons[i].setMessage(getSlotButtonLabel(i));
            }
        }
    }

    private static void saveToSlot(int index) {
        List<DropWhitelistConfig.EnchantEntryData> entries = new ArrayList<>();
        for (EnchantmentState.TargetCondition cond : targetConditions) {
            entries.add(new DropWhitelistConfig.EnchantEntryData(cond.enchantmentId().toString(), cond.minLevel()));
        }
        DropWhitelistConfig.saveEnchantSlot(index, entries, exactMatch, targetBookshelves);
        if (entries.isEmpty()) {
            EnchantmentState.sendChat("§e[RNG Enchant] Cleared preset slot §f" + (index + 1) + "§e.");
        } else {
            EnchantmentState.sendChat("§a[RNG Enchant] Saved §e" + entries.size() + " §aconditions to preset slot §e" + (index + 1) + "§a!");
        }
    }

    private static void loadFromSlot(Minecraft mc, EnchantmentScreen screen, int index) {
        DropWhitelistConfig.EnchantPresetSlot slot = DropWhitelistConfig.getEnchantSlot(index);
        if (slot.conditions == null || slot.conditions.isEmpty()) {
            EnchantmentState.sendChat("§7[RNG Enchant] Slot §e" + (index + 1) + " §7is empty; configure conditions then click Save (or Shift+Click slot).");
            return;
        }
        targetConditions.clear();
        exactMatch = slot.exactMatch;
        targetBookshelves = Math.max(0, Math.min(15, slot.bookshelves));
        if (exactButton != null) {
            exactButton.setMessage(getExactLabel());
        }
        if (mc.level != null) {
            Registry<Enchantment> reg = mc.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
            for (DropWhitelistConfig.EnchantEntryData entry : slot.conditions) {
                if (entry == null || entry.id == null) {
                    continue;
                }
                Identifier id = Identifier.tryParse(entry.id);
                if (id == null) {
                    continue;
                }
                int lvl = Math.max(1, entry.level);
                Optional<Holder.Reference<Enchantment>> opt = reg.get(ResourceKey.create(Registries.ENCHANTMENT, id));
                Component display = opt.map(h -> Enchantment.getFullname(h, lvl))
                        .orElseGet(() -> Component.literal(id.getPath() + " " + lvl));
                targetConditions.add(new EnchantmentState.TargetCondition(id, lvl, display));
            }
        }
        selectedConditionIndex = targetConditions.isEmpty() ? -1 : 0;
        refreshAvailableEnchantments(mc, screen.getMenu().getSlot(0).getItem());
        if (selectedConditionIndex >= 0) {
            liveEditSelectedLevel = true;
            syncPickerToCondition(targetConditions.get(selectedConditionIndex));
        } else {
            liveEditSelectedLevel = false;
        }
        EnchantmentState.sendChat("§a[RNG Enchant] Loaded preset slot §e" + (index + 1) + "§a (" + targetConditions.size() + " conditions, bookshelves=" + targetBookshelves + ").");
    }

    private static void syncPickerToCondition(EnchantmentState.TargetCondition cond) {
        if (cond == null) {
            return;
        }
        selectedMinLevel = Math.max(1, cond.minLevel());
        for (int i = 0; i < availableEnchantments.size(); i++) {
            Identifier id = availableEnchantments.get(i).holder().unwrapKey().map(ResourceKey::identifier).orElse(null);
            if (cond.enchantmentId().equals(id)) {
                selectedEnchantIndex = i;
                break;
            }
        }
    }

    private static int getActiveMaxLevel(Minecraft mc) {
        if (liveEditSelectedLevel && selectedConditionIndex >= 0 && selectedConditionIndex < targetConditions.size()) {
            Identifier condId = targetConditions.get(selectedConditionIndex).enchantmentId();
            for (EnchantmentSimulator.ObtainableEnchantment entry : availableEnchantments) {
                Identifier id = entry.holder().unwrapKey().map(ResourceKey::identifier).orElse(null);
                if (condId.equals(id)) {
                    return Math.max(1, entry.maxLevel());
                }
            }
            if (mc != null && mc.level != null) {
                Registry<Enchantment> reg = mc.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
                Optional<Holder.Reference<Enchantment>> opt = reg.get(ResourceKey.create(Registries.ENCHANTMENT, condId));
                if (opt.isPresent()) {
                    return Math.max(1, opt.get().value().getMaxLevel());
                }
            }
            return 5;
        }
        return Math.max(1, getCurrentMaxLevel());
    }

    private static boolean applyLevelToSelectedCondition(Minecraft mc, EnchantmentScreen screen, int newLvl) {
        if (selectedConditionIndex < 0 || selectedConditionIndex >= targetConditions.size() || mc.level == null) {
            return false;
        }
        EnchantmentState.TargetCondition cur = targetConditions.get(selectedConditionIndex);
        Registry<Enchantment> reg = mc.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        Optional<Holder.Reference<Enchantment>> opt = reg.get(ResourceKey.create(Registries.ENCHANTMENT, cur.enchantmentId()));
        if (opt.isPresent()) {
            ItemStack slotItem = screen != null ? screen.getMenu().getSlot(0).getItem() : ItemStack.EMPTY;
            String conflict = findAddConflictReason(mc, slotItem, opt.get(), cur.enchantmentId(), newLvl, targetConditions);
            if (conflict != null) {
                EnchantmentState.sendChat(conflict);
                return false;
            }
        }
        Component display = opt.map(h -> Enchantment.getFullname(h, newLvl))
                .orElseGet(() -> Component.literal(cur.enchantmentId().getPath() + " " + newLvl));
        targetConditions.set(selectedConditionIndex, new EnchantmentState.TargetCondition(
                cur.enchantmentId(),
                newLvl,
                display
        ));
        return true;
    }

    private static int[] getPowerRangeForMinLevel(Enchantment ench, int minLvl) {
        int low = Integer.MAX_VALUE;
        int high = Integer.MIN_VALUE;
        for (int lvl = Math.max(ench.getMinLevel(), minLvl); lvl <= ench.getMaxLevel(); lvl++) {
            low = Math.min(low, Math.max(1, ench.getMinCost(lvl)));
            high = Math.max(high, ench.getMaxCost(lvl));
        }
        return new int[]{low, high};
    }

    private static boolean canExistAtPower(Enchantment ench, int minLvl, int power) {
        for (int lvl = Math.max(ench.getMinLevel(), minLvl); lvl <= ench.getMaxLevel(); lvl++) {
            if (power >= ench.getMinCost(lvl) && power <= ench.getMaxCost(lvl)) {
                return true;
            }
        }
        return false;
    }

    private static String findAddConflictReason(Minecraft mc,
                                                ItemStack item,
                                                Holder<Enchantment> newHolder,
                                                Identifier newId,
                                                int newMinLvl,
                                                List<EnchantmentState.TargetCondition> existingList) {
        if (mc == null || mc.level == null) {
            return null;
        }
        Registry<Enchantment> reg = mc.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        Enchantment newEnch = newHolder.value();
        String newLabel = Enchantment.getFullname(newHolder, newMinLvl).getString();

        // 1. Check direct mutual exclusion (e.g. Protection vs Blast Protection, Sharpness vs Smite)
        for (EnchantmentState.TargetCondition ex : existingList) {
            if (ex.enchantmentId().equals(newId)) continue;
            Optional<Holder.Reference<Enchantment>> exOpt =
                    reg.get(ResourceKey.create(Registries.ENCHANTMENT, ex.enchantmentId()));
            if (exOpt.isPresent() && !Enchantment.areCompatible(newHolder, exOpt.get())) {
                return "§c[RNG Enchant] Cannot add '" + newLabel + "': incompatible with '"
                        + exOpt.get().value().description().getString() + "'.";
            }
        }

        boolean hasItem = item != null && !item.isEmpty() && item.isEnchantable();
        int maxPower = hasItem ? EnchantmentSimulator.getMaxReachablePower(item, targetBookshelves) : 45;
        int[] newRange = getPowerRangeForMinLevel(newEnch, newMinLvl);

        // 2. Check if the enchantment itself is reachable at all with current item & bookshelves
        boolean newReachable = false;
        for (int p = 1; p <= maxPower; p++) {
            if (canExistAtPower(newEnch, newMinLvl, p)) {
                newReachable = true;
                break;
            }
        }
        if (!newReachable) {
            return "§c[RNG Enchant] Cannot add '" + newLabel + "': requires power " + newRange[0] + "-" + newRange[1]
                    + ", but current item + " + targetBookshelves + " bookshelves maxes at " + maxPower + ".";
        }

        // 3. Pairwise power-interval overlap check against every existing condition
        for (EnchantmentState.TargetCondition ex : existingList) {
            if (ex.enchantmentId().equals(newId)) continue;
            Optional<Holder.Reference<Enchantment>> exOpt =
                    reg.get(ResourceKey.create(Registries.ENCHANTMENT, ex.enchantmentId()));
            if (exOpt.isEmpty()) continue;
            Enchantment exEnch = exOpt.get().value();
            boolean overlap = false;
            for (int p = 1; p <= maxPower; p++) {
                if (canExistAtPower(newEnch, newMinLvl, p) && canExistAtPower(exEnch, ex.minLevel(), p)) {
                    overlap = true;
                    break;
                }
            }
            if (!overlap) {
                int[] exRange = getPowerRangeForMinLevel(exEnch, ex.minLevel());
                String exLabel = Enchantment.getFullname(exOpt.get(), ex.minLevel()).getString();
                return "§c[RNG Enchant] Cannot add '" + newLabel + "' (power " + newRange[0] + "-" + newRange[1]
                        + "): no overlapping power range with '" + exLabel + "' (" + exRange[0] + "-" + exRange[1] + ").";
            }
        }

        // 4. Joint power-interval check across all selected conditions together
        if (!existingList.isEmpty()) {
            boolean anyJointPower = false;
            for (int p = 1; p <= maxPower; p++) {
                if (!canExistAtPower(newEnch, newMinLvl, p)) continue;
                boolean allOk = true;
                for (EnchantmentState.TargetCondition ex : existingList) {
                    if (ex.enchantmentId().equals(newId)) continue;
                    Optional<Holder.Reference<Enchantment>> exOpt =
                            reg.get(ResourceKey.create(Registries.ENCHANTMENT, ex.enchantmentId()));
                    if (exOpt.isPresent() && !canExistAtPower(exOpt.get().value(), ex.minLevel(), p)) {
                        allOk = false;
                        break;
                    }
                }
                if (allOk) {
                    anyJointPower = true;
                    break;
                }
            }
            if (!anyJointPower) {
                return "§c[RNG Enchant] Cannot add '" + newLabel + "' (power " + newRange[0] + "-" + newRange[1]
                        + "): no common power range with existing conditions (max " + maxPower + ").";
            }
        }
        return null;
    }

    private static String findListConflictReason(Minecraft mc, ItemStack item, List<EnchantmentState.TargetCondition> list) {
        if (mc == null || mc.level == null || list.isEmpty()) return null;
        Registry<Enchantment> reg = mc.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        List<EnchantmentState.TargetCondition> acc = new ArrayList<>();
        for (EnchantmentState.TargetCondition c : list) {
            Optional<Holder.Reference<Enchantment>> opt =
                    reg.get(ResourceKey.create(Registries.ENCHANTMENT, c.enchantmentId()));
            if (opt.isPresent()) {
                String reason = findAddConflictReason(mc, item, opt.get(), c.enchantmentId(), c.minLevel(), acc);
                if (reason != null) return reason;
            }
            acc.add(c);
        }
        return null;
    }

    public static boolean allowMouseClick(Screen rawScreen, MouseButtonEvent click) {
        if (!(rawScreen instanceof EnchantmentScreen screen)) {
            return true;
        }
        double mx = click.x();
        double my = click.y();
        int button = click.button();

        // Dispatch our panel buttons directly in EARLY_CLICK_PHASE so REI / MouseTweaks / IPN cannot swallow clicks
        for (Button btn : panelButtons) {
            if (btn.mouseClicked(click, false)) {
                return false;
            }
        }

        int x = getRightPanelX(screen);
        int y = getRightPanelY(screen);
        if (button == 0 && !targetConditions.isEmpty()) {
            int listLeft = x + 6;
            int listRight = x + RIGHT_PANEL_WIDTH - 6;
            int listTop = y + 101;
            int listBottom = y + 163;

            if (mx >= listLeft && mx <= listRight && my >= listTop && my <= listBottom) {
                int idx = (int) ((my - (listTop + 2)) / LIST_ROW_HEIGHT);
                if (idx >= 0 && idx < targetConditions.size()) {
                    selectedConditionIndex = idx;
                    liveEditSelectedLevel = true;
                    syncPickerToCondition(targetConditions.get(idx));
                    return false;
                }
            }
        }

        // Consume stray clicks inside our right panel so they don't click through into REI items underneath
        if (mx >= x && mx <= x + RIGHT_PANEL_WIDTH && my >= y && my <= y + 214) {
            return false;
        }
        return true;
    }

    private static void deleteSelectedCondition() {
        if (targetConditions.isEmpty()) {
            return;
        }
        if (selectedConditionIndex >= 0 && selectedConditionIndex < targetConditions.size()) {
            targetConditions.remove(selectedConditionIndex);
            if (targetConditions.isEmpty()) {
                selectedConditionIndex = -1;
                liveEditSelectedLevel = false;
            } else {
                if (selectedConditionIndex >= targetConditions.size()) {
                    selectedConditionIndex = targetConditions.size() - 1;
                }
                liveEditSelectedLevel = true;
                syncPickerToCondition(targetConditions.get(selectedConditionIndex));
            }
        } else {
            EnchantmentState.sendChat("§e[RNG Enchant] Select a condition in the list first, then click Remove.");
        }
    }

    private static Component getExactLabel() {
        return Component.literal(exactMatch ? "Exact Only: ON" : "Exact Only: OFF");
    }

    private static int getRightPanelX(EnchantmentScreen screen) {
        int guiRight = (screen.width + 176) / 2;
        return Math.min(guiRight + 8, screen.width - RIGHT_PANEL_WIDTH - 4);
    }

    private static int getRightPanelY(EnchantmentScreen screen) {
        int guiTop = (screen.height - 166) / 2;
        return Math.max(4, guiTop - 32);
    }

    private static void refreshAvailableEnchantments(Minecraft mc, ItemStack slotItem) {
        if (mc.level == null) {
            return;
        }
        if (ItemStack.isSameItem(lastPickerItem, slotItem)
                && lastPickerBookshelves == targetBookshelves
                && !availableEnchantments.isEmpty()) {
            return;
        }
        lastPickerItem = slotItem.copy();
        lastPickerBookshelves = targetBookshelves;
        availableEnchantments = EnchantmentSimulator.getObtainableTableEnchantments(
                mc.level.registryAccess(), slotItem, targetBookshelves
        );
        if (selectedEnchantIndex >= availableEnchantments.size()) {
            selectedEnchantIndex = 0;
        }
        clampSelectedLevel();
    }

    private static int getCurrentMaxLevel() {
        if (availableEnchantments.isEmpty() || selectedEnchantIndex >= availableEnchantments.size()) {
            return 5;
        }
        return availableEnchantments.get(selectedEnchantIndex).maxLevel();
    }

    private static void clampSelectedLevel() {
        int max = getCurrentMaxLevel();
        if (selectedMinLevel > max) {
            selectedMinLevel = max;
        }
        if (selectedMinLevel < 1) {
            selectedMinLevel = 1;
        }
    }

    private static void addCurrentSelection(Minecraft mc, EnchantmentScreen screen) {
        if (availableEnchantments.isEmpty() || selectedEnchantIndex >= availableEnchantments.size()) {
            return;
        }
        EnchantmentSimulator.ObtainableEnchantment entry = availableEnchantments.get(selectedEnchantIndex);
        Holder<Enchantment> holder = entry.holder();
        Identifier id = holder.unwrapKey().map(k -> k.identifier()).orElse(null);
        if (id == null) {
            return;
        }

        int clampedLevel = Math.max(1, Math.min(entry.maxLevel(), selectedMinLevel));
        ItemStack slotItem = screen != null ? screen.getMenu().getSlot(0).getItem() : ItemStack.EMPTY;
        String conflictReason = findAddConflictReason(mc, slotItem, holder, id, clampedLevel, targetConditions);
        if (conflictReason != null) {
            EnchantmentState.sendChat(conflictReason);
            return;
        }
        targetConditions.removeIf(c -> c.enchantmentId().equals(id));
        if (targetConditions.size() >= MAX_CONDITIONS) {
            targetConditions.remove(0);
        }
        targetConditions.add(new EnchantmentState.TargetCondition(
                id,
                clampedLevel,
                Enchantment.getFullname(holder, clampedLevel)
        ));
        selectedConditionIndex = targetConditions.size() - 1;
    }

    private static void handleStartClick(Minecraft mc, EnchantmentScreen screen) {
        if (mc.player == null || mc.level == null) {
            return;
        }

        ItemStack targetItem = screen.getMenu().getSlot(0).getItem();
        if (targetItem.isEmpty() || !targetItem.isEnchantable()) {
            targetItem = mc.player.getMainHandItem();
        }
        if (targetItem.isEmpty() || !targetItem.isEnchantable()) {
            EnchantmentState.sendChat("§c[RNG Enchant] Place the target item in the enchanting slot (or hold it) before clicking Start.");
            return;
        }

        List<EnchantmentState.TargetCondition> queryConditions = new ArrayList<>(targetConditions);
        if (queryConditions.isEmpty()) {
            addCurrentSelection(mc, screen);
            queryConditions.addAll(targetConditions);
        }
        if (queryConditions.isEmpty()) {
            EnchantmentState.sendChat("§c[RNG Enchant] Select at least one target enchantment first.");
            return;
        }

        String startConflict = findListConflictReason(mc, targetItem, queryConditions);
        if (startConflict != null) {
            EnchantmentState.sendChat(startConflict);
            return;
        }

        EnchantmentState.PendingAutoEnchant req = new EnchantmentState.PendingAutoEnchant(
                targetItem.copy(),
                List.copyOf(queryConditions),
                exactMatch,
                targetBookshelves,
                DEFAULT_MAX_THROWS
        );

        if (EnchantmentState.getKnownPlayerRngSeed() == null) {
            EnchantmentState.setPendingAutoEnchant(req);
            EnchantmentTracker.startAutoDropCrack();
            return;
        }

        mc.player.closeContainer();
        EnchantmentState.executeSearchAndRun(req);
    }

    public static void onRenderScreenPost(Screen rawScreen, GuiGraphicsExtractor graphics, int mouseX, int mouseY, float tickDelta) {
        if (!(rawScreen instanceof EnchantmentScreen screen)) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }

        long now = System.currentTimeMillis();
        if (confirmClearUntil > 0L && now > confirmClearUntil) {
            confirmClearUntil = 0L;
            if (clearButton != null) {
                clearButton.setMessage(Component.literal("Clear"));
            }
        }
        if (confirmResetUntil > 0L && now > confirmResetUntil) {
            confirmResetUntil = 0L;
            if (resetButton != null) {
                resetButton.setMessage(Component.literal("Reset"));
            }
        }

        ItemStack slotItem = screen.getMenu().getSlot(0).getItem();
        refreshAvailableEnchantments(mc, slotItem);

        Font font = mc.font;

        renderLeftPredictionPanel(graphics, font, mc, screen, slotItem);
        renderRightControlPanel(graphics, font, screen, mouseX, mouseY, tickDelta);
    }

    private static void renderLeftPredictionPanel(GuiGraphicsExtractor graphics, Font font, Minecraft mc,
                                                  EnchantmentScreen screen, ItemStack slotItem) {
        Integer seed = EnchantmentState.getKnownEnchantmentSeed();
        boolean playerLocked = EnchantmentState.getKnownPlayerRngSeed() != null;
        int bookshelves = EnchantmentTracker.getLastBookshelves();
        boolean enchantable = !slotItem.isEmpty() && slotItem.isEnchantable();
        boolean desynced = false;

        if (seed != null && enchantable) {
            if (!ItemStack.isSameItem(lastPredItem, slotItem)
                    || !seed.equals(lastPredSeed)
                    || lastPredBookshelves != bookshelves) {
                lastPredItem = slotItem.copy();
                lastPredSeed = seed;
                lastPredBookshelves = bookshelves;
                cachedPreds = EnchantmentSimulator.simulateAllSlots(mc.level.registryAccess(), slotItem, seed, bookshelves);
            }
            List<EnchantmentSimulator.SlotPrediction> preds = cachedPreds;
            int[] realCosts = screen.getMenu().costs;
            desynced = preds.size() == 3 && (realCosts[0] > 0 || realCosts[1] > 0 || realCosts[2] > 0)
                    && (preds.get(0).cost() != realCosts[0]
                    || preds.get(1).cost() != realCosts[1]
                    || preds.get(2).cost() != realCosts[2]);
        }

        boolean dirty = cachedLeftLines.isEmpty()
                || !java.util.Objects.equals(seed, cachedLeftSeed)
                || playerLocked != cachedLeftPlayerLocked
                || bookshelves != cachedLeftBookshelves
                || enchantable != cachedLeftEnchantable
                || desynced != cachedLeftDesynced
                || (enchantable && cachedLeftPredRef != cachedPreds);

        if (dirty) {
            List<String> built = new ArrayList<>();
            built.add("RNG Enchant Forecast");
            built.add("Bookshelves: " + bookshelves);
            built.add("Player RNG: " + (playerLocked ? "Locked" : "Unlocked (Start)"));

            if (seed == null) {
                if (playerLocked) {
                    built.add("Ready - click Start on right");
                } else {
                    built.add("Keep whitelisted junk in");
                    built.add("hotbar, then click Start");
                }
            } else {
                built.add("Enchant Seed: " + seed);
                if (enchantable) {
                    if (desynced) {
                        built.add("§c! Seed desynced - click Reset");
                    }
                    for (EnchantmentSimulator.SlotPrediction pred : cachedPreds) {
                        built.add("Slot " + (pred.slotIndex() + 1) + " (Lv." + pred.cost() + "):");
                        if (pred.enchantments().isEmpty()) {
                            built.add("  None");
                        } else {
                            for (EnchantmentInstance inst : pred.enchantments()) {
                                built.add("  " + Enchantment.getFullname(inst.enchantment(), inst.level()).getString());
                            }
                        }
                    }
                } else {
                    built.add("Insert item to preview enchants");
                }
            }

            int w = 0;
            for (int i = 0, n = built.size(); i < n; i++) {
                w = Math.max(w, font.width(built.get(i)));
            }
            cachedLeftLines = built;
            cachedLeftPanelWidth = w + 14;
            cachedLeftSeed = seed;
            cachedLeftPlayerLocked = playerLocked;
            cachedLeftBookshelves = bookshelves;
            cachedLeftEnchantable = enchantable;
            cachedLeftDesynced = desynced;
            cachedLeftPredRef = enchantable ? cachedPreds : null;
        }

        List<String> lines = cachedLeftLines;
        int panelWidth = cachedLeftPanelWidth;
        int panelHeight = lines.size() * 10 + 12;

        int guiLeft = (screen.width - 176) / 2;
        int x = Math.max(4, guiLeft - panelWidth - 8);
        int y = getRightPanelY(screen);

        graphics.fill(x, y, x + panelWidth, y + panelHeight, 0xD810141E);
        graphics.outline(x, y, panelWidth, panelHeight, BORDER_SUBTLE);

        int textY = y + 6;
        for (String line : lines) {
            graphics.text(font, line, x + 7, textY, TEXT_WHITE, true);
            textY += 10;
        }
    }

    private static void renderRightControlPanel(GuiGraphicsExtractor graphics, Font font, EnchantmentScreen screen, int mouseX, int mouseY, float tickDelta) {
        int x = getRightPanelX(screen);
        int y = getRightPanelY(screen);
        int panelHeight = 214;

        graphics.fill(x, y, x + RIGHT_PANEL_WIDTH, y + panelHeight, 0xE210141E);
        graphics.outline(x, y, RIGHT_PANEL_WIDTH, panelHeight, BORDER_SUBTLE);
        for (Button btn : panelButtons) {
            btn.extractRenderState(graphics, mouseX, mouseY, tickDelta);
        }

        String title = "RNG Enchant Control";
        graphics.text(font, title, x + (RIGHT_PANEL_WIDTH - font.width(title)) / 2, y + 5, TEXT_WHITE, true);

        String enchantName;
        if (availableEnchantments.isEmpty() || selectedEnchantIndex >= availableEnchantments.size()) {
            enchantName = "No Enchants";
        } else {
            enchantName = availableEnchantments.get(selectedEnchantIndex).holder().value().description().getString();
        }
        graphics.text(font, enchantName, x + (RIGHT_PANEL_WIDTH - font.width(enchantName)) / 2, y + 43, TEXT_WHITE, true);


        String lvlStr = (liveEditSelectedLevel && selectedConditionIndex >= 0 && selectedConditionIndex < targetConditions.size())
                ? ("Set Lv." + selectedMinLevel)
                : ("Lv." + selectedMinLevel);
        graphics.text(font, lvlStr, x + 46 - font.width(lvlStr) / 2, y + 64, TEXT_WHITE, true);

        int listLeft = x + 6;
        int listRight = x + RIGHT_PANEL_WIDTH - 6;
        int listTop = y + 101;
        int listBottom = y + 163;
        graphics.outline(listLeft, listTop, listRight - listLeft, listBottom - listTop, BORDER_SUBTLE);

        if (targetConditions.isEmpty()) {
            graphics.text(font, "Click 1-5 above to load/save", listLeft + 4, listTop + 18, TEXT_WHITE, true);
            graphics.text(font, "Select an entry to edit/remove", listLeft + 4, listTop + 31, TEXT_WHITE, true);
        } else {
            for (int i = 0; i < targetConditions.size(); i++) {
                int rowTop = listTop + 2 + i * LIST_ROW_HEIGHT;
                if (i == selectedConditionIndex) {
                    graphics.fill(listLeft + 1, rowTop, listRight - 1, rowTop + LIST_ROW_HEIGHT, LIST_SELECTED_BG);
                }
                String label = (i == selectedConditionIndex ? "▸ " : "• ") + targetConditions.get(i).displayName().getString();
                graphics.text(font, label, listLeft + 4, rowTop + 1, TEXT_WHITE, true);
            }
        }
    }
}
