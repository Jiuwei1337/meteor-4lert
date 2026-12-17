package com.addon4lert.mixin.move;

import com.addon4lert.modules.AutoSprintModule;
import com.addon4lert.modules.LocalPlayerSprintSync;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Player.class)
public abstract class PlayerKeepSprintMixin {
    @Redirect(
            method = "causeExtraKnockback",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Player;setDeltaMovement(Lnet/minecraft/world/phys/Vec3;)V"
            )
    )
    private void addon4lert$keepVelocityOnAttack(Player instance, Vec3 deltaMovement) {
        if ((Object) instance instanceof LocalPlayer && AutoSprintModule.keepSprintOnAttack()) {
            return;
        }
        instance.setDeltaMovement(deltaMovement);
    }

    @Redirect(
            method = "causeExtraKnockback",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Player;setSprinting(Z)V"
            )
    )
    private void addon4lert$keepSprintOnAttack(Player instance, boolean sprinting) {
        if ((Object) instance instanceof LocalPlayer lp && !sprinting && AutoSprintModule.keepSprintOnAttack()) {
            if (lp instanceof LocalPlayerSprintSync sync) {
                sync.addon4lert$markServerSprintDirty();
            }
            return;
        }
        instance.setSprinting(sprinting);
    }
}
