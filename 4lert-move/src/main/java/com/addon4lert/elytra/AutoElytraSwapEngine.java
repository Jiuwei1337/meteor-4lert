package com.addon4lert.elytra;


import com.addon4lert.util.DiagnosticLog;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.KeybindSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.Settings;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.movement.ElytraBoost;
import meteordevelopment.meteorclient.utils.misc.Keybind;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.projectile.FireworkRocketEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.equipment.Equippable;
import net.minecraft.world.phys.AABB;

import java.lang.reflect.Method;

/**
 * Automatic Elytra <-> Chestplate swapper embedded inside Meteor+:
 * - Equips Elytra automatically when jumping/falling in mid-air (supports 2-step Space: 1st press equips Elytra without gliding, 2nd press deploys glide + triggers Meteor ElytraBoost).
 * - Restores your best Chestplate automatically after landing on the ground.
 * - Replaces low-durability Elytra mid-flight so you never fall out of the sky.
 * - Detects nearby Experience Orbs and equips a damaged Mending Elytra to repair it, then restores Chestplate.
 * - Supports a manual instant-swap hotkey.
 */
public class AutoElytraSwapEngine {
    private static final int CHEST_MENU_SLOT = 6; // InventoryMenu armor chest slot

    private static Method elytraBoostMethod;
    private static boolean elytraBoostMethodLookedUp = false;

    private final Minecraft mc = Minecraft.getInstance();

    private final Setting<Boolean> enabled;
    private final Setting<Boolean> equipInAir;
    private final Setting<Boolean> equipOnMidAirJump;
    private final Setting<Boolean> twoStepGlideBoost;
    private final Setting<Double> minFallDistance;
    private final Setting<Boolean> autoDeployGlide;
    private final Setting<Boolean> restoreOnLand;
    private final Setting<Integer> landDelayTicks;
    private final Setting<Keybind> manualSwapKey;
    private final Setting<Keybind> holdDisableKey;
    private final Setting<Boolean> replaceLowDurability;
    private final Setting<Integer> minDurability;
    private final Setting<Boolean> mendNearbyXp;
    private final Setting<Double> xpDetectRadius;
    private final Setting<Integer> mendThresholdPct;
    private final Setting<Boolean> showHints;

    private int swapCooldownTicks = 0;
    private int groundedTicks = 0;
    private int airTicks = 0;
    private int pendingDeployTicks = 0;
    private int pendingBoostTicks = 0;
    private int boostGraceTicks = 0;
    private boolean prevJumpDown = false;
    private boolean prevFallFlying = false;
    private boolean jumpReleasedInAir = false;
    private boolean armedSecondPressBoost = false;
    private boolean prevManualKeyDown = false;
    private boolean manualElytraLocked = false;
    private boolean mendingSwapActive = false;
    private int mendNoXpTicks = 0;
    private int lastChestplateMenuSlot = -1;
    private int xpProbeTickCounter = 0;

    public AutoElytraSwapEngine(Settings settings) {
        SettingGroup sg = settings.createGroup("Auto Elytra Swap");

        this.enabled = sg.add(new BoolSetting.Builder()
                .name("auto-elytra-swap")
                .description("Auto-swap between Chestplate and Elytra on mid-air jump/fall, restore Chestplate on land, replace low-durability Elytra, and auto-mend with nearby XP orbs.")
                .defaultValue(true)
                .onChanged(v -> {
                    if (!v) resetRuntimeState();
                })
                .build());

        this.equipInAir = sg.add(new BoolSetting.Builder()
                .name("equip-in-air")
                .description("Automatically swap Chestplate -> Elytra when jumping in mid-air or falling.")
                .defaultValue(true)
                .visible(enabled::get)
                .build());

        this.equipOnMidAirJump = sg.add(new BoolSetting.Builder()
                .name("mid-air-jump-trigger")
                .description("Equip Elytra immediately when pressing Space while airborne.")
                .defaultValue(true)
                .visible(() -> enabled.get() && equipInAir.get())
                .build());

        this.twoStepGlideBoost = sg.add(new BoolSetting.Builder()
                .name("two-step-glide-boost")
                .description("1st mid-air Space equips Elytra without gliding; 2nd Space deploys glide and triggers Meteor ElytraBoost.")
                .defaultValue(true)
                .visible(() -> enabled.get() && equipInAir.get() && equipOnMidAirJump.get())
                .build());

        this.minFallDistance = sg.add(new DoubleSetting.Builder()
                .name("min-fall-distance")
                .description("Also auto-equip Elytra if falling farther than this many blocks (0 = disable fall trigger).")
                .defaultValue(2.5)
                .range(0.0, 20.0)
                .sliderRange(0.0, 10.0)
                .visible(() -> enabled.get() && equipInAir.get())
                .build());

        this.autoDeployGlide = sg.add(new BoolSetting.Builder()
                .name("auto-deploy-glide")
                .description("Automatically open Elytra glide right after swapping it on in mid-air (ignored for 1st Space when Two-Step Glide Boost is on).")
                .defaultValue(true)
                .visible(() -> enabled.get() && equipInAir.get())
                .build());

        this.restoreOnLand = sg.add(new BoolSetting.Builder()
                .name("restore-on-land")
                .description("Automatically swap Elytra -> Chestplate after landing on the ground.")
                .defaultValue(true)
                .visible(enabled::get)
                .build());

        this.landDelayTicks = sg.add(new IntSetting.Builder()
                .name("land-delay-ticks")
                .description("Ground ticks to wait before restoring Chestplate (prevents rapid swapping while bunny-hopping).")
                .defaultValue(4)
                .range(1, 30)
                .sliderRange(1, 20)
                .visible(() -> enabled.get() && restoreOnLand.get())
                .build());

        this.manualSwapKey = sg.add(new KeybindSetting.Builder()
                .name("elytra-swap-key")
                .description("Optional hotkey to manually toggle between Elytra and Chestplate anytime.")
                .defaultValue(Keybind.none())
                .visible(enabled::get)
                .build());

        this.holdDisableKey = sg.add(new KeybindSetting.Builder()
                .name("hold-disable-key")
                .description("Hold this key to temporarily disable Auto Elytra Swap (e.g., while using AirJump).")
                .defaultValue(Keybind.none())
                .visible(enabled::get)
                .build());

        this.replaceLowDurability = sg.add(new BoolSetting.Builder()
                .name("replace-low-durability")
                .description("Automatically swap to a healthier Elytra when remaining durability drops below threshold.")
                .defaultValue(true)
                .visible(enabled::get)
                .build());

        this.minDurability = sg.add(new IntSetting.Builder()
                .name("elytra-min-durability")
                .description("Minimum remaining Elytra durability before swapping to a fresh one.")
                .defaultValue(15)
                .range(2, 200)
                .sliderRange(2, 80)
                .visible(() -> enabled.get() && replaceLowDurability.get())
                .build());

        this.mendNearbyXp = sg.add(new BoolSetting.Builder()
                .name("mend-nearby-xp")
                .description("When XP orbs are nearby, automatically equip a damaged Mending Elytra from your inventory to repair it, then restore Chestplate once full or XP is gone.")
                .defaultValue(true)
                .visible(enabled::get)
                .build());

        this.xpDetectRadius = sg.add(new DoubleSetting.Builder()
                .name("xp-detect-radius")
                .description("Radius (blocks) around the player to detect nearby Experience Orbs for Mending repair.")
                .defaultValue(5.0)
                .range(2.0, 12.0)
                .sliderRange(2.0, 10.0)
                .visible(() -> enabled.get() && mendNearbyXp.get())
                .build());

        this.mendThresholdPct = sg.add(new IntSetting.Builder()
                .name("mend-threshold-pct")
                .description("Auto-equip a Mending Elytra for XP repair when its durability is below this percentage (100 = repair any damage).")
                .defaultValue(85)
                .range(10, 100)
                .sliderRange(20, 100)
                .visible(() -> enabled.get() && mendNearbyXp.get())
                .build());

        this.showHints = sg.add(new BoolSetting.Builder()
                .name("elytra-swap-hints")
                .description("Show actionbar notification on armor/elytra swap.")
                .defaultValue(true)
                .visible(enabled::get)
                .build());
    }

    public boolean isEnabled() {
        return enabled.get();
    }

    public void onActivate() {
        resetRuntimeState();
    }

    public void onDeactivate() {
        resetRuntimeState();
    }

    public void onGameLeft() {
        resetRuntimeState();
    }

    private void resetRuntimeState() {
        swapCooldownTicks = 0;
        groundedTicks = 0;
        airTicks = 0;
        pendingDeployTicks = 0;
        pendingBoostTicks = 0;
        boostGraceTicks = 0;
        prevJumpDown = false;
        prevFallFlying = false;
        jumpReleasedInAir = false;
        armedSecondPressBoost = false;
        prevManualKeyDown = false;
        manualElytraLocked = false;
        mendingSwapActive = false;
        mendNoXpTicks = 0;
        lastChestplateMenuSlot = -1;
    }

    private void sendHint(String msg) {
        if (showHints.get() && mc != null && mc.player != null) {
            mc.player.sendOverlayMessage(Component.literal(msg));
        }
    }

    public void onTickPost() {
        if (!enabled.get()) return;
        if (mc == null || mc.player == null || mc.level == null || mc.gameMode == null || mc.options == null) {
            return;
        }
        if (swapCooldownTicks > 0) {
            swapCooldownTicks--;
        }

        Keybind pauseKb = holdDisableKey.get();
        if (pauseKb != null && pauseKb.isSet() && pauseKb.isPressed()) {
            pendingDeployTicks = 0;
            pendingBoostTicks = 0;
            boostGraceTicks = 0;
            armedSecondPressBoost = false;
            prevJumpDown = mc.options.keyJump.isDown();
            prevFallFlying = mc.player.isFallFlying();
            return;
        }

        boolean onGround = mc.player.onGround();
        boolean fallFlying = mc.player.isFallFlying();
        boolean jumpDown = mc.options.keyJump.isDown();
        boolean jumpPressedEdge = jumpDown && !prevJumpDown;
        ItemStack chestStack = mc.player.getItemBySlot(EquipmentSlot.CHEST);
        boolean wearingElytra = isElytra(chestStack);

        tickPendingDeployAndBoost(onGround, fallFlying);

        if (handleTwoStepSpaceBoost(onGround, fallFlying, jumpDown, jumpPressedEdge, wearingElytra)) {
            return;
        }

        boolean canClickInv = mc.player.containerMenu == mc.player.inventoryMenu
                && mc.player.containerMenu.getCarried().isEmpty();

        if (handleManualSwapHotkey(canClickInv, wearingElytra, jumpDown, fallFlying)) {
            return;
        }

        if (!canClickInv || swapCooldownTicks > 0) {
            if (!onGround) {
                airTicks++;
                if (!jumpDown) jumpReleasedInAir = true;
            }
            prevJumpDown = jumpDown;
            prevFallFlying = fallFlying;
            return;
        }

        if (handleXpMendingSwap(chestStack, wearingElytra, fallFlying, jumpDown)) {
            return;
        }

        handleDurabilityAndFlightSwap(chestStack, wearingElytra, onGround, fallFlying, jumpDown, jumpPressedEdge);
    }

    private void tickPendingDeployAndBoost(boolean onGround, boolean fallFlying) {
        if (pendingDeployTicks > 0) {
            if (onGround || fallFlying || mc.player.isInWater() || mc.player.getAbilities().flying) {
                pendingDeployTicks = 0;
            } else {
                // Retry START_FALL_FLYING until gliding engages
                if (pendingBoostTicks > 0 || (mc.player.getDeltaMovement().y <= 0.08 && (pendingDeployTicks % 2 == 0))) {
                    tryDeployElytra();
                }
                pendingDeployTicks--;
            }
        }

        if (pendingBoostTicks > 0) {
            if (onGround || mc.player.isInWater() || mc.player.getAbilities().flying) {
                pendingBoostTicks = 0;
                boostGraceTicks = 0;
            } else if (fallFlying) {
                if (hasActiveBoostFirework()) {
                    // Meteor ElytraBoost (e.g. Space keybind) already fired a boost -> do not double-boost
                    pendingBoostTicks = 0;
                    boostGraceTicks = 0;
                    sendHint("§a[AutoElytra] §fGlide + §6Boost!");
                } else if (boostGraceTicks > 0) {
                    boostGraceTicks--;
                } else {
                    pendingBoostTicks = 0;
                    if (triggerElytraBoost()) {
                        sendHint("§a[AutoElytra] §fGlide + §6Boost!");
                    } else {
                        sendHint("§e[AutoElytra] §fGliding §7(enable ElytraBoost for auto-boost)");
                    }
                }
            } else {
                pendingBoostTicks--;
            }
        }
    }

    private boolean handleTwoStepSpaceBoost(boolean onGround, boolean fallFlying, boolean jumpDown, boolean jumpPressedEdge, boolean wearingElytra) {
        if (twoStepGlideBoost.get() && equipInAir.get() && equipOnMidAirJump.get()
                && wearingElytra && !onGround
                && !mc.player.isInWater() && !mc.player.isInLava()
                && !mc.player.onClimbable() && !mc.player.getAbilities().flying
                && mc.gui.screen() == null
                && !prevFallFlying && jumpPressedEdge
                && (armedSecondPressBoost || (airTicks >= 2 && jumpReleasedInAir))) {
            armedSecondPressBoost = false;
            manualElytraLocked = false;
            if (!fallFlying) {
                tryDeployElytra();
                pendingDeployTicks = 12;
                pendingBoostTicks = 18;
                boostGraceTicks = 1;
            } else {
                // Vanilla already deployed Elytra on this tick -> wait 1 tick to see if Space-bound ElytraBoost already fired
                pendingDeployTicks = 0;
                if (hasActiveBoostFirework()) {
                    pendingBoostTicks = 0;
                    boostGraceTicks = 0;
                    sendHint("§a[AutoElytra] §fGlide + §6Boost!");
                } else {
                    pendingBoostTicks = 6;
                    boostGraceTicks = 1;
                }
            }
            prevJumpDown = jumpDown;
            prevFallFlying = fallFlying;
            return true;
        }
        return false;
    }

    private boolean handleManualSwapHotkey(boolean canClickInv, boolean wearingElytra, boolean jumpDown, boolean fallFlying) {
        Keybind kb = manualSwapKey.get();
        boolean manualDown = mc.gui.screen() == null && kb != null && kb.isSet() && kb.isPressed();
        if (manualDown && !prevManualKeyDown && canClickInv && swapCooldownTicks == 0) {
            mendingSwapActive = false;
            mendNoXpTicks = 0;
            armedSecondPressBoost = false;
            if (wearingElytra) {
                if (equipBestChestplate()) {
                    manualElytraLocked = false;
                    sendHint("§b[AutoElytra] §fSwapped to §aChestplate");
                }
            } else {
                if (equipBestElytra(false)) {
                    manualElytraLocked = true;
                    sendHint("§b[AutoElytra] §fSwapped to §dElytra");
                }
            }
            prevManualKeyDown = true;
            prevJumpDown = jumpDown;
            prevFallFlying = fallFlying;
            return true;
        }
        prevManualKeyDown = manualDown;
        return false;
    }

    private boolean handleXpMendingSwap(ItemStack chestStack, boolean wearingElytra, boolean fallFlying, boolean jumpDown) {
        if (mendNearbyXp.get() && !fallFlying) {
            boolean currentNeedsMend = wearingElytra && hasMending(chestStack) && chestStack.getDamageValue() > 0;
            int mendThreshold = mendThresholdPct.get();
            boolean anyDamagedMend = currentNeedsMend || hasAnyDamagedMendingElytra(mendThreshold);
            boolean xpNearby = anyDamagedMend && (mendingSwapActive || (xpProbeTickCounter++ % 4 == 0)) && hasNearbyXpOrbs();
            if (xpNearby) {
                mendNoXpTicks = 0;
                if (currentNeedsMend) {
                    mendingSwapActive = true;
                    prevJumpDown = jumpDown;
                    prevFallFlying = fallFlying;
                    return true; // Keep wearing it while absorbing XP orbs
                }
                int damagedMendSlot = findDamagedMendingElytraSlot(mendThreshold);
                if (damagedMendSlot >= 0) {
                    if (isChestplate(chestStack)) {
                        lastChestplateMenuSlot = damagedMendSlot;
                    }
                    performChestSwap(damagedMendSlot);
                    mendingSwapActive = true;
                    sendHint("§a[AutoElytra] §fXP nearby -> equipping Mending Elytra to repair");
                    prevJumpDown = jumpDown;
                    prevFallFlying = fallFlying;
                    return true;
                }
                // All Mending Elytras are full -> allow restoring Chestplate
                if (mendingSwapActive) {
                    mendingSwapActive = false;
                }
            } else if (mendingSwapActive) {
                if (++mendNoXpTicks >= 10) {
                    mendingSwapActive = false;
                    mendNoXpTicks = 0;
                } else {
                    prevJumpDown = jumpDown;
                    prevFallFlying = fallFlying;
                    return true; // Brief grace window for XP farm stream
                }
            }
        } else {
            mendingSwapActive = false;
            mendNoXpTicks = 0;
        }

        return false;
    }

    private void handleDurabilityAndFlightSwap(ItemStack chestStack, boolean wearingElytra, boolean onGround, boolean fallFlying, boolean jumpDown, boolean jumpPressedEdge) {
        // 3. Low-durability Elytra auto-replacement (skip while actively mending on ground)
        if (wearingElytra && replaceLowDurability.get() && !mendingSwapActive) {
            int rem = getRemainingDurability(chestStack);
            if (rem <= minDurability.get()) {
                int freshSlot = findBestElytraSlot(rem + 1);
                if (freshSlot >= 0) {
                    performChestSwap(freshSlot);
                    sendHint("§e[AutoElytra] §fReplaced low-durability Elytra (§c" + rem + "§f left)");
                    if (fallFlying || !onGround) {
                        pendingDeployTicks = 12;
                    }
                    prevJumpDown = jumpDown;
                    prevFallFlying = fallFlying;
                    return;
                }
            }
        }

        prevJumpDown = jumpDown;
        prevFallFlying = fallFlying;

        if (onGround && !fallFlying) {
            groundedTicks++;
            airTicks = 0;
            jumpReleasedInAir = false;
            armedSecondPressBoost = false;
            pendingBoostTicks = 0;
            // 4. Auto-restore Chestplate after landing
            if (wearingElytra && restoreOnLand.get() && !manualElytraLocked && !mendingSwapActive
                    && groundedTicks >= landDelayTicks.get()) {
                if (equipBestChestplate()) {
                    sendHint("§b[AutoElytra] §fLanded -> §aChestplate");
                }
            }
            return;
        }

        groundedTicks = 0;
        airTicks++;
        if (!jumpDown) {
            jumpReleasedInAir = true;
        }
        if (fallFlying) {
            manualElytraLocked = false;
            armedSecondPressBoost = false;
            return;
        }

        // 5. Airborne auto-equip Elytra (require Space to be released in air first so a normal 1st ground jump never triggers it)
        if (!wearingElytra && equipInAir.get()
                && !mc.player.isInWater()
                && !mc.player.isInLava()
                && !mc.player.onClimbable()
                && !mc.player.getAbilities().flying) {
            boolean byJump = equipOnMidAirJump.get() && airTicks >= 2 && jumpReleasedInAir && jumpPressedEdge;
            double fallTrig = minFallDistance.get();
            boolean byFall = fallTrig > 0.0 && mc.player.fallDistance >= fallTrig && mc.player.getDeltaMovement().y < -0.15;
            if (byJump || byFall) {
                if (equipBestElytra(true)) {
                    manualElytraLocked = false;
                    mendingSwapActive = false;
                    if (byJump && twoStepGlideBoost.get()) {
                        // 1st mid-air Space: equip Elytra only (no deploy yet); 2nd Space will deploy + boost
                        armedSecondPressBoost = true;
                        pendingDeployTicks = 0;
                        pendingBoostTicks = 0;
                        sendHint("§b[AutoElytra] §fEquipped §dElytra §7(Space again -> glide + boost)");
                    } else {
                        armedSecondPressBoost = false;
                        if (autoDeployGlide.get()) {
                            pendingDeployTicks = 12;
                        }
                        sendHint("§b[AutoElytra] §fAirborne -> §dElytra");
                    }
                }
            }
        }
    }

    private boolean hasActiveBoostFirework() {
        if (mc == null || mc.player == null || mc.level == null) return false;
        AABB box = mc.player.getBoundingBox().inflate(3.5);
        return !mc.level.getEntitiesOfClass(FireworkRocketEntity.class, box, Entity::isAlive).isEmpty();
    }

    private boolean triggerElytraBoost() {
        ElytraBoost eb = Modules.get().get(ElytraBoost.class);
        if (eb == null || !eb.isActive()) return false;
        try {
            if (!elytraBoostMethodLookedUp) {
                elytraBoostMethodLookedUp = true;
                Method m = ElytraBoost.class.getDeclaredMethod("boost");
                m.setAccessible(true);
                elytraBoostMethod = m;
            }
            if (elytraBoostMethod != null) {
                elytraBoostMethod.invoke(eb);
                return true;
            }
        } catch (Throwable t) {
            DiagnosticLog.debugOnce("AutoElytraSwapEngine:catch-1", "Handled exception in AutoElytraSwapEngine", t);
        }
        return false;
    }

    private boolean hasAnyDamagedMendingElytra(int maxDurabilityPct) {
        return findDamagedMendingElytraSlot(maxDurabilityPct) >= 0;
    }

    private boolean hasNearbyXpOrbs() {
        if (mc == null || mc.player == null || mc.level == null) return false;
        double r = xpDetectRadius.get();
        AABB box = mc.player.getBoundingBox().inflate(r);
        return !mc.level.getEntitiesOfClass(ExperienceOrb.class, box, Entity::isAlive).isEmpty();
    }

    private int findDamagedMendingElytraSlot(int maxDurabilityPct) {
        int bestSlot = -1;
        int lowestRem = Integer.MAX_VALUE;
        for (int slot = 9; slot <= 45; slot++) {
            ItemStack st = mc.player.inventoryMenu.getSlot(slot).getItem();
            if (!isElytra(st) || !hasMending(st)) continue;
            int maxD = st.getMaxDamage();
            if (maxD <= 0) continue;
            if (st.getDamageValue() <= 0) continue;
            int rem = maxD - st.getDamageValue();
            if (maxDurabilityPct < 100 && rem * 100 >= maxDurabilityPct * maxD) continue;
            if (rem < lowestRem) {
                lowestRem = rem;
                bestSlot = slot;
            }
        }
        return bestSlot;
    }

    private static boolean hasMending(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        ItemEnchantments enchs = stack.get(DataComponents.ENCHANTMENTS);
        if (enchs == null || enchs.isEmpty()) return false;
        for (Holder<Enchantment> holder : enchs.keySet()) {
            if (holder.is(Enchantments.MENDING)) {
                return true;
            }
        }
        return false;
    }

    private void tryDeployElytra() {
        if (mc == null || mc.player == null || mc.getConnection() == null) return;
        if (mc.player.onGround() || mc.player.isFallFlying() || mc.player.isInWater() || mc.player.getAbilities().flying) {
            return;
        }
        ItemStack chest = mc.player.getItemBySlot(EquipmentSlot.CHEST);
        if (!isUsableElytra(chest)) return;
        mc.getConnection().send(new ServerboundPlayerCommandPacket(mc.player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
    }

    private boolean equipBestElytra(boolean requireUsable) {
        int minRem = requireUsable ? Math.max(2, replaceLowDurability.get() ? minDurability.get() + 1 : 2) : 2;
        int slot = findBestElytraSlot(minRem);
        if (slot < 0 && minRem > 2) {
            slot = findBestElytraSlot(2);
        }
        if (slot < 0) return false;
        ItemStack currentChest = mc.player.getItemBySlot(EquipmentSlot.CHEST);
        if (isChestplate(currentChest)) {
            lastChestplateMenuSlot = slot;
        }
        performChestSwap(slot);
        return true;
    }

    private boolean equipBestChestplate() {
        int slot = -1;
        if (lastChestplateMenuSlot >= 9 && lastChestplateMenuSlot <= 45) {
            ItemStack remembered = mc.player.inventoryMenu.getSlot(lastChestplateMenuSlot).getItem();
            if (isChestplate(remembered)) {
                slot = lastChestplateMenuSlot;
            }
        }
        if (slot < 0) {
            slot = findBestChestplateSlot();
        }
        if (slot < 0) return false;
        performChestSwap(slot);
        lastChestplateMenuSlot = -1;
        return true;
    }

    private void performChestSwap(int menuSlot) {
        if (mc == null || mc.player == null || mc.gameMode == null) return;
        if (menuSlot >= 36 && menuSlot <= 44) {
            mc.gameMode.handleContainerInput(0, CHEST_MENU_SLOT, menuSlot - 36, ContainerInput.SWAP, mc.player);
        } else {
            mc.gameMode.handleContainerInput(0, menuSlot, 0, ContainerInput.PICKUP, mc.player);
            mc.gameMode.handleContainerInput(0, CHEST_MENU_SLOT, 0, ContainerInput.PICKUP, mc.player);
            if (!mc.player.inventoryMenu.getCarried().isEmpty()) {
                mc.gameMode.handleContainerInput(0, menuSlot, 0, ContainerInput.PICKUP, mc.player);
            }
        }
        swapCooldownTicks = 4;
    }

    private int findBestElytraSlot(int minRemainingDurability) {
        int bestSlot = -1;
        int bestRem = -1;
        for (int slot = 9; slot <= 44; slot++) {
            ItemStack st = mc.player.inventoryMenu.getSlot(slot).getItem();
            if (!isElytra(st)) continue;
            int rem = getRemainingDurability(st);
            if (rem < minRemainingDurability) continue;
            if (rem > bestRem) {
                bestRem = rem;
                bestSlot = slot;
            }
        }
        return bestSlot;
    }

    private int findBestChestplateSlot() {
        int bestSlot = -1;
        int bestScore = -1;
        for (int slot = 9; slot <= 44; slot++) {
            ItemStack st = mc.player.inventoryMenu.getSlot(slot).getItem();
            if (!isChestplate(st)) continue;
            int score = scoreChestplate(st);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = slot;
            }
        }
        return bestSlot;
    }

    private static boolean isElytra(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.is(Items.ELYTRA);
    }

    private static boolean isUsableElytra(ItemStack stack) {
        return isElytra(stack) && getRemainingDurability(stack) > 1;
    }

    private static int getRemainingDurability(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.isDamageableItem()) return 0;
        return stack.getMaxDamage() - stack.getDamageValue();
    }

    private static boolean isChestplate(ItemStack stack) {
        if (stack == null || stack.isEmpty() || stack.is(Items.ELYTRA)) return false;
        Equippable eq = stack.get(DataComponents.EQUIPPABLE);
        return eq != null && eq.slot() == EquipmentSlot.CHEST;
    }

    private static int scoreChestplate(ItemStack stack) {
        Item item = stack.getItem();
        int tier;
        if (item == Items.NETHERITE_CHESTPLATE) tier = 600;
        else if (item == Items.DIAMOND_CHESTPLATE) tier = 500;
        else if (item == Items.IRON_CHESTPLATE) tier = 400;
        else if (item == Items.CHAINMAIL_CHESTPLATE) tier = 300;
        else if (item == Items.GOLDEN_CHESTPLATE) tier = 200;
        else tier = 100;
        int enchBonus = stack.isEnchanted() ? 50 : 0;
        return tier + enchBonus + Math.min(49, getRemainingDurability(stack) / 20);
    }
}
