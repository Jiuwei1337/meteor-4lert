package com.addon4lert;

import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.commands.Addon4lertCommands;
import com.addon4lert.config.Addon4lertConfigStorage;
import com.addon4lert.modules.AntiSetbackModule;
import com.addon4lert.modules.PacketLimiterModule;
import com.addon4lert.packetlimit.PacketLimiterController;
import com.addon4lert.util.AntiSetbackController;
import com.addon4lert.util.DiagnosticLog;
import com.addon4lert.util.KillAuraOverrideCoordinator;
import com.addon4lert.util.PacketTpEngine;
import com.addon4lert.util.PacketTrailRenderer;
import com.addon4lert.util.SessionStateRegistry;
import com.addon4lert.util.SpearPoseState;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Modules;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.world.item.Items;

import java.util.List;

public class Addon4lert extends MeteorAddon {
    public static final String MOD_ID = "addon_4lert_core";
    public static final String CORE_VERSION = "v1.53";

    public static final Category CATEGORY_COMBAT = new Category("4lert Combat", () -> Items.DIAMOND_SWORD.getDefaultInstance());
    public static final Category CATEGORY_PLUS = new Category("4lert+", () -> Items.NETHER_STAR.getDefaultInstance());
    public static final Category CATEGORY_MISC = new Category("4lert Misc", () -> Items.CHEST.getDefaultInstance());
    public static final Category CATEGORY_RENDER = new Category("4lert Render", () -> Items.ENDER_EYE.getDefaultInstance());
    public static final Category CATEGORY_MOVE = new Category("4lert Move", () -> Items.ENDER_PEARL.getDefaultInstance());

    public static final List<Category> ALL_CATEGORIES = List.of(
            CATEGORY_COMBAT,
            CATEGORY_PLUS,
            CATEGORY_MISC,
            CATEGORY_RENDER,
            CATEGORY_MOVE
    );

    @Override
    public void onInitialize() {
        Modules.get().add(new AntiSetbackModule());
        Modules.get().add(new PacketLimiterModule());

        Addon4lertCommands.registerAll();
        PacketLimiterController.ensureLoaded();
        MeteorClient.EVENT_BUS.subscribe(PacketTpEngine.class);

        registerCoreSessionHandlers();

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            SessionStateRegistry.resetAll(SessionStateRegistry.ResetReason.JOIN);
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            SessionStateRegistry.resetAll(SessionStateRegistry.ResetReason.DISCONNECT);
        });

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            Addon4lertConfigStorage.saveAll();
            PacketLimiterController.saveProfiles();
        });

        ClientTickEvents.START_CLIENT_TICK.register(client -> {
            PacketTpEngine.onClientTickStart();
            if (AntiSetbackController.hasPendingRecovery()) {
                PacketTpEngine.suppressVanillaMoveThisTick();
            }
            PacketLimiterController.onClientTickStart();
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            AntiSetbackController.onClientTickEnd(client);
            PacketTpEngine.tickEndMaintenance(client);
            PacketLimiterController.flushPostTickEndIfNeeded(client);
        });
    }

    private static void registerCoreSessionHandlers() {
        SessionStateRegistry.register("core:packet-limiter", reason -> {
            if (reason == SessionStateRegistry.ResetReason.JOIN) {
                PacketLimiterController.onJoinServer();
            } else if (reason == SessionStateRegistry.ResetReason.DISCONNECT) {
                PacketLimiterController.onDisconnect();
            }
        });
        SessionStateRegistry.registerOnAll("core:anti-setback", AntiSetbackController::reset);
        SessionStateRegistry.register("core:packet-tp", reason -> {
            PacketTpEngine.resetState();
            if (reason == SessionStateRegistry.ResetReason.JOIN) {
                PacketTpEngine.markLoginOrRespawnGrace(1200L);
            }
        });
        SessionStateRegistry.registerOnDisconnect("core:baritone-timer", BaritoneTimerBridge::clearBreakLock);
        SessionStateRegistry.registerOnDisconnect("core:killaura-override", KillAuraOverrideCoordinator::resetAll);
        SessionStateRegistry.registerOnDisconnect("core:packet-trail", PacketTrailRenderer::clear);
        SessionStateRegistry.registerOnDisconnect("core:spear-pose", SpearPoseState::clearRuntimeOverrides);
        SessionStateRegistry.registerOnDisconnect("core:diagnostic-log", DiagnosticLog::resetLoggedKeys);
    }

    @Override
    public void onRegisterCategories() {
        for (Category cat : ALL_CATEGORIES) {
            Modules.registerCategory(cat);
        }
    }

    @Override
    public String getPackage() {
        return "com.addon4lert";
    }
}
