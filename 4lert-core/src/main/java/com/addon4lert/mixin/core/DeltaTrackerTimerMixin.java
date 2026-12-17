package com.addon4lert.mixin.core;

import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.packetlimit.PacketLimiterController;
import com.addon4lert.util.WarehouseSorterCompat;
import it.unimi.dsi.fastutil.floats.FloatUnaryOperator;
import net.minecraft.client.DeltaTracker;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = DeltaTracker.Timer.class, priority = 2000)
public abstract class DeltaTrackerTimerMixin {
    @Shadow private float deltaTicks;
    @Shadow private long lastMs;
    @Shadow private float msPerTick;
    @Shadow @Final private FloatUnaryOperator targetMsptProvider;

    @Unique
    private float addon4lert$normalDeltaTicks = 0.0F;

    @Inject(method = "advanceGameTime", at = @At("HEAD"))
    private void addon4lert$captureNormalDelta(long timeMillis, CallbackInfoReturnable<Integer> cir) {
        float effectiveMspt = this.targetMsptProvider != null
                ? this.targetMsptProvider.apply(this.msPerTick)
                : this.msPerTick;
        if (effectiveMspt > 0.0F) {
            this.addon4lert$normalDeltaTicks = (float) (timeMillis - this.lastMs) / effectiveMspt;
        } else {
            this.addon4lert$normalDeltaTicks = 0.0F;
        }
    }

    @Inject(method = "advanceGameTime", at = @At(value = "FIELD", target = "Lnet/minecraft/client/DeltaTracker$Timer;lastMs:J", opcode = Opcodes.PUTFIELD))
    private void addon4lert$scaleDelta(long timeMillis, CallbackInfoReturnable<Integer> cir) {
        // Yield timer control if standalone warehouse_sorter.jar is actively sorting
        if (!WarehouseSorterCompat.isSorterActive()) {
            float baritoneSpeed = BaritoneTimerBridge.getEffectiveTimerSpeed();
            if (Math.abs(baritoneSpeed - 1.0F) > 0.005F) {
                this.deltaTicks *= baritoneSpeed;
            }
        }

        // Paper-safe Timer rate limiting under PacketLimiter
        if (this.deltaTicks > this.addon4lert$normalDeltaTicks + 1.0E-4F) {
            float throttleScale = PacketLimiterController.getSafeTimerThrottleScale();
            if (throttleScale < 1.0F) {
                float normal = Math.max(0.0F, this.addon4lert$normalDeltaTicks);
                float excess = this.deltaTicks - normal;
                this.deltaTicks = normal + excess * throttleScale;
            }
        }
    }
}
