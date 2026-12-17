package com.addon4lert.mixin.render;

import com.addon4lert.freecam.FreecamController;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
public abstract class MouseHandlerFreecamMixin {
    @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    private void addon4lert$onScroll(long windowPointer, double xOffset, double yOffset, CallbackInfo ci) {
        if (FreecamController.onMouseScroll(yOffset)) {
            ci.cancel();
        }
    }
}
