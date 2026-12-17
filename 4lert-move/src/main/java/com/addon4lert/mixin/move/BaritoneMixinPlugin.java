package com.addon4lert.mixin.move;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Gates optional Baritone mixins via FabricLoader so they reliably apply whenever
 * baritone-meteor is installed and skip cleanly when Baritone is absent.
 */
public class BaritoneMixinPlugin implements IMixinConfigPlugin {
    private boolean baritonePresent = false;

    @Override
    public void onLoad(String mixinPackage) {
        try {
            FabricLoader loader = FabricLoader.getInstance();
            baritonePresent = loader.isModLoaded("baritone-meteor") || loader.isModLoaded("baritone");
        } catch (Throwable ignored) {
            baritonePresent = false;
        }
    }

    @Override
    public String getRefMapperConfig() { return null; }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.endsWith("BaritoneElytraProcessMixin")
                || mixinClassName.endsWith("BaritoneElytraBehaviorMixin")) {
            return baritonePresent;
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() { return null; }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
