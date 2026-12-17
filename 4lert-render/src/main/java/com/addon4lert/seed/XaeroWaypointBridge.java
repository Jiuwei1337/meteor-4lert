package com.addon4lert.seed;

import com.addon4lert.util.DiagnosticLog;
import net.minecraft.resources.Identifier;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Zero-hard-dependency reflection bridge to Xaero's Minimap 26.6.x+ ThirdPartyWaypointManager API.
 * Adds ephemeral in-memory structure markers under {@code addon_4lert:seed_structures} that appear on
 * both Xaero's Minimap and Xaero's World Map without ever modifying or polluting the user's own waypoints.
 */
public final class XaeroWaypointBridge {
    private static final Identifier ORIGIN_ID = Identifier.fromNamespaceAndPath("addon_4lert", "seed_structures");
    private static final long RETRY_COOLDOWN_MS = 3000L;

    private static final class BridgeState {
        boolean resolved = false;
        boolean available = false;
        long nextRetryAtMs = 0L;

        Object minimapHudModule;
        Method getCurrentSessionMethod;
        Method getWorldManagerMethod;
        Method getCurrentWorldMethod;
        Method getContainerMethod;
        Method getThirdPartyWaypointManagerMethod;
        Method tpMgrGetMethod;
        Method tpClearMethod;
        Method tpAddMethod;
        Constructor<?> waypointCtor;
        Method waypointSetVisibilityMethod;
        Object purposeNormal;
        Object visLocal;
        Object visWorldMapLocal;
        final Map<String, Object> colorMap = new HashMap<>();
    }

    private static final BridgeState STATE = new BridgeState();

    private XaeroWaypointBridge() {}

    private static void resolveIfNeeded() {
        if (STATE.resolved) return;
        long now = System.currentTimeMillis();
        if (now < STATE.nextRetryAtMs) return;

        try {
            Class<?> builtInCls = Class.forName("xaero.hud.minimap.BuiltInHudModules");
            Field minimapField = builtInCls.getField("MINIMAP");
            STATE.minimapHudModule = minimapField.get(null);
            if (STATE.minimapHudModule == null) {
                // Xaero HUD module may not have finished initializing yet; retry later instead of locking out.
                STATE.nextRetryAtMs = now + RETRY_COOLDOWN_MS;
                return;
            }

            STATE.getCurrentSessionMethod = STATE.minimapHudModule.getClass().getMethod("getCurrentSession");

            Class<?> sessionCls = Class.forName("xaero.hud.minimap.module.MinimapSession");
            STATE.getWorldManagerMethod = sessionCls.getMethod("getWorldManager");

            Class<?> worldMgrCls = Class.forName("xaero.hud.minimap.world.MinimapWorldManager");
            STATE.getCurrentWorldMethod = worldMgrCls.getMethod("getCurrentWorld");

            Class<?> worldCls = Class.forName("xaero.hud.minimap.world.MinimapWorld");
            STATE.getContainerMethod = worldCls.getMethod("getContainer");

            Class<?> containerCls = Class.forName("xaero.hud.minimap.world.container.MinimapWorldContainer");
            STATE.getThirdPartyWaypointManagerMethod = containerCls.getMethod("getThirdPartyWaypointManager");

            Class<?> tpMgrCls = Class.forName("xaero.hud.minimap.waypoint.thirdparty.ThirdPartyWaypointManager");
            STATE.tpMgrGetMethod = tpMgrCls.getMethod("get", Identifier.class);

            Class<?> tpWaypointsCls = Class.forName("xaero.hud.minimap.waypoint.thirdparty.ThirdPartyWaypoints");
            Class<?> waypointCls = Class.forName("xaero.common.minimap.waypoints.Waypoint");
            STATE.tpClearMethod = tpWaypointsCls.getMethod("clear");
            STATE.tpAddMethod = tpWaypointsCls.getMethod("add", String.class, waypointCls);

            STATE.colorMap.clear();
            Class<?> colorCls = Class.forName("xaero.hud.minimap.waypoint.WaypointColor");
            for (Object c : colorCls.getEnumConstants()) {
                STATE.colorMap.put(((Enum<?>) c).name(), c);
            }

            Class<?> purposeCls = Class.forName("xaero.hud.minimap.waypoint.WaypointPurpose");
            for (Object p : purposeCls.getEnumConstants()) {
                if ("NORMAL".equals(((Enum<?>) p).name())) {
                    STATE.purposeNormal = p;
                    break;
                }
            }

            Class<?> visCls = Class.forName("xaero.hud.minimap.waypoint.WaypointVisibilityType");
            for (Object v : visCls.getEnumConstants()) {
                String n = ((Enum<?>) v).name();
                if ("LOCAL".equals(n)) STATE.visLocal = v;
                else if ("WORLD_MAP_LOCAL".equals(n)) STATE.visWorldMapLocal = v;
            }

            // Waypoint(int x, int y, int z, String name, String initials, WaypointColor color, WaypointPurpose purpose, boolean temporary, boolean yIncluded)
            STATE.waypointCtor = waypointCls.getConstructor(
                    int.class, int.class, int.class,
                    String.class, String.class,
                    colorCls, purposeCls,
                    boolean.class, boolean.class
            );
            STATE.waypointSetVisibilityMethod = waypointCls.getMethod("setVisibility", visCls);

            STATE.available = (STATE.purposeNormal != null && !STATE.colorMap.isEmpty());
            STATE.resolved = true;
        } catch (ClassNotFoundException e) {
            STATE.available = false;
            STATE.resolved = true;
            DiagnosticLog.debugOnce("xaero:not-installed", "Xaero's Minimap ThirdPartyWaypointManager not installed", e);
        } catch (Throwable t) {
            STATE.available = false;
            STATE.nextRetryAtMs = now + RETRY_COOLDOWN_MS;
            DiagnosticLog.warnOnce("xaero:resolve-failed", "Failed to bind Xaero's Minimap ThirdPartyWaypointManager API", t);
        }
    }

    public static boolean isAvailable() {
        resolveIfNeeded();
        return STATE.available;
    }

    private static Object getThirdPartyBucket() {
        resolveIfNeeded();
        if (!STATE.available) return null;
        try {
            Object session = STATE.getCurrentSessionMethod.invoke(STATE.minimapHudModule);
            if (session == null) return null;
            Object worldMgr = STATE.getWorldManagerMethod.invoke(session);
            if (worldMgr == null) return null;
            Object world = STATE.getCurrentWorldMethod.invoke(worldMgr);
            if (world == null) return null;
            Object container = STATE.getContainerMethod.invoke(world);
            if (container == null) return null;
            Object tpMgr = STATE.getThirdPartyWaypointManagerMethod.invoke(container);
            if (tpMgr == null) return null;
            return STATE.tpMgrGetMethod.invoke(tpMgr, ORIGIN_ID);
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("xaero:get-bucket", "Failed to resolve Xaero ThirdPartyWaypoints bucket", t);
            return null;
        }
    }

    /**
     * Returns an identity token for Xaero's active ThirdPartyWaypoints bucket, or 0 if Xaero
     * has not finished initializing / switching worlds after join, respawn, or dimension change.
     */
    public static int getCurrentBucketIdentity() {
        Object bucket = getThirdPartyBucket();
        return bucket != null ? System.identityHashCode(bucket) : 0;
    }

    public static void clearMarkers() {
        Object bucket = getThirdPartyBucket();
        if (bucket == null) return;
        try {
            STATE.tpClearMethod.invoke(bucket);
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("xaero:clear-markers", "Failed to clear Xaero structure markers", t);
        }
    }

    public static int syncMarkers(List<StructureSimEngine.PredictedStructure> structures, boolean worldMapOnly) {
        Object bucket = getThirdPartyBucket();
        if (bucket == null) return 0;
        try {
            STATE.tpClearMethod.invoke(bucket);
            if (structures == null || structures.isEmpty()) return 0;

            Object vis = worldMapOnly ? STATE.visWorldMapLocal : STATE.visLocal;
            Object defaultColor = STATE.colorMap.getOrDefault("YELLOW", STATE.colorMap.values().iterator().next());
            int added = 0;
            for (StructureSimEngine.PredictedStructure s : structures) {
                Object col = STATE.colorMap.getOrDefault(s.kind().xaeroColorName, defaultColor);
                Object wp = STATE.waypointCtor.newInstance(
                        s.blockX(), s.blockY(), s.blockZ(),
                        s.kind().displayName,
                        s.kind().symbol,
                        col,
                        STATE.purposeNormal,
                        true,
                        true
                );
                if (vis != null && STATE.waypointSetVisibilityMethod != null) {
                    STATE.waypointSetVisibilityMethod.invoke(wp, vis);
                }
                STATE.tpAddMethod.invoke(bucket, s.markerId(), wp);
                added++;
            }
            return added;
        } catch (Throwable t) {
            DiagnosticLog.warnOnce("xaero:sync-markers", "Failed to sync Xaero structure markers", t);
            return 0;
        }
    }
}
