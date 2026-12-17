package com.addon4lert.mixin.combat;

import com.addon4lert.util.SpearPoseState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.KineticWeapon;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KineticWeapon.class)
public class KineticWeaponMixin {
    @Inject(method = "damageEntities", at = @At("HEAD"), cancellable = true)
    private void addon4lert$suppressClientEarlyPoke(ItemStack stack, int remainingUseDuration, LivingEntity entity, EquipmentSlot slot, CallbackInfo ci) {
        if (entity != null && entity.level().isClientSide() && SpearPoseState.suppressClientEarlyPoke) {
            ci.cancel();
        }
    }

    @Inject(method = "makeSound", at = @At("HEAD"), cancellable = true)
    private void addon4lert$suppressSeamlessRechargeSound(Entity entity, CallbackInfo ci) {
        if (entity != null && entity.level().isClientSide() && SpearPoseState.suppressEquipReset) {
            ci.cancel();
        }
    }
}
