package com.addon4lert.mixin.combat;

import com.addon4lert.modules.MaceSlamModule;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Minecraft.class)
public abstract class MinecraftMaceInterceptMixin {
    @Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
    private void addon4lert$interceptMaceStartAttack(CallbackInfoReturnable<Boolean> cir) {
        if (MaceSlamModule.shouldInterceptLocalAttack()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "continueAttack", at = @At("HEAD"), cancellable = true)
    private void addon4lert$interceptMaceContinueAttack(boolean leftClick, CallbackInfo ci) {
        if (leftClick && MaceSlamModule.shouldInterceptLocalAttack()) {
            ci.cancel();
        }
    }
}
