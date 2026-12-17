package com.addon4lert.util;

/**
 * Shared client-side state between SpearKineticModule and SpearAnimationsMixin.
 */
public final class SpearPoseState {
    public static volatile boolean lockStage1Animation = true;
    public static volatile boolean stage1LockedActive = false;
    public static volatile boolean suppressEquipReset = false;
    public static volatile boolean suppressClientEarlyPoke = false;
    public static volatile boolean hasServerRotOverride = false;
    public static volatile float serverYawOverride = 0.0F;
    public static volatile float serverPitchOverride = 0.0F;

    private SpearPoseState() {
    }

    public static void clearRuntimeOverrides() {
        stage1LockedActive = false;
        suppressEquipReset = false;
        suppressClientEarlyPoke = false;
        hasServerRotOverride = false;
    }
}
