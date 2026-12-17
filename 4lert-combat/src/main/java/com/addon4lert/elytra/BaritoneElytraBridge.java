package com.addon4lert.elytra;

import com.addon4lert.baritone.BaritoneBridge;

public final class BaritoneElytraBridge {
    private BaritoneElytraBridge() {}

    public static boolean isBaritoneLoaded() {
        return BaritoneBridge.isBaritoneLoaded();
    }

    public static boolean execute(String rawCommand) {
        String cmd = rawCommand == null ? "" : rawCommand.trim();
        if (cmd.startsWith("#")) cmd = cmd.substring(1).trim();
        if (cmd.isEmpty()) return false;
        BaritoneBridge.execute(cmd);
        return true;
    }

    public static void ensureTermsAccepted() {
        BaritoneBridge.setBooleanSetting("elytraTermsAccepted", true);
    }

    public static void startElytraGoal(int x, Integer y, int z) {
        updateGoal(x, y, z);
        execute("elytra");
    }

    public static void updateGoal(int x, Integer y, int z) {
        if (y != null) {
            execute("goal " + x + " " + y + " " + z);
        } else {
            execute("goal " + x + " " + z);
        }
    }

    public static void cancelAndClear() {
        execute("cancel");
        execute("goal clear");
    }
}
