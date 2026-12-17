package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.dodge.EndermanDodgeEngine;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.packets.PacketEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.orbit.EventHandler;

public class EndermanDodgeModule extends Module {
    private final EndermanDodgeEngine dodgeEngine = new EndermanDodgeEngine(settings);

    public EndermanDodgeModule() {
        super(Addon4lert.CATEGORY_PLUS, "enderman",
                "Silent-blink Enderman dodge for explosions (Creepers/TNT) and incoming projectiles.");
    }

    public static boolean isDodgeBusyStatic() {
        Modules modules = Modules.get();
        if (modules == null) return false;
        EndermanDodgeModule mod = modules.get(EndermanDodgeModule.class);
        return mod != null && mod.isActive() && mod.dodgeEngine.isBusy();
    }

    @Override
    public void onActivate() {
        dodgeEngine.onActivate();
    }

    @Override
    public void onDeactivate() {
        dodgeEngine.onDeactivate();
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        dodgeEngine.onGameLeft();
    }

    @EventHandler
    private void onPacketSend(PacketEvent.Send event) {
        dodgeEngine.onPacketSend(event);
    }

    @EventHandler
    private void onTickPre(TickEvent.Pre event) {
        dodgeEngine.onTickPre(event);
    }

    @Override
    public String getInfoString() {
        return dodgeEngine.isEnabled() ? "Dodge" : null;
    }
}
