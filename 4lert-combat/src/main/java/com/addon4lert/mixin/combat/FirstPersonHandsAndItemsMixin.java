package com.addon4lert.mixin.combat;

import com.addon4lert.util.SpearPoseState;
import net.minecraft.client.player.FirstPersonHandsAndItems;
import net.minecraft.world.InteractionHand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(FirstPersonHandsAndItems.class)
public class FirstPersonHandsAndItemsMixin {
    @Inject(method = "itemUsed", at = @At("HEAD"), cancellable = true)
    private void addon4lert$suppressEquipReset(InteractionHand hand, CallbackInfo ci) {
        if (SpearPoseState.suppressEquipReset) {
            ci.cancel();
        }
    }
}
