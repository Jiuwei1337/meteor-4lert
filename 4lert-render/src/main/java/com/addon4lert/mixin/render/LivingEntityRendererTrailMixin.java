package com.addon4lert.mixin.render;

import com.addon4lert.util.PacketTrailRenderer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LivingEntityRenderer.class)
public abstract class LivingEntityRendererTrailMixin<S extends LivingEntityRenderState> {
    @Shadow
    public abstract Identifier getTextureLocation(S state);

    @Inject(method = "getRenderType", at = @At("HEAD"), cancellable = true)
    private void addon4lert$ghostRenderType(S state, boolean bodyVisible, boolean translucent, boolean glowing,
                                            CallbackInfoReturnable<RenderType> cir) {
        if (PacketTrailRenderer.isRenderingGhost() && PacketTrailRenderer.getCurrentGhostAlphaByte() < 252) {
            Identifier tex = this.getTextureLocation(state);
            if (tex != null) {
                cir.setReturnValue(RenderTypes.entityTranslucent(tex));
            }
        }
    }

    @Inject(method = "getModelTint", at = @At("RETURN"), cancellable = true)
    private void addon4lert$ghostModelTint(S state, CallbackInfoReturnable<Integer> cir) {
        if (PacketTrailRenderer.isRenderingGhost()) {
            int alpha = PacketTrailRenderer.getCurrentGhostAlphaByte();
            int base = cir.getReturnValue();
            cir.setReturnValue((base & 0x00FFFFFF) | (alpha << 24));
        }
    }
}
