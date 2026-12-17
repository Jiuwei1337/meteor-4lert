package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.baritone.BaritoneControlScreen;
import meteordevelopment.meteorclient.gui.GuiTheme;
import meteordevelopment.meteorclient.gui.widgets.WWidget;
import meteordevelopment.meteorclient.gui.widgets.containers.WHorizontalList;
import meteordevelopment.meteorclient.gui.widgets.containers.WVerticalList;
import meteordevelopment.meteorclient.gui.widgets.pressable.WButton;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.misc.Keybind;

public class BaritoneGuiModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Keybind> openGuiKey = sgGeneral.add(new KeybindSetting.Builder()
            .name("open-gui-key")
            .description("Hotkey to open the Baritone Control Panel GUI anytime (works even when module is off).")
            .defaultValue(Keybind.none())
            .build());

    private final Setting<Boolean> guiShowHints = sgGeneral.add(new BoolSetting.Builder()
            .name("gui-show-hints")
            .description("Show chat hint messages from Baritone GUI actions.")
            .defaultValue(false)
            .onChanged(v -> BaritoneControlScreen.showHints = v)
            .build());

    private boolean prevGuiKeyDown = false;

    public BaritoneGuiModule() {
        super(Addon4lert.CATEGORY_PLUS, "baritone-gui",
                "Opens the Baritone Control Panel GUI via module toggle, hotkey, or button.");
    }

    public void openBaritoneGui() {
        BaritoneControlScreen.showHints = guiShowHints.get();
        if (mc != null && mc.player != null) {
            mc.gui.setScreen(new BaritoneControlScreen());
        }
    }

    @Override
    public void onActivate() {
        openBaritoneGui();
        toggle();
    }

    public static void pollGlobalKeybindsStatic() {
        Modules modules = Modules.get();
        if (modules == null) return;
        BaritoneGuiModule mod = modules.get(BaritoneGuiModule.class);
        if (mod != null) {
            mod.pollGlobalKeybinds();
        }
    }

    private void pollGlobalKeybinds() {
        if (mc == null || mc.player == null || mc.level == null) {
            prevGuiKeyDown = false;
            return;
        }
        boolean noScreen = mc.gui.screen() == null;
        Keybind guiKb = openGuiKey.get();
        boolean guiDown = noScreen && guiKb != null && guiKb.isSet() && guiKb.isPressed();
        if (guiDown && !prevGuiKeyDown) {
            openBaritoneGui();
        }
        prevGuiKeyDown = guiDown;
    }

    @Override
    public WWidget getWidget(GuiTheme theme) {
        WVerticalList list = theme.verticalList();
        WHorizontalList row = list.add(theme.horizontalList()).expandX().widget();
        WButton openGuiBtn = row.add(theme.button("Open Baritone GUI")).expandX().widget();
        openGuiBtn.action = this::openBaritoneGui;
        return list;
    }
}
