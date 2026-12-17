package com.addon4lert.mixin.combat;

import com.addon4lert.util.SpearPoseState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.effects.SpearAnimations;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.KineticWeapon;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(SpearAnimations.class)
public class SpearAnimationsMixin {
    @ModifyVariable(method = "firstPersonUse", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private static float addon4lert$suppressHitFeedback(float ticksSinceKineticHitFeedback) {
        if (SpearPoseState.lockStage1Animation && SpearPoseState.suppressClientEarlyPoke) {
            return 0.0F;
        }
        return ticksSinceKineticHitFeedback;
    }

    @ModifyVariable(method = "firstPersonUse", at = @At("HEAD"), argsOnly = true, ordinal = 1)
    private static float addon4lert$lockStage1Pose(float useDurationTicks) {
        if (!SpearPoseState.lockStage1Animation) return useDurationTicks;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) return useDurationTicks;
        ItemStack stack = mc.player.getUseItem();
        if (stack == null || stack.isEmpty()) return useDurationTicks;
        KineticWeapon kinetic = stack.get(DataComponents.KINETIC_WEAPON);
        if (kinetic == null) return useDurationTicks;
        float lockedTicks = kinetic.delayTicks() + 1.0F;
        if (SpearPoseState.stage1LockedActive || useDurationTicks >= kinetic.delayTicks()) {
            SpearPoseState.stage1LockedActive = true;
            return lockedTicks;
        }
        return useDurationTicks;
    }
}
