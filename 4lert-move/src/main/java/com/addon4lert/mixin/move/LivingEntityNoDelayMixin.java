package com.addon4lert.mixin.move;

import com.addon4lert.modules.NoDelayModule;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LivingEntity.class)
public abstract class LivingEntityNoDelayMixin {
    @Shadow private int noJumpDelay;

    @Inject(method = "aiStep", at = @At("HEAD"))
    private void addon4lert$removeJumpDelay(CallbackInfo ci) {
        if (NoDelayModule.isNoJumpDelayActive() && (Object) this == Minecraft.getInstance().player) {
            this.noJumpDelay = 0;
        }
    }
}
