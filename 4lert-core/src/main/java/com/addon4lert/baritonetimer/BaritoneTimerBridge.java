package com.addon4lert.baritonetimer;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.behavior.IPathingBehavior;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.path.IPathExecutor;
import baritone.api.utils.IInputOverrideHandler;
import baritone.api.utils.input.Input;
import com.addon4lert.baritone.BaritoneBridge;
import com.addon4lert.modules.PacketLimiterModule;
import com.addon4lert.packetlimit.PacketLimiterController;
import com.addon4lert.util.DiagnosticLog;
import com.addon4lert.util.WarehouseSorterCompat;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.utils.render.color.Color;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.world.item.ItemUseAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Smooth Baritone-integrated Auto-Timer, Break-Assist, Direct Packet-Mining & DoubleMine bridge:
 * - Direct Packet Mining: sends vanilla START/STOP_DESTROY_BLOCK packets directly without server detection.
 * - Independent DoubleMine toggles:
 *   1) Always-On DoubleMine (manual digging): left-clicking a 2nd block promotes the 1st block to the server's
 *      delayedDestroyPos background slot (progress -> 1.0) while mining the 2nd block in the primary slot (progress -> threshold).
 *   2) Baritone DoubleMine: automatically mines two upcoming path blocks (e.g. head + feet) concurrently while pathing.
 */
public final class BaritoneTimerBridge {
    public static volatile BooleanSupplier freecamActiveSupplier = () -> false;
    public static volatile BooleanSupplier elytraActiveSupplier = () -> false;
    public static volatile Predicate<Minecraft> elytraLandingPredicate = mc -> false;
    public static volatile boolean showHints = false;

    private static final Color PM_COLOR_ACTIVE = new Color(56, 189, 248, 240);
    private static final Color PM_COLOR_ALMOST = new Color(51, 242, 115, 240);
    private static final Color DM_COLOR_ACTIVE = new Color(199, 82, 250, 240);
    private static final Color DM_COLOR_ALMOST = new Color(250, 204, 51, 240);

    private static final RuntimeState STATE = new RuntimeState();

    private static final class RuntimeState {
        long lastFrameNs = 0L;
        float smoothedSpeed = 1.0F;
        float cachedDesiredSpeed = 1.0F;
        boolean cachedInstantOne = false;
        int lastProgressPct = -1;
        boolean lastBaritonePathing = false;
        boolean lastElytraTimerActive = false;
        // Progressive 5s PacketLimiter load-shedding stage: 0=normal, 1=no DoubleMine, 2=no Timer, 3=no PacketMine
        volatile int packetSyncStage = 0;
        String lastPhaseTag = "";

        // Baritone anti-abort assisted break-hold
        BlockPos lockedBreakPos = null;
        int lockedBreakTicks = 0;

        // Primary packet-mine slot (maps to server's destroyPos -> STOP at threshold)
        BlockPos packetMinePos = null;
        Direction packetMineDir = Direction.UP;
        float packetMineProgress = 0.0F;
        boolean packetMineStarted = false;
        long packetMineStartMs = 0L;
        long packetMineLastTickMs = 0L;
        BlockPos lastFinishedMinePos = null;
        long lastFinishedMineMs = 0L;

        // Secondary/Delayed DoubleMine slot (maps to server's delayedDestroyPos -> auto-breaks at 1.0)
        BlockPos delayedMinePos = null;
        float delayedMineProgress = 0.0F;
        long delayedMineStartMs = 0L;
        long delayedMineLastTickMs = 0L;
        long delayedMineFullAtMs = 0L;

        // Per-tick cached Baritone path snapshot
        long cachedTickPathStamp = -1L;
        int cachedTickPathPos = -1;
        List<? extends BlockPos> cachedTickPathList = null;
        final BlockPos.MutableBlockPos aboveBreakCursor = new BlockPos.MutableBlockPos();

        boolean assistedAttackHeld = false;
        boolean tempNoBreakActive = false;
        long tempNoBreakArmedAtMs = 0L;
        boolean tempAllowInventoryActive = false;
        boolean idleInventorySynced = false;
        long lastPathCheckMs = 0L;
        boolean cachedPathingActive = false;

        void clearDelayedSlot() {
            delayedMinePos = null;
            delayedMineProgress = 0.0F;
            delayedMineStartMs = 0L;
            delayedMineLastTickMs = 0L;
            delayedMineFullAtMs = 0L;
        }

        void clearPrimarySlot() {
            packetMinePos = null;
            packetMineProgress = 0.0F;
            packetMineStarted = false;
            packetMineStartMs = 0L;
            packetMineLastTickMs = 0L;
        }
    }

    /** Isolated compile-time BaritoneAPI access so Baritone classes are never loaded when Baritone is absent. */
    private static final class DirectBaritone {
        private static final Input SPRINT_INPUT = resolveSprintInput();

        private static Input resolveSprintInput() {
            try {
                return Input.valueOf("SPRINT");
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }

        static IBaritone primary() {
            return BaritoneAPI.getProvider().getPrimaryBaritone();
        }

        static Settings settings() {
            return BaritoneAPI.getSettings();
        }

        static boolean execute(String command) {
            IBaritone baritone = primary();
            return baritone != null && baritone.getCommandManager().execute(command);
        }

        static boolean isPathingOrHasPath() {
            IBaritone baritone = primary();
            if (baritone == null) return false;
            IPathingBehavior pb = baritone.getPathingBehavior();
            return pb != null && (pb.isPathing() || pb.hasPath());
        }

        static boolean isClickLeftForcedDown() {
            IBaritone baritone = primary();
            if (baritone == null) return false;
            IInputOverrideHandler handler = baritone.getInputOverrideHandler();
            return handler != null && handler.isInputForcedDown(Input.CLICK_LEFT);
        }

        static boolean applyMovementToInput(net.minecraft.client.player.ClientInput input) {
            IBaritone baritone = primary();
            if (baritone == null) return false;
            IInputOverrideHandler handler = baritone.getInputOverrideHandler();
            if (handler == null) return false;
            boolean up = handler.isInputForcedDown(Input.MOVE_FORWARD);
            boolean down = handler.isInputForcedDown(Input.MOVE_BACK);
            boolean left = handler.isInputForcedDown(Input.MOVE_LEFT);
            boolean right = handler.isInputForcedDown(Input.MOVE_RIGHT);
            boolean jump = handler.isInputForcedDown(Input.JUMP);
            boolean sneak = handler.isInputForcedDown(Input.SNEAK);
            boolean sprint = SPRINT_INPUT != null && up && !down && !sneak && handler.isInputForcedDown(SPRINT_INPUT);

            input.keyPresses = new net.minecraft.world.entity.player.Input(up, down, left, right, jump, sneak, sprint);
            float fwd = (up == down) ? 0.0F : (up ? 1.0F : -1.0F);
            float str = (left == right) ? 0.0F : (left ? 1.0F : -1.0F);
            ((com.addon4lert.mixin.core.ClientInputAccessor) input).addon4lert$setMoveVector(new net.minecraft.world.phys.Vec2(str, fwd).normalized());
            if (sprint) {
                Minecraft mc = Minecraft.getInstance();
                if (mc.player != null) mc.player.setSprinting(true);
            }
            return true;
        }

        static Boolean getAllowInventory() {
            Settings s = settings();
            return (s != null && s.allowInventory != null) ? s.allowInventory.value : null;
        }

        static void setAllowInventory(boolean value) {
            Settings s = settings();
            if (s != null && s.allowInventory != null) {
                s.allowInventory.value = value;
            }
        }

        static boolean isAllowBreakEnabled() {
            Settings s = settings();
            return s == null || s.allowBreak == null || !Boolean.FALSE.equals(s.allowBreak.value);
        }

        static IPathExecutor currentExecutor() {
            IBaritone baritone = primary();
            if (baritone == null) return null;
            IPathingBehavior pb = baritone.getPathingBehavior();
            return pb != null ? pb.getCurrent() : null;
        }
    }

    private BaritoneTimerBridge() {}

    public static int getPacketSyncStage() {
        return STATE.packetSyncStage;
    }

    private static boolean isCollidableBlock(Level level, BlockPos pos, BlockState state) {
        return !state.isAir() && !state.getCollisionShape(level, pos).isEmpty();
    }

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

    private static boolean isFreecamActive() {
        return freecamActiveSupplier.getAsBoolean();
    }

    public static boolean executeBaritoneCommand(String command) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return false;
        }
        if (BaritoneBridge.isBaritoneLoaded()) {
            try {
                if (DirectBaritone.execute(command)) {
                    return true;
                }
            } catch (Throwable t) {
                DiagnosticLog.warnOnce("BaritoneTimerBridge:exec", "Baritone command execution failed: " + command, t);
            }
        }
        if (mc.getConnection() != null) {
            mc.getConnection().sendChat("#" + command);
            return true;
        }
        return false;
    }

    public static void applyBaritoneBoostPreset() {
        String[] settings = {
                "set allowSprint true",
                "set sprintAscends true",
                "set overshootTraverse true",
                "set allowPlace true",
                "set allowInventory false",
                "set allowParkour true",
                "set allowParkourAscend true",
                "set allowParkourPlace true",
                "set allowDiagonalAscend true",
                "set allowDiagonalDescend true",
                "set allowOvershootDiagonalDescend true",
                "set allowWaterBucketFall true",
                "set maxFallHeightNoWater 4",
                "set blockBreakAdditionalPenalty 0",
                "set blockPlacementPenalty 10",
                "set autoTool true",
                "set itemSaver true",
                "set avoidance true",
                "set mobAvoidanceRadius 6",
                "set mobAvoidanceCoefficient 1.5",
                "set enterPortal false",
                "set allowVines true",
                "set chunkCaching true",
                "set cutoffAtLoadBoundary true",
                "set backtrackCostFavoringCoefficient 0.5",
                "set sprintInWater true",
                "set primaryTimeoutMS 1500",
                "set failureTimeoutMS 4000",
                "set planAheadPrimaryTimeoutMS 1500",
                "set planAheadFailureTimeoutMS 3000"
        };
        int ok = 0;
        for (String cmd : settings) {
            if (executeBaritoneCommand(cmd)) {
                ok++;
            }
        }
        sendChat("§a§l[Baritone Optimize] Applied " + ok + " pathing/parkour/auto-tool/anti-stuck optimizations!");
    }

    public static void gotoBlock(int x, int y, int z, boolean allowBreak, boolean allowPlaceWhenNoBreak) {
        if (!allowBreak) {
            STATE.tempNoBreakActive = true;
            STATE.tempNoBreakArmedAtMs = System.currentTimeMillis();
            executeBaritoneCommand("set allowBreak false");
            executeBaritoneCommand("set allowPlace " + allowPlaceWhenNoBreak);
        } else {
            STATE.tempNoBreakActive = false;
            executeBaritoneCommand("set allowBreak true");
            executeBaritoneCommand("set allowPlace true");
        }
        executeBaritoneCommand("goto " + x + " " + y + " " + z);
    }

    public static void cancelBaritoneAndRestoreBreak() {
        executeBaritoneCommand("cancel");
        if (STATE.tempNoBreakActive) {
            STATE.tempNoBreakActive = false;
            executeBaritoneCommand("set allowBreak true");
            executeBaritoneCommand("set allowPlace true");
        }
        if (STATE.tempAllowInventoryActive) {
            STATE.tempAllowInventoryActive = false;
            setBaritoneAllowInventorySilent(false);
        }
    }

    public static boolean applyBaritoneMovementToInput(net.minecraft.client.player.ClientInput input) {
        if (!isBaritonePathingNow() || !BaritoneBridge.isBaritoneLoaded()) {
            return false;
        }
        try {
            return DirectBaritone.applyMovementToInput(input);
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneTimerBridge:moveInput", "Failed to read Baritone movement inputs", t);
            return false;
        }
    }

    public static float getEffectiveTimerSpeed() {
        boolean walkOn = BaritoneTimerConfig.isBaritoneAutoTimer();
        boolean elytraOn = BaritoneTimerConfig.isElytraAutoTimer();
        if (!walkOn && !elytraOn) {
            STATE.smoothedSpeed = 1.0F;
            STATE.lastFrameNs = 0L;
            return 1.0F;
        }
        if (STATE.cachedInstantOne) {
            STATE.smoothedSpeed = 1.0F;
            STATE.lastFrameNs = 0L;
            return 1.0F;
        }
        float desired = STATE.cachedDesiredSpeed;
        boolean smoothEnabled = STATE.lastElytraTimerActive
                ? BaritoneTimerConfig.isElytraSmoothTimer()
                : BaritoneTimerConfig.isSmoothTimer();
        boolean activeMode = STATE.lastElytraTimerActive || STATE.lastBaritonePathing;
        if (!activeMode || !smoothEnabled) {
            STATE.smoothedSpeed = desired;
            STATE.lastFrameNs = 0L;
            return desired;
        }

        long nowNs = System.nanoTime();
        double dtSec = STATE.lastFrameNs == 0L ? 0.016 : Math.min(0.1, (nowNs - STATE.lastFrameNs) / 1_000_000_000.0);
        STATE.lastFrameNs = nowNs;

        if (Math.abs(STATE.smoothedSpeed - desired) < 0.015F) {
            STATE.smoothedSpeed = desired;
            return STATE.smoothedSpeed;
        }
        double curLog = Math.log(Math.max(0.01, STATE.smoothedSpeed));
        double desLog = Math.log(Math.max(0.01, desired));
        double maxStep = (desLog > curLog) ? (0.75 * dtSec) : (6.0 * dtSec);
        double diff = desLog - curLog;
        if (Math.abs(diff) <= maxStep) {
            STATE.smoothedSpeed = desired;
        } else {
            STATE.smoothedSpeed = (float) Math.exp(curLog + Math.signum(diff) * maxStep);
        }
        STATE.smoothedSpeed = Math.max(0.01F, STATE.smoothedSpeed);
        return STATE.smoothedSpeed;
    }

    private static float computeBaritoneDesiredSpeed(Level level, float targetSpeed) {
        if (!BaritoneBridge.isBaritoneLoaded()) {
            STATE.lastBaritonePathing = false;
            return 1.0F;
        }
        try {
            if (DirectBaritone.isClickLeftForcedDown()) {
                STATE.lastPhaseTag = "§cMining";
                return -1.0F;
            }

            if (STATE.cachedTickPathList != null && STATE.cachedTickPathPos >= 0 && !STATE.cachedTickPathList.isEmpty()) {
                STATE.lastBaritonePathing = true;
                int pos = STATE.cachedTickPathPos;
                int len = STATE.cachedTickPathList.size();
                if (len <= 1) {
                    STATE.lastProgressPct = 100;
                    STATE.lastPhaseTag = "§7Arrived";
                    return 1.0F;
                }
                double progress = Math.max(0.0, Math.min(1.0, (double) pos / (double) (len - 1)));
                STATE.lastProgressPct = (int) Math.round(progress * 100.0);
                int lookRange = Math.max(4, Math.min(24, (int) Math.ceil(STATE.smoothedSpeed * 1.2)));
                int breakDist = detectUpcomingBreakDistanceFromList(level, STATE.cachedTickPathList, pos, lookRange);
                if (breakDist >= 0) {
                    if (breakDist <= 2) {
                        STATE.lastPhaseTag = "§ePrep Mine";
                        return 1.0F;
                    }
                    STATE.lastPhaseTag = "§6Slowing";
                    return Math.min(targetSpeed, Math.max(1.2F, targetSpeed * ((float) breakDist / (float) Math.max(1, lookRange))));
                }
                STATE.lastPhaseTag = STATE.smoothedSpeed < targetSpeed * 0.9F ? "§aAccel" : "§bCruise";
                return targetSpeed;
            }

            if (!DirectBaritone.isPathingOrHasPath()) {
                STATE.lastBaritonePathing = false;
                STATE.lastProgressPct = -1;
                STATE.lastPhaseTag = "";
                return 1.0F;
            }

            STATE.lastBaritonePathing = true;
            IPathExecutor executor = DirectBaritone.currentExecutor();
            if (executor == null || executor.getPath() == null) {
                STATE.lastProgressPct = 0;
                STATE.lastPhaseTag = "§aLaunch";
                return targetSpeed;
            }

            IPath path = executor.getPath();
            int pos = executor.getPosition();
            int len = path.length();
            if (len <= 1) {
                STATE.lastProgressPct = 100;
                STATE.lastPhaseTag = "§7Arrived";
                return 1.0F;
            }

            double progress = Math.max(0.0, Math.min(1.0, (double) pos / (double) (len - 1)));
            STATE.lastProgressPct = (int) Math.round(progress * 100.0);

            int lookRange = Math.max(4, Math.min(24, (int) Math.ceil(STATE.smoothedSpeed * 1.2)));
            int breakDist = detectUpcomingBreakDistance(level, path, pos, lookRange);
            if (breakDist >= 0) {
                if (breakDist <= 2) {
                    STATE.lastPhaseTag = "§eNear Break (1.0x)";
                    return 1.0F;
                }
                double frac = (double) (breakDist - 2) / (double) Math.max(1, lookRange - 2);
                STATE.lastPhaseTag = "§eBreak in " + breakDist + "m (Slow)";
                return (float) Math.max(1.0, Math.pow(Math.max(1.0, targetSpeed), frac * 0.7));
            }

            if (progress > 0.75) {
                double t = (1.0 - progress) / 0.25;
                double smoothT = t * t * (3.0 - 2.0 * t);
                STATE.lastPhaseTag = "§eApproaching";
                return (float) Math.max(0.2, Math.pow(Math.max(0.01, targetSpeed), smoothT));
            }
            STATE.lastPhaseTag = STATE.smoothedSpeed < targetSpeed * 0.92F ? "§aSmooth Accel" : "§bFull Cruise";
            return Math.max(0.01F, targetSpeed);
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneTimerBridge:desiredSpeed", "Failed to compute Baritone desired timer speed", t);
            STATE.lastBaritonePathing = false;
            return 1.0F;
        }
    }

    private static Boolean getBaritoneAllowInventory() {
        if (!BaritoneBridge.isBaritoneLoaded()) return null;
        try {
            return DirectBaritone.getAllowInventory();
        } catch (Throwable t) {
            DiagnosticLog.debugOnce("BaritoneTimerBridge:getAllowInv", "Failed to read Baritone allowInventory", t);
            return null;
        }
    }

    private static void setBaritoneAllowInventorySilent(boolean value) {
        if (!BaritoneBridge.isBaritoneLoaded()) return;
        try {
            DirectBaritone.setAllowInventory(value);
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneTimerBridge:catch-1", "Handled exception in BaritoneTimerBridge", t);
        }
    }

    private static boolean isBaritoneAllowBreakEnabled() {
        if (STATE.tempNoBreakActive) return false;
        if (!BaritoneBridge.isBaritoneLoaded()) return true;
        try {
            return DirectBaritone.isAllowBreakEnabled();
        } catch (Throwable t) {
            DiagnosticLog.debugOnce("BaritoneTimerBridge:allowBreak", "Failed to read Baritone allowBreak", t);
            return true;
        }
    }

    private static void refreshTickPathSnapshot(long stamp) {
        if (STATE.cachedTickPathStamp == stamp) return;
        STATE.cachedTickPathStamp = stamp;
        STATE.cachedTickPathPos = -1;
        STATE.cachedTickPathList = null;
        if (!BaritoneBridge.isBaritoneLoaded()) return;
        try {
            IPathExecutor executor = DirectBaritone.currentExecutor();
            IPath path = executor != null ? executor.getPath() : null;
            if (path == null) return;
            STATE.cachedTickPathPos = executor.getPosition();
            List<? extends BlockPos> list = path.positions();
            if (list != null && !list.isEmpty()) {
                STATE.cachedTickPathList = list;
            }
        } catch (Throwable t) {
            DiagnosticLog.debugOnce("BaritoneTimerBridge:pathSnap", "Failed to snapshot Baritone path", t);
            STATE.cachedTickPathList = null;
            STATE.cachedTickPathPos = -1;
        }
    }

    private static int detectUpcomingBreakDistance(Level level, IPath path, int pos, int lookRange) {
        if (path == null || level == null) {
            return -1;
        }
        try {
            List<? extends BlockPos> list = (STATE.cachedTickPathList != null && STATE.cachedTickPathPos == pos)
                    ? STATE.cachedTickPathList
                    : path.positions();
            if (list == null || list.isEmpty()) {
                return -1;
            }
            return detectUpcomingBreakDistanceFromList(level, list, pos, lookRange);
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneTimerBridge:catch-2", "Handled exception in BaritoneTimerBridge", t);
        }
        return -1;
    }

    private static int detectUpcomingBreakDistanceFromList(Level level, List<? extends BlockPos> list, int pos, int lookRange) {
        int maxCheck = Math.min(list.size() - 1, pos + lookRange);
        for (int idx = Math.max(0, pos); idx <= maxCheck; idx++) {
            BlockPos bp = list.get(idx);
            if (bp != null) {
                STATE.aboveBreakCursor.set(bp.getX(), bp.getY() + 1, bp.getZ());
                if (isCollidableBlock(level, bp, level.getBlockState(bp))
                        || isCollidableBlock(level, STATE.aboveBreakCursor, level.getBlockState(STATE.aboveBreakCursor))) {
                    return idx - pos;
                }
            }
        }
        return -1;
    }

    public static boolean isBaritonePathingNow() {
        long now = System.currentTimeMillis();
        long interval = STATE.cachedPathingActive ? 40L : 100L;
        if (now - STATE.lastPathCheckMs < interval) {
            return STATE.cachedPathingActive;
        }
        STATE.lastPathCheckMs = now;
        if (!BaritoneBridge.isBaritoneLoaded()) {
            STATE.cachedPathingActive = false;
            return false;
        }
        try {
            STATE.cachedPathingActive = DirectBaritone.isPathingOrHasPath();
            return STATE.cachedPathingActive;
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneTimerBridge:pathingNow", "Failed to query Baritone pathing state", t);
            STATE.cachedPathingActive = false;
            return false;
        }
    }

    private static void updatePacketLimitSyncStage(Minecraft mc) {
        if (!BaritoneTimerConfig.isPacketLimitSync()) {
            STATE.packetSyncStage = 0;
            return;
        }
        PacketLimiterModule pl = PacketLimiterModule.getInstance();
        if (pl == null || !pl.isActive() || !pl.isEnforceLimit()
                || (pl.isIgnoreSingleplayer() && mc != null && mc.isLocalServer())) {
            STATE.packetSyncStage = 0;
            return;
        }
        int limit5s = PacketLimiterController.getEffectiveLimitPps();
        if (limit5s <= 0) {
            STATE.packetSyncStage = 0;
            return;
        }
        double ratioWin = PacketLimiterController.get5sAvgPps() / (double) limit5s;
        int burst1s = PacketLimiterController.getEffectiveBurst1sLimitPps();
        double ratio1s = burst1s > 0 ? (PacketLimiterController.getCurrent1sPps() / (double) burst1s) : 0.0;
        double ratio = Math.max(ratioWin, ratio1s);
        int cur = STATE.packetSyncStage;
        // Escalate progressively (aligned with 65%->88% Timer brake): 65% -> shed DoubleMine, 78% -> shed Timer, 85% -> shed PacketMine
        if (ratio >= 0.85) {
            cur = 3;
        } else if (ratio >= 0.78 && cur < 2) {
            cur = 2;
        } else if (ratio >= 0.65 && cur < 1) {
            cur = 1;
        }
        // Recover cleanly with 10% hysteresis gap
        if (cur >= 3 && ratio < 0.75) cur = 2;
        if (cur >= 2 && ratio < 0.68) cur = 1;
        if (cur >= 1 && ratio < 0.55) cur = 0;
        STATE.packetSyncStage = cur;
    }

    private static boolean isAnyPacketMineEnabled() {
        if (STATE.packetSyncStage >= 3) return false;
        boolean doubleOk = STATE.packetSyncStage < 1;
        return BaritoneTimerConfig.isBaritonePacketMine()
                || (doubleOk && (BaritoneTimerConfig.isBaritoneDoubleMine() || BaritoneTimerConfig.isAlwaysDoubleMine()));
    }

    private static boolean isBaritonePacketModeEnabled() {
        if (STATE.packetSyncStage >= 3) return false;
        return BaritoneTimerConfig.isBaritonePacketMine()
                || (STATE.packetSyncStage < 1 && BaritoneTimerConfig.isBaritoneDoubleMine());
    }

    public static boolean isPacketMining(BlockPos pos) {
        if (pos == null || !isAnyPacketMineEnabled()) return false;
        return (STATE.packetMinePos != null && STATE.packetMinePos.equals(pos))
                || (STATE.delayedMinePos != null && STATE.delayedMinePos.equals(pos));
    }

    public static boolean isPacketMineActiveFor(Minecraft mc) {
        if (mc == null || mc.getConnection() == null) return false;
        if (WarehouseSorterCompat.isSorterActive()) return false;
        if (STATE.packetSyncStage >= 3) return false;
        boolean alwaysDoubleOk = STATE.packetSyncStage < 1 && BaritoneTimerConfig.isAlwaysDoubleMine();
        if (isBaritonePathingNow()) {
            return isBaritonePacketModeEnabled() || alwaysDoubleOk;
        }
        return alwaysDoubleOk;
    }

    /**
     * Promotes the current primary block into the server's delayedDestroyPos slot by sending STOP_DESTROY_BLOCK early,
     * allowing a second block to be started concurrently in the primary destroyPos slot (DoubleMine).
     */
    private static boolean promotePrimaryToDelayed(Minecraft mc, long nowMs) {
        if (!STATE.packetMineStarted || STATE.packetMinePos == null || STATE.delayedMinePos != null
                || mc == null || mc.getConnection() == null || mc.level == null) {
            return false;
        }
        BlockState st = mc.level.getBlockState(STATE.packetMinePos);
        if (st.isAir() || st.getDestroySpeed(mc.level, STATE.packetMinePos) < 0.0F) {
            return false;
        }
        mc.getConnection().send(new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, STATE.packetMinePos, STATE.packetMineDir));
        mc.getConnection().send(ServerboundPunchPacket.INSTANCE);

        STATE.delayedMinePos = STATE.packetMinePos;
        STATE.delayedMineStartMs = STATE.packetMineStartMs;
        STATE.delayedMineLastTickMs = nowMs;
        STATE.delayedMineProgress = STATE.packetMineProgress;
        STATE.delayedMineFullAtMs = 0L;

        STATE.clearPrimarySlot();
        return true;
    }

    /**
     * Intercepts vanilla startDestroyBlock / continueDestroyBlock calls:
     * - While Baritone is pathing: active when Baritone PacketMine or Baritone DoubleMine (or Always DoubleMine) is ON.
     * - While player mines manually (Baritone idle): active ONLY when Always-On DoubleMine is ON.
     * - When relevant toggles are OFF: returns false so Baritone / vanilla runs natively with zero packets sent.
     */
    public static boolean tryInterceptVanillaMine(Minecraft mc, BlockPos pos, Direction dir) {
        if (pos == null || mc == null || mc.player == null || mc.level == null || !isPacketMineActiveFor(mc)) {
            return false;
        }
        BlockState state = mc.level.getBlockState(pos);
        if (state.isAir() || state.getDestroySpeed(mc.level, pos) < 0.0F) {
            return false;
        }
        // Let vanilla / Litematica Printer handle insta-breakable blocks natively (1-packet break + immediate client removal)
        if (mc.player.getAbilities().instabuild || state.getDestroyProgress(mc.player, mc.level, pos) >= 1.0F) {
            return false;
        }
        // Skip PacketMine for straight-vertical blocks (directly under feet or above head) during Baritone pathing
        // to avoid server-side falling/jumping desync ghost blocks; let Baritone break them natively.
        if (isBaritonePathingNow() && isVerticalMiningPos(mc, pos)) {
            return false;
        }
        if (STATE.lastFinishedMinePos != null && STATE.lastFinishedMinePos.equals(pos)) {
            return true;
        }
        if (STATE.delayedMinePos != null && STATE.delayedMinePos.equals(pos)) {
            return true; // Already mining in the background delayed slot
        }

        boolean pathingNow = isBaritonePathingNow();
        boolean allowDouble = STATE.packetSyncStage < 1 && (pathingNow
                ? (isBaritonePacketModeEnabled()
                        ? BaritoneTimerConfig.isBaritoneDoubleMine()
                        : BaritoneTimerConfig.isAlwaysDoubleMine())
                : BaritoneTimerConfig.isAlwaysDoubleMine());

        long nowMs = System.currentTimeMillis();
        if (STATE.packetMinePos == null || !STATE.packetMinePos.equals(pos)) {
            if (allowDouble && STATE.packetMineStarted && STATE.packetMinePos != null && STATE.delayedMinePos == null) {
                // Promote previous primary block into delayed background slot instead of aborting it!
                promotePrimaryToDelayed(mc, nowMs);
            } else {
                abortPacketMine(mc);
            }
            STATE.packetMinePos = pos.immutable();
            STATE.packetMineDir = dir != null ? dir : computeBestFace(mc.player.getEyePosition(), STATE.packetMinePos);
            STATE.packetMineProgress = 0.0F;
            STATE.packetMineStarted = false;
            STATE.packetMineStartMs = 0L;
            STATE.packetMineLastTickMs = 0L;
        } else if (dir != null) {
            STATE.packetMineDir = dir;
        }
        // Immediately pump packet-mine step so START/instant-break fires with zero 1-tick delay
        tickPacketMiner(mc, nowMs);
        return true;
    }

    private static boolean isVerticalMiningPos(Minecraft mc, BlockPos pos) {
        if (mc == null || mc.player == null || pos == null) return false;
        BlockPos feet = mc.player.blockPosition();
        return pos.getX() == feet.getX()
                && pos.getZ() == feet.getZ()
                && (pos.getY() < feet.getY() || pos.getY() >= feet.getY() + 2);
    }

    private static Direction computeBestFace(Vec3 eye, BlockPos pos) {
        double dx = eye.x - (pos.getX() + 0.5);
        double dy = eye.y - (pos.getY() + 0.5);
        double dz = eye.z - (pos.getZ() + 0.5);
        double ax = Math.abs(dx), ay = Math.abs(dy), az = Math.abs(dz);
        if (ay >= ax && ay >= az) {
            return dy >= 0.0 ? Direction.UP : Direction.DOWN;
        }
        if (ax >= az) {
            return dx >= 0.0 ? Direction.EAST : Direction.WEST;
        }
        return dz >= 0.0 ? Direction.SOUTH : Direction.NORTH;
    }

    private static void abortPacketMine(Minecraft mc) {
        if (STATE.packetMineStarted && STATE.packetMinePos != null && mc != null && mc.getConnection() != null) {
            if (mc.level != null && !mc.level.getBlockState(STATE.packetMinePos).isAir()) {
                mc.getConnection().send(new ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, STATE.packetMinePos, STATE.packetMineDir));
            }
        }
        STATE.packetMineStarted = false;
        STATE.packetMineStartMs = 0L;
        STATE.packetMineLastTickMs = 0L;
    }

    public static void clearPacketMineState() {
        Minecraft mc = Minecraft.getInstance();
        abortPacketMine(mc);
        STATE.clearPrimarySlot();
        STATE.lastFinishedMinePos = null;
        STATE.lastFinishedMineMs = 0L;
        STATE.clearDelayedSlot();
    }

    public static void clearPacketMineStateIfIdle() {
        Minecraft mc = Minecraft.getInstance();
        if (!isPacketMineActiveFor(mc)) {
            clearPacketMineState();
        }
    }

    public static void onStartDestroyBlock(BlockPos pos, Direction dir) {
        onBreakProgressTick(pos, dir);
    }

    public static void onBreakProgressTick(BlockPos pos, Direction dir) {
        if (pos == null) {
            return;
        }
        if (STATE.lockedBreakPos == null || !STATE.lockedBreakPos.equals(pos)) {
            STATE.lockedBreakPos = pos.immutable();
            STATE.lockedBreakTicks = 0;
        }
    }

    public static void clearVanillaBreakLockOnly() {
        STATE.lockedBreakPos = null;
        STATE.lockedBreakTicks = 0;
        releaseAssistedAttack();
    }

    public static void clearBreakLock() {
        clearPacketMineState();
        STATE.lockedBreakPos = null;
        STATE.lockedBreakTicks = 0;
        STATE.cachedPathingActive = false;
        STATE.lastPathCheckMs = 0L;
        STATE.cachedTickPathList = null;
        STATE.cachedTickPathPos = -1;
        STATE.cachedTickPathStamp = -1L;
        if (STATE.tempAllowInventoryActive) {
            STATE.tempAllowInventoryActive = false;
            setBaritoneAllowInventorySilent(false);
        }
        releaseAssistedAttack();
    }

    private static BlockPos findUpcomingPathBreakBlock(Minecraft mc, double maxDistSq, BlockPos excludePos) {
        if (!isBaritoneAllowBreakEnabled() || !BaritoneBridge.isBaritoneLoaded() || mc.player == null || mc.level == null) {
            return null;
        }
        try {
            List<? extends BlockPos> list = STATE.cachedTickPathList;
            int posIdx = STATE.cachedTickPathPos;
            if (list == null || list.isEmpty() || posIdx < 0) {
                IPathExecutor executor = DirectBaritone.currentExecutor();
                IPath path = executor != null ? executor.getPath() : null;
                if (path == null) return null;
                posIdx = executor.getPosition();
                list = path.positions();
                if (list == null || list.isEmpty()) return null;
            }
            int start = Math.max(0, posIdx);
            int end = Math.min(list.size() - 1, posIdx + 5);
            Vec3 eye = mc.player.getEyePosition();
            for (int i = start; i <= end; i++) {
                BlockPos bp = list.get(i);
                if (bp != null) {
                    BlockPos nextBp = (i + 1 < list.size()) ? list.get(i + 1) : null;
                    boolean ascending = nextBp != null && nextBp.getY() > bp.getY();
                    boolean descending = nextBp != null && nextBp.getY() < bp.getY();
                    BlockPos[] checks;
                    if (ascending) {
                        checks = new BlockPos[]{bp.above(), bp, bp.above(2)};
                    } else if (descending) {
                        checks = new BlockPos[]{bp.above(), bp, nextBp.above(2)};
                    } else {
                        checks = new BlockPos[]{bp.above(), bp};
                    }
                    for (BlockPos c : checks) {
                        if (STATE.lastFinishedMinePos != null && STATE.lastFinishedMinePos.equals(c)) continue;
                        if (STATE.delayedMinePos != null && STATE.delayedMinePos.equals(c)) continue;
                        if (excludePos != null && excludePos.equals(c)) continue;
                        if (isVerticalMiningPos(mc, c)) continue;
                        BlockState st = mc.level.getBlockState(c);
                        if (isCollidableBlock(mc.level, c, st) && st.getDestroySpeed(mc.level, c) >= 0.0F) {
                            if (eye.distanceToSqr(c.getX() + 0.5, c.getY() + 0.5, c.getZ() + 0.5) <= maxDistSq) {
                                return c.immutable();
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("BaritoneTimerBridge:catch-3", "Handled exception in BaritoneTimerBridge", t);
        }
        return null;
    }

    public static void onRender3D(Render3DEvent event) {
        if (!isAnyPacketMineEnabled() || (STATE.packetMinePos == null && STATE.delayedMinePos == null)) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        if (STATE.packetMinePos != null) {
            float threshold = BaritoneTimerConfig.getPacketMineThreshold();
            float p = threshold <= 0.0F ? 1.0F : Math.max(0.05F, Math.min(1.0F, STATE.packetMineProgress / threshold));
            double shrink = (1.0 - p) * 0.25;
            boolean almostDone = p >= 0.85F;
            BlockPos bp = STATE.packetMinePos;
            Color c = almostDone ? PM_COLOR_ALMOST : PM_COLOR_ACTIVE;
            event.renderer.box(
                    bp.getX() + shrink, bp.getY() + shrink, bp.getZ() + shrink,
                    bp.getX() + 1.0 - shrink, bp.getY() + 1.0 - shrink, bp.getZ() + 1.0 - shrink,
                    c, c, ShapeMode.Lines, 0
            );
        }
        if (STATE.delayedMinePos != null) {
            float p = Math.max(0.05F, Math.min(1.0F, STATE.delayedMineProgress));
            double shrink = (1.0 - p) * 0.25;
            boolean almostDone = p >= 0.85F;
            BlockPos bp = STATE.delayedMinePos;
            Color c = almostDone ? DM_COLOR_ALMOST : DM_COLOR_ACTIVE;
            event.renderer.box(
                    bp.getX() + shrink, bp.getY() + shrink, bp.getZ() + shrink,
                    bp.getX() + 1.0 - shrink, bp.getY() + 1.0 - shrink, bp.getZ() + 1.0 - shrink,
                    c, c, ShapeMode.Lines, 0
            );
        }
    }

    public static void releaseAssistedAttack() {
        if (STATE.assistedAttackHeld) {
            STATE.assistedAttackHeld = false;
            Minecraft mc = Minecraft.getInstance();
            if (mc.options != null) {
                mc.options.keyAttack.setDown(false);
            }
        }
    }

    private static boolean isTargetBlockOnBaritonePath(Minecraft mc, BlockPos targetPos) {
        if (targetPos == null || mc.level == null) {
            return false;
        }
        BlockState state = mc.level.getBlockState(targetPos);
        if (!isCollidableBlock(mc.level, targetPos, state) || state.getDestroySpeed(mc.level, targetPos) < 0.0F) {
            return false;
        }
        if (!BaritoneBridge.isBaritoneLoaded()) {
            return false;
        }
        try {
            if (DirectBaritone.isClickLeftForcedDown()) {
                return true;
            }
            List<? extends BlockPos> list = STATE.cachedTickPathList;
            int pos = STATE.cachedTickPathPos;
            if (list == null || list.isEmpty() || pos < 0) {
                IPathExecutor executor = DirectBaritone.currentExecutor();
                IPath path = executor != null ? executor.getPath() : null;
                if (path == null) return false;
                pos = executor.getPosition();
                list = path.positions();
                if (list == null || list.isEmpty()) return false;
            }
            int start = Math.max(0, pos);
            int end = Math.min(list.size() - 1, pos + 2);
            for (int i = start; i <= end; i++) {
                BlockPos bp = list.get(i);
                if (bp != null && (targetPos.equals(bp) || targetPos.equals(bp.above()))) {
                    return true;
                }
            }
        } catch (Throwable t) {
            DiagnosticLog.debugOnce("BaritoneTimerBridge:onPath", "Failed to check if target block is on Baritone path", t);
        }
        return false;
    }

    public static boolean shouldHoldBreakLock(Minecraft mc, BlockPos pos) {
        if (mc == null || mc.player == null || mc.level == null || pos == null) {
            return false;
        }
        if (!BaritoneTimerConfig.isBaritoneBreakAssist() || !isBaritonePathingNow()) {
            return false;
        }
        if (STATE.lockedBreakPos == null || !STATE.lockedBreakPos.equals(pos)) {
            return false;
        }
        if (STATE.lockedBreakTicks > 160) {
            return false;
        }
        BlockState state = mc.level.getBlockState(pos);
        if (state.isAir() || state.getDestroySpeed(mc.level, pos) < 0.0F) {
            return false;
        }
        double reach = Math.max(5.5, mc.player.blockInteractionRange() + 1.0);
        double distSq = mc.player.getEyePosition().distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
        return distSq <= reach * reach;
    }

    private static void finishPacketMineStop(Minecraft mc, BlockPos donePos, Direction doneDir, long nowMs) {
        STATE.clearPrimarySlot();
        STATE.lockedBreakPos = null;
        STATE.lockedBreakTicks = 0;
        STATE.lastFinishedMinePos = donePos;
        STATE.lastFinishedMineMs = nowMs;
        mc.getConnection().send(new ServerboundPlayerActionPacket(
                ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, donePos, doneDir));
        mc.getConnection().send(ServerboundPunchPacket.INSTANCE);
    }

    private static void tickDelayedSlot(Minecraft mc, long nowMs, double maintainReachSq) {
        if (STATE.delayedMinePos == null) return;
        BlockState st = mc.level.getBlockState(STATE.delayedMinePos);
        if (st.isAir()
                || st.getDestroySpeed(mc.level, STATE.delayedMinePos) < 0.0F
                || mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(STATE.delayedMinePos)) > maintainReachSq) {
            STATE.clearDelayedSlot();
            return;
        }
        float step = st.getDestroyProgress(mc.player, mc.level, STATE.delayedMinePos);
        long prevMs = STATE.delayedMineLastTickMs > 0L ? STATE.delayedMineLastTickMs : STATE.delayedMineStartMs;
        double dtServerTicks = Math.min(4.0, Math.max(0.0, (nowMs - prevMs) / 50.0));
        STATE.delayedMineLastTickMs = nowMs;
        if (step > 0.0F && dtServerTicks > 0.0) {
            STATE.delayedMineProgress = (float) Math.min(1.0, STATE.delayedMineProgress + step * dtServerTicks);
        }

        double elapsedServerTicks = Math.max(0.0, (nowMs - STATE.delayedMineStartMs) / 50.0);
        if (STATE.delayedMineProgress >= 1.0F) {
            if (STATE.delayedMineFullAtMs == 0L) {
                STATE.delayedMineFullAtMs = nowMs;
            } else if ((nowMs - STATE.delayedMineFullAtMs) > 350L) {
                STATE.clearDelayedSlot();
            }
        } else if (elapsedServerTicks > 300.0) {
            STATE.clearDelayedSlot();
        }
    }

    private static void tickPacketMiner(Minecraft mc, long nowMs) {
        if (STATE.lastFinishedMinePos != null) {
            if (mc.level.getBlockState(STATE.lastFinishedMinePos).isAir() || (nowMs - STATE.lastFinishedMineMs) > 350L) {
                STATE.lastFinishedMinePos = null;
                STATE.lastFinishedMineMs = 0L;
            }
        }

        if (mc.getConnection() == null) {
            clearPacketMineState();
            return;
        }

        boolean pathing = isBaritonePathingNow();
        boolean baritoneAutoMine = pathing && isBaritonePacketModeEnabled();
        boolean baritoneDouble = pathing && BaritoneTimerConfig.isBaritoneDoubleMine();
        boolean manualDouble = BaritoneTimerConfig.isAlwaysDoubleMine();

        if (!baritoneAutoMine && !manualDouble) {
            clearPacketMineState();
            return;
        }

        double baseReach = mc.player.blockInteractionRange();
        double acquireReach = Math.max(4.5, baseReach + 0.3);
        double maintainReach = acquireReach + 0.5;
        double acquireReachSq = acquireReach * acquireReach;
        double maintainReachSq = maintainReach * maintainReach;
        float threshold = BaritoneTimerConfig.getPacketMineThreshold();

        // Always update the background delayed slot first
        tickDelayedSlot(mc, nowMs, maintainReachSq);

        // Allow up to 4 zero-gap chained steps per tick
        for (int chain = 0; chain < 4; chain++) {
            if (STATE.packetMinePos == null) {
                if (!baritoneAutoMine) {
                    return; // Manual Always-On DoubleMine only mines blocks the player clicks
                }
                BlockPos nextBlock = findUpcomingPathBreakBlock(mc, acquireReachSq, null);
                if (nextBlock == null) {
                    return;
                }
                STATE.packetMinePos = nextBlock;
                STATE.packetMineDir = computeBestFace(mc.player.getEyePosition(), nextBlock);
                STATE.packetMineProgress = 0.0F;
                STATE.packetMineStarted = false;
                STATE.packetMineStartMs = 0L;
            }

            BlockState pmState = mc.level.getBlockState(STATE.packetMinePos);
            if (pmState.isAir()
                    || pmState.getDestroySpeed(mc.level, STATE.packetMinePos) < 0.0F
                    || mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(STATE.packetMinePos)) > maintainReachSq) {
                abortPacketMine(mc);
                STATE.packetMinePos = null;
                STATE.packetMineProgress = 0.0F;
                continue;
            }

            float step = pmState.getDestroyProgress(mc.player, mc.level, STATE.packetMinePos);
            if (!STATE.packetMineStarted) {
                STATE.packetMineDir = computeBestFace(mc.player.getEyePosition(), STATE.packetMinePos);
                mc.getConnection().send(new ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, STATE.packetMinePos, STATE.packetMineDir));
                mc.getConnection().send(ServerboundPunchPacket.INSTANCE);
                STATE.packetMineStarted = true;
                STATE.packetMineStartMs = nowMs;
                STATE.packetMineLastTickMs = nowMs;

                if (mc.player.getAbilities().instabuild || step >= 1.0F) {
                    BlockPos instaPos = STATE.packetMinePos;
                    STATE.lastFinishedMinePos = instaPos;
                    STATE.lastFinishedMineMs = nowMs;
                    STATE.clearPrimarySlot();
                    STATE.lockedBreakPos = null;
                    STATE.lockedBreakTicks = 0;
                    continue;
                } else if (step > 0.0F && (threshold <= 0.0F || step >= threshold)) {
                    finishPacketMineStop(mc, STATE.packetMinePos, STATE.packetMineDir, nowMs);
                    continue;
                }
                STATE.packetMineProgress = step;

                // Baritone DoubleMine: immediately promote 1st block to delayed slot and start 2nd path block in primary!
                if (baritoneDouble && STATE.delayedMinePos == null) {
                    BlockPos secondBlock = findUpcomingPathBreakBlock(mc, acquireReachSq, STATE.packetMinePos);
                    if (secondBlock != null) {
                        promotePrimaryToDelayed(mc, nowMs);
                        STATE.packetMinePos = secondBlock;
                        STATE.packetMineDir = computeBestFace(mc.player.getEyePosition(), secondBlock);
                        continue; // Immediately START the 2nd block in the same tick!
                    }
                }
                return;
            } else {
                long prevMs = STATE.packetMineLastTickMs > 0L ? STATE.packetMineLastTickMs : STATE.packetMineStartMs;
                double dtServerTicks = Math.min(4.0, Math.max(0.0, (nowMs - prevMs) / 50.0));
                STATE.packetMineLastTickMs = nowMs;
                if (step > 0.0F && dtServerTicks > 0.0) {
                    STATE.packetMineProgress = (float) Math.min(1.0, STATE.packetMineProgress + step * dtServerTicks);
                }
                double elapsedServerTicks = Math.max(0.0, (nowMs - STATE.packetMineStartMs) / 50.0);
                if (step > 0.0F && STATE.packetMineProgress >= threshold) {
                    finishPacketMineStop(mc, STATE.packetMinePos, STATE.packetMineDir, nowMs);
                    continue;
                } else if (baritoneDouble && STATE.delayedMinePos == null && STATE.packetMineProgress < threshold * 0.85F) {
                    // If delayed slot just freed up while primary is still mining, promote primary and grab next block!
                    BlockPos secondBlock = findUpcomingPathBreakBlock(mc, acquireReachSq, STATE.packetMinePos);
                    if (secondBlock != null) {
                        promotePrimaryToDelayed(mc, nowMs);
                        STATE.packetMinePos = secondBlock;
                        STATE.packetMineDir = computeBestFace(mc.player.getEyePosition(), secondBlock);
                        continue;
                    }
                } else if (elapsedServerTicks > 300.0) {
                    abortPacketMine(mc);
                    STATE.packetMinePos = null;
                    STATE.packetMineProgress = 0.0F;
                }
                return;
            }
        }
    }

    public static void onClientTick() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            clearBreakLock();
            return;
        }

        long nowMs = System.currentTimeMillis();
        updatePacketLimitSyncStage(mc);
        syncPathingAndInventoryState(nowMs);
        updateTimerSpeedState(mc, isCloseToPacketMineTarget(mc));
        tickTempNoBreakRestore(nowMs);
        tickPacketMinerIfEnabled(mc, nowMs);
        tickBreakAssist(mc);
        renderTimerActionBarHints();
    }

    private static void syncPathingAndInventoryState(long nowMs) {
        if (isBaritonePathingNow()) {
            refreshTickPathSnapshot(nowMs);
            STATE.idleInventorySynced = false;
            if (!WarehouseSorterCompat.isSorterActive()
                    && BaritoneTimerConfig.isAutoAllowInventory()
                    && !STATE.tempAllowInventoryActive
                    && Boolean.FALSE.equals(getBaritoneAllowInventory())) {
                setBaritoneAllowInventorySilent(true);
                STATE.tempAllowInventoryActive = true;
            }
        } else {
            STATE.cachedTickPathList = null;
            STATE.cachedTickPathPos = -1;
            if (STATE.tempAllowInventoryActive
                    || (!STATE.idleInventorySynced && BaritoneTimerConfig.isAutoAllowInventory() && Boolean.TRUE.equals(getBaritoneAllowInventory()))) {
                STATE.tempAllowInventoryActive = false;
                setBaritoneAllowInventorySilent(false);
            }
            STATE.idleInventorySynced = true;
        }
    }

    private static boolean isCloseToPacketMineTarget(Minecraft mc) {
        if (!isAnyPacketMineEnabled() || (STATE.packetMinePos == null && STATE.delayedMinePos == null)) {
            return false;
        }
        Vec3 eye = mc.player.getEyePosition();
        final double closeSq = 2.6 * 2.6;
        if (STATE.packetMinePos != null && eye.distanceToSqr(Vec3.atCenterOf(STATE.packetMinePos)) <= closeSq) {
            return true;
        }
        return STATE.delayedMinePos != null && eye.distanceToSqr(Vec3.atCenterOf(STATE.delayedMinePos)) <= closeSq;
    }

    private static void updateTimerSpeedState(Minecraft mc, boolean closePacketMine) {
        boolean autoTimerOn = BaritoneTimerConfig.isBaritoneAutoTimer() && STATE.packetSyncStage < 2;
        boolean elytraTimerOn = BaritoneTimerConfig.isElytraAutoTimer() && STATE.packetSyncStage < 2;
        boolean baritoneElytraFlying = mc.player.isFallFlying() && elytraActiveSupplier.getAsBoolean();
        boolean eatingOrDrinking = mc.player.isUsingItem()
                && (mc.player.getUseItem().getUseAnimation() == ItemUseAnimation.EAT
                || mc.player.getUseItem().getUseAnimation() == ItemUseAnimation.DRINK);

        if (WarehouseSorterCompat.isSorterActive()) {
            STATE.lastElytraTimerActive = false;
            STATE.cachedInstantOne = true;
            STATE.cachedDesiredSpeed = 1.0F;
            STATE.lastPhaseTag = "§eSorter 1.0x";
        } else if (mc.player.isFallFlying()) {
            STATE.lastBaritonePathing = false;
            if (elytraTimerOn && baritoneElytraFlying) {
                STATE.lastElytraTimerActive = true;
                if (eatingOrDrinking) {
                    STATE.cachedInstantOne = true;
                    STATE.cachedDesiredSpeed = 1.0F;
                    STATE.lastPhaseTag = "§eEating";
                } else if (elytraLandingPredicate.test(mc)) {
                    STATE.cachedInstantOne = false;
                    STATE.cachedDesiredSpeed = 1.0F;
                    STATE.lastPhaseTag = "§eLanding";
                } else {
                    float targetElytra = BaritoneTimerConfig.getElytraTimerSpeed();
                    STATE.cachedInstantOne = false;
                    STATE.cachedDesiredSpeed = targetElytra;
                    STATE.lastPhaseTag = STATE.smoothedSpeed < targetElytra * 0.92F ? "§aElytra Accel" : "§bElytra Cruise";
                }
            } else {
                STATE.lastElytraTimerActive = false;
                STATE.cachedInstantOne = true;
                STATE.cachedDesiredSpeed = 1.0F;
                STATE.lastPhaseTag = "§eElytra 1.0x";
            }
        } else if (!autoTimerOn) {
            STATE.lastElytraTimerActive = false;
            STATE.cachedInstantOne = false;
            STATE.cachedDesiredSpeed = 1.0F;
            STATE.lastBaritonePathing = false;
        } else if ((mc.gameMode != null && mc.gameMode.isDestroying()) || closePacketMine) {
            STATE.lastElytraTimerActive = false;
            STATE.cachedInstantOne = true;
            STATE.cachedDesiredSpeed = 1.0F;
            STATE.lastPhaseTag = "§cMining";
        } else if (eatingOrDrinking) {
            STATE.cachedInstantOne = true;
            STATE.cachedDesiredSpeed = 1.0F;
            STATE.lastPhaseTag = "§eEating";
        } else {
            STATE.lastElytraTimerActive = false;
            float desired = computeBaritoneDesiredSpeed(mc.level, BaritoneTimerConfig.getBaritoneTimerSpeed());
            if (desired < 0.0F) {
                STATE.cachedInstantOne = true;
                STATE.cachedDesiredSpeed = 1.0F;
            } else {
                STATE.cachedInstantOne = false;
                STATE.cachedDesiredSpeed = desired;
            }
        }
    }

    private static void tickTempNoBreakRestore(long nowMs) {
        if (STATE.tempNoBreakActive && (nowMs - STATE.tempNoBreakArmedAtMs) > 1500L && !isBaritonePathingNow()) {
            STATE.tempNoBreakActive = false;
            executeBaritoneCommand("set allowBreak true");
            executeBaritoneCommand("set allowPlace true");
            sendChat("§7[Baritone] Temporary V-key pathing finished; restored allowBreak and allowPlace.");
        }
    }

    private static void tickPacketMinerIfEnabled(Minecraft mc, long nowMs) {
        if (isAnyPacketMineEnabled()) {
            tickPacketMiner(mc, nowMs);
        } else if (STATE.packetMinePos != null || STATE.packetMineStarted || STATE.delayedMinePos != null) {
            clearPacketMineState();
        }
    }

    private static void tickBreakAssist(Minecraft mc) {
        boolean holdViaCrosshair = BaritoneTimerConfig.isBaritoneBreakAssist()
                && mc.gui.screen() == null
                && !isFreecamActive()
                && isBaritonePathingNow()
                && mc.hitResult instanceof BlockHitResult bhr
                && bhr.getType() == HitResult.Type.BLOCK
                && !isPacketMining(bhr.getBlockPos())
                && isTargetBlockOnBaritonePath(mc, bhr.getBlockPos());
        boolean holdViaLock = BaritoneTimerConfig.isBaritoneBreakAssist()
                && mc.gui.screen() == null
                && !isFreecamActive()
                && STATE.lockedBreakPos != null
                && !isPacketMining(STATE.lockedBreakPos)
                && shouldHoldBreakLock(mc, STATE.lockedBreakPos)
                && mc.gameMode != null
                && mc.gameMode.isDestroying();

        if (holdViaCrosshair || holdViaLock) {
            if (holdViaCrosshair && mc.hitResult instanceof BlockHitResult bhr2) {
                onBreakProgressTick(bhr2.getBlockPos(), bhr2.getDirection());
            }
            mc.options.keyAttack.setDown(true);
            STATE.assistedAttackHeld = true;
            if (mc.gameMode != null && mc.gameMode.isDestroying()) {
                STATE.lockedBreakTicks++;
            }
        } else {
            releaseAssistedAttack();
            if (STATE.lockedBreakPos != null && (mc.gameMode == null || !mc.gameMode.isDestroying())) {
                STATE.lockedBreakPos = null;
                STATE.lockedBreakTicks = 0;
            }
        }
    }

    private static void renderTimerActionBarHints() {
        if (showHints && BaritoneTimerConfig.isElytraAutoTimer() && STATE.lastElytraTimerActive) {
            String msg = String.format("§d[Elytra Timer] §fSpeed: §a%.2fx §7(Target %.1fx) %s",
                    STATE.smoothedSpeed, BaritoneTimerConfig.getElytraTimerSpeed(), STATE.lastPhaseTag);
            sendActionBar(msg);
        } else if (showHints && BaritoneTimerConfig.isBaritoneAutoTimer() && STATE.lastBaritonePathing) {
            int pct = Math.max(0, STATE.lastProgressPct);
            String msg = String.format("§b[Auto Timer] §fProgress: §e%d%% §7| §fSpeed: §a%.2fx §7(Target %.1fx) %s",
                    pct, STATE.smoothedSpeed, BaritoneTimerConfig.getBaritoneTimerSpeed(), STATE.lastPhaseTag);
            sendActionBar(msg);
        }
    }
}
