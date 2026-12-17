package com.addon4lert.mixin.render;

import com.addon4lert.seed.SeedManager;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerRenderMixin {
    @Inject(method = "handleLogin", at = @At("TAIL"))
    private void addon4lert$onHandleLoginSeed(ClientboundLoginPacket packet, CallbackInfo ci) {
        if (packet != null && packet.commonPlayerSpawnInfo() != null) {
            SeedManager.onServerHashedSeed(packet.commonPlayerSpawnInfo().seed());
        }
    }

    @Inject(method = "handleRespawn", at = @At("TAIL"))
    private void addon4lert$onHandleRespawnSeed(ClientboundRespawnPacket packet, CallbackInfo ci) {
        if (packet != null && packet.commonPlayerSpawnInfo() != null) {
            SeedManager.onServerHashedSeed(packet.commonPlayerSpawnInfo().seed());
        }
    }
}
