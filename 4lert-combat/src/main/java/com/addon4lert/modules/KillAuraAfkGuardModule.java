package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.util.KillAuraOverrideCoordinator;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.util.Mth;

public class KillAuraAfkGuardModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Boolean> afkGuard = sgGeneral.add(new BoolSetting.Builder()
            .name("afk-guard")
            .description("Automatically enable KillAura auto-attack and 360-deg FOV when you are idle (AFK).")
            .defaultValue(true)
            .build());

    private final Setting<Integer> afkTimeoutSeconds = sgGeneral.add(new IntSetting.Builder()
            .name("afk-timeout-seconds")
            .description("Seconds without movement or input before AFK auto-attack activates (default 60s = 1 min).")
            .defaultValue(60)
            .range(5, 600)
            .sliderRange(10, 300)
            .visible(afkGuard::get)
            .build());

    private final Setting<Double> afkLookThreshold = sgGeneral.add(new DoubleSetting.Builder()
            .name("afk-look-threshold")
            .description("Camera rotation angle (degrees) required to cancel AFK (ignores small accidental mouse bumps).")
            .defaultValue(25.0)
            .range(5.0, 90.0)
            .sliderRange(5.0, 60.0)
            .visible(afkGuard::get)
            .build());

    private final Setting<Boolean> afk360Fov = sgGeneral.add(new BoolSetting.Builder()
            .name("afk-360-fov")
            .description("Disable FOV limit (360-deg attack) while AFK.")
            .defaultValue(true)
            .visible(afkGuard::get)
            .build());

    private final Setting<Boolean> afkAutoSwitch = sgGeneral.add(new BoolSetting.Builder()
            .name("afk-auto-switch")
            .description("Enable KillAura's Auto Switch while AFK.")
            .defaultValue(true)
            .visible(afkGuard::get)
            .build());

    private final Setting<Boolean> afkEnableKillAura = sgGeneral.add(new BoolSetting.Builder()
            .name("afk-enable-killaura")
            .description("Also turn on KillAura while AFK if it was off, then turn it back off when you return.")
            .defaultValue(false)
            .visible(afkGuard::get)
            .build());

    private final Setting<Boolean> afkDisableOnlyOnLook = sgGeneral.add(new BoolSetting.Builder()
            .name("afk-disable-only-on-look")
            .description("Also temporarily disable KillAura's Only On Look while AFK.")
            .defaultValue(false)
            .visible(afkGuard::get)
            .build());

    private final Setting<Boolean> ignoreWhileAutoClicker = sgGeneral.add(new BoolSetting.Builder()
            .name("ignore-while-auto-clicker")
            .description("Do not trigger AFK Guard while Meteor's Auto Clicker module is active.")
            .defaultValue(true)
            .visible(afkGuard::get)
            .build());

    private boolean afkActive = false;
    private long lastActivityMs = 0L;
    private float anchorYaw = Float.NaN;
    private float anchorPitch = Float.NaN;
    private Module cachedAutoClicker;

    public KillAuraAfkGuardModule() {
        super(Addon4lert.CATEGORY_PLUS, "killaura-afk-guard",
                "Automatically enables KillAura 360-deg auto-attack and Auto Switch when idle (AFK).");
    }

    private void resetRuntimeState() {
        afkActive = false;
        lastActivityMs = System.currentTimeMillis();
        anchorYaw = Float.NaN;
        anchorPitch = Float.NaN;
    }

    @Override
    public void onActivate() {
        resetRuntimeState();
    }

    @Override
    public void onDeactivate() {
        resetRuntimeState();
        KillAuraOverrideCoordinator.updateAfk(false, false, false, false, false);
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        resetRuntimeState();
        KillAuraOverrideCoordinator.updateAfk(false, false, false, false, false);
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null) return;

        long nowMs = System.currentTimeMillis();
        if (KillAuraOverrideCoordinator.isBaritoneOverrideActive() || (ignoreWhileAutoClicker.get() && isAutoClickerActive())) {
            lastActivityMs = nowMs;
            afkActive = false;
        } else if (afkGuard.get()) {
            if (detectUserActivity()) {
                lastActivityMs = nowMs;
                if (afkActive) {
                    afkActive = false;
                    info("Detected movement — AFK 360° auto-attack disabled.");
                }
            } else if (!afkActive) {
                long idleMs = nowMs - lastActivityMs;
                if (idleMs >= afkTimeoutSeconds.get() * 1000L) {
                    afkActive = true;
                    info("Idle for %ds — AFK auto-attack & 360° FOV enabled.", afkTimeoutSeconds.get());
                }
            }
        } else {
            afkActive = false;
            lastActivityMs = nowMs;
        }

        KillAuraOverrideCoordinator.updateAfk(
                afkActive,
                afk360Fov.get(),
                afkAutoSwitch.get(),
                afkEnableKillAura.get(),
                afkDisableOnlyOnLook.get()
        );
    }

    private boolean detectUserActivity() {
        if (mc == null || mc.player == null || mc.options == null) return false;

        boolean walked = mc.options.keyUp.isDown()
                || mc.options.keyDown.isDown()
                || mc.options.keyLeft.isDown()
                || mc.options.keyRight.isDown()
                || mc.options.keyJump.isDown()
                || mc.options.keyShift.isDown()
                || (mc.player.input != null && mc.player.input.getMoveVector().lengthSquared() > 1.0E-4F);

        float curYaw = mc.player.getYRot();
        float curPitch = mc.player.getXRot();
        if (Float.isNaN(anchorYaw) || Float.isNaN(anchorPitch)) {
            anchorYaw = curYaw;
            anchorPitch = curPitch;
            return walked;
        }

        double lookThreshold = afkLookThreshold.get();
        float yawDelta = Math.abs(Mth.wrapDegrees(curYaw - anchorYaw));
        float pitchDelta = Math.abs(curPitch - anchorPitch);
        boolean largeTurn = yawDelta >= lookThreshold || pitchDelta >= lookThreshold;

        if (walked || largeTurn) {
            anchorYaw = curYaw;
            anchorPitch = curPitch;
            return true;
        }
        return false;
    }

    private boolean isAutoClickerActive() {
        Module ac = cachedAutoClicker;
        if (ac == null) {
            Modules modules = Modules.get();
            if (modules == null) return false;
            ac = modules.get("auto-clicker");
            cachedAutoClicker = ac;
        }
        return ac != null && ac.isActive();
    }

    @Override
    public String getInfoString() {
        return afkActive ? (afk360Fov.get() ? "AFK 360°" : "AFK") : null;
    }
}
