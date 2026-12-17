package com.addon4lert.mixin.core;

import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.baritonetimer.BaritoneTimerConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(MultiPlayerGameMode.class)
public abstract class MultiPlayerGameModeCoreMixin {
    @Shadow @Final private Minecraft minecraft;
    @Shadow private boolean isDestroying;
    @Shadow private BlockPos destroyBlockPos;

    @Inject(method = "continueDestroyBlock", at = @At("HEAD"), cancellable = true)
    private void addon4lert$cont(BlockPos pos, Direction dir, CallbackInfoReturnable<Boolean> cir) {
        if (BaritoneTimerBridge.tryInterceptVanillaMine(this.minecraft, pos, dir)) {
            cir.setReturnValue(true);
            return;
        }
        if (BaritoneTimerConfig.isBaritoneBreakAssist() && BaritoneTimerBridge.isBaritonePathingNow()) {
            BaritoneTimerBridge.onBreakProgressTick(pos, dir);
        }
    }

    @Inject(method = "startDestroyBlock", at = @At("HEAD"), cancellable = true)
    private void addon4lert$start(BlockPos pos, Direction dir, CallbackInfoReturnable<Boolean> cir) {
        if (BaritoneTimerBridge.tryInterceptVanillaMine(this.minecraft, pos, dir)) {
            cir.setReturnValue(true);
            return;
        }
        if (BaritoneTimerConfig.isBaritoneBreakAssist() && BaritoneTimerBridge.isBaritonePathingNow()) {
            BaritoneTimerBridge.onStartDestroyBlock(pos, dir);
        }
    }

    @Inject(method = "stopDestroyBlock", at = @At("HEAD"), cancellable = true)
    private void addon4lert$stop(CallbackInfo ci) {
        if (!this.isDestroying || this.destroyBlockPos == null) return;
        if (BaritoneTimerBridge.isPacketMining(this.destroyBlockPos)) {
            ci.cancel();
            return;
        }
        if (!BaritoneTimerConfig.isBaritoneBreakAssist()) return;
        if (BaritoneTimerBridge.shouldHoldBreakLock(this.minecraft, this.destroyBlockPos)) ci.cancel();
        else BaritoneTimerBridge.clearVanillaBreakLockOnly();
    }
}
