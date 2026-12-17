package com.addon4lert.mixin.render;

import com.addon4lert.freecam.FreecamController;
import net.minecraft.client.player.AbstractClientPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(AbstractClientPlayer.class)
public abstract class AbstractClientPlayerFreecamMixin {
    @Inject(method = "getFieldOfViewModifier", at = @At("HEAD"), cancellable = true)
    private void addon4lert$lockFovModifier(boolean isFirstPerson, float fovEffectScale, CallbackInfoReturnable<Float> cir) {
        if (FreecamController.isActive()) {
            cir.setReturnValue(1.0F);
        }
    }
}
