package com.addon4lert.mixin.move;

import baritone.api.BaritoneAPI;
import baritone.process.ElytraProcess;
import com.addon4lert.elytra.BaritoneElytraBoostBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Directly patches Baritone's ElytraProcess firework-count check (private boolean a()):
 * when 4lert's Elytra Boost Bridge is active, completely ignores firework count and only checks Elytra durability.
 */
@Mixin(value = ElytraProcess.class, remap = false)
public abstract class BaritoneElytraProcessMixin {
    @Inject(method = "a()Z", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void addon4lert$bypassFireworkCountCheck(CallbackInfoReturnable<Boolean> cir) {
        if (!BaritoneElytraBoostBridge.isBridgeEnabled()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) {
            cir.setReturnValue(false);
            return;
        }
        ItemStack chest = mc.player.getItemBySlot(EquipmentSlot.CHEST);
        int minDur = BaritoneAPI.getSettings().elytraMinimumDurability.value;
        boolean lowElytra = chest.isEmpty()
                || !chest.is(Items.ELYTRA)
                || (chest.getMaxDamage() - chest.getDamageValue()) < minDur;
        cir.setReturnValue(lowElytra);
    }
}
