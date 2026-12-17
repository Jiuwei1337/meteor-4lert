package com.addon4lert.mixin.render;

import com.addon4lert.freecam.FreecamController;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Entity.class)
public abstract class EntityTurnMixin {
    @Inject(method = "turn", at = @At("HEAD"), cancellable = true)
    private void addon4lert$turn(double yRot, double xRot, CallbackInfo ci) {
        if (FreecamController.isActive() && (Object) this == Minecraft.getInstance().player) {
            FreecamController.onMouseTurn(yRot, xRot);
            ci.cancel();
        }
    }
}
