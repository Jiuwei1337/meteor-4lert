package com.addon4lert.elytra;

import com.addon4lert.baritone.BaritoneBridge;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.utils.render.color.Color;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Fireworks;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;

public final class ElytraChaseController {
    public enum Mode {
        IDLE,
        AUTO_CHASE,
        ELYTRA_CHASE,
        WALK_FOLLOW,
        GOTO_COORD
    }

    public static volatile boolean showHints = false;
    public static boolean autoTakeoff = true;
    public static boolean takeoffFirework = true;
    public static int hoverOffset = 2;
    public static float stopDistance = 4.0F;
    public static float updateIntervalSec = 1.0F;

    private static final class RuntimeState {
        Mode mode = Mode.IDLE;
        boolean targetIsMob = false;
        String targetNameQuery = "";
        UUID lockedTargetId = null;
        String lockedTargetName = "";
        Vec3 lastTargetPos = null;
        long lastSeenTargetMs = 0L;

        int gotoX = 0;
        Integer gotoY = null;
        int gotoZ = 0;

        int lastSentGoalX = Integer.MIN_VALUE;
        Integer lastSentGoalY = null;
        int lastSentGoalZ = Integer.MIN_VALUE;
        long lastGoalUpdateMs = 0L;
        boolean elytraCommandIssued = false;
        boolean walkFollowIssued = false;

        int jumpCooldownTicks = 0;
        long lastTakeoffPacketMs = 0L;
        long lastFireworkMs = 0L;
        long lastNoElytraWarnMs = 0L;
        boolean termsEnsured = false;
        String livePhase = "Idle";
    }

    private static final RuntimeState STATE = new RuntimeState();
    private static final Color CHASE_BOX_COLOR = new Color(245, 76, 217, 240);
    private static final Color GOTO_BOX_COLOR = new Color(56, 189, 248, 240);

    private ElytraChaseController() {}

    private static void sendChat(String msg) {
        if (!showHints) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.sendSystemMessage(Component.literal(msg));
    }

    private static void sendActionBar(String msg) {
        if (!showHints) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.sendOverlayMessage(Component.literal(msg));
    }

    public static boolean isActive() { return STATE.mode != Mode.IDLE; }

    public static void start(String optionalTargetName) {
        startChase(Mode.AUTO_CHASE, false, optionalTargetName);
    }

    public static void startChase(Mode chaseMode, boolean isMob, String optionalTargetName) {
        STATE.targetNameQuery = optionalTargetName == null ? "" : optionalTargetName.trim();
        STATE.targetIsMob = isMob;
        resetFlightTracking();
        STATE.mode = chaseMode;
        STATE.livePhase = "Searching";
        if (!STATE.termsEnsured) {
            BaritoneElytraBridge.ensureTermsAccepted();
            STATE.termsEnsured = true;
        }
        if (chaseMode == Mode.WALK_FOLLOW || isMob) {
            issueWalkFollow();
        }
        String label = STATE.targetNameQuery.isEmpty() ? (isMob ? "Any Mob" : "Nearest Player") : STATE.targetNameQuery;
        sendChat("§d[Chase] §aStarted (" + chaseMode.name() + ") §7| Target: §e" + label);
    }

    public static void startGoto(int x, Integer y, int z) {
        resetFlightTracking();
        STATE.gotoX = x;
        STATE.gotoY = y;
        STATE.gotoZ = z;
        STATE.mode = Mode.GOTO_COORD;
        STATE.livePhase = "Starting Baritone";
        if (!STATE.termsEnsured) {
            BaritoneElytraBridge.ensureTermsAccepted();
            STATE.termsEnsured = true;
        }
        BaritoneElytraBridge.startElytraGoal(x, y, z);
        STATE.elytraCommandIssued = true;
        STATE.lastSentGoalX = x;
        STATE.lastSentGoalY = y;
        STATE.lastSentGoalZ = z;
        STATE.lastGoalUpdateMs = System.currentTimeMillis();
        String coord = y != null ? (x + ", " + y + ", " + z) : (x + ", " + z);
        sendChat("§b[Chase] §aFlying to: §e(" + coord + ")");
    }

    public static void stop(boolean notify) {
        boolean wasActive = STATE.mode != Mode.IDLE;
        STATE.mode = Mode.IDLE;
        resetFlightTracking();
        STATE.livePhase = "Idle";
        if (wasActive) {
            BaritoneElytraBridge.cancelAndClear();
            if (notify) {
                sendChat("§d[Chase] §cStopped and cancelled Baritone path.");
            }
        }
    }

    private static void issueWalkFollow() {
        if (STATE.elytraCommandIssued) {
            BaritoneElytraBridge.cancelAndClear();
            STATE.elytraCommandIssued = false;
            STATE.lastSentGoalX = Integer.MIN_VALUE;
        }
        if (STATE.targetIsMob) {
            if (!STATE.targetNameQuery.isEmpty()) {
                BaritoneBridge.execute("follow entity " + STATE.targetNameQuery);
            } else {
                BaritoneBridge.execute("follow entities");
            }
        } else {
            if (!STATE.targetNameQuery.isEmpty()) {
                BaritoneBridge.execute("follow player " + STATE.targetNameQuery);
            } else {
                BaritoneBridge.execute("follow players");
            }
        }
        STATE.walkFollowIssued = true;
        STATE.livePhase = "Walking (#follow)";
    }

    private static void resetFlightTracking() {
        STATE.lockedTargetId = null;
        STATE.lockedTargetName = "";
        STATE.lastTargetPos = null;
        STATE.lastSeenTargetMs = 0L;
        STATE.lastSentGoalX = Integer.MIN_VALUE;
        STATE.lastSentGoalY = null;
        STATE.lastSentGoalZ = Integer.MIN_VALUE;
        STATE.lastGoalUpdateMs = 0L;
        STATE.elytraCommandIssued = false;
        STATE.walkFollowIssued = false;
        STATE.jumpCooldownTicks = 0;
        STATE.lastTakeoffPacketMs = 0L;
    }

    public static boolean hasUsableElytra(Minecraft mc) {
        if (mc == null || mc.player == null) return false;
        ItemStack chest = mc.player.getItemBySlot(EquipmentSlot.CHEST);
        return chest.is(Items.ELYTRA) && chest.getDamageValue() < chest.getMaxDamage() - 1;
    }

    private static boolean containsIgnoreCase(String text, String query) {
        int qLen = query.length();
        if (qLen == 0) return true;
        int limit = text.length() - qLen;
        for (int i = 0; i <= limit; i++) {
            if (text.regionMatches(true, i, query, 0, qLen)) return true;
        }
        return false;
    }

    private static Player findTargetPlayer(Minecraft mc) {
        if (mc.level == null || mc.player == null) return null;
        String query = STATE.targetNameQuery == null ? "" : STATE.targetNameQuery.trim();
        boolean hasQuery = !query.isEmpty();
        Player best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (Player p : mc.level.players()) {
            if (p == mc.player || !p.isAlive() || p.isSpectator()) continue;
            if (hasQuery) {
                String pName = p.getGameProfile().name();
                if (pName.equalsIgnoreCase(query)) return p;
                if (!containsIgnoreCase(pName, query)) continue;
                double d = mc.player.distanceToSqr(p);
                if (d < bestDistSq) { bestDistSq = d; best = p; }
            } else {
                double d = mc.player.distanceToSqr(p);
                if (STATE.lockedTargetId != null && STATE.lockedTargetId.equals(p.getUUID())) d *= 0.80;
                if (d < bestDistSq) { bestDistSq = d; best = p; }
            }
        }
        return best;
    }

    private static boolean isSafeFirework(ItemStack stack) {
        if (!stack.is(Items.FIREWORK_ROCKET)) return false;
        Fireworks fw = stack.get(DataComponents.FIREWORKS);
        return fw == null || fw.explosions().isEmpty();
    }

    private static boolean tryTakeoffFirework(Minecraft mc, long nowMs) {
        if (!takeoffFirework || mc.player == null || mc.gameMode == null) return false;
        if ((nowMs - STATE.lastFireworkMs) < 1200L) return false;

        ItemStack offhand = mc.player.getOffhandItem();
        if (isSafeFirework(offhand)) {
            mc.gameMode.useItem(mc.player, InteractionHand.OFF_HAND);
            STATE.lastFireworkMs = nowMs;
            return true;
        }
        int origSlot = mc.player.getInventory().getSelectedSlot();
        int safeSlot = -1;
        for (int i = 0; i < 9; i++) {
            ItemStack st = mc.player.getInventory().getItem(i);
            if (isSafeFirework(st)) {
                safeSlot = i;
                break;
            }
        }
        if (safeSlot < 0) return false;

        if (safeSlot != origSlot) {
            mc.player.getInventory().setSelectedSlot(safeSlot);
            if (mc.getConnection() != null) mc.getConnection().send(new ServerboundSetCarriedItemPacket(safeSlot));
        }
        mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND);
        if (safeSlot != origSlot) {
            mc.player.getInventory().setSelectedSlot(origSlot);
            if (mc.getConnection() != null) mc.getConnection().send(new ServerboundSetCarriedItemPacket(origSlot));
        }
        STATE.lastFireworkMs = nowMs;
        return true;
    }

    private static void performAutoTakeoff(Minecraft mc, Vec3 towardPos, long nowMs) {
        if (!autoTakeoff || mc.player == null || mc.getConnection() == null) {
            STATE.livePhase = "Waiting Takeoff";
            return;
        }
        if (mc.player.onGround() && !mc.player.isInWater()) {
            if (STATE.jumpCooldownTicks == 0) {
                if (towardPos != null) {
                    Vec3 to = towardPos.subtract(mc.player.getEyePosition());
                    float yaw = (float) (Math.toDegrees(Math.atan2(to.z, to.x)) - 90.0);
                    mc.player.setYRot(yaw);
                    mc.player.setXRot(-28.0F);
                }
                mc.player.jumpFromGround();
                STATE.jumpCooldownTicks = 6;
            }
            STATE.livePhase = "Auto Jump";
        } else if (!mc.player.onGround() && !mc.player.isInWater() && mc.player.getDeltaMovement().y < 0.05) {
            if ((nowMs - STATE.lastTakeoffPacketMs) >= 250L) {
                mc.getConnection().send(new ServerboundPlayerCommandPacket(
                        mc.player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
                mc.player.startFallFlying();
                STATE.lastTakeoffPacketMs = nowMs;
                tryTakeoffFirework(mc, nowMs);
            }
            STATE.livePhase = "Deploying Elytra";
        } else {
            STATE.livePhase = "Preparing";
        }
    }

    public static void onClientTick(Minecraft mc) {
        if (STATE.mode == Mode.IDLE) return;
        if (mc == null || mc.player == null || mc.level == null || mc.getConnection() == null) {
            STATE.mode = Mode.IDLE;
            resetFlightTracking();
            return;
        }
        long nowMs = System.currentTimeMillis();
        if (STATE.jumpCooldownTicks > 0) STATE.jumpCooldownTicks--;

        if (STATE.mode == Mode.WALK_FOLLOW || (STATE.mode == Mode.AUTO_CHASE && STATE.targetIsMob)) {
            if (!STATE.walkFollowIssued) {
                issueWalkFollow();
            }
            return;
        }

        if (STATE.mode == Mode.AUTO_CHASE) {
            if (!hasUsableElytra(mc)) {
                if (!STATE.walkFollowIssued) {
                    issueWalkFollow();
                }
                return;
            } else if (STATE.walkFollowIssued) {
                BaritoneElytraBridge.cancelAndClear();
                STATE.walkFollowIssued = false;
            }
            tickPlayerChase(mc, nowMs);
            return;
        }

        if (!hasUsableElytra(mc)) {
            STATE.livePhase = "No Elytra";
            if ((nowMs - STATE.lastNoElytraWarnMs) >= 3000L) {
                STATE.lastNoElytraWarnMs = nowMs;
                sendActionBar("§c[Chase] Equip a usable Elytra first!");
            }
            return;
        }

        if (STATE.mode == Mode.GOTO_COORD) {
            tickGotoCoord(mc, nowMs);
        } else if (STATE.mode == Mode.ELYTRA_CHASE) {
            tickPlayerChase(mc, nowMs);
        }
    }

    private static void tickGotoCoord(Minecraft mc, long nowMs) {
        double ty = STATE.gotoY != null ? STATE.gotoY : mc.player.getY();
        Vec3 targetVec = new Vec3(STATE.gotoX + 0.5, ty, STATE.gotoZ + 0.5);
        double dist = STATE.gotoY != null
                ? mc.player.position().distanceTo(targetVec)
                : Math.hypot(mc.player.getX() - (STATE.gotoX + 0.5), mc.player.getZ() - (STATE.gotoZ + 0.5));

        if (dist <= Math.max(4.0, stopDistance)) {
            STATE.livePhase = "Arrived";
            if (showHints) sendActionBar(String.format("§b[Chase] §aArrived near target (%.1fm)", dist));
            if (mc.player.onGround()) {
                BaritoneElytraBridge.cancelAndClear();
                STATE.mode = Mode.IDLE;
                resetFlightTracking();
            }
            return;
        }

        if (!mc.player.isFallFlying()) {
            performAutoTakeoff(mc, targetVec, nowMs);
            if (!STATE.elytraCommandIssued) {
                BaritoneElytraBridge.startElytraGoal(STATE.gotoX, STATE.gotoY, STATE.gotoZ);
                STATE.elytraCommandIssued = true;
            }
        } else {
            STATE.livePhase = "Cruising";
        }
        if (showHints) {
            double speed = mc.player.getDeltaMovement().length() * 20.0;
            sendActionBar(String.format("§b[Chase] §fGoal: §e(%d, %s, %d) §7| §b%.1fm §7| §a%.1fm/s §7| %s",
                    STATE.gotoX, STATE.gotoY != null ? String.valueOf(STATE.gotoY) : "~", STATE.gotoZ, dist, speed, STATE.livePhase));
        }
    }

    private static void tickPlayerChase(Minecraft mc, long nowMs) {
        Player target = findTargetPlayer(mc);
        if (target != null) {
            STATE.lockedTargetId = target.getUUID();
            STATE.lockedTargetName = target.getGameProfile().name();
            STATE.lastTargetPos = target.position();
            STATE.lastSeenTargetMs = nowMs;
        } else if (STATE.lastTargetPos == null || (nowMs - STATE.lastSeenTargetMs) > 8000L) {
            STATE.livePhase = "Searching...";
            if (showHints) {
                String q = STATE.targetNameQuery.isEmpty() ? "Nearest" : STATE.targetNameQuery;
                sendActionBar("§d[Chase] §7Searching target: §e" + q);
            }
            return;
        }

        double dist = mc.player.position().distanceTo(STATE.lastTargetPos);
        if (dist <= stopDistance) {
            if (STATE.elytraCommandIssued) {
                BaritoneElytraBridge.cancelAndClear();
                STATE.elytraCommandIssued = false;
                STATE.lastSentGoalX = Integer.MIN_VALUE;
            }
            STATE.livePhase = "Near Target";
            if (showHints) sendActionBar(String.format("§d[Chase] §fTarget: §e%s §7| §aReached (%.1fm)", STATE.lockedTargetName, dist));
            return;
        }

        int gx = Mth.floor(STATE.lastTargetPos.x);
        int gy = Mth.clamp(Mth.floor(STATE.lastTargetPos.y) + hoverOffset,
                mc.level.getMinY() + 2, mc.level.getMaxY() - 4);
        int gz = Mth.floor(STATE.lastTargetPos.z);

        long intervalMs = (long) (updateIntervalSec * 1000.0F);
        boolean movedEnough = STATE.lastSentGoalX == Integer.MIN_VALUE
                || Math.abs(gx - STATE.lastSentGoalX) + Math.abs(gz - STATE.lastSentGoalZ) >= 3
                || (STATE.lastSentGoalY != null && Math.abs(gy - STATE.lastSentGoalY) >= 3);

        if (!STATE.elytraCommandIssued) {
            BaritoneElytraBridge.startElytraGoal(gx, gy, gz);
            STATE.elytraCommandIssued = true;
            STATE.lastSentGoalX = gx; STATE.lastSentGoalY = gy; STATE.lastSentGoalZ = gz;
            STATE.lastGoalUpdateMs = nowMs;
        } else if (movedEnough && (nowMs - STATE.lastGoalUpdateMs) >= intervalMs) {
            if (mc.player.isFallFlying()) {
                BaritoneElytraBridge.updateGoal(gx, gy, gz);
            } else {
                BaritoneElytraBridge.startElytraGoal(gx, gy, gz);
            }
            STATE.lastSentGoalX = gx; STATE.lastSentGoalY = gy; STATE.lastSentGoalZ = gz;
            STATE.lastGoalUpdateMs = nowMs;
        }

        if (!mc.player.isFallFlying()) {
            performAutoTakeoff(mc, STATE.lastTargetPos.add(0.0, hoverOffset, 0.0), nowMs);
        } else {
            STATE.livePhase = "Chasing";
        }

        if (showHints) {
            double speed = mc.player.getDeltaMovement().length() * 20.0;
            sendActionBar(String.format("§d[Chase] §fTarget: §e%s §7| §b%.1fm §7| §a%.1fm/s §7| %s",
                    STATE.lockedTargetName, dist, speed, STATE.livePhase));
        }
    }

    public static void onRender3D(Render3DEvent event) {
        if (STATE.mode == Mode.IDLE || STATE.mode == Mode.WALK_FOLLOW) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;

        if ((STATE.mode == Mode.AUTO_CHASE || STATE.mode == Mode.ELYTRA_CHASE) && STATE.lastTargetPos != null && !STATE.walkFollowIssued) {
            event.renderer.box(
                    STATE.lastTargetPos.x - 0.45, STATE.lastTargetPos.y, STATE.lastTargetPos.z - 0.45,
                    STATE.lastTargetPos.x + 0.45, STATE.lastTargetPos.y + 1.95, STATE.lastTargetPos.z + 0.45,
                    CHASE_BOX_COLOR, CHASE_BOX_COLOR, ShapeMode.Lines, 0
            );
        } else if (STATE.mode == Mode.GOTO_COORD) {
            double y = STATE.gotoY != null ? STATE.gotoY : mc.player.getY();
            event.renderer.box(
                    STATE.gotoX, y, STATE.gotoZ, STATE.gotoX + 1.0, y + 2.0, STATE.gotoZ + 1.0,
                    GOTO_BOX_COLOR, GOTO_BOX_COLOR, ShapeMode.Lines, 0
            );
        }
    }
}
