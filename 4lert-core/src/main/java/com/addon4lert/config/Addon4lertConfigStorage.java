package com.addon4lert.config;

import com.addon4lert.Addon4lert;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Persists all 4lert Meteor module settings (toggles, keybinds, sliders, lists)
 * inside .minecraft/config/4lert/modules.nbt using atomic merge-writes so
 * hot-unloading modules never erases their saved configuration.
 */
public final class Addon4lertConfigStorage {
    private static final Logger LOGGER = LoggerFactory.getLogger("4lert-config");
    private static final Path CONFIG_DIR = FabricLoader.getInstance().getConfigDir().resolve("4lert");
    private static final Path MODULES_FILE = CONFIG_DIR.resolve("modules.nbt");

    private Addon4lertConfigStorage() {}

    public static List<Module> collectAllOwnModules() {
        Modules modules = Modules.get();
        List<Module> allOwn = new ArrayList<>();
        if (modules == null) return allOwn;
        for (Category cat : Addon4lert.ALL_CATEGORIES) {
            List<Module> group = modules.getGroup(cat);
            if (group != null) allOwn.addAll(group);
        }
        return allOwn;
    }

    private static CompoundTag readRootOrEmpty() {
        if (!Files.exists(MODULES_FILE)) return new CompoundTag();
        try {
            return NbtIo.readCompressed(MODULES_FILE, NbtAccounter.unlimitedHeap());
        } catch (Exception e) {
            LOGGER.warn("Failed to read existing 4lert module config, starting fresh", e);
            return new CompoundTag();
        }
    }

    private static void writeRootAtomic(CompoundTag root) throws Exception {
        Files.createDirectories(CONFIG_DIR);
        Path tmp = CONFIG_DIR.resolve("modules.nbt.tmp");
        NbtIo.writeCompressed(root, tmp);
        try {
            Files.move(tmp, MODULES_FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception atomicEx) {
            Files.move(tmp, MODULES_FILE, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static synchronized void saveAll() {
        try {
            List<Module> allOwn = collectAllOwnModules();
            if (allOwn.isEmpty()) return;

            // Merge into existing root so temporarily unloaded hot modules are never wiped
            CompoundTag root = readRootOrEmpty();
            for (Module m : allOwn) {
                CompoundTag tag = m.toTag();
                if (tag != null) {
                    root.put(m.name, tag);
                }
            }
            writeRootAtomic(root);
        } catch (Exception e) {
            LOGGER.warn("Failed to save 4lert module config", e);
        }
    }

    public static synchronized void saveModuleTags(Map<String, CompoundTag> tagsByName) {
        if (tagsByName == null || tagsByName.isEmpty()) return;
        try {
            CompoundTag root = readRootOrEmpty();
            for (Map.Entry<String, CompoundTag> entry : tagsByName.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    root.put(entry.getKey(), entry.getValue().copy());
                }
            }
            writeRootAtomic(root);
        } catch (Exception e) {
            LOGGER.warn("Failed to persist hot module tags", e);
        }
    }

    public static synchronized CompoundTag readSavedModuleTag(String moduleName) {
        if (moduleName == null || moduleName.isEmpty() || !Files.exists(MODULES_FILE)) return null;
        try {
            CompoundTag root = readRootOrEmpty();
            return root.getCompound(moduleName).orElse(null);
        } catch (Exception e) {
            LOGGER.warn("Failed to read saved config for module {}", moduleName, e);
            return null;
        }
    }

    public static synchronized void loadAll() {
        try {
            if (!Files.exists(MODULES_FILE)) {
                saveAll();
                return;
            }
            List<Module> allOwn = collectAllOwnModules();
            if (allOwn.isEmpty()) return;

            CompoundTag root = readRootOrEmpty();
            for (Module m : allOwn) {
                root.getCompound(m.name).ifPresent(tag -> {
                    try {
                        m.fromTag(tag);
                    } catch (Throwable t) {
                        LOGGER.warn("Failed to restore config for module {}", m.name, t);
                    }
                });
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to load 4lert module config", e);
        }
    }
}
