package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemUseAnimation;
import net.minecraft.world.phys.Vec2;

public class AutoSprintModule extends Module {
    private static volatile boolean moduleActive = false;
    private static volatile boolean sprintEnabledFlag = true;
    private static volatile boolean omniFlag = false;
    private static volatile boolean faceMoveDirFlag = true;
    private static volatile boolean whileUsingFlag = true;
    private static volatile boolean keepSprintFlag = true;
    private static volatile boolean ignoreCollisionFlag = false;
    private static volatile float syncedServerMoveYaw = Float.NaN;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Boolean> autoSprint = sgGeneral.add(new BoolSetting.Builder()
            .name("auto-sprint")
            .description("Smooth, jitter-free auto sprint inside LocalPlayer.aiStep (compatible with Speed & NoSlow).")
            .defaultValue(true)
            .onChanged(v -> sprintEnabledFlag = v)
            .build());

    private final Setting<Boolean> omniSprint = sgGeneral.add(new BoolSetting.Builder()
            .name("omni-sprint")
            .description("Allow sprinting in all directions (WASD) instead of forward only.")
            .defaultValue(false)
            .visible(autoSprint::get)
            .onChanged(v -> omniFlag = v)
            .build());

    private final Setting<Boolean> faceMoveDirection = sgGeneral.add(new BoolSetting.Builder()
            .name("face-move-direction")
            .description("Rotate your player model toward your WASD movement direction (S faces back, A faces left, D faces right).")
            .defaultValue(true)
            .visible(autoSprint::get)
            .onChanged(v -> faceMoveDirFlag = v)
            .build());

    private final Setting<Boolean> serverRotateModel = sgGeneral.add(new BoolSetting.Builder()
            .name("server-rotate-model")
            .description("Also sync the movement-direction yaw to the server (low priority) so other players can see you turn and run in that direction while your camera stays forward.")
            .defaultValue(true)
            .visible(() -> autoSprint.get() && faceMoveDirection.get())
            .build());

    private final Setting<Boolean> whileUsingItem = sgGeneral.add(new BoolSetting.Builder()
            .name("while-using-item")
            .description("Keep full sprint speed (no 20% slowdown) while eating food, drinking potions, blocking with a shield, or charging a spear.")
            .defaultValue(true)
            .visible(autoSprint::get)
            .onChanged(v -> whileUsingFlag = v)
            .build());

    private final Setting<Boolean> keepSprint = sgGeneral.add(new BoolSetting.Builder()
            .name("keep-sprint")
            .description("Keep sprinting and prevent speed/FOV oscillation when attacking or stabbing mobs (fixes spear attack sprint-walk twitching).")
            .defaultValue(true)
            .visible(autoSprint::get)
            .onChanged(v -> keepSprintFlag = v)
            .build());

    private final Setting<Boolean> ignoreCollision = sgGeneral.add(new BoolSetting.Builder()
            .name("ignore-collision")
            .description("Keep sprinting even when touching walls.")
            .defaultValue(false)
            .visible(autoSprint::get)
            .onChanged(v -> ignoreCollisionFlag = v)
            .build());

    public AutoSprintModule() {
        super(Addon4lert.CATEGORY_PLUS, "sprint+",
                "Smooth, jitter-free Mixin-backed Auto Sprint with OmniSprint and movement-direction model rotation.");
    }

    public static boolean isAutoSprintActive() { return moduleActive && sprintEnabledFlag; }
    public static boolean isOmniSprint() { return moduleActive && sprintEnabledFlag && omniFlag; }
    public static boolean isFaceMoveDirection() { return moduleActive && sprintEnabledFlag && faceMoveDirFlag; }
    public static float getSyncedServerMoveYaw() { return syncedServerMoveYaw; }
    public static boolean allowSprintWhileUsingItem() { return moduleActive && sprintEnabledFlag && whileUsingFlag; }
    public static boolean keepSprintOnAttack() { return moduleActive && sprintEnabledFlag && keepSprintFlag; }
    public static boolean ignoreSprintWallCollision() { return moduleActive && sprintEnabledFlag && ignoreCollisionFlag; }

    @Override
    public void onActivate() {
        sprintEnabledFlag = autoSprint.get();
        omniFlag = omniSprint.get();
        faceMoveDirFlag = faceMoveDirection.get();
        whileUsingFlag = whileUsingItem.get();
        keepSprintFlag = keepSprint.get();
        ignoreCollisionFlag = ignoreCollision.get();
        moduleActive = true;
    }

    @Override
    public void onDeactivate() {
        moduleActive = false;
        syncedServerMoveYaw = Float.NaN;
    }

    @EventHandler
    private void onTickPre(TickEvent.Pre event) {
        if (!autoSprint.get() || !faceMoveDirection.get()) {
            syncedServerMoveYaw = Float.NaN;
            return;
        }
        if (mc == null || mc.player == null || mc.player.input == null || mc.options == null) {
            syncedServerMoveYaw = Float.NaN;
            return;
        }
        var p = mc.player;
        boolean eatingOrDrinking = p.isUsingItem()
                && (p.getUseItem().getUseAnimation() == ItemUseAnimation.EAT
                || p.getUseItem().getUseAnimation() == ItemUseAnimation.DRINK);
        boolean blockedByUse = !eatingOrDrinking && (p.isUsingItem() || mc.options.keyUse.isDown());
        if (p.isSwinging() || blockedByUse || p.isPassenger() || p.isFallFlying() || p.isSwimming()
                || mc.options.keyAttack.isDown()) {
            syncedServerMoveYaw = Float.NaN;
            return;
        }

        Vec2 move = p.input.getMoveVector();
        if (move.lengthSquared() <= 1.0E-4F) {
            syncedServerMoveYaw = Float.NaN;
            return;
        }

        float moveOffsetDeg = (float) Math.toDegrees(Math.atan2(-move.x, move.y));
        if (Math.abs(moveOffsetDeg) < 10.0F) {
            syncedServerMoveYaw = Float.NaN;
            return;
        }

        float targetYaw = Mth.wrapDegrees(p.getYRot() + moveOffsetDeg);
        syncedServerMoveYaw = targetYaw;
        if (serverRotateModel.get()) {
            Rotations.rotate(targetYaw, p.getXRot(), -50);
        }
    }
}
