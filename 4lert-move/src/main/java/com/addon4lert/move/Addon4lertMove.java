package com.addon4lert.move;

import com.addon4lert.Addon4lert;
import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.commands.Addon4lertCommands;
import com.addon4lert.elytra.BaritoneElytraBoostBridge;
import com.addon4lert.modules.AutoElytraSwapModule;
import com.addon4lert.modules.AutoSprintModule;
import com.addon4lert.modules.BaritoneElytraBoostModule;
import com.addon4lert.modules.FlightPlusModule;
import com.addon4lert.modules.NoDelayModule;
import com.addon4lert.modules.TpPickupModule;
import com.addon4lert.util.SessionStateRegistry;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Modules;

public class Addon4lertMove extends MeteorAddon {
    @Override
    public void onInitialize() {
        Addon4lertCommands.registerPack("Move " + Addon4lert.CORE_VERSION);
        BaritoneTimerBridge.elytraActiveSupplier = BaritoneElytraBoostBridge::isBaritoneElytraActive;
        BaritoneTimerBridge.elytraLandingPredicate = BaritoneElytraBoostBridge::isBaritoneElytraLandingOrNearDest;

        Modules.get().add(new TpPickupModule());
        Modules.get().add(new AutoSprintModule());
        Modules.get().add(new AutoElytraSwapModule());
        Modules.get().add(new BaritoneElytraBoostModule());
        Modules.get().add(new NoDelayModule());
        Modules.get().add(new FlightPlusModule());

        SessionStateRegistry.registerOnDisconnect("move:baritone-elytra-boost", BaritoneElytraBoostBridge::reset);
    }

    @Override
    public String getPackage() {
        return "com.addon4lert.move";
    }
}
