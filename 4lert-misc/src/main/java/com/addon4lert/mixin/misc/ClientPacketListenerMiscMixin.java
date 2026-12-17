package com.addon4lert.mixin.misc;

import com.addon4lert.modules.RngEnchantModule;
import com.addon4lert.rngenchant.EnchantmentTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetDataPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.inventory.EnchantmentMenu;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPacketListenerMiscMixin {
    @Unique
    private static EntityType<?> addon4lert$cachedItemEntityType;

    @Unique
    private static EntityType<?> addon4lert$getItemEntityType() {
        EntityType<?> cached = addon4lert$cachedItemEntityType;
        if (cached == null) {
            cached = BuiltInRegistries.ENTITY_TYPE.getValue(Identifier.withDefaultNamespace("item"));
            addon4lert$cachedItemEntityType = cached;
        }
        return cached;
    }

    @Inject(method = "handleAddEntity", at = @At("TAIL"))
    private void addon4lert$onHandleAddEntity(ClientboundAddEntityPacket packet, CallbackInfo ci) {
        if (EnchantmentTracker.isDropCrackActive() && packet.getType() == addon4lert$getItemEntityType()) {
            Vec3 m = packet.getMovement();
            EnchantmentTracker.onItemEntityPacket(packet.getX(), packet.getY(), packet.getZ(), m.x, m.y, m.z);
        }
    }

    @Inject(method = "handleContainerSetData", at = @At("TAIL"))
    private void addon4lert$onHandleContainerSetData(ClientboundContainerSetDataPacket packet, CallbackInfo ci) {
        if (packet.getId() == 3 && RngEnchantModule.isActiveStatic()) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null
                    && mc.player.containerMenu instanceof EnchantmentMenu
                    && mc.player.containerMenu.containerId == packet.getContainerId()) {
                EnchantmentTracker.onServerEnchantmentSeedShort((short) packet.getValue());
            }
        }
    }
}
