package com.addon4lert.util;

import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.combat.KillAura;

/**
 * Coordinates KillAura temporary overrides shared between KillAuraBaritoneModule and KillAuraAfkGuardModule
 * so both can safely request 360-deg FOV, AutoSwitch, and auto-attack without conflicting on restore.
 */
public final class KillAuraOverrideCoordinator {
    private static volatile boolean baritoneRequest = false;
    private static volatile boolean baritone360 = false;
    private static volatile boolean baritoneAutoSwitch = false;
    private static volatile boolean baritoneEnableKa = false;
    private static volatile boolean baritoneNoLook = false;

    private static volatile boolean afkRequest = false;
    private static volatile boolean afk360 = false;
    private static volatile boolean afkAutoSwitch = false;
    private static volatile boolean afkEnableKa = false;
    private static volatile boolean afkNoLook = false;

    private static volatile boolean fovSuppressed = false;
    private static boolean overrideSnapshotTaken = false;
    private static Boolean savedOnlyOnClick = null;
    private static Boolean savedAutoSwitch = null;
    private static Boolean savedOnlyOnLook = null;
    private static boolean enabledKillAuraByUs = false;

    private static KillAura cachedKillAura;
    private static Setting<Boolean> cachedOnlyOnClick;
    private static Setting<Boolean> cachedAutoSwitch;
    private static Setting<Boolean> cachedOnlyOnLook;

    private KillAuraOverrideCoordinator() {}

    public static boolean isFovSuppressed() {
        return fovSuppressed;
    }

    public static boolean isBaritoneOverrideActive() {
        return baritoneRequest;
    }

    public static void updateBaritone(boolean active, boolean want360, boolean wantAutoSwitch, boolean wantEnableKa, boolean wantNoLook) {
        boolean n360 = active && want360;
        boolean nAuto = active && wantAutoSwitch;
        boolean nKa = active && wantEnableKa;
        boolean nLook = active && wantNoLook;
        if (baritoneRequest == active && baritone360 == n360 && baritoneAutoSwitch == nAuto
                && baritoneEnableKa == nKa && baritoneNoLook == nLook
                && !active && !overrideSnapshotTaken) {
            return;
        }
        baritoneRequest = active;
        baritone360 = n360;
        baritoneAutoSwitch = nAuto;
        baritoneEnableKa = nKa;
        baritoneNoLook = nLook;
        reconcile();
    }

    public static void updateAfk(boolean active, boolean want360, boolean wantAutoSwitch, boolean wantEnableKa, boolean wantNoLook) {
        boolean n360 = active && want360;
        boolean nAuto = active && wantAutoSwitch;
        boolean nKa = active && wantEnableKa;
        boolean nLook = active && wantNoLook;
        if (afkRequest == active && afk360 == n360 && afkAutoSwitch == nAuto
                && afkEnableKa == nKa && afkNoLook == nLook
                && !active && !overrideSnapshotTaken) {
            return;
        }
        afkRequest = active;
        afk360 = n360;
        afkAutoSwitch = nAuto;
        afkEnableKa = nKa;
        afkNoLook = nLook;
        reconcile();
    }

    public static void resetAll() {
        baritoneRequest = false;
        baritone360 = false;
        baritoneAutoSwitch = false;
        baritoneEnableKa = false;
        baritoneNoLook = false;
        afkRequest = false;
        afk360 = false;
        afkAutoSwitch = false;
        afkEnableKa = false;
        afkNoLook = false;
        fovSuppressed = false;
        restoreKillAuraState();
    }

    @SuppressWarnings("unchecked")
    private static KillAura resolveKillAura() {
        KillAura ka = cachedKillAura;
        if (ka != null) return ka;
        Modules modules = Modules.get();
        if (modules == null) return null;
        ka = modules.get(KillAura.class);
        if (ka != null) {
            cachedKillAura = ka;
            cachedOnlyOnClick = (Setting<Boolean>) ka.settings.get("only-on-click");
            cachedAutoSwitch = (Setting<Boolean>) ka.settings.get("auto-switch");
            cachedOnlyOnLook = (Setting<Boolean>) ka.settings.get("only-on-look");
        }
        return ka;
    }

    private static void reconcile() {
        boolean wantOverride = baritoneRequest || afkRequest;
        if (wantOverride) {
            fovSuppressed = baritone360 || afk360;
            applyKillAuraOverride(
                    baritoneAutoSwitch || afkAutoSwitch,
                    baritoneEnableKa || afkEnableKa,
                    baritoneNoLook || afkNoLook
            );
        } else {
            fovSuppressed = false;
            if (overrideSnapshotTaken) {
                restoreKillAuraState();
            }
        }
    }

    private static void applyKillAuraOverride(boolean wantAutoSwitch, boolean wantEnableKa, boolean wantNoLook) {
        KillAura ka = resolveKillAura();
        if (ka == null) return;

        Setting<Boolean> onlyOnClick = cachedOnlyOnClick;
        Setting<Boolean> autoSwitch = cachedAutoSwitch;
        Setting<Boolean> onlyOnLook = cachedOnlyOnLook;

        if (!overrideSnapshotTaken) {
            savedOnlyOnClick = onlyOnClick != null ? onlyOnClick.get() : null;
            savedAutoSwitch = autoSwitch != null ? autoSwitch.get() : null;
            savedOnlyOnLook = onlyOnLook != null ? onlyOnLook.get() : null;
            enabledKillAuraByUs = false;
            overrideSnapshotTaken = true;
        }

        if (onlyOnClick != null && Boolean.TRUE.equals(onlyOnClick.get())) {
            onlyOnClick.set(false);
        }
        if (wantAutoSwitch && autoSwitch != null && Boolean.FALSE.equals(autoSwitch.get())) {
            autoSwitch.set(true);
        }
        if (wantNoLook && onlyOnLook != null && Boolean.TRUE.equals(onlyOnLook.get())) {
            onlyOnLook.set(false);
        }
        if (wantEnableKa && !ka.isActive()) {
            ka.toggle();
            enabledKillAuraByUs = ka.isActive();
        }
    }

    private static void restoreKillAuraState() {
        if (!overrideSnapshotTaken) return;
        try {
            KillAura ka = resolveKillAura();
            if (ka != null) {
                if (savedOnlyOnClick != null && cachedOnlyOnClick != null) {
                    cachedOnlyOnClick.set(savedOnlyOnClick);
                }
                if (savedAutoSwitch != null && cachedAutoSwitch != null) {
                    cachedAutoSwitch.set(savedAutoSwitch);
                }
                if (savedOnlyOnLook != null && cachedOnlyOnLook != null) {
                    cachedOnlyOnLook.set(savedOnlyOnLook);
                }
                if (enabledKillAuraByUs && ka.isActive()) {
                    ka.toggle();
                }
            }
        } finally {
            overrideSnapshotTaken = false;
            savedOnlyOnClick = null;
            savedAutoSwitch = null;
            savedOnlyOnLook = null;
            enabledKillAuraByUs = false;
        }
    }
}
