package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.elytra.ElytraChaseController;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.settings.StringSetting;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;

public class ElytraChaseModule extends Module {
    public enum ChaseMode {
        Auto,
        ElytraChase,
        WalkFollow,
        CoordFlight
    }

    public enum TargetType {
        Player,
        Mob
    }

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<ChaseMode> chaseMode = sgGeneral.add(new EnumSetting.Builder<ChaseMode>()
            .name("chase-mode")
            .description("Auto: use Elytra if equipped, otherwise walk with Baritone #follow.")
            .defaultValue(ChaseMode.Auto)
            .build());

    private final Setting<TargetType> chaseTargetType = sgGeneral.add(new EnumSetting.Builder<TargetType>()
            .name("chase-target-type")
            .description("Follow a player or a mob/entity (mob always uses Baritone #follow).")
            .defaultValue(TargetType.Player)
            .visible(() -> chaseMode.get() != ChaseMode.CoordFlight)
            .build());

    private final Setting<String> chaseTargetName = sgGeneral.add(new StringSetting.Builder()
            .name("chase-target-name")
            .description("Player or entity name (e.g. pig). Leave empty for nearest/all players.")
            .defaultValue("")
            .visible(() -> chaseMode.get() != ChaseMode.CoordFlight)
            .build());

    private final Setting<Boolean> chaseShowHints = sgGeneral.add(new BoolSetting.Builder()
            .name("chase-show-hints")
            .description("Show chat and actionbar status messages while chasing.")
            .defaultValue(false)
            .onChanged(v -> ElytraChaseController.showHints = v)
            .build());

    private final Setting<Integer> gotoX = sgGeneral.add(new IntSetting.Builder()
            .name("goto-x")
            .description("Target X coordinate for CoordFlight.")
            .defaultValue(0)
            .noSlider()
            .visible(() -> chaseMode.get() == ChaseMode.CoordFlight)
            .build());

    private final Setting<Boolean> useGotoY = sgGeneral.add(new BoolSetting.Builder()
            .name("use-goto-y")
            .description("Specify a target Y coordinate (if off, Baritone chooses altitude).")
            .defaultValue(false)
            .visible(() -> chaseMode.get() == ChaseMode.CoordFlight)
            .build());

    private final Setting<Integer> gotoY = sgGeneral.add(new IntSetting.Builder()
            .name("goto-y")
            .description("Target Y coordinate.")
            .defaultValue(120)
            .noSlider()
            .visible(() -> chaseMode.get() == ChaseMode.CoordFlight && useGotoY.get())
            .build());

    private final Setting<Integer> gotoZ = sgGeneral.add(new IntSetting.Builder()
            .name("goto-z")
            .description("Target Z coordinate for CoordFlight.")
            .defaultValue(0)
            .noSlider()
            .visible(() -> chaseMode.get() == ChaseMode.CoordFlight)
            .build());

    private final Setting<Boolean> autoTakeoff = sgGeneral.add(new BoolSetting.Builder()
            .name("auto-takeoff")
            .description("Automatically jump and deploy Elytra from the ground.")
            .defaultValue(true)
            .onChanged(v -> ElytraChaseController.autoTakeoff = v)
            .build());

    private final Setting<Boolean> takeoffFirework = sgGeneral.add(new BoolSetting.Builder()
            .name("takeoff-firework")
            .description("Use a safe (non-explosive) firework rocket on takeoff.")
            .defaultValue(true)
            .onChanged(v -> ElytraChaseController.takeoffFirework = v)
            .build());

    private final Setting<Integer> hoverOffset = sgGeneral.add(new IntSetting.Builder()
            .name("hover-offset")
            .description("Altitude offset above the chased player.")
            .defaultValue(2)
            .range(-2, 20)
            .sliderRange(-2, 20)
            .onChanged(v -> ElytraChaseController.hoverOffset = v)
            .build());

    private final Setting<Double> stopDistance = sgGeneral.add(new DoubleSetting.Builder()
            .name("stop-distance")
            .description("Distance at which to pause/stop Baritone flight.")
            .defaultValue(4.0)
            .range(1.0, 25.0)
            .sliderRange(1.0, 25.0)
            .onChanged(v -> ElytraChaseController.stopDistance = v.floatValue())
            .build());

    private final Setting<Double> updateInterval = sgGeneral.add(new DoubleSetting.Builder()
            .name("update-interval")
            .description("Seconds between Baritone #goal updates while chasing.")
            .defaultValue(1.0)
            .range(0.3, 5.0)
            .sliderRange(0.3, 5.0)
            .onChanged(v -> ElytraChaseController.updateIntervalSec = v.floatValue())
            .build());

    public ElytraChaseModule() {
        super(Addon4lert.CATEGORY_PLUS, "elytra-chase",
                "Elytra / Baritone player & mob chase and coordinate flight (use Meteor module bind to toggle).");
    }

    public void syncChaseSettings() {
        ElytraChaseController.showHints = chaseShowHints.get();
        ElytraChaseController.autoTakeoff = autoTakeoff.get();
        ElytraChaseController.takeoffFirework = takeoffFirework.get();
        ElytraChaseController.hoverOffset = hoverOffset.get();
        ElytraChaseController.stopDistance = stopDistance.get().floatValue();
        ElytraChaseController.updateIntervalSec = updateInterval.get().floatValue();
    }

    private void startChase() {
        syncChaseSettings();
        ChaseMode m = chaseMode.get();
        if (m == ChaseMode.CoordFlight) {
            ElytraChaseController.startGoto(gotoX.get(), useGotoY.get() ? gotoY.get() : null, gotoZ.get());
        } else {
            ElytraChaseController.Mode ctrlMode = switch (m) {
                case ElytraChase -> ElytraChaseController.Mode.ELYTRA_CHASE;
                case WalkFollow -> ElytraChaseController.Mode.WALK_FOLLOW;
                default -> ElytraChaseController.Mode.AUTO_CHASE;
            };
            ElytraChaseController.startChase(ctrlMode, chaseTargetType.get() == TargetType.Mob, chaseTargetName.get());
        }
    }

    @Override
    public void onActivate() {
        if (mc != null && mc.player != null && mc.level != null) {
            startChase();
        }
    }

    @Override
    public void onDeactivate() {
        if (ElytraChaseController.isActive()) {
            ElytraChaseController.stop(true);
        }
    }

    @EventHandler
    private void onTickPost(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null) return;
        if (ElytraChaseController.isActive()) {
            ElytraChaseController.onClientTick(mc);
        } else {
            toggle();
        }
    }

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        if (mc == null || mc.player == null || mc.level == null) return;
        if (ElytraChaseController.isActive()) {
            ElytraChaseController.onRender3D(event);
        }
    }

    @Override
    public String getInfoString() {
        return ElytraChaseController.isActive() ? "Active" : null;
    }
}
