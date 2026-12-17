package com.addon4lert.freecam;

import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.mixin.core.ClientInputAccessor;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.player.ClientInput;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

public final class FreecamController {
    private static boolean active = false;
    private static double flySpeed = 0.8;
    private static boolean noBreakAllowPlace = false;
    private static boolean showHud = false;
    private static boolean showChatHints = false;

    private static double camX, camY, camZ;
    private static double prevCamX, prevCamY, prevCamZ;
    private static float camYaw, camPitch;
    private static long lastMoveNs = 0L;
    private static long lastRaycastMs = 0L;
    private static double lastRcX = Double.NaN, lastRcY = Double.NaN, lastRcZ = Double.NaN;
    private static float lastRcYaw = Float.NaN, lastRcPitch = Float.NaN;
    private static String cachedTargetLine = "§7Aim at a block within 160m";
    private static double lastHeaderSpeed = Double.NaN;
    private static String cachedHeaderLine = "";

    private FreecamController() {}

    public static double getFlySpeed() { return flySpeed; }
    public static void setFlySpeed(double spd) { flySpeed = Math.max(0.2, Math.min(5.0, Math.round(spd * 10.0) / 10.0)); }
    public static void setNoBreakAllowPlace(boolean v) { noBreakAllowPlace = v; }
    public static void setShowHud(boolean v) { showHud = v; }
    public static void setShowChatHints(boolean v) { showChatHints = v; }

    public static boolean isActive() { return active; }
    public static double getCamX(float pt) { return Mth.lerp(pt, prevCamX, camX); }
    public static double getCamY(float pt) { return Mth.lerp(pt, prevCamY, camY); }
    public static double getCamZ(float pt) { return Mth.lerp(pt, prevCamZ, camZ); }
    public static float getCamYaw() { return camYaw; }
    public static float getCamPitch() { return camPitch; }

    public static void onMouseTurn(double yRot, double xRot) {
        camYaw += (float) (yRot * 0.15);
        camPitch = Mth.clamp(camPitch + (float) (xRot * 0.15), -90.0F, 90.0F);
    }

    private static void sendChat(String msg) {
        if (!showChatHints) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.sendSystemMessage(Component.literal(msg));
    }

    private static void sendActionBar(String msg) {
        if (!showChatHints) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.sendOverlayMessage(Component.literal(msg));
    }

    public static void enable() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        active = true;
        camX = prevCamX = mc.player.getX();
        camY = prevCamY = mc.player.getEyeY();
        camZ = prevCamZ = mc.player.getZ();
        camYaw = mc.player.getYRot();
        camPitch = mc.player.getXRot();
        lastMoveNs = System.nanoTime();
        mc.gui.setScreen(null);
        if (showChatHints) {
            sendChat("§b[BaritoneFreecam] Enabled: §eLMB§7 Goto | §aV§7 No-Break Goto | §cRMB§7 Cancel | §dScroll§7 Speed");
        }
    }

    public static void disable() {
        if (active) {
            active = false;
            sendActionBar("§7[BaritoneFreecam] Disabled.");
        }
    }

    public static void onMovementInputUpdate(ClientInput input) {
        if (!active) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) { active = false; return; }

        prevCamX = camX; prevCamY = camY; prevCamZ = camZ;
        double forward = (isPhysicallyDown(mc, mc.options.keyUp) ? 1.0 : 0.0) - (isPhysicallyDown(mc, mc.options.keyDown) ? 1.0 : 0.0);
        double strafe = (isPhysicallyDown(mc, mc.options.keyLeft) ? 1.0 : 0.0) - (isPhysicallyDown(mc, mc.options.keyRight) ? 1.0 : 0.0);
        double up = (isPhysicallyDown(mc, mc.options.keyJump) ? 1.0 : 0.0) - (isPhysicallyDown(mc, mc.options.keyShift) ? 1.0 : 0.0);

        long nowNs = System.nanoTime();
        double dtTicks = (lastMoveNs == 0L) ? 1.0 : Math.min(2.0, Math.max(0.0, (nowNs - lastMoveNs) / 50_000_000.0));
        lastMoveNs = nowNs;

        double baseSpd = getFlySpeed();
        double speed = (isPhysicallyDown(mc, mc.options.keySprint) ? baseSpd * 2.0 : baseSpd) * dtTicks;
        double hLen = Math.sqrt(forward * forward + strafe * strafe);
        if (hLen > 1.0) { forward /= hLen; strafe /= hLen; }
        double yawRad = Math.toRadians(camYaw);
        double sinY = Math.sin(yawRad), cosY = Math.cos(yawRad);

        camX += (-sinY * forward + cosY * strafe) * speed;
        camZ += (cosY * forward + sinY * strafe) * speed;
        camY += up * speed;

        if (!BaritoneTimerBridge.applyBaritoneMovementToInput(input)) {
            input.keyPresses = Input.EMPTY;
            ((ClientInputAccessor) input).addon4lert$setMoveVector(Vec2.ZERO);
        }
    }

    private static boolean isPhysicallyDown(Minecraft mc, KeyMapping key) {
        if (mc.gui.screen() != null || key == null) return false;
        InputConstants.Key bound = KeyMappingHelper.getBoundKeyOf(key);
        if (bound.getType() == InputConstants.Type.KEYBOARD) return InputConstants.isKeyDown(bound.getValue());
        return key.isDown();
    }

    public static boolean onMouseScroll(double dy) {
        if (!active) return false;
        Minecraft mc = Minecraft.getInstance();
        if (mc.gui.screen() != null) return false;
        if (dy != 0.0) {
            setFlySpeed(getFlySpeed() + (dy > 0 ? 0.2 : -0.2));
            sendActionBar(String.format("§b[BaritoneFreecam] Speed: §e%.1f", getFlySpeed()));
            return true;
        }
        return false;
    }

    public static boolean onAttackTriggered() {
        if (!active) return false;
        triggerGotoFromCam(true);
        return true;
    }

    public static boolean onUseItemTriggered() {
        if (!active) return false;
        BaritoneTimerBridge.cancelBaritoneAndRestoreBreak();
        sendChat("§e[BaritoneFreecam] Cancelled Baritone path (#cancel).");
        return true;
    }

    public static void triggerGotoFromCam(boolean allowBreak) {
        if (!active) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return;
        BlockHitResult hit = raycastFromCam(mc, 160.0);
        if (hit == null || hit.getType() != HitResult.Type.BLOCK) {
            sendActionBar("§c[BaritoneFreecam] No block aimed within 160m");
            return;
        }
        BlockPos dest = hit.getBlockPos().relative(hit.getDirection());
        BaritoneTimerBridge.gotoBlock(dest.getX(), dest.getY(), dest.getZ(), allowBreak, noBreakAllowPlace);
        sendChat(String.format("§a[BaritoneFreecam] Goto (%s): §e(%d, %d, %d)",
                allowBreak ? "Allow Break" : "No Break", dest.getX(), dest.getY(), dest.getZ()));
    }

    private static BlockHitResult raycastFromCam(Minecraft mc, double range) {
        Vec3 start = new Vec3(camX, camY, camZ);
        float f = camPitch * ((float) Math.PI / 180.0F);
        float f1 = -camYaw * ((float) Math.PI / 180.0F);
        Vec3 look = new Vec3(Mth.sin(f1) * Mth.cos(f), -Mth.sin(f), Mth.cos(f1) * Mth.cos(f));
        return mc.level.clip(new ClipContext(start, start.add(look.scale(range)), ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, mc.player));
    }

    public static void onRender2D(GuiGraphicsExtractor g) {
        if (!active || !showHud) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        long nowMs = System.currentTimeMillis();
        boolean moved = Math.abs(camX - lastRcX) > 0.02 || Math.abs(camY - lastRcY) > 0.02 || Math.abs(camZ - lastRcZ) > 0.02
                || Math.abs(camYaw - lastRcYaw) > 0.1F || Math.abs(camPitch - lastRcPitch) > 0.1F;
        if ((moved && (nowMs - lastRaycastMs) >= 50L) || (nowMs - lastRaycastMs) >= 150L) {
            lastRaycastMs = nowMs;
            lastRcX = camX; lastRcY = camY; lastRcZ = camZ; lastRcYaw = camYaw; lastRcPitch = camPitch;
            BlockHitResult hit = raycastFromCam(mc, 160.0);
            if (hit != null && hit.getType() == HitResult.Type.BLOCK) {
                BlockPos dest = hit.getBlockPos().relative(hit.getDirection());
                double dist = Math.sqrt(mc.player.distanceToSqr(dest.getX() + 0.5, dest.getY(), dest.getZ() + 0.5));
                cachedTargetLine = String.format("§aTarget: (%d, %d, %d)  §7Dist: %.1fm", dest.getX(), dest.getY(), dest.getZ(), dist);
            } else {
                cachedTargetLine = "§7Aim at a block within 160m";
            }
        }
        double spd = getFlySpeed();
        if (spd != lastHeaderSpeed) {
            lastHeaderSpeed = spd;
            cachedHeaderLine = String.format("§b§l[Freecam] §fLMB: Goto | V: No-Break | RMB: Cancel | Scroll: §e%.1f", spd);
        }
        Font font = mc.font;
        int sw = mc.getWindow().getGuiScaledWidth();
        int w = Math.max(font.width(cachedHeaderLine), font.width(cachedTargetLine)) + 16;
        int x = (sw - w) / 2, y = 10;
        g.fill(x, y, x + w, y + 28, 0xB8101622);
        g.outline(x, y, w, 28, 0xFF38BDF8);
        g.text(font, cachedHeaderLine, x + (w - font.width(cachedHeaderLine)) / 2, y + 4, 0xFFFFFFFF, true);
        g.text(font, cachedTargetLine, x + (w - font.width(cachedTargetLine)) / 2, y + 16, 0xFFFFFFFF, true);
    }
}
