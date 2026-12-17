package com.addon4lert.mixin.core;

import com.addon4lert.config.Addon4lertConfigStorage;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.HashSet;
import java.util.Set;

@Mixin(value = Modules.class, remap = false)
public abstract class ModulesConfigMixin {
    @Inject(method = "toTag", at = @At("TAIL"))
    private void addon4lert$saveSeparateConfig(CallbackInfoReturnable<CompoundTag> cir) {
        Addon4lertConfigStorage.saveAll();
    }

    @Inject(method = "fromTag(Lnet/minecraft/nbt/CompoundTag;)Lmeteordevelopment/meteorclient/systems/modules/Modules;", at = @At("TAIL"))
    private void addon4lert$loadSeparateConfig(CompoundTag tag, CallbackInfoReturnable<Modules> cir) {
        if (tag != null && addon4lert$tagContainsOwnModules(tag)) {
            return;
        }
        Addon4lertConfigStorage.loadAll();
    }

    private static boolean addon4lert$tagContainsOwnModules(CompoundTag tag) {
        ListTag modulesList = tag.getListOrEmpty("modules");
        if (modulesList.isEmpty()) return false;
        Set<String> ownNames = new HashSet<>(32);
        for (Module m : Addon4lertConfigStorage.collectAllOwnModules()) {
            ownNames.add(m.name);
        }
        if (ownNames.isEmpty()) return false;
        for (int i = 0; i < modulesList.size(); i++) {
            var opt = modulesList.getCompound(i);
            if (opt.isPresent() && ownNames.contains(opt.get().getStringOr("name", ""))) {
                return true;
            }
        }
        return false;
    }
}
