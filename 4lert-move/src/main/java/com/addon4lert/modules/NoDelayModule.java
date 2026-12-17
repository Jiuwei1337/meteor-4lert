package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;

public class NoDelayModule extends Module {
    private static volatile boolean jumpDelayActive = false;
    private static volatile boolean breakDelayActive = false;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Boolean> noJumpDelay = sgGeneral.add(new BoolSetting.Builder()
            .name("no-jump-delay")
            .description("Removes the 10-tick cooldown between consecutive jumps.")
            .defaultValue(true)
            .onChanged(v -> jumpDelayActive = isActive() && v)
            .build());

    private final Setting<Boolean> noBreakDelay = sgGeneral.add(new BoolSetting.Builder()
            .name("no-break-delay")
            .description("Removes the 5-tick cooldown between breaking consecutive blocks.")
            .defaultValue(true)
            .onChanged(v -> breakDelayActive = isActive() && v)
            .build());

    public NoDelayModule() {
        super(Addon4lert.CATEGORY_PLUS, "no-delay",
                "Removes jump cooldown and block-break cooldown.");
    }

    public static boolean isNoJumpDelayActive() { return jumpDelayActive; }
    public static boolean isNoBreakDelayActive() { return breakDelayActive; }

    @Override
    public void onActivate() {
        jumpDelayActive = noJumpDelay.get();
        breakDelayActive = noBreakDelay.get();
    }

    @Override
    public void onDeactivate() {
        jumpDelayActive = false;
        breakDelayActive = false;
    }
}
