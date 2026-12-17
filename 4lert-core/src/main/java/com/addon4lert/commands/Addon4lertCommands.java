package com.addon4lert.commands;

import com.addon4lert.Addon4lert;
import com.addon4lert.packetlimit.PacketLimiterController;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import meteordevelopment.meteorclient.commands.Command;
import meteordevelopment.meteorclient.commands.Commands;
import net.minecraft.client.multiplayer.ClientSuggestionProvider;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Unified root command `.4` for 4lert Core and all installed feature packs.
 */
public final class Addon4lertCommands {
    private static final List<String> INSTALLED_PACKS = new CopyOnWriteArrayList<>();
    private static final List<String> EXTRA_HELP_LINES = new CopyOnWriteArrayList<>();
    private static final List<Consumer<LiteralArgumentBuilder<ClientSuggestionProvider>>> SUBCOMMANDS = new CopyOnWriteArrayList<>();

    private Addon4lertCommands() {}

    public static void registerPack(String label) {
        if (label != null && !label.isEmpty() && !INSTALLED_PACKS.contains(label)) {
            INSTALLED_PACKS.add(label);
        }
    }

    public static void registerSubcommand(String helpLine, Consumer<LiteralArgumentBuilder<ClientSuggestionProvider>> contributor) {
        if (helpLine != null && !helpLine.isEmpty() && !EXTRA_HELP_LINES.contains(helpLine)) {
            EXTRA_HELP_LINES.add(helpLine);
        }
        if (contributor != null) {
            SUBCOMMANDS.add(contributor);
        }
    }

    public static void registerAll() {
        registerPack("Core " + Addon4lert.CORE_VERSION);
        Commands.add(new RootCommand());
    }

    private static class RootCommand extends Command {
        RootCommand() {
            super("4", "Unified 4lert command (.4 status|packetlimit|...)");
        }

        @Override
        public void build(LiteralArgumentBuilder<ClientSuggestionProvider> builder) {
            builder.executes(ctx -> {
                showHelp();
                return SINGLE_SUCCESS;
            });

            builder.then(literal("help").executes(ctx -> {
                showHelp();
                return SINGLE_SUCCESS;
            }));

            builder.then(literal("status").executes(ctx -> {
                showModStatus();
                return SINGLE_SUCCESS;
            }));

            builder.then(literal("mod")
                    .executes(ctx -> {
                        showModStatus();
                        return SINGLE_SUCCESS;
                    })
                    .then(literal("status").executes(ctx -> {
                        showModStatus();
                        return SINGLE_SUCCESS;
                    }))
            );

            builder.then(literal("packetlimit")
                    .executes(ctx -> {
                        printPacketLimitStatus();
                        return SINGLE_SUCCESS;
                    })
                    .then(literal("status").executes(ctx -> {
                        printPacketLimitStatus();
                        return SINGLE_SUCCESS;
                    }))
                    .then(literal("set").then(argument("pps", IntegerArgumentType.integer(0, 2000)).executes(ctx -> {
                        int pps = IntegerArgumentType.getInteger(ctx, "pps");
                        String key = PacketLimiterController.resolveCurrentServerKey();
                        PacketLimiterController.setProfileLimit(key, pps);
                        info(String.format("Set learned packet limit for '%s' to %d pps.", key, pps));
                        return SINGLE_SUCCESS;
                    })))
                    .then(literal("reset").executes(ctx -> {
                        String key = PacketLimiterController.resolveCurrentServerKey();
                        boolean removed = PacketLimiterController.resetProfile(key);
                        info(removed ? String.format("Reset learned packet limit for '%s'.", key)
                                : String.format("No saved packet limit profile for '%s'.", key));
                        return SINGLE_SUCCESS;
                    }))
                    .then(literal("resetall").executes(ctx -> {
                        int count = PacketLimiterController.resetAllProfiles();
                        info(String.format("Cleared %d saved packet limit profile(s).", count));
                        return SINGLE_SUCCESS;
                    }))
            );

            for (Consumer<LiteralArgumentBuilder<ClientSuggestionProvider>> sub : SUBCOMMANDS) {
                sub.accept(builder);
            }
        }

        private void showHelp() {
            info("=== 4lert Commands (.4) ===");
            info(".4 status");
            info(".4 packetlimit <status|set <pps>|reset|resetall>");
            for (String line : EXTRA_HELP_LINES) {
                info("%s", line);
            }
        }

        private void showModStatus() {
            info("=== 4lert Modular Status ===");
            info("Installed Packs: %s", String.join(" | ", INSTALLED_PACKS));
        }

        private void printPacketLimitStatus() {
            String key = PacketLimiterController.resolveCurrentServerKey();
            PacketLimiterController.ServerProfile p = PacketLimiterController.getCurrentProfileSnapshot();
            int cur = PacketLimiterController.getCurrent1sPps();
            int peak = PacketLimiterController.getRecentPeak1sPps();
            double avg5 = PacketLimiterController.get5sAvgPps();
            int eff5s = PacketLimiterController.getEffectiveLimitPps();
            int eff1s = PacketLimiterController.getEffectiveBurst1sLimitPps();
            int q = PacketLimiterController.getQueueSize();
            long dropped = PacketLimiterController.getSessionDroppedCount();

            info(String.format("Server: %s | Now: %d pps (3s peak: %d, 5s avg: %.1f)", key, cur, peak, avg5));
            info(String.format("5s Avg Limit: %s | 1s Burst Limit: %s | Upper Bound: %s | Kicks: %d | Q: %d | Dropped: %d",
                    eff5s > 0 ? eff5s + " pps" : "unlimited (auto)",
                    eff1s > 0 ? eff1s + " pps" : "unlimited",
                    p.upperBoundPps > 0 ? p.upperBoundPps + " pps" : "none",
                    p.kickCount, q, dropped));
            if (p.kickCount > 0) {
                info(String.format("Last Kick: %d pps (5s avg %.1f) | Reason: %s",
                        p.lastKickPps, p.lastKick5sAvgPps,
                        p.lastKickReason == null || p.lastKickReason.isEmpty() ? "(empty)" : p.lastKickReason));
            }
        }
    }
}
