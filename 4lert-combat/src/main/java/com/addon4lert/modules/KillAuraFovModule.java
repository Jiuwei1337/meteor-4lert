package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import com.addon4lert.util.KillAuraOverrideCoordinator;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.modules.Module;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

public class KillAuraFovModule extends Module {
    private static volatile boolean moduleActive = false;
    private static volatile boolean fovLimitEnabled = true;
    private static volatile double cachedMaxAngle = 45.0;
    private static volatile double cachedCosLimit = Math.cos(Math.toRadians(45.0));
    private static volatile boolean cachedClosestPoint = true;

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<Boolean> enableFovLimit = sgGeneral.add(new BoolSetting.Builder()
            .name("fov-limit")
            .description("Restrict Meteor KillAura targets to a 3D cone FOV around your crosshair.")
            .defaultValue(true)
            .onChanged(v -> fovLimitEnabled = v)
            .build());

    private final Setting<Double> maxAngle = sgGeneral.add(new DoubleSetting.Builder()
            .name("fov-angle")
            .description("Max 3D cone angle from crosshair in degrees (45 = +-45 deg cone, 90 = front hemisphere, 180 = all around).")
            .defaultValue(45.0)
            .range(1.0, 180.0)
            .sliderRange(5.0, 180.0)
            .visible(enableFovLimit::get)
            .onChanged(KillAuraFovModule::updateAngleCache)
            .build());

    private final Setting<Boolean> useClosestHitboxPoint = sgGeneral.add(new BoolSetting.Builder()
            .name("closest-hitbox-point")
            .description("Measure angle to the closest point on the target hitbox instead of its center.")
            .defaultValue(true)
            .visible(enableFovLimit::get)
            .onChanged(v -> cachedClosestPoint = v)
            .build());

    public KillAuraFovModule() {
        super(Addon4lert.CATEGORY_PLUS, "killaura-fov",
                "Restricts Meteor KillAura targets to a 3D cone FOV around your crosshair.");
    }

    private static void updateAngleCache(double deg) {
        cachedMaxAngle = deg;
        cachedCosLimit = Math.cos(Math.toRadians(deg));
    }

    @Override
    public void onActivate() {
        fovLimitEnabled = enableFovLimit.get();
        updateAngleCache(maxAngle.get());
        cachedClosestPoint = useClosestHitboxPoint.get();
        moduleActive = true;
    }

    @Override
    public void onDeactivate() {
        moduleActive = false;
    }

    public static boolean checkFovFast(Entity entity) {
        if (!moduleActive || !fovLimitEnabled || KillAuraOverrideCoordinator.isFovSuppressed() || cachedMaxAngle >= 180.0) {
            return true;
        }
        return isEntityWithinFov(Minecraft.getInstance(), entity, cachedCosLimit, cachedClosestPoint);
    }

    public static boolean isEntityWithinFov(Minecraft mc, Entity entity, double cosLimit, boolean closestPoint) {
        if (entity == null || mc == null || mc.player == null) return true;
        Vec3 eye = mc.player.getEyePosition();
        Vec3 look = mc.player.getLookAngle();
        double lx = look.x;
        double ly = look.y;
        double lz = look.z;
        double lookLenSq = lx * lx + ly * ly + lz * lz;
        if (lookLenSq < 1.0E-8) return true;
        if (Math.abs(lookLenSq - 1.0) > 1.0E-4) {
            double inv = 1.0 / Math.sqrt(lookLenSq);
            lx *= inv;
            ly *= inv;
            lz *= inv;
        }

        AABB box = entity.getBoundingBox();
        double cx = (box.minX + box.maxX) * 0.5;
        double cy = (box.minY + box.maxY) * 0.5;
        double cz = (box.minZ + box.maxZ) * 0.5;
        double tx;
        double ty;
        double tz;
        if (closestPoint) {
            double proj = (cx - eye.x) * lx + (cy - eye.y) * ly + (cz - eye.z) * lz;
            if (proj < 0.0) proj = 0.0;
            tx = Mth.clamp(eye.x + lx * proj, box.minX, box.maxX);
            ty = Mth.clamp(eye.y + ly * proj, box.minY, box.maxY);
            tz = Mth.clamp(eye.z + lz * proj, box.minZ, box.maxZ);
        } else {
            tx = cx;
            ty = cy;
            tz = cz;
        }

        double dx = tx - eye.x;
        double dy = ty - eye.y;
        double dz = tz - eye.z;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq < 1.0E-6) return true;

        double cosAngle = (lx * dx + ly * dy + lz * dz) / Math.sqrt(distSq);
        return cosAngle >= cosLimit;
    }

    @Override
    public String getInfoString() {
        if (KillAuraOverrideCoordinator.isFovSuppressed()) return "360°";
        return enableFovLimit.get() ? Math.round(maxAngle.get()) + "°" : "360°";
    }
}
