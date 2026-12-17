package com.addon4lert.mixin.core;

import com.addon4lert.modules.AntiSetbackModule;
import com.addon4lert.util.AntiSetbackController;
import com.addon4lert.util.PacketTpEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerCoreMixin {
    @Unique private float addon4lert$savedYaw;
    @Unique private float addon4lert$savedPitch;
    @Unique private boolean addon4lert$restoreRot = false;

    @Inject(method = "handleLogin", at = @At("TAIL"))
    private void addon4lert$onHandleLogin(ClientboundLoginPacket packet, CallbackInfo ci) {
        AntiSetbackController.reset();
        PacketTpEngine.markLoginOrRespawnGrace(1200L);
    }

    @Inject(method = "handleRespawn", at = @At("TAIL"))
    private void addon4lert$onHandleRespawn(ClientboundRespawnPacket packet, CallbackInfo ci) {
        AntiSetbackController.reset();
        PacketTpEngine.resetState();
        PacketTpEngine.markLoginOrRespawnGrace(1200L);
    }

    @Inject(
            method = "handleMovePlayer",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/network/protocol/PacketUtils;ensureRunningOnSameThread(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketListener;Lnet/minecraft/network/PacketProcessor;)V",
                    shift = At.Shift.AFTER
            ),
            cancellable = true
    )
    private void addon4lert$onHandleMovePlayerHead(ClientboundPlayerPositionPacket packet, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (AntiSetbackController.onIncomingPositionPacket(mc, packet)) {
            addon4lert$restoreRot = false;
            ci.cancel();
            return;
        }
        AntiSetbackModule mod = AntiSetbackModule.getInstance();
        if (mod != null && mod.isActive() && mod.isKeepCameraRotation()
                && !PacketTpEngine.isInLoginGrace() && mc.player != null) {
            addon4lert$savedYaw = mc.player.getYRot();
            addon4lert$savedPitch = mc.player.getXRot();
            addon4lert$restoreRot = true;
        } else {
            addon4lert$restoreRot = false;
        }
    }

    @Inject(method = "handleMovePlayer", at = @At("TAIL"))
    private void addon4lert$onHandleMovePlayerTail(ClientboundPlayerPositionPacket packet, CallbackInfo ci) {
        if (!addon4lert$restoreRot) return;
        addon4lert$restoreRot = false;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.setYRot(addon4lert$savedYaw);
            mc.player.setXRot(addon4lert$savedPitch);
            mc.player.yRotO = addon4lert$savedYaw;
            mc.player.xRotO = addon4lert$savedPitch;
        }
    }
}
