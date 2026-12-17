package com.addon4lert.modules;

/**
 * Bridge implemented via Mixin on {@code LocalPlayer} so {@code PlayerKeepSprintMixin}
 * can mark server-side sprint state dirty without stripping client sprint/FOV.
 */
public interface LocalPlayerSprintSync {
    void addon4lert$markServerSprintDirty();
}