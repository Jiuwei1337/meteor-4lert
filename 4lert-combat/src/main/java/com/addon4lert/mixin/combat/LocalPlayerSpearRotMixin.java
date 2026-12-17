package com.addon4lert.mixin.combat;

import com.addon4lert.util.SpearPoseState;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(LocalPlayer.class)
public abstract class LocalPlayerSpearRotMixin {
    @Redirect(
            method = "sendPosition",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/player/LocalPlayer;getYRot()F"
            )
    )
    private float addon4lert$overrideServerYaw(LocalPlayer instance) {
        return SpearPoseState.hasServerRotOverride ? SpearPoseState.serverYawOverride : instance.getYRot();
    }

    @Redirect(
            method = "sendPosition",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/player/LocalPlayer;getXRot()F"
            )
    )
    private float addon4lert$overrideServerPitch(LocalPlayer instance) {
        return SpearPoseState.hasServerRotOverride ? SpearPoseState.serverPitchOverride : instance.getXRot();
    }
}
