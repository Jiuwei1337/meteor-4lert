package com.addon4lert.mixin.render;

import com.addon4lert.freecam.FreecamController;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Minecraft.class)
public abstract class MinecraftFreecamMixin {
    @Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
    private void addon4lert$onStartAttack(CallbackInfoReturnable<Boolean> cir) {
        if (FreecamController.onAttackTriggered()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "startUseItem", at = @At("HEAD"), cancellable = true)
    private void addon4lert$onStartUseItem(CallbackInfo ci) {
        if (FreecamController.onUseItemTriggered()) {
            ci.cancel();
        }
    }
}
