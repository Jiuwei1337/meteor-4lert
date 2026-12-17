package com.addon4lert.mixin.core;

import com.addon4lert.packetlimit.PacketLimiterController;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientCommonPacketListenerImpl.class)
public abstract class ClientCommonPacketListenerMixin {
    @Inject(method = "handleDisconnect", at = @At("HEAD"))
    private void addon4lert$onHandleDisconnect(ClientboundDisconnectPacket packet, CallbackInfo ci) {
        PacketLimiterController.onServerDisconnectPacket(packet.reason());
    }
}
