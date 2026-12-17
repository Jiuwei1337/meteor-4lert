package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.packetlimit.PacketLimiterController;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;

public class PacketLimiterModule extends Module {
    public enum KickFilter {
        Smart,
        KeywordOnly,
        AnyServerKick
    }

    public enum LimitMode {
        Drop,
        Queue
    }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgLimits = settings.createGroup("Rate Limits (Sliders)");
    private final SettingGroup sgDetect = settings.createGroup("Kick Detection & Narrowing");
    private final SettingGroup sgThrottle = settings.createGroup("Packet Throttling");

    private final Setting<Boolean> enforceLimit = sgGeneral.add(new BoolSetting.Builder()
            .name("enforce-limit")
            .description("Limit overall outgoing packets using the sliding average window and 1s burst sliders.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> autoDetectKick = sgGeneral.add(new BoolSetting.Builder()
            .name("auto-detect-kick")
            .description("Record peak PPS when kicked by the server and narrow the auto-learned limit on repeat kicks.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> perServerProfile = sgGeneral.add(new BoolSetting.Builder()
            .name("per-server-profile")
            .description("Save and narrow auto-learned packet limits separately for each server IP.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> ignoreSingleplayer = sgGeneral.add(new BoolSetting.Builder()
            .name("ignore-singleplayer")
            .description("Disable kick detection and packet throttling in singleplayer worlds.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> showNotifications = sgGeneral.add(new BoolSetting.Builder()
            .name("show-notifications")
            .description("Show a chat summary on rejoin after a kick limit was detected or narrowed.")
            .defaultValue(true)
            .build());

    private final Setting<Integer> avgWindowSeconds = sgLimits.add(new IntSetting.Builder()
            .name("avg-window-seconds")
            .description("Sliding average window in seconds (Paper packet-limiter default is 7s).")
            .defaultValue(7)
            .range(1, 15)
            .sliderRange(1, 10)
            .build());

    private final Setting<Integer> avg5sLimitPps = sgLimits.add(new IntSetting.Builder()
            .name("avg-5s-limit-pps")
            .description("Max sustained average PPS over the configured window (0 = use auto-learned limit).")
            .defaultValue(199)
            .range(0, 2000)
            .sliderRange(0, 500)
            .onChanged(PacketLimiterController::onSliderLimitChanged)
            .build());

    private final Setting<Integer> burst1sLimitPps = sgLimits.add(new IntSetting.Builder()
            .name("burst-1s-limit-pps")
            .description("Max 1-second burst PPS (slider starts at 199). Allowed briefly while the window average is under limit.")
            .defaultValue(350)
            .range(199, 2000)
            .sliderRange(199, 600)
            .build());

    private final Setting<KickFilter> kickFilter = sgDetect.add(new EnumSetting.Builder<KickFilter>()
            .name("kick-filter")
            .description("Smart ignores restarts/bans/timeouts; KeywordOnly requires packet/spam keywords; AnyServerKick records all.")
            .defaultValue(KickFilter.KeywordOnly)
            .build());

    private final Setting<Integer> minDetectPps = sgDetect.add(new IntSetting.Builder()
            .name("min-detect-pps")
            .description("Minimum recent peak PPS required to classify a disconnect as a packet-rate kick.")
            .defaultValue(120)
            .range(5, 500)
            .sliderRange(10, 200)
            .build());

    private final Setting<Integer> safetyMarginPct = sgDetect.add(new IntSetting.Builder()
            .name("safety-margin-pct")
            .description("Percentage below the lowest observed kick PPS to set as the safe limit.")
            .defaultValue(10)
            .range(1, 40)
            .sliderRange(1, 30)
            .build());

    private final Setting<Integer> stepDownPct = sgDetect.add(new IntSetting.Builder()
            .name("step-down-pct")
            .description("Minimum percentage reduction applied each time you are kicked again.")
            .defaultValue(10)
            .range(2, 35)
            .sliderRange(2, 25)
            .build());

    private final Setting<Integer> minLimitFloor = sgDetect.add(new IntSetting.Builder()
            .name("min-limit-floor")
            .description("Lowest PPS cap that automatic narrowing can shrink down to.")
            .defaultValue(20)
            .range(5, 200)
            .sliderRange(10, 100)
            .build());

    private final Setting<LimitMode> limitMode = sgThrottle.add(new EnumSetting.Builder<LimitMode>()
            .name("limit-mode")
            .description("Drop (safest) discards excess action packets; Queue buffers non-movement actions briefly (<=250ms).")
            .defaultValue(LimitMode.Drop)
            .build());

    private final Setting<Boolean> smoothBurst = sgThrottle.add(new BoolSetting.Builder()
            .name("smooth-burst")
            .description("Cap per-tick burst to 20% of the 1s burst limit. Turn off if normal actions feel throttled.")
            .defaultValue(false)
            .build());

    private final Setting<Boolean> throttleMovement = sgThrottle.add(new BoolSetting.Builder()
            .name("throttle-movement")
            .description("Also drop excess MovePlayer packets when over limit (OFF by default to prevent invalid-packet kicks).")
            .defaultValue(false)
            .build());

    private final Setting<Boolean> grimTickEndFraming = sgThrottle.add(new BoolSetting.Builder()
            .name("grim-tick-end-framing")
            .description("Inject ClientTickEnd between same-tick MovePlayer packets (REQUIRED on MC/Paper 26.3+ and Grim to prevent invalid_player_movement kicks).")
            .defaultValue(true)
            .build());

    private final Setting<Integer> maxQueueSize = sgThrottle.add(new IntSetting.Builder()
            .name("max-queue-size")
            .description("Maximum buffered action packets in Queue mode before dropping overflow.")
            .defaultValue(64)
            .range(8, 512)
            .sliderRange(16, 256)
            .visible(() -> limitMode.get() == LimitMode.Queue)
            .build());

    private static volatile PacketLimiterModule cachedInstance;

    public PacketLimiterModule() {
        super(Addon4lert.CATEGORY_PLUS, "packet-limiter",
                "Dual-window packet limiter (configurable average window + 1s burst) with auto kick detection & Paper 26.3 tick-end framing.");
        cachedInstance = this;
    }

    public static PacketLimiterModule getInstance() {
        PacketLimiterModule inst = cachedInstance;
        if (inst != null) return inst;
        Modules modules = Modules.get();
        inst = modules == null ? null : modules.get(PacketLimiterModule.class);
        if (inst != null) cachedInstance = inst;
        return inst;
    }

    @Override
    public void onActivate() {
        PacketLimiterController.ensureLoaded();
    }

    @Override
    public void onDeactivate() {
        PacketLimiterController.clearQueue();
    }

    @Override
    public String getInfoString() {
        int cur1s = PacketLimiterController.getCurrent1sPps();
        int avg5s = (int) Math.round(PacketLimiterController.get5sAvgPps());
        int limit5s = PacketLimiterController.getEffectiveLimitPps();
        int burst1s = PacketLimiterController.getEffectiveBurst1sLimitPps();
        int queued = PacketLimiterController.getQueueSize();
        if (limit5s > 0) {
            int winSec = PacketLimiterController.getAvgWindowSeconds();
            String base = "1s:" + cur1s + "/" + burst1s + " " + winSec + "s:" + avg5s + "/" + limit5s;
            return queued > 0 ? base + " Q:" + queued : base;
        }
        return cur1s + " pps (auto)";
    }

    public boolean isEnforceLimit() { return enforceLimit.get(); }
    public boolean isAutoDetectKick() { return autoDetectKick.get(); }
    public boolean isPerServerProfile() { return perServerProfile.get(); }
    public boolean isIgnoreSingleplayer() { return ignoreSingleplayer.get(); }
    public boolean isShowNotifications() { return showNotifications.get(); }
    public int getAvgWindowSeconds() { return avgWindowSeconds.get(); }
    public int getAvg5sLimitPps() { return avg5sLimitPps.get(); }
    public int getBurst1sLimitPps() { return burst1sLimitPps.get(); }
    public KickFilter getKickFilter() { return kickFilter.get(); }
    public int getMinDetectPps() { return minDetectPps.get(); }
    public int getSafetyMarginPct() { return safetyMarginPct.get(); }
    public int getStepDownPct() { return stepDownPct.get(); }
    public int getMinLimitFloor() { return minLimitFloor.get(); }
    public LimitMode getLimitMode() { return limitMode.get(); }
    public boolean isSmoothBurst() { return smoothBurst.get(); }
    public boolean isThrottleMovement() { return throttleMovement.get(); }
    public boolean isGrimTickEndFraming() { return grimTickEndFraming.get(); }
    public int getMaxQueueSize() { return maxQueueSize.get(); }
}
