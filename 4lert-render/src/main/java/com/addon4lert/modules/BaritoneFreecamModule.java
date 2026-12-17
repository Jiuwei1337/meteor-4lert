package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.freecam.FreecamController;
import meteordevelopment.meteorclient.events.render.Render2DEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import meteordevelopment.orbit.EventHandler;
import com.mojang.blaze3d.platform.InputConstants;

public class BaritoneFreecamModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Keybind> freecamToggleKey = sgGeneral.add(new KeybindSetting.Builder()
            .name("freecam-toggle-key")
            .description("Hotkey to toggle Baritone Freecam anytime (LMB: Goto, V: No-Break Goto, RMB: Cancel, Scroll: Speed).")
            .defaultValue(Keybind.none())
            .build());

    private final Setting<Double> flySpeed = sgGeneral.add(new DoubleSetting.Builder()
            .name("fly-speed")
            .description("Camera fly speed (also adjustable via mouse wheel while active).")
            .defaultValue(0.8)
            .range(0.2, 5.0)
            .sliderRange(0.2, 5.0)
            .onChanged(FreecamController::setFlySpeed)
            .build());

    private final Setting<Boolean> noBreakAllowPlace = sgGeneral.add(new BoolSetting.Builder()
            .name("no-break-allow-place")
            .description("Allow Baritone to place blocks when using No-Break Goto.")
            .defaultValue(false)
            .onChanged(FreecamController::setNoBreakAllowPlace)
            .build());

    private final Setting<Keybind> noBreakKey = sgGeneral.add(new KeybindSetting.Builder()
            .name("no-break-goto-key")
            .description("Press while in Freecam to set a Baritone No-Break #goto at the aimed block.")
            .defaultValue(Keybind.fromKey(InputConstants.KEY_V))
            .build());

    private final Setting<Boolean> freecamShowHud = sgGeneral.add(new BoolSetting.Builder()
            .name("freecam-show-hud")
            .description("Display top crosshair target coordinates and distance HUD in Freecam.")
            .defaultValue(false)
            .onChanged(FreecamController::setShowHud)
            .build());

    private final Setting<Boolean> freecamChatHints = sgGeneral.add(new BoolSetting.Builder()
            .name("freecam-chat-hints")
            .description("Show keybind hint message in chat when enabling Baritone Freecam.")
            .defaultValue(false)
            .onChanged(FreecamController::setShowChatHints)
            .build());

    private boolean prevFreecamKeyDown = false;
    private boolean prevNoBreakDown = false;

    public BaritoneFreecamModule() {
        super(Addon4lert.CATEGORY_PLUS, "freecam+",
                "Freecam with Baritone click-to-goto and no-break goto (toggle via module or hotkey).");
    }

    private void enableFreecam() {
        FreecamController.setFlySpeed(flySpeed.get());
        FreecamController.setNoBreakAllowPlace(noBreakAllowPlace.get());
        FreecamController.setShowHud(freecamShowHud.get());
        FreecamController.setShowChatHints(freecamChatHints.get());
        prevNoBreakDown = false;
        FreecamController.enable();
    }

    public static void pollGlobalKeybindsStatic() {
        Modules modules = Modules.get();
        if (modules == null) return;
        BaritoneFreecamModule mod = modules.get(BaritoneFreecamModule.class);
        if (mod != null) {
            mod.pollGlobalKeybinds();
        }
    }

    private void pollGlobalKeybinds() {
        if (mc == null || mc.player == null || mc.level == null) {
            prevFreecamKeyDown = false;
            prevNoBreakDown = false;
            return;
        }
        boolean noScreen = mc.gui.screen() == null;

        Keybind fcKb = freecamToggleKey.get();
        boolean fcDown = noScreen && fcKb != null && fcKb.isSet() && fcKb.isPressed();
        if (fcDown && !prevFreecamKeyDown) {
            toggle();
        }
        prevFreecamKeyDown = fcDown;

        if (FreecamController.isActive()) {
            if (Math.abs(flySpeed.get() - FreecamController.getFlySpeed()) > 0.05) {
                flySpeed.set(FreecamController.getFlySpeed());
            }
            Keybind nbKb = noBreakKey.get();
            boolean nbDown = noScreen && nbKb != null && nbKb.isSet() && nbKb.isPressed();
            if (nbDown && !prevNoBreakDown) {
                FreecamController.triggerGotoFromCam(false);
            }
            prevNoBreakDown = nbDown;
        } else {
            prevNoBreakDown = false;
        }
    }

    @Override
    public void onActivate() {
        if (!FreecamController.isActive()) {
            enableFreecam();
        }
    }

    @Override
    public void onDeactivate() {
        prevNoBreakDown = false;
        if (FreecamController.isActive()) {
            FreecamController.disable();
        }
    }

    @EventHandler
    private void onRender2D(Render2DEvent event) {
        if (FreecamController.isActive()) {
            FreecamController.onRender2D(event.graphics);
        }
    }
}
