package com.addon4lert.rngenchant;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class DropWhitelistConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("4lert-rng-cfg");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("4lert").resolve("rng_enchant.json");

    private static boolean whitelistEnabled = true;
    private static boolean adaptiveThrowSpeed = true;
    private static int minThrowsPerTick = 1;
    private static int throwsPerTick = 30;
    private static int minReserveCount = 32;
    private static boolean exactMatch = true;
    public static final int ENCHANT_SLOT_COUNT = 5;
    private static final Set<Identifier> allowedItems = new LinkedHashSet<>();
    private static final List<EnchantPresetSlot> enchantSlots = new ArrayList<>();

    public static class EnchantEntryData {
        public String id;
        public int level;
        public EnchantEntryData() {}
        public EnchantEntryData(String id, int level) { this.id = id; this.level = level; }
    }

    public static class EnchantPresetSlot {
        public boolean exactMatch = true;
        public int bookshelves = 15;
        public List<EnchantEntryData> conditions = new ArrayList<>();
    }

    private static class ConfigData {
        boolean whitelistEnabled = true;
        boolean adaptiveThrowSpeed = true;
        int minThrowsPerTick = 1;
        int throwsPerTick = 30;
        int minReserveCount = 32;
        boolean exactMatch = true;
        List<String> allowedItems = new ArrayList<>();
        List<EnchantPresetSlot> enchantSlots = new ArrayList<>();
    }

    static {
        ensureEnchantSlotsInitialized();
        resetDefaultsInternal();
        load();
    }

    private static EnchantPresetSlot makeDefaultSlot(Object... pairs) {
        EnchantPresetSlot slot = new EnchantPresetSlot();
        slot.exactMatch = true;
        slot.bookshelves = 15;
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            slot.conditions.add(new EnchantEntryData("minecraft:" + pairs[i], (Integer) pairs[i + 1]));
        }
        return slot;
    }

    private static List<EnchantPresetSlot> createDefaultEnchantSlots() {
        List<EnchantPresetSlot> defaults = new ArrayList<>();
        defaults.add(makeDefaultSlot("sharpness", 4, "looting", 3, "unbreaking", 3, "sweeping_edge", 3));
        defaults.add(makeDefaultSlot("protection", 4, "respiration", 3, "aqua_affinity", 1, "unbreaking", 3));
        defaults.add(makeDefaultSlot("protection", 4, "unbreaking", 3, "thorns", 3));
        defaults.add(makeDefaultSlot("protection", 4, "unbreaking", 3, "thorns", 3));
        defaults.add(makeDefaultSlot("protection", 4, "feather_falling", 4, "depth_strider", 3, "unbreaking", 3));
        return defaults;
    }

    private static void ensureEnchantSlotsInitialized() {
        if (enchantSlots.isEmpty()) enchantSlots.addAll(createDefaultEnchantSlots());
        while (enchantSlots.size() < ENCHANT_SLOT_COUNT) enchantSlots.add(new EnchantPresetSlot());
    }

    private DropWhitelistConfig() {}

    private static void resetDefaultsInternal() {
        allowedItems.clear();
        String[] defaults = {"cobblestone", "dirt", "netherrack", "cobbled_deepslate", "stone", "sand", "gravel", "granite", "diorite", "andesite"};
        for (String id : defaults) allowedItems.add(Identifier.withDefaultNamespace(id));
    }

    public static void load() {
        try {
            if (!Files.exists(CONFIG_PATH)) { save(); return; }
            ConfigData data = GSON.fromJson(Files.readString(CONFIG_PATH), ConfigData.class);
            if (data == null) return;
            whitelistEnabled = data.whitelistEnabled;
            adaptiveThrowSpeed = data.adaptiveThrowSpeed;
            throwsPerTick = Math.max(1, Math.min(64, data.throwsPerTick));
            minThrowsPerTick = Math.max(1, Math.min(throwsPerTick, data.minThrowsPerTick));
            minReserveCount = Math.max(0, Math.min(64, data.minReserveCount));
            exactMatch = data.exactMatch;
            if (data.allowedItems != null && !data.allowedItems.isEmpty()) {
                allowedItems.clear();
                for (String s : data.allowedItems) {
                    Identifier id = Identifier.tryParse(s);
                    if (id != null) allowedItems.add(id);
                }
            }
            ensureEnchantSlotsInitialized();
            if (data.enchantSlots != null && !data.enchantSlots.isEmpty()) {
                boolean anyNonEmpty = false;
                for (EnchantPresetSlot s : data.enchantSlots) {
                    if (s != null && s.conditions != null && !s.conditions.isEmpty()) { anyNonEmpty = true; break; }
                }
                if (anyNonEmpty) {
                    for (int i = 0; i < Math.min(ENCHANT_SLOT_COUNT, data.enchantSlots.size()); i++) {
                        EnchantPresetSlot loaded = data.enchantSlots.get(i);
                        if (loaded != null) {
                            if (loaded.conditions == null) loaded.conditions = new ArrayList<>();
                            loaded.bookshelves = Math.max(0, Math.min(15, loaded.bookshelves));
                            enchantSlots.set(i, loaded);
                        }
                    }
                } else {
                    enchantSlots.clear();
                    enchantSlots.addAll(createDefaultEnchantSlots());
                    save();
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to load rng_enchant.json", e);
        }
    }

    private static final java.util.concurrent.ExecutorService SAVE_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "rng-enchant-config-saver");
                t.setDaemon(true);
                return t;
            });

    public static void save() {
        try {
            ConfigData data = new ConfigData();
            data.whitelistEnabled = whitelistEnabled;
            data.adaptiveThrowSpeed = adaptiveThrowSpeed;
            data.minThrowsPerTick = minThrowsPerTick;
            data.throwsPerTick = throwsPerTick;
            data.minReserveCount = minReserveCount;
            data.exactMatch = exactMatch;
            for (Identifier id : allowedItems) data.allowedItems.add(id.toString());
            ensureEnchantSlotsInitialized();
            for (EnchantPresetSlot slot : enchantSlots) {
                EnchantPresetSlot copy = new EnchantPresetSlot();
                copy.exactMatch = slot.exactMatch;
                copy.bookshelves = slot.bookshelves;
                copy.conditions = new ArrayList<>(slot.conditions);
                data.enchantSlots.add(copy);
            }
            final String json = GSON.toJson(data);
            SAVE_EXECUTOR.execute(() -> {
                try {
                    Files.createDirectories(CONFIG_PATH.getParent());
                    Path tmp = CONFIG_PATH.resolveSibling("rng_enchant.json.tmp");
                    Files.writeString(tmp, json);
                    try {
                        Files.move(tmp, CONFIG_PATH, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (Exception atomicEx) {
                        Files.move(tmp, CONFIG_PATH, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (Exception e) {
                    LOGGER.warn("Failed to save rng_enchant.json", e);
                }
            });
        } catch (Exception e) {
            LOGGER.warn("Failed to serialize rng_enchant.json", e);
        }
    }

    public static void batchUpdate(boolean whitelist, java.util.Collection<net.minecraft.world.item.Item> items,
                                   boolean adaptive, int minThrows, int maxThrows, int reserve, boolean exact) {
        whitelistEnabled = whitelist;
        allowedItems.clear();
        if (items != null) {
            for (net.minecraft.world.item.Item item : items) {
                if (item != null) allowedItems.add(BuiltInRegistries.ITEM.getKey(item));
            }
        }
        adaptiveThrowSpeed = adaptive;
        throwsPerTick = Math.max(1, Math.min(64, maxThrows));
        minThrowsPerTick = Math.max(1, Math.min(throwsPerTick, minThrows));
        minReserveCount = Math.max(0, Math.min(64, reserve));
        exactMatch = exact;
        save();
    }

    public static void setWhitelistEnabled(boolean enabled) { whitelistEnabled = enabled; save(); }
    public static void setAdaptiveThrowSpeed(boolean enabled) { adaptiveThrowSpeed = enabled; save(); }
    public static void setMinThrowsPerTick(int rate) { minThrowsPerTick = Math.max(1, rate); if (minThrowsPerTick > throwsPerTick) throwsPerTick = minThrowsPerTick; save(); }
    public static void setThrowsPerTick(int rate) { throwsPerTick = Math.max(1, rate); if (throwsPerTick < minThrowsPerTick) minThrowsPerTick = throwsPerTick; save(); }
    public static int getMinReserveCount() { return minReserveCount; }
    public static void setMinReserveCount(int reserve) { minReserveCount = Math.max(0, reserve); save(); }

    public static int computeAdaptiveRate(int droppableItems) {
        if (droppableItems <= 0) return 0;
        int maxR = throwsPerTick;
        if (!adaptiveThrowSpeed) return Math.min(maxR, droppableItems);
        int minR = Math.min(minThrowsPerTick, maxR);
        double t = Math.max(0.0, Math.min(1.0, (droppableItems - 8.0) / (128.0 - 8.0)));
        int rate = minR + (int) Math.round(t * (maxR - minR));
        return Math.max(1, Math.min(rate, droppableItems));
    }

    public static boolean isExactMatch() { return exactMatch; }
    public static void setExactMatch(boolean enabled) { exactMatch = enabled; save(); }

    public static void setAllowedItems(java.util.Collection<net.minecraft.world.item.Item> items) {
        allowedItems.clear();
        if (items != null) {
            for (net.minecraft.world.item.Item item : items) {
                if (item != null) allowedItems.add(BuiltInRegistries.ITEM.getKey(item));
            }
        }
        save();
    }

    public static boolean isAllowedToDrop(ItemStack stack) {
        if (stack.isEmpty() || stack.isEnchantable() || stack.isEnchanted() || stack.is(Items.ENCHANTED_BOOK) || stack.is(Items.CHORUS_FRUIT)) return false;
        if (!whitelistEnabled) return true;
        return allowedItems.contains(BuiltInRegistries.ITEM.getKey(stack.getItem()));
    }

    public static EnchantPresetSlot getEnchantSlot(int index) {
        ensureEnchantSlotsInitialized();
        if (index < 0 || index >= ENCHANT_SLOT_COUNT) return new EnchantPresetSlot();
        return enchantSlots.get(index);
    }

    public static boolean hasEnchantSlotData(int index) {
        EnchantPresetSlot slot = getEnchantSlot(index);
        return slot.conditions != null && !slot.conditions.isEmpty();
    }

    public static void saveEnchantSlot(int index, List<EnchantEntryData> entries, boolean exact, int bookshelves) {
        ensureEnchantSlotsInitialized();
        if (index < 0 || index >= ENCHANT_SLOT_COUNT) return;
        EnchantPresetSlot slot = new EnchantPresetSlot();
        slot.exactMatch = exact;
        slot.bookshelves = Math.max(0, Math.min(15, bookshelves));
        slot.conditions = new ArrayList<>(entries);
        enchantSlots.set(index, slot);
        save();
    }
}
