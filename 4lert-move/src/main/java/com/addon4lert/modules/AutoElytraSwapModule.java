package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.elytra.AutoElytraSwapEngine;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;

public class AutoElytraSwapModule extends Module {
    private final AutoElytraSwapEngine elytraSwapEngine = new AutoElytraSwapEngine(settings);

    public AutoElytraSwapModule() {
        super(Addon4lert.CATEGORY_PLUS, "elytra-swap",
                "Auto-swaps between Chestplate and Elytra in mid-air, restores on land, replaces low durability, and mends with XP.");
    }

    @Override
    public void onActivate() {
        elytraSwapEngine.onActivate();
    }

    @Override
    public void onDeactivate() {
        elytraSwapEngine.onDeactivate();
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        elytraSwapEngine.onGameLeft();
    }

    @EventHandler
    private void onTickPost(TickEvent.Post event) {
        elytraSwapEngine.onTickPost();
    }
}
