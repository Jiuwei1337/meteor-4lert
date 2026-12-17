package com.addon4lert.mixin.move;

import com.addon4lert.modules.AutoSprintModule;
import com.addon4lert.modules.FlightPlusModule;
import com.addon4lert.modules.LocalPlayerSprintSync;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemUseAnimation;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Abilities;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LocalPlayer.class)
public abstract class LocalPlayerAutoSprintMixin implements LocalPlayerSprintSync {
    @Unique
    private static final Identifier ADDON4LERT$SPRINTING_MODIFIER_ID = Identifier.withDefaultNamespace("sprinting");
    @Unique
    private boolean addon4lert$wasOverridingYaw = false;

    @Shadow public ClientInput input;
    @Shadow private double xLast;
    @Shadow private double yLast;
    @Shadow private double zLast;
    @Shadow private boolean wasSprinting;

    @Shadow protected abstract boolean isSprintingPossible(boolean flying);
    @Shadow protected abstract boolean canStartSprinting();
    @Shadow protected abstract boolean isSlowDueToUsingItem();

    @Unique
    private boolean addon4lert$hasSprintMoveInput() {
        if (this.input == null) return false;
        if (AutoSprintModule.isOmniSprint()) {
            return this.input.getMoveVector().lengthSquared() > 1.0E-5F;
        }
        return this.input.hasForwardImpulse();
    }

    @Inject(method = "isSlowDueToUsingItem", at = @At("HEAD"), cancellable = true)
    private void addon4lert$allowSprintWhileUsingItem(CallbackInfoReturnable<Boolean> cir) {
        if (AutoSprintModule.allowSprintWhileUsingItem()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "itemUseSpeedMultiplier", at = @At("HEAD"), cancellable = true)
    private void addon4lert$noSlowItemUseSpeedMultiplier(CallbackInfoReturnable<Float> cir) {
        if (AutoSprintModule.allowSprintWhileUsingItem()) {
            cir.setReturnValue(1.0F);
        }
    }

    @Override
    public void addon4lert$markServerSprintDirty() {
        this.wasSprinting = false;
    }

    @Inject(method = "canStartSprinting", at = @At("HEAD"), cancellable = true)
    private void addon4lert$canStartSprinting(CallbackInfoReturnable<Boolean> cir) {
        if (!AutoSprintModule.isAutoSprintActive()) return;
        LocalPlayer self = (LocalPlayer) (Object) this;
        Abilities abilities = self.getAbilities();
        boolean can = !self.isSprinting()
                && addon4lert$hasSprintMoveInput()
                && this.isSprintingPossible(abilities.flying)
                && (AutoSprintModule.allowSprintWhileUsingItem() || !this.isSlowDueToUsingItem())
                && (!self.isFallFlying() || self.isUnderWater())
                && (!self.isMovingSlowly() || self.isUnderWater());
        cir.setReturnValue(can);
    }

    @Inject(method = "shouldStopRunSprinting", at = @At("HEAD"), cancellable = true)
    private void addon4lert$shouldStopRunSprinting(CallbackInfoReturnable<Boolean> cir) {
        if (!AutoSprintModule.isAutoSprintActive()) return;
        LocalPlayer self = (LocalPlayer) (Object) this;
        boolean possible = this.isSprintingPossible(self.getAbilities().flying);
        boolean moving = addon4lert$hasSprintMoveInput();
        boolean blockedByWall = !AutoSprintModule.ignoreSprintWallCollision()
                && self.horizontalCollision && !self.minorHorizontalCollision;
        boolean blockedByItem = !AutoSprintModule.allowSprintWhileUsingItem() && this.isSlowDueToUsingItem();
        cir.setReturnValue(!possible || !moving || blockedByWall || blockedByItem);
    }

    @Inject(method = "aiStep", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/player/LocalPlayer;canStartSprinting()Z"))
    private void addon4lert$triggerSmoothSprint(CallbackInfo ci) {
        if (!AutoSprintModule.isAutoSprintActive()) return;
        LocalPlayer self = (LocalPlayer) (Object) this;
        if (!self.isSprinting()) {
            if (this.canStartSprinting()) {
                self.setSprinting(true);
            }
        } else {
            AttributeInstance speed = self.getAttribute(Attributes.MOVEMENT_SPEED);
            if (speed != null && !speed.hasModifier(ADDON4LERT$SPRINTING_MODIFIER_ID)) {
                self.setSprinting(true);
            }
        }
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void addon4lert$faceMoveDirectionModel(CallbackInfo ci) {
        if (!AutoSprintModule.isFaceMoveDirection() || this.input == null) return;
        LocalPlayer self = (LocalPlayer) (Object) this;
        boolean eatingOrDrinking = self.isUsingItem()
                && (self.getUseItem().getUseAnimation() == ItemUseAnimation.EAT
                || self.getUseItem().getUseAnimation() == ItemUseAnimation.DRINK);
        if (self.isSwinging() || (self.isUsingItem() && !eatingOrDrinking) || self.isPassenger() || self.isFallFlying() || self.isSwimming()) {
            return;
        }
        float synced = AutoSprintModule.getSyncedServerMoveYaw();
        if (!Float.isNaN(synced)) {
            self.yBodyRotO = synced;
            self.yHeadRotO = synced;
            self.yBodyRot = synced;
            self.yHeadRot = synced;
            addon4lert$wasOverridingYaw = true;
        } else if (addon4lert$wasOverridingYaw) {
            addon4lert$wasOverridingYaw = false;
            float cam = self.getYRot();
            self.yBodyRotO = cam;
            self.yHeadRotO = cam;
            self.yBodyRot = cam;
            self.yHeadRot = cam;
        }
    }

    @Inject(method = "sendPosition", at = @At("HEAD"))
    private void addon4lert$clampFlightDeltaBeforeSend(CallbackInfo ci) {
        FlightPlusModule.clampPositionDeltaBeforeSend((LocalPlayer) (Object) this, this.xLast, this.yLast, this.zLast);
    }
}
