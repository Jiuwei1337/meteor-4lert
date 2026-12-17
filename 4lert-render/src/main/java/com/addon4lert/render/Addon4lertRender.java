package com.addon4lert.render;

import com.addon4lert.Addon4lert;
import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.commands.Addon4lertCommands;
import com.addon4lert.freecam.FreecamController;
import com.addon4lert.modules.BaritoneFreecamModule;
import com.addon4lert.modules.EntityRadarModule;
import com.addon4lert.modules.RenderPathModule;
import com.addon4lert.modules.SeedModule;
import com.addon4lert.seed.SeedManager;
import com.addon4lert.util.PacketTrailRenderer;
import com.addon4lert.util.SessionStateRegistry;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.utils.player.ChatUtils;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.multiplayer.ClientSuggestionProvider;

public class Addon4lertRender extends MeteorAddon {
    @Override
    public void onInitialize() {
        Addon4lertCommands.registerPack("Render " + Addon4lert.CORE_VERSION);
        BaritoneTimerBridge.freecamActiveSupplier = FreecamController::isActive;

        Modules.get().add(new RenderPathModule());
        Modules.get().add(new EntityRadarModule());
        Modules.get().add(new BaritoneFreecamModule());
        Modules.get().add(new SeedModule());

        SeedManager.ensureLoaded();
        MeteorClient.EVENT_BUS.subscribe(PacketTrailRenderer.class);

        Addon4lertCommands.registerSubcommand(".4 seed <status|set <seed>|clear|reset>", builder ->
            builder.then(LiteralArgumentBuilder.<ClientSuggestionProvider>literal("seed")
                .executes(ctx -> { showSeedStatus(); return Command.SINGLE_SUCCESS; })
                .then(LiteralArgumentBuilder.<ClientSuggestionProvider>literal("status")
                    .executes(ctx -> { showSeedStatus(); return Command.SINGLE_SUCCESS; }))
                .then(LiteralArgumentBuilder.<ClientSuggestionProvider>literal("set")
                    .then(RequiredArgumentBuilder.<ClientSuggestionProvider, String>argument("seed", StringArgumentType.greedyString())
                        .executes(ctx -> {
                            String raw = StringArgumentType.getString(ctx, "seed");
                            long seed = SeedManager.parseSeedString(raw);
                            SeedManager.setCurrentSeed(seed, true);
                            String serverKey = SeedManager.resolveCurrentServerKey();
                            Long hashed = SeedManager.getServerHashedSeed();
                            if (hashed != null) {
                                boolean match = SeedManager.matchesServerHashedSeed(seed);
                                ChatUtils.info("Set world seed for '%s' to %d (SHA-256 match: %s).", serverKey, seed, match ? "YES" : "NO");
                            } else {
                                ChatUtils.info("Set world seed for '%s' to %d.", serverKey, seed);
                            }
                            SeedModule seedMod = Modules.get() != null ? Modules.get().get(SeedModule.class) : null;
                            if (seedMod != null) seedMod.invalidateAllCaches();
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(LiteralArgumentBuilder.<ClientSuggestionProvider>literal("clear")
                    .executes(ctx -> { clearSeed(); return Command.SINGLE_SUCCESS; }))
                .then(LiteralArgumentBuilder.<ClientSuggestionProvider>literal("reset")
                    .executes(ctx -> { clearSeed(); return Command.SINGLE_SUCCESS; }))
            )
        );

        SessionStateRegistry.registerOnDisconnect("render:freecam", FreecamController::disable);
        SessionStateRegistry.registerOnDisconnect("render:seed-manager", SeedManager::onDisconnect);

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> SeedManager.saveAll());

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            BaritoneFreecamModule.pollGlobalKeybindsStatic();
        });
    }

    private static void showSeedStatus() {
        Long seed = SeedManager.getCurrentSeed();
        Long hashed = SeedManager.getServerHashedSeed();
        ChatUtils.info("=== 4lert Seed Status ===");
        ChatUtils.info("Server Key: %s", SeedManager.resolveCurrentServerKey());
        ChatUtils.info("World Seed: %s", seed != null ? String.valueOf(seed) : "Not set");
        ChatUtils.info("Server HashedSeed: %s", hashed != null ? String.valueOf(hashed) : "Unavailable");
        if (seed != null && hashed != null) {
            ChatUtils.info("SHA-256 Match: %s", SeedManager.matchesServerHashedSeed(seed) ? "YES" : "NO");
        }
    }

    private static void clearSeed() {
        String serverKey = SeedManager.resolveCurrentServerKey();
        SeedManager.clearCurrentSeed();
        SeedModule seedMod = Modules.get() != null ? Modules.get().get(SeedModule.class) : null;
        if (seedMod != null) seedMod.invalidateAllCaches();
        ChatUtils.info("Cleared saved world seed for '%s'.", serverKey);
    }

    @Override
    public String getPackage() {
        return "com.addon4lert.render";
    }
}
