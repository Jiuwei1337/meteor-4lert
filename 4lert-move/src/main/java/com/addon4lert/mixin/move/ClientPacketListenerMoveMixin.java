package com.addon4lert.mixin.move;

import com.addon4lert.modules.AutoSprintModule;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMoveMixin {
    @Inject(method = "handleUpdateAttributes", at = @At("TAIL"))
    private void addon4lert$preserveSprintModifier(ClientboundUpdateAttributesPacket packet, CallbackInfo ci) {
        if (!AutoSprintModule.isAutoSprintActive()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null && packet.getEntityId() == mc.player.getId() && mc.player.isSprinting()) {
            mc.player.setSprinting(true);
        }
    }
}
