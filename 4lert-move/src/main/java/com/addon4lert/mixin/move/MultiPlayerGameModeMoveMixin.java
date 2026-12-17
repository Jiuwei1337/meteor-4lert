package com.addon4lert.mixin.move;

import com.addon4lert.modules.NoDelayModule;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MultiPlayerGameMode.class)
public abstract class MultiPlayerGameModeMoveMixin {
    @Shadow private int destroyDelay;

    @Inject(method = "continueDestroyBlock", at = @At("HEAD"))
    private void addon4lert$noBreakDelayContHead(BlockPos pos, Direction dir, CallbackInfoReturnable<Boolean> cir) {
        if (NoDelayModule.isNoBreakDelayActive()) {
            this.destroyDelay = 0;
        }
    }

    @Inject(method = "startDestroyBlock", at = @At("HEAD"))
    private void addon4lert$noBreakDelayStart(BlockPos pos, Direction dir, CallbackInfoReturnable<Boolean> cir) {
        if (NoDelayModule.isNoBreakDelayActive()) {
            this.destroyDelay = 0;
        }
    }

    @Inject(method = "continueDestroyBlock", at = @At("TAIL"))
    private void addon4lert$noBreakDelayContTail(BlockPos pos, Direction dir, CallbackInfoReturnable<Boolean> cir) {
        if (NoDelayModule.isNoBreakDelayActive()) {
            this.destroyDelay = 0;
        }
    }
}
