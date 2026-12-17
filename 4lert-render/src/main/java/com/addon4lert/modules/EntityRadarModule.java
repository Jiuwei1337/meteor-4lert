package com.addon4lert.modules;

import com.addon4lert.Addon4lert;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.render.Render2DEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.DoubleSetting;
import meteordevelopment.meteorclient.settings.EntityTypeListSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.ItemListSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.systems.friends.Friends;
import meteordevelopment.meteorclient.gui.GuiTheme;
import meteordevelopment.meteorclient.gui.widgets.WWidget;
import meteordevelopment.meteorclient.gui.widgets.containers.WHorizontalList;
import meteordevelopment.meteorclient.gui.widgets.pressable.WButton;
import meteordevelopment.meteorclient.systems.modules.Module;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import meteordevelopment.meteorclient.utils.render.RenderUtils;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3x2fStack;

import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure client-side read-only entity monitor with a 2D HUD radar and optional 3D tracers.
 * Tracks loaded players (pinned at top with enter-range alerts), aggregated dropped items,
 * and configurable non-item entities/vehicles without sending any network packets.
 */
public class EntityRadarModule extends Module {
    public enum ItemSortMode {
        Distance,
        Count
    }

    public enum ItemFilterMode {
        All,
        Whitelist,
        Blacklist
    }

    private record HudLine(String text, int argb) {}

    private static final class ItemAggregate {
        final String localizedName;
        int totalCount;
        double nearestDistSq;

        ItemAggregate(String localizedName, int initialCount, double initialDistSq) {
            this.localizedName = localizedName;
            this.totalCount = initialCount;
            this.nearestDistSq = initialDistSq;
        }
    }

    private static final class EntityAggregate {
        final String localizedName;
        int count;
        double nearestDistSq;

        EntityAggregate(String localizedName, double initialDistSq) {
            this.localizedName = localizedName;
            this.count = 1;
            this.nearestDistSq = initialDistSq;
        }
    }

    private final SettingGroup sgPlayers = settings.createGroup("Players");
    private final SettingGroup sgItems = settings.createGroup("Dropped Items");
    private final SettingGroup sgEntities = settings.createGroup("Entities & Vehicles");
    private final SettingGroup sgTracers = settings.createGroup("3D Tracers");
    private final SettingGroup sgHud = settings.createGroup("HUD Layout");

    // --- Players ---
    private final Setting<Boolean> showPlayers = sgPlayers.add(new BoolSetting.Builder()
            .name("show-players")
            .description("Display loaded players pinned at the top of the radar HUD.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> ignoreNpcs = sgPlayers.add(new BoolSetting.Builder()
            .name("ignore-npcs")
            .description("Ignore players not present in the server Tab list (filters out NPCs and fake players).")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> ignoreFriends = sgPlayers.add(new BoolSetting.Builder()
            .name("ignore-friends")
            .description("Exclude Meteor Friends from player monitoring, alerts, and tracers.")
            .defaultValue(false)
            .build());

    private final Setting<Integer> maxPlayerRange = sgPlayers.add(new IntSetting.Builder()
            .name("max-player-range")
            .description("Maximum distance (blocks) to monitor, alert, display, and trace players (0 = unlimited).")
            .defaultValue(256)
            .range(0, 2048)
            .sliderRange(0, 512)
            .build());

    private final Setting<Boolean> showPlayerCoords = sgPlayers.add(new BoolSetting.Builder()
            .name("show-player-coords")
            .description("Append block coordinates to each player entry on the HUD.")
            .defaultValue(false)
            .visible(showPlayers::get)
            .build());

    private final Setting<Boolean> showPlayerHealth = sgPlayers.add(new BoolSetting.Builder()
            .name("show-player-health")
            .description("Append current health (including absorption) to each player entry on the HUD.")
            .defaultValue(false)
            .visible(showPlayers::get)
            .build());

    private final Setting<Boolean> playerAlertSound = sgPlayers.add(new BoolSetting.Builder()
            .name("player-alert-sound")
            .description("Play a client-side alert sound when a new player enters render distance.")
            .defaultValue(true)
            .build());

    private final Setting<Double> alertSoundVolume = sgPlayers.add(new DoubleSetting.Builder()
            .name("alert-sound-volume")
            .description("Volume of the player entry alert sound (values > 1.0 stack crisp UI chimes for extra loudness).")
            .defaultValue(2.0)
            .range(0.0, 4.0)
            .sliderRange(0.0, 4.0)
            .visible(playerAlertSound::get)
            .build());

    private final Setting<Double> alertSoundPitch = sgPlayers.add(new DoubleSetting.Builder()
            .name("alert-sound-pitch")
            .description("Pitch of the player entry alert sound.")
            .defaultValue(1.2)
            .range(0.5, 2.0)
            .sliderRange(0.5, 2.0)
            .visible(playerAlertSound::get)
            .build());

    private final Setting<Boolean> playerAlertChat = sgPlayers.add(new BoolSetting.Builder()
            .name("player-alert-chat")
            .description("Print a client-side chat notice with the name and distance of newly entered players.")
            .defaultValue(true)
            .build());

    // --- Dropped Items ---
    private final Setting<Boolean> showItems = sgItems.add(new BoolSetting.Builder()
            .name("show-items")
            .description("Display aggregated dropped items below players on the HUD.")
            .defaultValue(true)
            .build());

    private final Setting<ItemSortMode> itemSortMode = sgItems.add(new EnumSetting.Builder<ItemSortMode>()
            .name("item-sort-mode")
            .description("Sort aggregated dropped items by nearest distance or total stack count.")
            .defaultValue(ItemSortMode.Distance)
            .visible(showItems::get)
            .build());

    private final Setting<Integer> maxItemLines = sgItems.add(new IntSetting.Builder()
            .name("max-item-lines")
            .description("Maximum number of dropped item lines shown on the HUD.")
            .defaultValue(10)
            .range(1, 50)
            .sliderRange(1, 30)
            .visible(showItems::get)
            .build());

    private final Setting<ItemFilterMode> itemFilterMode = sgItems.add(new EnumSetting.Builder<ItemFilterMode>()
            .name("item-filter-mode")
            .description("All: track all dropped items; Whitelist: only listed items; Blacklist: ignore listed items.")
            .defaultValue(ItemFilterMode.All)
            .build());

    private final Setting<List<Item>> filterItems = sgItems.add(new ItemListSetting.Builder()
            .name("filter-items")
            .description("Item list used by Whitelist or Blacklist filter mode.")
            .visible(() -> itemFilterMode.get() != ItemFilterMode.All)
            .onChanged(v -> rebuildFilterItemCache(v))
            .build());

    // --- Specific Entities / Vehicles ---
    private final Setting<Boolean> showEntities = sgEntities.add(new BoolSetting.Builder()
            .name("show-entities")
            .description("Display aggregated tracked entities and vehicles below dropped items.")
            .defaultValue(true)
            .build());

    private final Setting<Set<EntityType<?>>> trackedEntities = sgEntities.add(new EntityTypeListSetting.Builder()
            .name("tracked-entities")
            .description("Non-item entity types to aggregate and optionally trace.")
            .defaultValue(
                    EntityTypes.CHEST_MINECART,
                    EntityTypes.HOPPER_MINECART,
                    EntityTypes.OAK_BOAT,
                    EntityTypes.OAK_CHEST_BOAT,
                    EntityTypes.SPRUCE_BOAT,
                    EntityTypes.SPRUCE_CHEST_BOAT,
                    EntityTypes.BIRCH_BOAT,
                    EntityTypes.BIRCH_CHEST_BOAT,
                    EntityTypes.JUNGLE_BOAT,
                    EntityTypes.JUNGLE_CHEST_BOAT,
                    EntityTypes.ACACIA_BOAT,
                    EntityTypes.ACACIA_CHEST_BOAT,
                    EntityTypes.DARK_OAK_BOAT,
                    EntityTypes.DARK_OAK_CHEST_BOAT,
                    EntityTypes.MANGROVE_BOAT,
                    EntityTypes.MANGROVE_CHEST_BOAT,
                    EntityTypes.CHERRY_BOAT,
                    EntityTypes.CHERRY_CHEST_BOAT,
                    EntityTypes.PALE_OAK_BOAT,
                    EntityTypes.PALE_OAK_CHEST_BOAT,
                    EntityTypes.BAMBOO_RAFT,
                    EntityTypes.BAMBOO_CHEST_RAFT
            )
            .build());

    private final Setting<Boolean> showEntityDistance = sgEntities.add(new BoolSetting.Builder()
            .name("show-entity-distance")
            .description("Append the nearest distance to each tracked entity summary line.")
            .defaultValue(true)
            .visible(showEntities::get)
            .build());

    private final Setting<Integer> maxEntityLines = sgEntities.add(new IntSetting.Builder()
            .name("max-entity-lines")
            .description("Maximum number of tracked entity lines shown on the HUD.")
            .defaultValue(12)
            .range(1, 50)
            .sliderRange(1, 30)
            .visible(showEntities::get)
            .build());

    // --- 3D Tracers ---
    private final Setting<Integer> maxTracerRange = sgTracers.add(new IntSetting.Builder()
            .name("max-tracer-range")
            .description("Maximum distance (blocks) to render 3D tracer lines (0 = unlimited).")
            .defaultValue(256)
            .range(0, 2048)
            .sliderRange(0, 512)
            .build());

    private final Setting<Boolean> playerTracers = sgTracers.add(new BoolSetting.Builder()
            .name("player-tracers")
            .description("Render 3D tracer lines to monitored players.")
            .defaultValue(true)
            .build());

    private final Setting<SettingColor> playerTracerColor = sgTracers.add(new ColorSetting.Builder()
            .name("player-tracer-color")
            .description("Color of 3D tracer lines drawn to players.")
            .defaultValue(new SettingColor(255, 70, 70, 220))
            .visible(playerTracers::get)
            .build());

    private final Setting<Boolean> entityTracers = sgTracers.add(new BoolSetting.Builder()
            .name("entity-tracers")
            .description("Render 3D tracer lines to tracked entities and vehicles.")
            .defaultValue(false)
            .build());

    private final Setting<SettingColor> entityTracerColor = sgTracers.add(new ColorSetting.Builder()
            .name("entity-tracer-color")
            .description("Color of 3D tracer lines drawn to tracked entities.")
            .defaultValue(new SettingColor(60, 220, 255, 200))
            .visible(entityTracers::get)
            .build());

    private final Setting<Boolean> itemTracers = sgTracers.add(new BoolSetting.Builder()
            .name("item-tracers")
            .description("Render 3D tracer lines to filtered dropped items.")
            .defaultValue(false)
            .build());

    private final Setting<SettingColor> itemTracerColor = sgTracers.add(new ColorSetting.Builder()
            .name("item-tracer-color")
            .description("Color of 3D tracer lines drawn to dropped items.")
            .defaultValue(new SettingColor(255, 220, 70, 180))
            .visible(itemTracers::get)
            .build());

    // --- HUD Layout ---
    private final Setting<Integer> hudX = sgHud.add(new IntSetting.Builder()
            .name("hud-x")
            .description("Horizontal screen position (in scaled GUI pixels) of the radar HUD.")
            .defaultValue(8)
            .range(0, 4000)
            .sliderRange(0, 1200)
            .build());

    private final Setting<Integer> hudY = sgHud.add(new IntSetting.Builder()
            .name("hud-y")
            .description("Vertical screen position (in scaled GUI pixels) of the radar HUD.")
            .defaultValue(8)
            .range(0, 4000)
            .sliderRange(0, 800)
            .build());

    private final Setting<Double> hudScale = sgHud.add(new DoubleSetting.Builder()
            .name("hud-scale")
            .description("Font scale multiplier for the radar HUD.")
            .defaultValue(1.0)
            .range(0.5, 2.5)
            .sliderRange(0.5, 2.0)
            .build());

    private final Setting<Boolean> hudShadow = sgHud.add(new BoolSetting.Builder()
            .name("hud-shadow")
            .description("Draw a drop shadow behind HUD text.")
            .defaultValue(true)
            .build());

    private final Setting<Boolean> hudBackground = sgHud.add(new BoolSetting.Builder()
            .name("hud-background")
            .description("Draw a semi-transparent backdrop behind radar lines for legibility.")
            .defaultValue(true)
            .build());

    private final Setting<SettingColor> hudBgColor = sgHud.add(new ColorSetting.Builder()
            .name("hud-bg-color")
            .description("Semi-transparent background color (adjust alpha for transparency).")
            .defaultValue(new SettingColor(10, 14, 24, 80))
            .visible(hudBackground::get)
            .build());

    private final Setting<SettingColor> playerHudColor = sgHud.add(new ColorSetting.Builder()
            .name("player-hud-color")
            .description("HUD text color for player entries.")
            .defaultValue(new SettingColor(255, 85, 85, 255))
            .build());

    private final Setting<SettingColor> itemHudColor = sgHud.add(new ColorSetting.Builder()
            .name("item-hud-color")
            .description("HUD text color for dropped item entries.")
            .defaultValue(new SettingColor(255, 230, 85, 255))
            .build());

    private final Setting<SettingColor> entityHudColor = sgHud.add(new ColorSetting.Builder()
            .name("entity-hud-color")
            .description("HUD text color for tracked entity and vehicle entries.")
            .defaultValue(new SettingColor(85, 235, 255, 255))
            .build());

    private static final int MAX_TRACERS_PER_CATEGORY = 256;
    private static final int HUD_REBUILD_INTERVAL_TICKS = 4;

    private final ObjectOpenHashSet<UUID> seenPlayers = new ObjectOpenHashSet<>();
    private final ObjectOpenHashSet<UUID> onlineUuidsPool = new ObjectOpenHashSet<>();
    private final ObjectOpenHashSet<UUID> currentPlayerIdsPool = new ObjectOpenHashSet<>();
    private final ReferenceOpenHashSet<Item> cachedFilterSet = new ReferenceOpenHashSet<>();
    private List<Item> lastFilterListRef = null;
    private int lastFilterListSize = -1;
    private final List<HudLine> cachedLines = new ArrayList<>();
    private final List<AbstractClientPlayer> cachedPlayers = new ArrayList<>();
    private final List<ItemEntity> cachedItems = new ArrayList<>();
    private final List<Entity> cachedEntities = new ArrayList<>();
    private ClientLevel lastLevel = null;
    private int cachedMaxHudWidth = 0;
    private int hudRebuildCountdown = 0;

    public EntityRadarModule() {
        super(Addon4lert.CATEGORY_RENDER, "entity-radar",
                "Client-side read-only 2D entity radar HUD and 3D tracers for players, dropped items, and vehicles/mobs.");
    }

    @Override
    public void onActivate() {
        resetState();
    }

    @Override
    public void onDeactivate() {
        resetState();
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        resetState();
    }

    private void resetState() {
        seenPlayers.clear();
        cachedLines.clear();
        cachedPlayers.clear();
        cachedItems.clear();
        cachedEntities.clear();
        lastLevel = null;
        cachedMaxHudWidth = 0;
        hudRebuildCountdown = 0;
    }

    private void rebuildFilterItemCache(List<Item> list) {
        cachedFilterSet.clear();
        if (list != null && !list.isEmpty()) {
            cachedFilterSet.addAll(list);
        }
        lastFilterListRef = list;
        lastFilterListSize = list != null ? list.size() : -1;
    }

    private boolean matchesItemFilter(Item item) {
        ItemFilterMode mode = itemFilterMode.get();
        if (mode == ItemFilterMode.All) return true;
        List<Item> list = filterItems.get();
        if (list != lastFilterListRef || (list != null && list.size() != lastFilterListSize)) {
            rebuildFilterItemCache(list);
        }
        boolean listed = cachedFilterSet.contains(item);
        return mode == ItemFilterMode.Whitelist ? listed : !listed;
    }

    private static int toArgb(Color c) {
        return ((c.a & 0xFF) << 24)
                | ((c.r & 0xFF) << 16)
                | ((c.g & 0xFF) << 8)
                | (c.b & 0xFF);
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null) {
            resetState();
            return;
        }
        if (lastLevel != mc.level) {
            seenPlayers.clear();
            lastLevel = mc.level;
        }

        Vec3 selfPos = mc.player.position();
        scanPlayers(selfPos);

        // Skip 75% of world scans when tracers are off
        boolean rebuildHudNow = (hudRebuildCountdown-- <= 0);
        if (rebuildHudNow) {
            hudRebuildCountdown = HUD_REBUILD_INTERVAL_TICKS - 1;
        }
        boolean needItemTracers = itemTracers.get();
        boolean needEntityTracers = entityTracers.get();
        boolean scanItemsNow = needItemTracers || (rebuildHudNow && showItems.get());
        boolean scanEntitiesNow = needEntityTracers || (rebuildHudNow && showEntities.get());
        cachedItems.clear();
        cachedEntities.clear();

        Map<Item, ItemAggregate> itemMap = (rebuildHudNow && showItems.get()) ? new HashMap<>() : null;
        Map<EntityType<?>, EntityAggregate> entityMap = (rebuildHudNow && showEntities.get()) ? new HashMap<>() : null;
        if (scanItemsNow || scanEntitiesNow) {
            scanItemsAndEntities(selfPos, scanItemsNow, scanEntitiesNow, needItemTracers, needEntityTracers, itemMap, entityMap);
        }

        if (rebuildHudNow) {
            rebuildHudLines(selfPos, itemMap, entityMap);
        }
    }

    private void scanPlayers(Vec3 selfPos) {
        // Build Tab-list UUID set for NPC filtering (reused ObjectOpenHashSet, zero allocation)
        ObjectOpenHashSet<UUID> onlineUuids = null;
        if (ignoreNpcs.get() && mc.getConnection() != null) {
            onlineUuidsPool.clear();
            onlineUuids = onlineUuidsPool;
            for (PlayerInfo pi : mc.getConnection().getOnlinePlayers()) {
                if (pi != null && pi.getProfile() != null && pi.getProfile().id() != null) {
                    onlineUuids.add(pi.getProfile().id());
                }
            }
        }

        cachedPlayers.clear();
        currentPlayerIdsPool.clear();
        boolean playedAlertThisTick = false;
        int maxRange = maxPlayerRange.get();
        double maxRangeSq = maxRange > 0 ? (double) maxRange * (double) maxRange : Double.POSITIVE_INFINITY;

        for (AbstractClientPlayer player : mc.level.players()) {
            if (player == null || player == mc.player || !player.isAlive()) continue;
            double distSq = selfPos.distanceToSqr(player.position());
            if (distSq > maxRangeSq) continue;
            UUID uuid = player.getUUID();
            if (onlineUuids != null && !onlineUuids.contains(uuid)) continue;
            if (ignoreFriends.get() && Friends.get().isFriend(player)) continue;

            cachedPlayers.add(player);
            currentPlayerIdsPool.add(uuid);

            if (!seenPlayers.contains(uuid)) {
                double dist = Math.sqrt(distSq);
                String name = player.getGameProfile() != null && player.getGameProfile().name() != null
                        ? player.getGameProfile().name()
                        : player.getName().getString();
                if (playerAlertChat.get()) {
                    info("Player entered range: %s (%.1fm)", name, dist);
                }
                if (playerAlertSound.get() && !playedAlertThisTick) {
                    playAlertSound();
                    playedAlertThisTick = true;
                }
            }
        }
        seenPlayers.clear();
        seenPlayers.addAll(currentPlayerIdsPool);
        cachedPlayers.sort(Comparator.comparingDouble(p -> selfPos.distanceToSqr(p.position())));
    }

    private void scanItemsAndEntities(
            Vec3 selfPos,
            boolean scanItemsNow,
            boolean scanEntitiesNow,
            boolean needItemTracers,
            boolean needEntityTracers,
            Map<Item, ItemAggregate> itemMap,
            Map<EntityType<?>, EntityAggregate> entityMap
    ) {
        Set<EntityType<?>> trackedTypes = scanEntitiesNow ? trackedEntities.get() : Collections.emptySet();
        for (Entity entity : mc.level.entitiesForRendering()) {
            if (entity == null || entity == mc.player || !entity.isAlive()) continue;

            if (entity instanceof ItemEntity itemEntity) {
                if (!scanItemsNow) continue;
                ItemStack stack = itemEntity.getItem();
                if (stack.isEmpty()) continue;
                Item item = stack.getItem();
                if (!matchesItemFilter(item)) continue;

                if (needItemTracers) {
                    cachedItems.add(itemEntity);
                }
                if (itemMap != null) {
                    double distSq = selfPos.distanceToSqr(itemEntity.position());
                    ItemAggregate agg = itemMap.get(item);
                    if (agg == null) {
                        String localized = item.getName(stack).getString();
                        itemMap.put(item, new ItemAggregate(localized, stack.getCount(), distSq));
                    } else {
                        agg.totalCount += stack.getCount();
                        if (distSq < agg.nearestDistSq) agg.nearestDistSq = distSq;
                    }
                }
            } else if (scanEntitiesNow && trackedTypes.contains(entity.getType())) {
                if (needEntityTracers) {
                    cachedEntities.add(entity);
                }
                if (entityMap != null) {
                    EntityType<?> type = entity.getType();
                    double distSq = selfPos.distanceToSqr(entity.position());
                    EntityAggregate agg = entityMap.get(type);
                    if (agg == null) {
                        entityMap.put(type, new EntityAggregate(type.getDescription().getString(), distSq));
                    } else {
                        agg.count++;
                        if (distSq < agg.nearestDistSq) agg.nearestDistSq = distSq;
                    }
                }
            }
        }
    }

    private void rebuildHudLines(
            Vec3 selfPos,
            Map<Item, ItemAggregate> itemMap,
            Map<EntityType<?>, EntityAggregate> entityMap
    ) {
        // Build ordered HUD lines: Players (Red) -> Dropped Items (Yellow) -> Entities (Cyan)
        cachedLines.clear();
        cachedMaxHudWidth = 0;

        if (showPlayers.get() && !cachedPlayers.isEmpty()) {
            int color = toArgb(playerHudColor.get());
            boolean coords = showPlayerCoords.get();
            boolean health = showPlayerHealth.get();
            for (AbstractClientPlayer p : cachedPlayers) {
                double dist = Math.sqrt(selfPos.distanceToSqr(p.position()));
                String name = p.getGameProfile() != null && p.getGameProfile().name() != null
                        ? p.getGameProfile().name()
                        : p.getName().getString();
                StringBuilder sb = new StringBuilder();
                sb.append(name).append(String.format(Locale.ROOT, " (%.1f m)", dist));
                if (coords) {
                    sb.append(String.format(Locale.ROOT, " [%d, %d, %d]", p.getBlockX(), p.getBlockY(), p.getBlockZ()));
                }
                if (health) {
                    float hp = p.getHealth() + p.getAbsorptionAmount();
                    sb.append(String.format(Locale.ROOT, " %.1f HP", hp));
                }
                cachedLines.add(new HudLine(sb.toString(), color));
            }
        }

        if (itemMap != null && !itemMap.isEmpty()) {
            int color = toArgb(itemHudColor.get());
            List<ItemAggregate> sorted = new ArrayList<>(itemMap.values());
            if (itemSortMode.get() == ItemSortMode.Count) {
                sorted.sort(Comparator.comparingInt((ItemAggregate a) -> a.totalCount).reversed()
                        .thenComparingDouble(a -> a.nearestDistSq));
            } else {
                sorted.sort(Comparator.comparingDouble((ItemAggregate a) -> a.nearestDistSq)
                        .thenComparing(Comparator.comparingInt((ItemAggregate a) -> a.totalCount).reversed()));
            }
            int limit = Math.min(maxItemLines.get(), sorted.size());
            for (int i = 0; i < limit; i++) {
                ItemAggregate agg = sorted.get(i);
                double dist = Math.sqrt(agg.nearestDistSq);
                cachedLines.add(new HudLine(
                        String.format(Locale.ROOT, "%s x%d (%.1f m)", agg.localizedName, agg.totalCount, dist),
                        color
                ));
            }
        }

        if (entityMap != null && !entityMap.isEmpty()) {
            int color = toArgb(entityHudColor.get());
            boolean distFlag = showEntityDistance.get();
            List<EntityAggregate> sorted = new ArrayList<>(entityMap.values());
            sorted.sort(Comparator.comparingDouble((EntityAggregate a) -> a.nearestDistSq)
                    .thenComparing(Comparator.comparingInt((EntityAggregate a) -> a.count).reversed()));
            int limit = Math.min(maxEntityLines.get(), sorted.size());
            for (int i = 0; i < limit; i++) {
                EntityAggregate agg = sorted.get(i);
                String line = distFlag
                        ? String.format(Locale.ROOT, "%s x%d (%.1f m)", agg.localizedName, agg.count, Math.sqrt(agg.nearestDistSq))
                        : String.format(Locale.ROOT, "%s x%d", agg.localizedName, agg.count);
                cachedLines.add(new HudLine(line, color));
            }
        }

        if (mc.font != null && !cachedLines.isEmpty()) {
            int maxW = 0;
            for (int i = 0, n = cachedLines.size(); i < n; i++) {
                int w = mc.font.width(cachedLines.get(i).text());
                if (w > maxW) maxW = w;
            }
            cachedMaxHudWidth = maxW;
        }
    }

    @EventHandler
    private void onRender2D(Render2DEvent event) {
        if (mc == null || mc.player == null || mc.level == null || cachedLines.isEmpty()) return;
        GuiGraphicsExtractor g = event.graphics;
        Font font = mc.font;
        if (g == null || font == null) return;

        float scale = hudScale.get().floatValue();
        int x = hudX.get();
        int y = hudY.get();
        boolean shadow = hudShadow.get();
        int lineHeight = font.lineHeight + 2;

        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(x, y);
        pose.scale(scale, scale);

        if (hudBackground.get()) {
            int maxWidth = cachedMaxHudWidth;
            if (maxWidth <= 0) {
                for (HudLine line : cachedLines) {
                    int w = font.width(line.text());
                    if (w > maxWidth) maxWidth = w;
                }
            }
            int totalHeight = cachedLines.size() * lineHeight;
            g.fill(-3, -2, maxWidth + 4, totalHeight + 1, toArgb(hudBgColor.get()));
        }

        int curY = 0;
        for (HudLine line : cachedLines) {
            g.text(font, line.text(), 0, curY, line.argb(), shadow);
            curY += lineHeight;
        }

        pose.popMatrix();
    }

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        if (mc == null || mc.player == null || mc.level == null) return;
        if (!playerTracers.get() && !entityTracers.get() && !itemTracers.get()) return;
        if (RenderUtils.center == null) return;

        double sx = RenderUtils.center.x;
        double sy = RenderUtils.center.y;
        double sz = RenderUtils.center.z;
        Vec3 selfPos = mc.player.getPosition(event.tickDelta);
        int maxRange = maxTracerRange.get();
        double maxRangeSq = maxRange > 0 ? (double) maxRange * (double) maxRange : Double.POSITIVE_INFINITY;

        if (playerTracers.get() && !cachedPlayers.isEmpty()) {
            Color c = playerTracerColor.get();
            int drawn = 0;
            for (AbstractClientPlayer p : cachedPlayers) {
                if (drawn >= MAX_TRACERS_PER_CATEGORY) break;
                if (p == null || !p.isAlive() || p.isRemoved()) continue;
                Vec3 pos = p.getPosition(event.tickDelta);
                if (selfPos.distanceToSqr(pos) > maxRangeSq) continue;
                event.renderer.line(sx, sy, sz, pos.x, pos.y + p.getBbHeight() * 0.5, pos.z, c);
                drawn++;
            }
        }

        if (entityTracers.get() && !cachedEntities.isEmpty()) {
            Color c = entityTracerColor.get();
            int drawn = 0;
            for (Entity e : cachedEntities) {
                if (drawn >= MAX_TRACERS_PER_CATEGORY) break;
                if (e == null || !e.isAlive() || e.isRemoved()) continue;
                Vec3 pos = e.getPosition(event.tickDelta);
                if (selfPos.distanceToSqr(pos) > maxRangeSq) continue;
                event.renderer.line(sx, sy, sz, pos.x, pos.y + e.getBbHeight() * 0.5, pos.z, c);
                drawn++;
            }
        }

        if (itemTracers.get() && !cachedItems.isEmpty()) {
            Color c = itemTracerColor.get();
            int drawn = 0;
            for (ItemEntity item : cachedItems) {
                if (drawn >= MAX_TRACERS_PER_CATEGORY) break;
                if (item == null || !item.isAlive() || item.isRemoved()) continue;
                Vec3 pos = item.getPosition(event.tickDelta);
                if (selfPos.distanceToSqr(pos) > maxRangeSq) continue;
                event.renderer.line(sx, sy, sz, pos.x, pos.y + 0.15, pos.z, c);
                drawn++;
            }
        }
    }

    private void playAlertSound() {
        if (mc == null || mc.getSoundManager() == null) return;
        float vol = Math.max(0.0f, alertSoundVolume.get().floatValue());
        if (vol <= 0.001f) return;
        float pitch = alertSoundPitch.get().floatValue();
        int layers = Math.min(4, Math.max(1, (int) Math.ceil(vol)));
        float perLayerVol = vol > 1.0f ? 1.0f : Math.min(1.0f, vol);
        for (int i = 0; i < layers; i++) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(
                    SoundEvents.NOTE_BLOCK_PLING.value(), pitch, perLayerVol));
        }
    }

    @Override
    public WWidget getWidget(GuiTheme theme) {
        WHorizontalList row = theme.horizontalList();
        WButton testBtn = row.add(theme.button("Test Alert Sound")).expandX().widget();
        testBtn.action = this::playAlertSound;
        return row;
    }

    @Override
    public String getInfoString() {
        return cachedPlayers.isEmpty() ? null : String.valueOf(cachedPlayers.size());
    }
}
