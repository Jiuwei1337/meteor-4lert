package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.util.PacketTrailRenderer;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;

/**
 * Standalone toggle & settings for the global 3D packet trail visualizer under 4lert Render.
 */
public class RenderPathModule extends Module {
    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Integer> renderDurationMs = sgGeneral.add(new IntSetting.Builder()
            .name("render-duration-ms")
            .description("How long the global 3D packet trail stays visible (ms).")
            .defaultValue(900)
            .range(150, 15000)
            .sliderRange(250, 15000)
            .onChanged(v -> PacketTrailRenderer.durationMs = v)
            .build());

    private final Setting<Double> minPlayerDistance = sgGeneral.add(new DoubleSetting.Builder()
            .name("min-player-distance")
            .description("Hide trail boxes and player ghost models closer than this distance to your own position.")
            .defaultValue(2.0)
            .range(0.0, 8.0)
            .sliderRange(0.0, 8.0)
            .onChanged(v -> PacketTrailRenderer.minPlayerDistance = v)
            .build());

    private final Setting<Boolean> renderPlayerModel = sgGeneral.add(new BoolSetting.Builder()
            .name("render-player-model")
            .description("Render your static textured local player model inside each 3D wireframe box.")
            .defaultValue(true)
            .onChanged(v -> PacketTrailRenderer.renderPlayerModel = v)
            .build());

    private final Setting<Double> modelAlpha = sgGeneral.add(new DoubleSetting.Builder()
            .name("model-alpha")
            .description("Opacity of the rendered player ghost models (0.1 = very translucent, 1.0 = solid).")
            .defaultValue(0.55)
            .range(0.1, 1.0)
            .sliderRange(0.1, 1.0)
            .visible(renderPlayerModel::get)
            .onChanged(v -> PacketTrailRenderer.modelAlpha = v.floatValue())
            .build());

    private final Setting<Boolean> modelFade = sgGeneral.add(new BoolSetting.Builder()
            .name("model-fade")
            .description("Smoothly fade ghost models out in exact sync with the 3D wireframe boxes.")
            .defaultValue(true)
            .visible(renderPlayerModel::get)
            .onChanged(v -> PacketTrailRenderer.modelFade = v)
            .build());

    public RenderPathModule() {
        super(Addon4lert.CATEGORY_RENDER, "render-path",
                "Global 3D wireframe & static player-model trail for all movement packets (Spear, Mace, TpPickup, Dodge, Printer).");
    }

    @Override
    public void onActivate() {
        PacketTrailRenderer.durationMs = renderDurationMs.get();
        PacketTrailRenderer.minPlayerDistance = minPlayerDistance.get();
        PacketTrailRenderer.renderPlayerModel = renderPlayerModel.get();
        PacketTrailRenderer.modelAlpha = modelAlpha.get().floatValue();
        PacketTrailRenderer.modelFade = modelFade.get();
        PacketTrailRenderer.enabled = true;
    }

    @Override
    public void onDeactivate() {
        PacketTrailRenderer.enabled = false;
        PacketTrailRenderer.clear();
    }
}
