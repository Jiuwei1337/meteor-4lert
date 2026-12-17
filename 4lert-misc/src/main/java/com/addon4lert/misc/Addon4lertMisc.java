package com.addon4lert.misc;

import com.addon4lert.Addon4lert;
import com.addon4lert.baritone.BaritoneBridge;
import com.addon4lert.baritone.BaritoneControlScreen;
import com.addon4lert.commands.Addon4lertCommands;
import com.addon4lert.modules.AutoFarmerModule;
import com.addon4lert.modules.BaritoneGuiModule;
import com.addon4lert.modules.BaritonePacketMineModule;
import com.addon4lert.modules.BaritoneTimerModule;
import com.addon4lert.modules.LibrarianFinderModule;
import com.addon4lert.modules.PrinterHelperModule;
import com.addon4lert.modules.RngEnchantModule;
import com.addon4lert.rngenchant.EnchantmentGuiPanel;
import com.addon4lert.rngenchant.EnchantmentState;
import com.addon4lert.rngenchant.EnchantmentTracker;
import com.addon4lert.util.SessionStateRegistry;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.client.gui.screens.inventory.EnchantmentScreen;
import net.minecraft.client.multiplayer.ClientSuggestionProvider;
import net.minecraft.resources.Identifier;
import net.minecraft.world.InteractionResult;

public class Addon4lertMisc extends MeteorAddon {
    private static final Identifier LATE_EXTRACT_PHASE = Identifier.fromNamespaceAndPath("addon_4lert_misc", "late_extract");
    private static final Identifier EARLY_CLICK_PHASE = Identifier.fromNamespaceAndPath("addon_4lert_misc", "early_click");

    @Override
    public void onInitialize() {
        Addon4lertCommands.registerPack("Misc " + Addon4lert.CORE_VERSION);
        BaritoneBridge.showHintsSupplier = () -> BaritoneControlScreen.showHints;

        Modules.get().add(new AutoFarmerModule());
        Modules.get().add(new LibrarianFinderModule());
        Modules.get().add(new PrinterHelperModule());
        Modules.get().add(new RngEnchantModule());
        Modules.get().add(new BaritoneTimerModule());
        Modules.get().add(new BaritonePacketMineModule());
        Modules.get().add(new BaritoneGuiModule());

        Addon4lertCommands.registerSubcommand(".4 crack player", builder ->
            builder.then(LiteralArgumentBuilder.<ClientSuggestionProvider>literal("crack")
                .then(LiteralArgumentBuilder.<ClientSuggestionProvider>literal("player")
                    .executes(ctx -> {
                        EnchantmentState.setPendingAutoEnchant(null);
                        EnchantmentTracker.startAutoDropCrack();
                        return Command.SINGLE_SUCCESS;
                    })))
        );

        SessionStateRegistry.registerOnDisconnect("misc:enchantment-state", EnchantmentState::reset);

        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (RngEnchantModule.isActiveStatic()) {
                EnchantmentTracker.onRightClickBlock(world, hitResult.getBlockPos());
            }
            return InteractionResult.PASS;
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            BaritoneGuiModule.pollGlobalKeybindsStatic();
            if (RngEnchantModule.isActiveStatic()) {
                EnchantmentTracker.onClientTick();
            }
        });

        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (!(screen instanceof EnchantmentScreen)) return;
            EnchantmentGuiPanel.onScreenInitPost(screen);

            var afterExtract = ScreenEvents.afterExtract(screen);
            afterExtract.addPhaseOrdering(Event.DEFAULT_PHASE, LATE_EXTRACT_PHASE);
            afterExtract.register(LATE_EXTRACT_PHASE, (s, graphics, mouseX, mouseY, tickDelta) -> {
                if (RngEnchantModule.isActiveStatic()) {
                    EnchantmentGuiPanel.onRenderScreenPost(s, graphics, mouseX, mouseY, tickDelta);
                }
            });

            var allowClick = ScreenMouseEvents.allowMouseClick(screen);
            allowClick.addPhaseOrdering(EARLY_CLICK_PHASE, Event.DEFAULT_PHASE);
            allowClick.register(EARLY_CLICK_PHASE, (s, click) -> {
                if (!RngEnchantModule.isActiveStatic()) return true;
                return EnchantmentGuiPanel.allowMouseClick(s, click);
            });
        });
    }

    @Override
    public String getPackage() {
        return "com.addon4lert.misc";
    }
}
