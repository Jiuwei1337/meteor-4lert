package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.rngenchant.DropWhitelistConfig;
import com.addon4lert.rngenchant.EnchantmentGuiPanel;
import com.addon4lert.rngenchant.EnchantmentState;
import com.addon4lert.rngenchant.EnchantmentTracker;
import meteordevelopment.meteorclient.gui.GuiTheme;
import meteordevelopment.meteorclient.gui.widgets.WWidget;
import meteordevelopment.meteorclient.gui.widgets.containers.WHorizontalList;
import meteordevelopment.meteorclient.gui.widgets.containers.WVerticalList;
import meteordevelopment.meteorclient.gui.widgets.pressable.WButton;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.ItemListSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import java.util.List;

public class RngEnchantModule extends Module {
    private static volatile boolean activeFlag = false;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();
    private final SettingGroup sgDrop = settings.createGroup("Auto Drop");

    private final Setting<Boolean> whitelistEnabled = sgDrop.add(new BoolSetting.Builder()
            .name("whitelist-only")
            .description("Only drop items listed in drop-whitelist.")
            .defaultValue(true)
            .onChanged(DropWhitelistConfig::setWhitelistEnabled)
            .build());

    private final Setting<List<Item>> dropWhitelist = sgDrop.add(new ItemListSetting.Builder()
            .name("drop-whitelist")
            .description("Junk items allowed to be dropped for RNG cracking and advancing.")
            .defaultValue(List.of(
                    Items.COBBLESTONE, Items.DIRT, Items.NETHERRACK, Items.COBBLED_DEEPSLATE,
                    Items.STONE, Items.SAND, Items.GRAVEL, Items.GRANITE, Items.DIORITE, Items.ANDESITE
            ))
            .onChanged(DropWhitelistConfig::setAllowedItems)
            .build());

    private final Setting<Boolean> adaptiveSpeed = sgDrop.add(new BoolSetting.Builder()
            .name("adaptive-throw-speed")
            .description("Automatically scales throw speed based on remaining droppable items.")
            .defaultValue(true)
            .onChanged(DropWhitelistConfig::setAdaptiveThrowSpeed)
            .build());

    private final Setting<Integer> minThrowsPerTick = sgDrop.add(new IntSetting.Builder()
            .name("min-throws-per-tick")
            .description("Minimum items thrown per tick when inventory is low.")
            .defaultValue(1)
            .range(1, 64)
            .sliderRange(1, 64)
            .onChanged(DropWhitelistConfig::setMinThrowsPerTick)
            .build());

    private final Setting<Integer> maxThrowsPerTick = sgDrop.add(new IntSetting.Builder()
            .name("max-throws-per-tick")
            .description("Maximum items thrown per tick.")
            .defaultValue(30)
            .range(1, 64)
            .sliderRange(1, 64)
            .onChanged(DropWhitelistConfig::setThrowsPerTick)
            .build());

    private final Setting<Integer> minReserve = sgDrop.add(new IntSetting.Builder()
            .name("min-reserve-count")
            .description("Minimum whitelisted items to keep in inventory before pausing auto-drop.")
            .defaultValue(32)
            .range(0, 64)
            .sliderRange(0, 64)
            .onChanged(DropWhitelistConfig::setMinReserveCount)
            .build());

    private final Setting<Boolean> exactMatch = sgGeneral.add(new BoolSetting.Builder()
            .name("exact-match")
            .description("Only accept enchantment outcomes containing the exact selected enchantments.")
            .defaultValue(true)
            .onChanged(v -> {
                DropWhitelistConfig.setExactMatch(v);
                EnchantmentGuiPanel.syncExactMatchFromConfig();
            })
            .build());

    private final Setting<Boolean> showHints = sgGeneral.add(new BoolSetting.Builder()
            .name("show-hints")
            .description("Show chat and actionbar hints from RNG Enchant.")
            .defaultValue(true)
            .onChanged(v -> EnchantmentState.showHints = v)
            .build());

    public RngEnchantModule() {
        super(Addon4lert.CATEGORY_MISC, "rng-enchant", "48-bit player RNG cracker, enchantment predictor, and auto-throw manipulator.");
    }

    public static boolean isActiveStatic() {
        return activeFlag;
    }

    private void syncConfig() {
        EnchantmentState.showHints = showHints.get();
        DropWhitelistConfig.batchUpdate(
                whitelistEnabled.get(),
                dropWhitelist.get(),
                adaptiveSpeed.get(),
                minThrowsPerTick.get(),
                maxThrowsPerTick.get(),
                minReserve.get(),
                exactMatch.get()
        );
        EnchantmentGuiPanel.syncExactMatchFromConfig();
    }

    @Override
    public void onActivate() {
        activeFlag = true;
        syncConfig();
    }

    @Override
    public void onDeactivate() {
        activeFlag = false;
        EnchantmentState.cancelThrows();
        EnchantmentTracker.cancelDropCrack();
    }

    @Override
    public WWidget getWidget(GuiTheme theme) {
        WVerticalList list = theme.verticalList();
        WHorizontalList row = list.add(theme.horizontalList()).expandX().widget();

        WButton crackBtn = row.add(theme.button("Crack RNG Now")).expandX().widget();
        crackBtn.action = () -> {
            syncConfig();
            if (!isActive()) toggle();
            if (mc != null) mc.gui.setScreen(null);
            EnchantmentState.setPendingAutoEnchant(null);
            EnchantmentTracker.startAutoDropCrack();
        };

        WButton stopBtn = row.add(theme.button("Stop Task")).expandX().widget();
        stopBtn.action = () -> {
            EnchantmentState.cancelThrows();
            EnchantmentTracker.cancelDropCrack();
        };

        WButton resetBtn = row.add(theme.button("Reset Seed")).expandX().widget();
        resetBtn.action = EnchantmentState::reset;

        return list;
    }
}
