package com.addon4lert.mixin.move;

import baritone.process.elytra.ElytraBehavior;
import com.addon4lert.elytra.BaritoneElytraBoostBridge;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Directly intercepts Baritone's ElytraBehavior firework-use method:
 * when 4lert's Elytra Boost Bridge is active, completely cancels Baritone's inventory firework scan
 * and "no fireworks" spam since Meteor ElytraBoost handles propulsion.
 */
@Mixin(value = ElytraBehavior.class, remap = false)
public abstract class BaritoneElytraBehaviorMixin {
    @Inject(
            method = "a(Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;ZZ)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false,
            require = 0
    )
    private void addon4lert$cancelBaritoneFireworkUse(Vec3 playerPos, Vec3 dest, boolean slowDown, boolean force, CallbackInfo ci) {
        if (BaritoneElytraBoostBridge.isBridgeEnabled()) {
            ci.cancel();
        }
    }
}
