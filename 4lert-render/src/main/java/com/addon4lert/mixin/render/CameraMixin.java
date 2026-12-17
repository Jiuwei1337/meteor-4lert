package com.addon4lert.mixin.render;

import com.addon4lert.freecam.FreecamController;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Camera.class)
public abstract class CameraMixin {
    @Shadow protected abstract void setPosition(double x, double y, double z);
    @Shadow protected abstract void setRotation(float yRot, float xRot);
    @Shadow private boolean detached;

    @Inject(method = "alignWithEntity", at = @At("TAIL"))
    private void addon4lert$alignWithEntity(float partialTick, CallbackInfo ci) {
        if (FreecamController.isActive()) {
            this.detached = true;
            this.setRotation(FreecamController.getCamYaw(), FreecamController.getCamPitch());
            this.setPosition(
                    FreecamController.getCamX(partialTick),
                    FreecamController.getCamY(partialTick),
                    FreecamController.getCamZ(partialTick)
            );
        }
    }
}
