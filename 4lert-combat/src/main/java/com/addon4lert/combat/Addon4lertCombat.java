package com.addon4lert.combat;

import com.addon4lert.Addon4lert;
import com.addon4lert.commands.Addon4lertCommands;
import com.addon4lert.elytra.ElytraChaseController;
import com.addon4lert.modules.ElytraChaseModule;
import com.addon4lert.modules.EndermanDodgeModule;
import com.addon4lert.modules.KillAuraAfkGuardModule;
import com.addon4lert.modules.KillAuraBaritoneModule;
import com.addon4lert.modules.KillAuraFovModule;
import com.addon4lert.modules.MaceSlamModule;
import com.addon4lert.modules.SpearKineticModule;
import com.addon4lert.util.SessionStateRegistry;
import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.systems.modules.Modules;

public class Addon4lertCombat extends MeteorAddon {
    @Override
    public void onInitialize() {
        Addon4lertCommands.registerPack("Combat " + Addon4lert.CORE_VERSION);

        Modules.get().add(new SpearKineticModule());
        Modules.get().add(new MaceSlamModule());
        Modules.get().add(new KillAuraFovModule());
        Modules.get().add(new KillAuraBaritoneModule());
        Modules.get().add(new KillAuraAfkGuardModule());
        Modules.get().add(new EndermanDodgeModule());
        Modules.get().add(new ElytraChaseModule());

        SessionStateRegistry.registerOnDisconnect("combat:elytra-chase", () -> ElytraChaseController.stop(false));
    }

    @Override
    public String getPackage() {
        return "com.addon4lert.combat";
    }
}
