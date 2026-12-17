package com.addon4lert.mixin.render;

import com.addon4lert.util.PacketTrailRenderer;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererTrailMixin {
    @Shadow
    @Final
    private EntityRenderDispatcher entityRenderDispatcher;

    @Inject(method = "submitEntities", at = @At("TAIL"))
    private void addon4lert$submitPacketTrailModels(PoseStack poseStack, LevelRenderState levelRenderState,
                                                    SubmitNodeCollector submitNodeCollector, CallbackInfo ci) {
        PacketTrailRenderer.submitGhostModels(this.entityRenderDispatcher, poseStack, levelRenderState, submitNodeCollector);
    }
}
