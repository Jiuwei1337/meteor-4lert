package com.addon4lert.combat;

import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.movement.NoFall;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.List;

/**
 * Coordinates temporarily setting Meteor Flight's "Anti Kick -> mode" to None
 * while SpearKineticModule or MaceSlamModule is actively sending packet-TP sequences.
 *
 * Keeps both Meteor Flight and 4lert-move's Flight+ enabled so the player never drops
 * out of the sky and Flight+ speed state is undisturbed, while preventing Flight.onSendPacket
 * from mutating packet-TP Y coordinates or converting Rot/StatusOnly packets into live-pos PosRot.
 */
public final class FlightPauseCoordinator {
    private static final class SavedSetting {
        final Setting<Object> setting;
        final Object previousValue;

        SavedSetting(Setting<Object> setting, Object previousValue) {
            this.setting = setting;
            this.previousValue = previousValue;
        }
    }

    private static boolean spearHolding = false;
    private static boolean maceHolding = false;
    private static final List<SavedSetting> SAVED_SETTINGS = new ArrayList<>();
    private static boolean pausedNoFall = false;

    private FlightPauseCoordinator() {}

    public static void setSpearActive(boolean active) {
        if (spearHolding == active) return;
        spearHolding = active;
        reconcile();
    }

    public static void setMaceActive(boolean active) {
        if (maceHolding == active) return;
        maceHolding = active;
        reconcile();
    }

    public static void releaseAll() {
        spearHolding = false;
        maceHolding = false;
        reconcile();
    }

    /** Retained as no-op for API compatibility; Flight stays enabled so no hover lock is needed. */
    public static void maintainHover(Minecraft mc) {
        // Flight remains active while only Anti Kick -> mode is temporarily set to None.
    }

    @SuppressWarnings("unchecked")
    private static void reconcile() {
        boolean wantSuppressed = spearHolding || maceHolding;
        if (wantSuppressed) {
            Modules modules = Modules.get();
            if (modules == null) return;
            if (!pausedNoFall) {
                NoFall noFall = modules.get(NoFall.class);
                if (noFall != null && noFall.isActive()) {
                    noFall.toggle();
                    pausedNoFall = true;
                }
            }
            if (!SAVED_SETTINGS.isEmpty()) return;
            for (Module mod : modules.getAll()) {
                if (mod == null || !mod.isActive() || mod.name == null) continue;
                String lower = mod.name.toLowerCase();
                if (!lower.contains("flight") && !lower.contains("fly")) continue;

                // Scan every SettingGroup so we reliably find Meteor Flight's "Anti Kick" -> "mode"
                // (whose key is "mode", NOT "anti-kick", so settings.get("anti-kick") previously missed it!)
                for (SettingGroup group : mod.settings.groups) {
                    if (group == null) continue;
                    String gName = group.name != null ? group.name.toLowerCase() : "";
                    boolean isAntiKickGroup = gName.contains("anti") && gName.contains("kick");
                    for (Setting<?> raw : group) {
                        if (raw == null || raw.name == null) continue;
                        String sName = raw.name.toLowerCase();
                        Object cur = raw.get();
                        boolean enumIsAntiKick = cur instanceof Enum<?> e
                                && e.getDeclaringClass().getSimpleName().toLowerCase().contains("antikick");
                        boolean nameMatches = sName.contains("anti-kick") || sName.contains("antikick")
                                || (isAntiKickGroup && sName.equals("mode"));
                        if (!enumIsAntiKick && !nameMatches) continue;

                        if (cur instanceof Boolean b && b) {
                            Setting<Object> s = (Setting<Object>) raw;
                            SAVED_SETTINGS.add(new SavedSetting(s, cur));
                            s.set(Boolean.FALSE);
                        } else if (cur instanceof Enum<?> e && !"None".equalsIgnoreCase(e.name())) {
                            for (Object constant : e.getDeclaringClass().getEnumConstants()) {
                                if (constant instanceof Enum<?> ce && "None".equalsIgnoreCase(ce.name())) {
                                    Setting<Object> s = (Setting<Object>) raw;
                                    SAVED_SETTINGS.add(new SavedSetting(s, cur));
                                    s.set(ce);
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        } else {
            if (!SAVED_SETTINGS.isEmpty()) {
                for (int i = SAVED_SETTINGS.size() - 1; i >= 0; i--) {
                    SavedSetting entry = SAVED_SETTINGS.get(i);
                    try {
                        entry.setting.set(entry.previousValue);
                    } catch (Throwable ignored) {
                    }
                }
                SAVED_SETTINGS.clear();
            }
            if (pausedNoFall) {
                pausedNoFall = false;
                Modules modules = Modules.get();
                if (modules != null) {
                    NoFall noFall = modules.get(NoFall.class);
                    if (noFall != null && !noFall.isActive()) {
                        noFall.toggle();
                    }
                }
            }
        }
    }
}
