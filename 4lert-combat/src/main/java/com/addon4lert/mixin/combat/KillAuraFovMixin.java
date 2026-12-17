package com.addon4lert.mixin.combat;

import com.addon4lert.modules.KillAuraFovModule;
import meteordevelopment.meteorclient.systems.modules.combat.KillAura;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = KillAura.class, remap = false)
public abstract class KillAuraFovMixin {
    @Inject(method = "entityCheck", at = @At("RETURN"), cancellable = true)
    private void addon4lert$limit3dConeFov(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) return;
        if (!KillAuraFovModule.checkFovFast(entity)) {
            cir.setReturnValue(false);
        }
    }
}
