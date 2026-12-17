package com.addon4lert.mixin.move;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.systems.modules.movement.Flight;
import meteordevelopment.meteorclient.utils.player.Rotations;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = Flight.class, remap = false)
public abstract class MeteorFlightSmoothMixin {
    @Shadow private float lastYaw;
    @Shadow private boolean flip;

    @Inject(method = "onPreTick", at = @At("HEAD"), cancellable = true, remap = false)
    private void addon4lert$silentHoverAntiKick(TickEvent.Pre event, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null) {
            float yaw = mc.player.getYRot();
            if (mc.player.fallDistance >= 3.0 && yaw == this.lastYaw && mc.player.getDeltaMovement().length() < 0.003) {
                Rotations.rotate(yaw + (this.flip ? 1.0F : -1.0F), mc.player.getXRot(), -100);
                this.flip = !this.flip;
            }
            this.lastYaw = yaw;
        }
        ci.cancel();
    }

    @Inject(method = "onPostTick", at = @At("HEAD"), remap = false)
    private void addon4lert$keepLiveCameraYaw(TickEvent.Post event, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null) {
            this.lastYaw = mc.player.getYRot();
        }
    }
}
