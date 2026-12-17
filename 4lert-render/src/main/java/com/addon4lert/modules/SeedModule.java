package com.addon4lert.modules;

import com.addon4lert.util.DiagnosticLog;

import com.addon4lert.Addon4lert;
import com.addon4lert.baritone.BaritoneBridge;
import com.addon4lert.baritonetimer.BaritoneTimerBridge;
import com.addon4lert.seed.OreSimEngine;
import com.addon4lert.seed.OreSimEngine.OreKind;
import com.addon4lert.seed.SeedManager;
import com.addon4lert.seed.StructureSimEngine;
import com.addon4lert.seed.StructureSimEngine.DimensionKind;
import com.addon4lert.seed.StructureSimEngine.PredictedStructure;
import com.addon4lert.seed.StructureSimEngine.StructureKind;
import com.addon4lert.seed.StructureSimEngine.WorldType;
import com.addon4lert.seed.XaeroWaypointBridge;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.render.Render3DEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.renderer.ShapeMode;
import meteordevelopment.meteorclient.settings.BoolSetting;
import meteordevelopment.meteorclient.settings.ColorSetting;
import meteordevelopment.meteorclient.settings.EnumSetting;
import meteordevelopment.meteorclient.settings.IntSetting;
import meteordevelopment.meteorclient.settings.Setting;
import meteordevelopment.meteorclient.settings.SettingGroup;
import meteordevelopment.meteorclient.gui.GuiTheme;
import meteordevelopment.meteorclient.gui.widgets.WWidget;
import meteordevelopment.meteorclient.gui.widgets.containers.WHorizontalList;
import meteordevelopment.meteorclient.gui.widgets.pressable.WButton;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.render.color.Color;
import meteordevelopment.meteorclient.utils.render.color.SettingColor;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone Seed toolbox module:
 * 1. Seed Ore ESP (async seed-based ore vein renderer)
 * 2. Baritone Seed Mine (auto-tunnel Baritone directly to simulated ore veins)
 * 3. Xaero Map Structures (toggleable seed-predicted structure markers on Xaero's Minimap & World Map)
 */
public class SeedModule extends Module {
    private static final Color MINE_TARGET_LINE = new Color(255, 215, 0, 255);
    private static final Color MINE_TARGET_SIDE = new Color(255, 215, 0, 70);
    private static final Color EXPOSED_TARGET_LINE = new Color(34, 255, 136, 255);
    private static final Color EXPOSED_TARGET_SIDE = new Color(34, 255, 136, 80);

    private final SettingGroup sgOre = settings.createGroup("Ore ESP");
    private final SettingGroup sgMine = settings.createGroup("Baritone Seed Mine");
    private final SettingGroup sgMap = settings.createGroup("Xaero Map Structures");

    // --- 1. Ore ESP ---
    private final Setting<Boolean> oreEspEnabled = sgOre.add(new BoolSetting.Builder()
            .name("ore-esp")
            .description("Render seed-simulated ore veins in 3D.")
            .defaultValue(true)
            .onChanged(v -> {
                invalidateOreSimCache();
                if (v && isActive()) announceSeedStatus();
            })
            .build());

    private final Setting<Integer> oreRadius = sgOre.add(new IntSetting.Builder()
            .name("ore-radius")
            .description("Horizontal chunk radius around the player to simulate ores.")
            .defaultValue(4)
            .range(1, 10)
            .sliderRange(1, 8)
            .visible(oreEspEnabled::get)
            .onChanged(v -> invalidateOreSimCache())
            .build());

    private final Setting<Boolean> oreAirCheck = sgOre.add(new BoolSetting.Builder()
            .name("ore-air-check")
            .description("Hide simulated ore positions that are currently air or fluid.")
            .defaultValue(true)
            .visible(oreEspEnabled::get)
            .build());

    private final Setting<ShapeMode> oreShapeMode = sgOre.add(new EnumSetting.Builder<ShapeMode>()
            .name("ore-shape-mode")
            .description("3D render mode for simulated ore blocks.")
            .defaultValue(ShapeMode.Lines)
            .visible(oreEspEnabled::get)
            .build());

    private final Setting<Boolean> showDiamond = sgOre.add(new BoolSetting.Builder()
            .name("diamond").defaultValue(true).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());
    private final Setting<Boolean> showDebris = sgOre.add(new BoolSetting.Builder()
            .name("ancient-debris").defaultValue(true).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());
    private final Setting<Boolean> showEmerald = sgOre.add(new BoolSetting.Builder()
            .name("emerald").defaultValue(true).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());
    private final Setting<Boolean> showGold = sgOre.add(new BoolSetting.Builder()
            .name("gold").defaultValue(false).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());
    private final Setting<Boolean> showIron = sgOre.add(new BoolSetting.Builder()
            .name("iron").defaultValue(false).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());
    private final Setting<Boolean> showRedstone = sgOre.add(new BoolSetting.Builder()
            .name("redstone").defaultValue(false).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());
    private final Setting<Boolean> showLapis = sgOre.add(new BoolSetting.Builder()
            .name("lapis").defaultValue(false).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());
    private final Setting<Boolean> showCopper = sgOre.add(new BoolSetting.Builder()
            .name("copper").defaultValue(false).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());
    private final Setting<Boolean> showCoal = sgOre.add(new BoolSetting.Builder()
            .name("coal").defaultValue(false).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());
    private final Setting<Boolean> showNetherGold = sgOre.add(new BoolSetting.Builder()
            .name("nether-gold").defaultValue(false).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());
    private final Setting<Boolean> showNetherQuartz = sgOre.add(new BoolSetting.Builder()
            .name("nether-quartz").defaultValue(false).visible(oreEspEnabled::get).onChanged(v -> invalidateOreSimCache()).build());

    private final Setting<SettingColor> diamondColor = sgOre.add(new ColorSetting.Builder()
            .name("diamond-color").defaultValue(new SettingColor(56, 224, 255, 220)).visible(() -> oreEspEnabled.get() && showDiamond.get()).build());
    private final Setting<SettingColor> debrisColor = sgOre.add(new ColorSetting.Builder()
            .name("debris-color").defaultValue(new SettingColor(245, 130, 48, 230)).visible(() -> oreEspEnabled.get() && showDebris.get()).build());
    private final Setting<SettingColor> emeraldColor = sgOre.add(new ColorSetting.Builder()
            .name("emerald-color").defaultValue(new SettingColor(34, 197, 94, 220)).visible(() -> oreEspEnabled.get() && showEmerald.get()).build());
    private final Setting<SettingColor> goldColor = sgOre.add(new ColorSetting.Builder()
            .name("gold-color").defaultValue(new SettingColor(250, 204, 21, 210)).visible(() -> oreEspEnabled.get() && (showGold.get() || showNetherGold.get())).build());
    private final Setting<SettingColor> ironColor = sgOre.add(new ColorSetting.Builder()
            .name("iron-color").defaultValue(new SettingColor(214, 179, 150, 200)).visible(() -> oreEspEnabled.get() && showIron.get()).build());
    private final Setting<SettingColor> redstoneColor = sgOre.add(new ColorSetting.Builder()
            .name("redstone-color").defaultValue(new SettingColor(239, 68, 68, 200)).visible(() -> oreEspEnabled.get() && showRedstone.get()).build());
    private final Setting<SettingColor> lapisColor = sgOre.add(new ColorSetting.Builder()
            .name("lapis-color").defaultValue(new SettingColor(59, 130, 246, 210)).visible(() -> oreEspEnabled.get() && showLapis.get()).build());
    private final Setting<SettingColor> copperColor = sgOre.add(new ColorSetting.Builder()
            .name("copper-color").defaultValue(new SettingColor(234, 128, 72, 200)).visible(() -> oreEspEnabled.get() && showCopper.get()).build());
    private final Setting<SettingColor> coalColor = sgOre.add(new ColorSetting.Builder()
            .name("coal-color").defaultValue(new SettingColor(75, 85, 99, 190)).visible(() -> oreEspEnabled.get() && showCoal.get()).build());
    private final Setting<SettingColor> netherQuartzColor = sgOre.add(new ColorSetting.Builder()
            .name("quartz-color").defaultValue(new SettingColor(241, 245, 249, 190)).visible(() -> oreEspEnabled.get() && showNetherQuartz.get()).build());

    // --- 2. Baritone Seed Mine ---
    private final Setting<Boolean> baritoneSeedMine = sgMine.add(new BoolSetting.Builder()
            .name("baritone-seed-mine")
            .description("Enable Baritone seed ore mining options (press the Start button below to begin mining).")
            .defaultValue(false)
            .onChanged(v -> {
                if (!v) {
                    stopBaritoneSeedMine(false);
                }
            })
            .build());

    private final Setting<Integer> mineMinY = sgMine.add(new IntSetting.Builder()
            .name("mine-min-y")
            .description("Minimum Y level for Baritone seed ore targeting.")
            .defaultValue(-64)
            .range(-64, 320)
            .sliderRange(-64, 64)
            .visible(baritoneSeedMine::get)
            .build());

    private final Setting<Integer> mineMaxY = sgMine.add(new IntSetting.Builder()
            .name("mine-max-y")
            .description("Maximum Y level for Baritone seed ore targeting.")
            .defaultValue(320)
            .range(-64, 320)
            .sliderRange(-32, 128)
            .visible(baritoneSeedMine::get)
            .build());

    private final Setting<Integer> mineTimeoutSec = sgMine.add(new IntSetting.Builder()
            .name("mine-timeout-sec")
            .description("Max seconds to reach a simulated ore before skipping to the next nearest vein.")
            .defaultValue(45)
            .range(10, 180)
            .sliderRange(15, 90)
            .visible(baritoneSeedMine::get)
            .build());

    private final Setting<Boolean> mineExposedOres = sgMine.add(new BoolSetting.Builder()
            .name("mine-exposed-ores")
            .description("Prioritize and mine real exposed ores matching enabled ore types (anti-xray safe: only blocks touching air or non-occluding blocks).")
            .defaultValue(true)
            .visible(baritoneSeedMine::get)
            .build());

    private final Setting<Integer> exposedOreRadius = sgMine.add(new IntSetting.Builder()
            .name("exposed-ore-radius")
            .description("Scan radius (blocks) around the player for exposed real ores to mine along the way.")
            .defaultValue(7)
            .range(3, 16)
            .sliderRange(4, 12)
            .visible(() -> baritoneSeedMine.get() && mineExposedOres.get())
            .build());

    private final Setting<Boolean> pickupMinedOres = sgMine.add(new BoolSetting.Builder()
            .name("pickup-mined-ores")
            .description("Walk over to collect nearby dropped ores and gems matching enabled ore types after mining.")
            .defaultValue(true)
            .visible(baritoneSeedMine::get)
            .build());

    private final Setting<Integer> pickupOreRadius = sgMine.add(new IntSetting.Builder()
            .name("pickup-ore-radius")
            .description("Radius (blocks) around the player to collect dropped ore items.")
            .defaultValue(8)
            .range(3, 16)
            .sliderRange(4, 12)
            .visible(() -> baritoneSeedMine.get() && pickupMinedOres.get())
            .build());

    private final Setting<Boolean> backfillTunnel = sgMine.add(new BoolSetting.Builder()
            .name("backfill-tunnel")
            .description("Automatically seal dug tunnel and ore blocks behind you using hotbar stone/deepslate/netherrack.")
            .defaultValue(false)
            .visible(baritoneSeedMine::get)
            .build());

    // --- 3. Xaero Map Structures ---
    private final Setting<Boolean> mapStructuresEnabled = sgMap.add(new BoolSetting.Builder()
            .name("map-structure-markers")
            .description("Display seed-predicted structure markers on Xaero's Minimap & World Map without altering user waypoints.")
            .defaultValue(false)
            .onChanged(v -> {
                if (!v) {
                    XaeroWaypointBridge.clearMarkers();
                    lastMapMarkerCount = 0;
                } else {
                    markStructuresDirty();
                }
            })
            .build());

    private final Setting<Integer> structureRadius = sgMap.add(new IntSetting.Builder()
            .name("structure-scan-radius")
            .description("Horizontal scan radius in blocks around the player for map structure markers.")
            .defaultValue(2000)
            .range(500, 10000)
            .sliderRange(500, 5000)
            .visible(mapStructuresEnabled::get)
            .onChanged(v -> markStructuresDirty())
            .build());

    private final Setting<WorldType> worldType = sgMap.add(new EnumSetting.Builder<WorldType>()
            .name("world-type")
            .description("World generation type: Default, Amplified, or LargeBiomes.")
            .defaultValue(WorldType.Default)
            .visible(mapStructuresEnabled::get)
            .onChanged(v -> markStructuresDirty())
            .build());

    private final Setting<Boolean> worldMapOnly = sgMap.add(new BoolSetting.Builder()
            .name("world-map-only")
            .description("Only show markers on Xaero's fullscreen World Map (hide on minimap).")
            .defaultValue(false)
            .visible(mapStructuresEnabled::get)
            .onChanged(v -> markStructuresDirty())
            .build());

    private final Setting<Boolean> markSpawnPoint = sgMap.add(new BoolSetting.Builder()
            .name("spawn-point").description("Mark world spawn point on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markSlimeChunk = sgMap.add(new BoolSetting.Builder()
            .name("slime-chunks").description("Mark slime chunks on the map (max 256 blocks).").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());

    private final Setting<Boolean> markVillage = sgMap.add(new BoolSetting.Builder()
            .name("villages").description("Mark Villages on the map.").defaultValue(true)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markTrialChambers = sgMap.add(new BoolSetting.Builder()
            .name("trial-chambers").description("Mark Trial Chambers on the map.").defaultValue(true)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markAncientCity = sgMap.add(new BoolSetting.Builder()
            .name("ancient-cities").description("Mark Ancient Cities on the map.").defaultValue(true)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markDesertPyramid = sgMap.add(new BoolSetting.Builder()
            .name("desert-pyramids").description("Mark Desert Pyramids on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markIgloo = sgMap.add(new BoolSetting.Builder()
            .name("igloos").description("Mark Igloos on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markSwampHut = sgMap.add(new BoolSetting.Builder()
            .name("swamp-huts").description("Mark Swamp Huts on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markJungleTemple = sgMap.add(new BoolSetting.Builder()
            .name("jungle-temples").description("Mark Jungle Temples on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markMonument = sgMap.add(new BoolSetting.Builder()
            .name("ocean-monuments").description("Mark Ocean Monuments on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markMansion = sgMap.add(new BoolSetting.Builder()
            .name("woodland-mansions").description("Mark Woodland Mansions on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markOutpost = sgMap.add(new BoolSetting.Builder()
            .name("pillager-outposts").description("Mark Pillager Outposts on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markShipwreck = sgMap.add(new BoolSetting.Builder()
            .name("shipwrecks").description("Mark Shipwrecks on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markBuriedTreasure = sgMap.add(new BoolSetting.Builder()
            .name("buried-treasure").description("Mark Buried Treasure on the map (max 1200 blocks).").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markStronghold = sgMap.add(new BoolSetting.Builder()
            .name("strongholds").description("Mark Strongholds on the map.").defaultValue(true)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markMineshaft = sgMap.add(new BoolSetting.Builder()
            .name("mineshafts").description("Mark Mineshafts on the map (max 600 blocks).").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markOceanRuins = sgMap.add(new BoolSetting.Builder()
            .name("ocean-ruins").description("Mark Ocean Ruins on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markTrailRuins = sgMap.add(new BoolSetting.Builder()
            .name("trail-ruins").description("Mark Trail Ruins on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markRuinedPortal = sgMap.add(new BoolSetting.Builder()
            .name("ruined-portals").description("Mark Ruined Portals on the map.").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markAmethystGeode = sgMap.add(new BoolSetting.Builder()
            .name("amethyst-geodes").description("Mark Amethyst Geodes on the map (max 400 blocks).").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markDesertWell = sgMap.add(new BoolSetting.Builder()
            .name("desert-wells").description("Mark Desert Wells on the map (max 1200 blocks).").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markFossil = sgMap.add(new BoolSetting.Builder()
            .name("fossils").description("Mark Fossils on the map (max 600 blocks).").defaultValue(false)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markNetherFortress = sgMap.add(new BoolSetting.Builder()
            .name("nether-fortresses").description("Mark Nether Fortresses on the map.").defaultValue(true)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markBastion = sgMap.add(new BoolSetting.Builder()
            .name("bastion-remnants").description("Mark Bastion Remnants on the map.").defaultValue(true)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());
    private final Setting<Boolean> markEndCity = sgMap.add(new BoolSetting.Builder()
            .name("end-cities").description("Mark End Cities on the map.").defaultValue(true)
            .visible(mapStructuresEnabled::get).onChanged(v -> markStructuresDirty()).build());

    // Async pools & caches
    private static final ExecutorService SEED_SIM_POOL = Executors.newFixedThreadPool(
            Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() / 2)),
            r -> {
                Thread t = new Thread(r, "4lert-seedsim");
                t.setDaemon(true);
                return t;
            }
    );

    private final Map<Long, Map<OreKind, List<BlockPos>>> oreChunkCache = new ConcurrentHashMap<>();
    private final Map<OreKind, List<BlockPos>> oreRenderSnapshot = new EnumMap<>(OreKind.class);
    private final Set<Long> oreInFlight = ConcurrentHashMap.newKeySet();
    private final AtomicInteger oreCacheGeneration = new AtomicInteger(0);
    private Long oreLastSeed = null;
    private ResourceKey<Level> oreLastDimension = null;
    private int oreTickCounter = 0;
    private int lastOrePruneChunkX = Integer.MIN_VALUE;
    private int lastOrePruneChunkZ = Integer.MIN_VALUE;

    // Baritone Seed Mine state
    private final LongOpenHashSet visitedMinePositions = new LongOpenHashSet();
    private final LongOpenHashSet minedOrBackfilledPositions = new LongOpenHashSet();
    private static final double DIRECT_MINE_REACH_SQ = 4.2 * 4.2;

    private BlockPos currentMineTarget = null;
    private boolean currentMineTargetExposed = false;
    private long mineTargetStartMs = 0L;
    private int exposedPreemptTick = 0;
    private boolean seedMineActive = false;

    // Direct Reach-Mine state (mines exposed real ores within 4.2 blocks without requiring Baritone to stand inside them)
    private BlockPos directMinePos = null;
    private Direction directMineDir = Direction.UP;
    private float directMineProgress = 0.0F;
    private boolean directMineStarted = false;
    private int directMinePostStopTicks = 0;
    private int postDirectMineWaitTicks = 0;

    // Dropped ore pickup state
    private int currentPickupEntityId = -1;
    private long pickupStartMs = 0L;
    private final IntOpenHashSet ignoredDropEntityIds = new IntOpenHashSet();

    // Tunnel backfill state (exact solid->air dug-block tracker + confirm-until-solid retry)
    private final Deque<BlockPos> backfillQueue = new ArrayDeque<>();
    private final LongOpenHashSet backfillQueuedSet = new LongOpenHashSet();
    private final LongOpenHashSet knownSolidNearby = new LongOpenHashSet();
    private final Long2LongOpenHashMap backfillDugAtMs = new Long2LongOpenHashMap();
    private final Long2LongOpenHashMap backfillRetryAfterMs = new Long2LongOpenHashMap();
    private final Long2IntOpenHashMap backfillAttempts = new Long2IntOpenHashMap();
    private double lastPlayerX = Double.NaN;
    private double lastPlayerZ = Double.NaN;
    private double moveHeadingX = 0.0;
    private double moveHeadingZ = 0.0;
    private int solidScanTick = 0;
    private boolean seedMineRunning = false;

    // Xaero Structure Marker state
    private final AtomicInteger mapGeneration = new AtomicInteger(0);
    private volatile boolean mapDirty = true;
    private boolean mapInFlight = false;
    private Long mapLastSeed = null;
    private DimensionKind mapLastDimension = null;
    private int mapLastCenterX = Integer.MIN_VALUE;
    private int mapLastCenterZ = Integer.MIN_VALUE;
    private int lastMapMarkerCount = 0;
    private int mapLastBucketId = 0;
    private long mapRetryAfterMs = 0L;
    private boolean warnedNoXaero = false;

    public SeedModule() {
        super(Addon4lert.CATEGORY_MISC, "seed",
                "Seed Ore ESP, Baritone seed-guided ore mining, and Xaero map structure markers.");
        SeedManager.addSeedChangeListener(this::invalidateAllCaches);
    }

    public void invalidateOreSimCache() {
        oreCacheGeneration.incrementAndGet();
        oreChunkCache.clear();
        oreRenderSnapshot.clear();
        oreInFlight.clear();
        minedOrBackfilledPositions.clear();
        lastOrePruneChunkX = Integer.MIN_VALUE;
        lastOrePruneChunkZ = Integer.MIN_VALUE;
    }

    public void markStructuresDirty() {
        mapGeneration.incrementAndGet();
        mapDirty = true;
    }

    public void invalidateAllCaches() {
        invalidateOreSimCache();
        markStructuresDirty();
        resetSeedMineState();
    }

    @Override
    public void onActivate() {
        invalidateAllCaches();
        oreTickCounter = 0;
        mapLastBucketId = 0;
        mapRetryAfterMs = 0L;
        warnedNoXaero = false;
        announceSeedStatus();
    }

    @Override
    public void onDeactivate() {
        stopBaritoneSeedMine(false);
        XaeroWaypointBridge.clearMarkers();
        lastMapMarkerCount = 0;
        invalidateAllCaches();
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        stopBaritoneSeedMine(false);
        XaeroWaypointBridge.clearMarkers();
        lastMapMarkerCount = 0;
        invalidateAllCaches();
    }

    private void announceSeedStatus() {
        if (mc == null || mc.player == null) return;
        Long seed = SeedManager.getCurrentSeed();
        if (seed == null) {
            mc.player.sendSystemMessage(Component.literal(
                    "§e[Seed] World seed not set. Run §f.4 seed set <seed> §eto enable Ore ESP, Seed Mine, and structure markers."));
        } else {
            mc.player.sendSystemMessage(Component.literal(
                    "§a[Seed] Loaded world seed §e" + seed + "§a."));
        }
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc == null || mc.player == null || mc.level == null) return;

        boolean wantSeedMine = baritoneSeedMine.get() && seedMineRunning;
        if (oreEspEnabled.get() || wantSeedMine) {
            tickOreSim();
        }
        if (wantSeedMine) {
            tickBaritoneSeedMine();
        } else if (seedMineActive || seedMineRunning) {
            stopBaritoneSeedMine(false);
        }
        if (mapStructuresEnabled.get()) {
            tickXaeroMapStructures();
        }
    }

    @EventHandler
    private void onRender3D(Render3DEvent event) {
        if (mc == null || mc.player == null || mc.level == null) return;
        if (oreEspEnabled.get() && !oreRenderSnapshot.isEmpty()) {
            renderOreSim3D(event);
        }
        if (baritoneSeedMine.get() && seedMineRunning && currentMineTarget != null && mc.level.isLoaded(currentMineTarget)) {
            Color side = currentMineTargetExposed ? EXPOSED_TARGET_SIDE : MINE_TARGET_SIDE;
            Color line = currentMineTargetExposed ? EXPOSED_TARGET_LINE : MINE_TARGET_LINE;
            event.renderer.box(currentMineTarget, side, line, ShapeMode.Both, 0);
        }
    }

    // --- 1. Ore ESP ---
    private Set<OreKind> getEnabledOres() {
        EnumSet<OreKind> set = EnumSet.noneOf(OreKind.class);
        if (showDiamond.get()) set.add(OreKind.DIAMOND);
        if (showDebris.get()) set.add(OreKind.ANCIENT_DEBRIS);
        if (showEmerald.get()) set.add(OreKind.EMERALD);
        if (showGold.get()) set.add(OreKind.GOLD);
        if (showIron.get()) set.add(OreKind.IRON);
        if (showRedstone.get()) set.add(OreKind.REDSTONE);
        if (showLapis.get()) set.add(OreKind.LAPIS);
        if (showCopper.get()) set.add(OreKind.COPPER);
        if (showCoal.get()) set.add(OreKind.COAL);
        if (showNetherGold.get()) set.add(OreKind.NETHER_GOLD);
        if (showNetherQuartz.get()) set.add(OreKind.NETHER_QUARTZ);
        return set;
    }

    private SettingColor getOreColor(OreKind kind) {
        return switch (kind) {
            case DIAMOND -> diamondColor.get();
            case ANCIENT_DEBRIS -> debrisColor.get();
            case EMERALD -> emeraldColor.get();
            case GOLD, NETHER_GOLD -> goldColor.get();
            case IRON -> ironColor.get();
            case REDSTONE -> redstoneColor.get();
            case LAPIS -> lapisColor.get();
            case COPPER -> copperColor.get();
            case COAL -> coalColor.get();
            case NETHER_QUARTZ -> netherQuartzColor.get();
        };
    }

    private void tickOreSim() {
        Long seedObj = SeedManager.getCurrentSeed();
        if (seedObj == null) return;

        ResourceKey<Level> dim = mc.level.dimension();
        if (!seedObj.equals(oreLastSeed) || dim != oreLastDimension) {
            oreLastSeed = seedObj;
            oreLastDimension = dim;
            invalidateOreSimCache();
        }

        if (++oreTickCounter < 5) return;
        oreTickCounter = 0;

        int r = oreRadius.get();
        int pcx = mc.player.chunkPosition().x();
        int pcz = mc.player.chunkPosition().z();
        long seed = seedObj;
        int minY = mc.level.getMinY();
        int maxY = mc.level.getMaxY() - 1;
        Set<OreKind> enabled = null;
        int gen = oreCacheGeneration.get();

        if (pcx != lastOrePruneChunkX || pcz != lastOrePruneChunkZ) {
            lastOrePruneChunkX = pcx;
            lastOrePruneChunkZ = pcz;
            int maxKeep = r + 2;
            oreChunkCache.keySet().removeIf(packed -> {
                int cx = ChunkPos.getX(packed);
                int cz = ChunkPos.getZ(packed);
                return Math.abs(cx - pcx) > maxKeep || Math.abs(cz - pcz) > maxKeep;
            });
        }

        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                int cx = pcx + dx;
                int cz = pcz + dz;
                long key = ChunkPos.pack(cx, cz);
                if (oreChunkCache.containsKey(key) || !oreInFlight.add(key)) continue;
                LevelChunk loadedChunk = mc.level.getChunkSource().getChunkNow(cx, cz);
                if (loadedChunk == null) {
                    oreInFlight.remove(key);
                    continue;
                }
                if (enabled == null) enabled = getEnabledOres();
                final Set<OreKind> enabledFinal = enabled;
                ResourceKey<Biome> biomeKey = OreSimEngine.getChunkBiomeKey(mc.level, cx, cz);
                int chunkMaxTerrainY = minY;
                if (dim == Level.NETHER) {
                    chunkMaxTerrainY = maxY;
                } else {
                    for (int lx = 0; lx < 16; lx += 4) {
                        for (int lz = 0; lz < 16; lz += 4) {
                            int h = loadedChunk.getHeight(Heightmap.Types.OCEAN_FLOOR, lx, lz);
                            if (h > chunkMaxTerrainY) chunkMaxTerrainY = h;
                        }
                    }
                    chunkMaxTerrainY = Math.min(maxY, chunkMaxTerrainY + 8);
                }
                final int maxTerrainYFinal = chunkMaxTerrainY;
                SEED_SIM_POOL.submit(() -> {
                    try {
                        if (gen != oreCacheGeneration.get()) return;
                        Map<OreKind, List<BlockPos>> ores = OreSimEngine.simulateChunk(
                                seed, cx, cz, biomeKey, enabledFinal, minY, maxY, maxTerrainYFinal
                        );
                        if (gen == oreCacheGeneration.get()) {
                            oreChunkCache.put(key, ores);
                        }
                    } finally {
                        oreInFlight.remove(key);
                    }
                });
            }
        }

        if (oreEspEnabled.get()) {
            rebuildOreRenderSnapshot(pcx, pcz, r);
        } else if (!oreRenderSnapshot.isEmpty()) {
            oreRenderSnapshot.clear();
        }
    }

    private void rebuildOreRenderSnapshot(int pcx, int pcz, int r) {
        for (List<BlockPos> bucket : oreRenderSnapshot.values()) {
            bucket.clear();
        }
        if (oreChunkCache.isEmpty()) return;

        boolean checkAir = oreAirCheck.get();
        for (Map.Entry<Long, Map<OreKind, List<BlockPos>>> chunkEntry : oreChunkCache.entrySet()) {
            long packed = chunkEntry.getKey();
            int cx = ChunkPos.getX(packed);
            int cz = ChunkPos.getZ(packed);
            if (Math.abs(cx - pcx) > r || Math.abs(cz - pcz) > r) continue;

            LevelChunk chunk = checkAir ? mc.level.getChunkSource().getChunkNow(cx, cz) : null;
            for (Map.Entry<OreKind, List<BlockPos>> oreEntry : chunkEntry.getValue().entrySet()) {
                List<BlockPos> src = oreEntry.getValue();
                if (src.isEmpty()) continue;
                List<BlockPos> out = oreRenderSnapshot.computeIfAbsent(oreEntry.getKey(), k -> new ArrayList<>());
                for (int i = 0, n = src.size(); i < n; i++) {
                    BlockPos pos = src.get(i);
                    if (minedOrBackfilledPositions.contains(pos.asLong())) continue;
                    if (checkAir) {
                        BlockState st = (chunk != null && (pos.getX() >> 4) == cx && (pos.getZ() >> 4) == cz)
                                ? chunk.getBlockState(pos)
                                : mc.level.getBlockState(pos);
                        if (!isValidOreHostOrOreBlock(st)) continue;
                    }
                    out.add(pos);
                }
            }
        }
    }

    private static final int MAX_ORE_RENDER_BOXES = 2048;

    private void renderOreSim3D(Render3DEvent event) {
        ShapeMode mode = oreShapeMode.get();
        boolean checkAir = oreAirCheck.get();
        int rendered = 0;
        for (Map.Entry<OreKind, List<BlockPos>> oreEntry : oreRenderSnapshot.entrySet()) {
            List<BlockPos> list = oreEntry.getValue();
            if (list.isEmpty()) continue;
            SettingColor col = getOreColor(oreEntry.getKey());
            for (int i = 0, n = list.size(); i < n; i++) {
                if (rendered >= MAX_ORE_RENDER_BOXES) return;
                BlockPos pos = list.get(i);
                if (minedOrBackfilledPositions.contains(pos.asLong())) continue;
                if (checkAir) {
                    BlockState st = mc.level.getBlockState(pos);
                    if (st.isAir() || !st.getFluidState().isEmpty()) continue;
                }
                event.renderer.box(pos, col, col, mode, 0);
                rendered++;
            }
        }
    }

    // --- 2. Baritone Seed Mine ---
    private void resetDirectMineState(boolean sendAbort) {
        if (sendAbort && directMineStarted && directMinePos != null && directMineProgress < 1.0F
                && mc != null && mc.getConnection() != null) {
            mc.getConnection().send(new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, directMinePos, directMineDir));
        }
        directMinePos = null;
        directMineDir = Direction.UP;
        directMineProgress = 0.0F;
        directMineStarted = false;
        directMinePostStopTicks = 0;
    }

    private void resetSeedMineState() {
        resetDirectMineState(true);
        postDirectMineWaitTicks = 0;
        currentPickupEntityId = -1;
        pickupStartMs = 0L;
        ignoredDropEntityIds.clear();
        backfillQueue.clear();
        backfillQueuedSet.clear();
        knownSolidNearby.clear();
        backfillDugAtMs.clear();
        backfillRetryAfterMs.clear();
        backfillAttempts.clear();
        lastPlayerX = Double.NaN;
        lastPlayerZ = Double.NaN;
        moveHeadingX = 0.0;
        moveHeadingZ = 0.0;
        solidScanTick = 0;
        currentMineTarget = null;
        currentMineTargetExposed = false;
        mineTargetStartMs = 0L;
        visitedMinePositions.clear();
        seedMineActive = false;
    }

    private void startBaritoneSeedMine() {
        if (mc == null || mc.player == null || mc.level == null) return;
        if (SeedManager.getCurrentSeed() == null) {
            mc.player.sendSystemMessage(Component.literal("§c[SeedMine] World seed not set; run .4 seed set <seed> first."));
            return;
        }
        if (!BaritoneBridge.isBaritoneLoaded()) {
            mc.player.sendSystemMessage(Component.literal("§c[SeedMine] Baritone not detected."));
            return;
        }
        if (!isActive()) {
            toggle();
        }
        if (!baritoneSeedMine.get()) {
            baritoneSeedMine.set(true);
        }
        resetSeedMineState();
        seedMineRunning = true;
        oreTickCounter = 5;
        mc.player.sendSystemMessage(Component.literal("§a[SeedMine] Started Baritone seed mining."));
    }

    private void stopBaritoneSeedMine(boolean notify) {
        boolean wasActive = seedMineActive || seedMineRunning;
        seedMineRunning = false;
        resetSeedMineState();
        if (wasActive && BaritoneBridge.isBaritoneLoaded()) {
            BaritoneBridge.execute("cancel");
            BaritoneBridge.execute("goal clear");
            if (notify && mc != null && mc.player != null) {
                mc.player.sendSystemMessage(Component.literal("§e[SeedMine] Stopped Baritone seed mining."));
            }
        }
    }

    private static boolean isValidOreHostOrOreBlock(BlockState st) {
        if (st.isAir() || !st.getFluidState().isEmpty()) return false;
        if (st.is(BlockTags.STONE_ORE_REPLACEABLES)
                || st.is(BlockTags.DEEPSLATE_ORE_REPLACEABLES)
                || st.is(BlockTags.BASE_STONE_NETHER)) {
            return true;
        }
        var b = st.getBlock();
        return b == Blocks.DIAMOND_ORE || b == Blocks.DEEPSLATE_DIAMOND_ORE
                || b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE
                || b == Blocks.GOLD_ORE || b == Blocks.DEEPSLATE_GOLD_ORE || b == Blocks.NETHER_GOLD_ORE
                || b == Blocks.COAL_ORE || b == Blocks.DEEPSLATE_COAL_ORE
                || b == Blocks.COPPER_ORE || b == Blocks.DEEPSLATE_COPPER_ORE
                || b == Blocks.REDSTONE_ORE || b == Blocks.DEEPSLATE_REDSTONE_ORE
                || b == Blocks.LAPIS_ORE || b == Blocks.DEEPSLATE_LAPIS_ORE
                || b == Blocks.EMERALD_ORE || b == Blocks.DEEPSLATE_EMERALD_ORE
                || b == Blocks.NETHER_QUARTZ_ORE || b == Blocks.ANCIENT_DEBRIS;
    }

    private BlockPos findNearestSimulatedOre() {
        if (oreChunkCache.isEmpty() || mc.player == null || mc.level == null) return null;
        Vec3 playerPos = mc.player.position();
        int minY = mineMinY.get();
        int maxY = mineMaxY.get();
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;

        for (Map<OreKind, List<BlockPos>> chunkMap : oreChunkCache.values()) {
            for (List<BlockPos> list : chunkMap.values()) {
                for (int i = 0, n = list.size(); i < n; i++) {
                    BlockPos pos = list.get(i);
                    int y = pos.getY();
                    if (y < minY || y > maxY) continue;
                    double dSq = pos.distToCenterSqr(playerPos);
                    if (dSq >= bestDistSq) continue;
                    long packedPos = pos.asLong();
                    if (visitedMinePositions.contains(packedPos) || minedOrBackfilledPositions.contains(packedPos)) continue;
                    if (!mc.level.isLoaded(pos)) continue;
                    BlockState st = mc.level.getBlockState(pos);
                    if (!isValidOreHostOrOreBlock(st)) continue;
                    bestDistSq = dSq;
                    best = pos;
                }
            }
        }
        return best;
    }

    private static OreKind getOreKindForBlock(Block b) {
        if (b == Blocks.DIAMOND_ORE || b == Blocks.DEEPSLATE_DIAMOND_ORE) return OreKind.DIAMOND;
        if (b == Blocks.ANCIENT_DEBRIS) return OreKind.ANCIENT_DEBRIS;
        if (b == Blocks.EMERALD_ORE || b == Blocks.DEEPSLATE_EMERALD_ORE) return OreKind.EMERALD;
        if (b == Blocks.GOLD_ORE || b == Blocks.DEEPSLATE_GOLD_ORE) return OreKind.GOLD;
        if (b == Blocks.NETHER_GOLD_ORE) return OreKind.NETHER_GOLD;
        if (b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE) return OreKind.IRON;
        if (b == Blocks.REDSTONE_ORE || b == Blocks.DEEPSLATE_REDSTONE_ORE) return OreKind.REDSTONE;
        if (b == Blocks.LAPIS_ORE || b == Blocks.DEEPSLATE_LAPIS_ORE) return OreKind.LAPIS;
        if (b == Blocks.COPPER_ORE || b == Blocks.DEEPSLATE_COPPER_ORE) return OreKind.COPPER;
        if (b == Blocks.COAL_ORE || b == Blocks.DEEPSLATE_COAL_ORE) return OreKind.COAL;
        if (b == Blocks.NETHER_QUARTZ_ORE) return OreKind.NETHER_QUARTZ;
        return null;
    }

    private boolean matchesEnabledOre(BlockState st, Set<OreKind> enabled) {
        if (st == null || st.isAir() || enabled.isEmpty()) return false;
        OreKind kind = getOreKindForBlock(st.getBlock());
        return kind != null && enabled.contains(kind);
    }

    /**
     * Anti-xray safe check: Paper/Folia Engine Mode 2 only obfuscates fully buried blocks.
     * Any ore with at least one non-occluding orthogonal neighbor (air, fluid, torch, rail, glass, etc.)
     * is guaranteed to be a real block sent by the server.
     */
    private boolean isExposedToAirOrTransparent(BlockPos pos) {
        if (mc.level == null) return false;
        BlockPos.MutableBlockPos nb = new BlockPos.MutableBlockPos();
        for (Direction dir : Direction.values()) {
            nb.setWithOffset(pos, dir);
            if (!mc.level.isLoaded(nb)) continue;
            BlockState ns = mc.level.getBlockState(nb);
            if (ns.isAir() || !ns.canOcclude()) {
                return true;
            }
        }
        return false;
    }

    private BlockPos findNearestExposedRealOre(Set<OreKind> enabled, double maxDistSq) {
        if (mc.player == null || mc.level == null || enabled.isEmpty()) return null;
        int radius = exposedOreRadius.get();
        if (maxDistSq < (double) radius * (double) radius) {
            radius = Math.min(radius, (int) Math.ceil(Math.sqrt(maxDistSq)) + 1);
        }
        int minY = Math.max(mineMinY.get(), mc.level.getMinY());
        int maxY = Math.min(mineMaxY.get(), mc.level.getMaxY() - 1);

        BlockPos center = mc.player.blockPosition();
        Vec3 refPos = (maxDistSq <= DIRECT_MINE_REACH_SQ) ? mc.player.getEyePosition() : mc.player.position();
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();

        int yStart = Math.max(minY, cy - radius);
        int yEnd = Math.min(maxY, cy + radius);

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        BlockPos best = null;
        double bestDistSq = Math.min(Double.MAX_VALUE, maxDistSq);

        for (int x = cx - radius; x <= cx + radius; x++) {
            for (int z = cz - radius; z <= cz + radius; z++) {
                if (!mc.level.isLoaded(cursor.set(x, cy, z))) continue;
                for (int y = yStart; y <= yEnd; y++) {
                    cursor.set(x, y, z);
                    double dSq = cursor.distToCenterSqr(refPos);
                    if (dSq >= bestDistSq) continue;
                    if (visitedMinePositions.contains(cursor.asLong())) continue;
                    BlockState st = mc.level.getBlockState(cursor);
                    if (!matchesEnabledOre(st, enabled)) continue;
                    if (!isExposedToAirOrTransparent(cursor)) continue;
                    bestDistSq = dSq;
                    best = cursor.immutable();
                }
            }
        }
        return best;
    }

    private Direction pickExposedFace(BlockPos pos) {
        if (mc.player == null || mc.level == null) return Direction.UP;
        Vec3 eye = mc.player.getEyePosition();
        Direction bestDir = Direction.UP;
        double bestDistSq = Double.MAX_VALUE;
        BlockPos.MutableBlockPos nb = new BlockPos.MutableBlockPos();
        for (Direction dir : Direction.values()) {
            nb.setWithOffset(pos, dir);
            if (!mc.level.isLoaded(nb)) continue;
            BlockState ns = mc.level.getBlockState(nb);
            if (!ns.isAir() && ns.canOcclude()) continue;
            double fx = pos.getX() + 0.5 + dir.getStepX() * 0.5;
            double fy = pos.getY() + 0.5 + dir.getStepY() * 0.5;
            double fz = pos.getZ() + 0.5 + dir.getStepZ() * 0.5;
            double dSq = eye.distanceToSqr(fx, fy, fz);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                bestDir = dir;
            }
        }
        return bestDir;
    }

    private void selectBestToolForBlock(BlockState state) {
        if (mc.player == null || state == null) return;
        int currentSlot = mc.player.getInventory().getSelectedSlot();
        ItemStack currentStack = mc.player.getInventory().getItem(currentSlot);
        float bestSpeed = currentStack.getDestroySpeed(state);
        int bestSlot = currentSlot;

        for (int i = 0; i < 9; i++) {
            ItemStack st = mc.player.getInventory().getItem(i);
            if (st.isEmpty()) continue;
            float spd = st.getDestroySpeed(state);
            if (spd > bestSpeed) {
                bestSpeed = spd;
                bestSlot = i;
            }
        }
        if (bestSlot != currentSlot) {
            mc.player.getInventory().setSelectedSlot(bestSlot);
            if (mc.getConnection() != null) {
                mc.getConnection().send(new ServerboundSetCarriedItemPacket(bestSlot));
            }
        }
    }

    private static OreKind getOreKindForItem(Item item) {
        if (item == Items.DIAMOND || item == Items.DIAMOND_ORE || item == Items.DEEPSLATE_DIAMOND_ORE) return OreKind.DIAMOND;
        if (item == Items.ANCIENT_DEBRIS) return OreKind.ANCIENT_DEBRIS;
        if (item == Items.EMERALD || item == Items.EMERALD_ORE || item == Items.DEEPSLATE_EMERALD_ORE) return OreKind.EMERALD;
        if (item == Items.RAW_GOLD || item == Items.GOLD_ORE || item == Items.DEEPSLATE_GOLD_ORE) return OreKind.GOLD;
        if (item == Items.GOLD_NUGGET || item == Items.NETHER_GOLD_ORE) return OreKind.NETHER_GOLD;
        if (item == Items.RAW_IRON || item == Items.IRON_ORE || item == Items.DEEPSLATE_IRON_ORE) return OreKind.IRON;
        if (item == Items.REDSTONE || item == Items.REDSTONE_ORE || item == Items.DEEPSLATE_REDSTONE_ORE) return OreKind.REDSTONE;
        if (item == Items.LAPIS_LAZULI || item == Items.LAPIS_ORE || item == Items.DEEPSLATE_LAPIS_ORE) return OreKind.LAPIS;
        if (item == Items.RAW_COPPER || item == Items.COPPER_ORE || item == Items.DEEPSLATE_COPPER_ORE) return OreKind.COPPER;
        if (item == Items.COAL || item == Items.COAL_ORE || item == Items.DEEPSLATE_COAL_ORE) return OreKind.COAL;
        if (item == Items.QUARTZ || item == Items.NETHER_QUARTZ_ORE) return OreKind.NETHER_QUARTZ;
        return null;
    }

    private boolean canFitInInventory(ItemStack stack) {
        if (mc.player == null || stack.isEmpty()) return false;
        var inv = mc.player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack slot = inv.getItem(i);
            if (slot.isEmpty()) return true;
            if (ItemStack.isSameItemSameComponents(slot, stack) && slot.getCount() < slot.getMaxStackSize()) {
                return true;
            }
        }
        return false;
    }

    private ItemEntity findNearestDroppedOre(Set<OreKind> enabled, double radius) {
        if (mc.player == null || mc.level == null || enabled.isEmpty()) return null;
        AABB box = mc.player.getBoundingBox().inflate(radius, Math.min(radius, 6.0), radius);
        List<ItemEntity> items = mc.level.getEntitiesOfClass(ItemEntity.class, box,
                e -> e != null && e.isAlive() && !e.getItem().isEmpty() && !ignoredDropEntityIds.contains(e.getId()));
        if (items.isEmpty()) return null;

        Vec3 playerPos = mc.player.position();
        double maxDistSq = radius * radius;
        ItemEntity best = null;
        double bestDistSq = maxDistSq;

        for (int i = 0, n = items.size(); i < n; i++) {
            ItemEntity ie = items.get(i);
            ItemStack st = ie.getItem();
            OreKind kind = getOreKindForItem(st.getItem());
            if (kind == null) continue;
            // Allow gold nuggets when either GOLD or NETHER_GOLD is enabled
            boolean match = enabled.contains(kind)
                    || (kind == OreKind.NETHER_GOLD && enabled.contains(OreKind.GOLD));
            if (!match) continue;
            if (!canFitInInventory(st)) continue;
            double dSq = ie.position().distanceToSqr(playerPos);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                best = ie;
            }
        }
        return best;
    }

    private void recordMinedOrBackfilled(BlockPos pos) {
        if (pos == null) return;
        if (minedOrBackfilledPositions.size() > 65536) {
            minedOrBackfilledPositions.clear();
        }
        minedOrBackfilledPositions.add(pos.asLong());
    }

    private void enqueueBackfillPos(BlockPos pos) {
        if (pos == null) return;
        recordMinedOrBackfilled(pos);
        if (!backfillTunnel.get()) return;
        long key = pos.asLong();
        if (!backfillQueuedSet.add(key)) return;
        backfillDugAtMs.put(key, System.currentTimeMillis());
        backfillQueue.addLast(pos.immutable());
        while (backfillQueue.size() > 128) {
            BlockPos old = backfillQueue.pollFirst();
            if (old != null) {
                long ok = old.asLong();
                backfillQueuedSet.remove(ok);
                backfillDugAtMs.remove(ok);
                backfillRetryAfterMs.remove(ok);
                backfillAttempts.remove(ok);
            }
        }
    }

    /**
     * Tracks every solid block within 4 blocks of the player and detects exact solid -> air transitions.
     * Captures all blocks dug by Baritone, PacketMine, DoubleMine, or Direct Reach-Mine without sealing natural caves.
     */
    private void trackDugBlocksForBackfill() {
        if (!backfillTunnel.get() || mc.player == null || mc.level == null) return;
        BlockPos center = mc.player.blockPosition();
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        // Check previously known solid blocks for solid -> air transitions every tick
        var solidIt = knownSolidNearby.iterator();
        while (solidIt.hasNext()) {
            long packed = solidIt.nextLong();
            int x = BlockPos.getX(packed);
            int y = BlockPos.getY(packed);
            int z = BlockPos.getZ(packed);
            if (Math.abs(x - cx) > 6 || Math.abs(y - cy) > 6 || Math.abs(z - cz) > 6) {
                solidIt.remove();
                continue;
            }
            cursor.set(x, y, z);
            if (!mc.level.isLoaded(cursor)) continue;
            BlockState st = mc.level.getBlockState(cursor);
            if (st.isAir() || st.canBeReplaced()) {
                solidIt.remove();
                enqueueBackfillPos(cursor);
            }
        }

        // Refresh solid block snapshot in [-4, +4] around player every 2 ticks
        if ((++solidScanTick & 1) == 0) {
            int minY = Math.max(mc.level.getMinY(), cy - 3);
            int maxY = Math.min(mc.level.getMaxY() - 1, cy + 4);
            for (int x = cx - 4; x <= cx + 4; x++) {
                for (int z = cz - 4; z <= cz + 4; z++) {
                    if (!mc.level.isLoaded(cursor.set(x, cy, z))) continue;
                    for (int y = minY; y <= maxY; y++) {
                        cursor.set(x, y, z);
                        BlockState st = mc.level.getBlockState(cursor);
                        if (!st.isAir() && !st.canBeReplaced() && st.getFluidState().isEmpty()
                                && st.getDestroySpeed(mc.level, cursor) >= 0.0F) {
                            knownSolidNearby.add(cursor.asLong());
                        }
                    }
                }
            }
        }
    }

    private boolean hasValuableOreDropInside(AABB blockBox, Set<OreKind> enabled) {
        if (mc.level == null || enabled.isEmpty()) return false;
        List<ItemEntity> items = mc.level.getEntitiesOfClass(ItemEntity.class, blockBox.inflate(0.25),
                e -> e != null && e.isAlive() && !e.getItem().isEmpty());
        for (int i = 0, n = items.size(); i < n; i++) {
            OreKind kind = getOreKindForItem(items.get(i).getItem().getItem());
            if (kind != null && (enabled.contains(kind)
                    || (kind == OreKind.NETHER_GOLD && enabled.contains(OreKind.GOLD)))) {
                return true;
            }
        }
        return false;
    }

    private static int getFillerPriority(Item item) {
        if (item == Items.COBBLED_DEEPSLATE) return 10;
        if (item == Items.COBBLESTONE) return 9;
        if (item == Items.DEEPSLATE) return 8;
        if (item == Items.STONE) return 7;
        if (item == Items.NETHERRACK) return 7;
        if (item == Items.TUFF) return 6;
        if (item == Items.DIORITE || item == Items.ANDESITE || item == Items.GRANITE) return 5;
        if (item == Items.BASALT || item == Items.BLACKSTONE) return 5;
        if (item == Items.DIRT) return 4;
        return 0;
    }

    private int findBestFillerHotbarSlot() {
        if (mc.player == null) return -1;
        int bestSlot = -1;
        int bestPrio = 0;
        for (int i = 0; i < 9; i++) {
            ItemStack st = mc.player.getInventory().getItem(i);
            if (st.isEmpty()) continue;
            int prio = getFillerPriority(st.getItem());
            if (prio > bestPrio) {
                bestPrio = prio;
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    private void updatePlayerMoveHeading() {
        if (mc.player == null) return;
        double px = mc.player.getX();
        double pz = mc.player.getZ();
        if (!Double.isNaN(lastPlayerX)) {
            double dx = px - lastPlayerX;
            double dz = pz - lastPlayerZ;
            double lenSq = dx * dx + dz * dz;
            if (lenSq > 0.0025) { // moved > 0.05 blocks
                double inv = 1.0 / Math.sqrt(lenSq);
                moveHeadingX = dx * inv;
                moveHeadingZ = dz * inv;
            }
        }
        lastPlayerX = px;
        lastPlayerZ = pz;
    }

    private void tickTunnelBackfill(Set<OreKind> enabled, long nowMs) {
        if (!backfillTunnel.get() || mc.player == null || mc.level == null || mc.getConnection() == null) return;
        updatePlayerMoveHeading();
        trackDugBlocksForBackfill();
        if (backfillQueue.isEmpty()) return;
        if (directMinePos != null || currentPickupEntityId >= 0) return;

        int fillerSlot = findBestFillerHotbarSlot();
        if (fillerSlot < 0) return;

        Vec3 eye = mc.player.getEyePosition();
        double px = mc.player.getX();
        double pz = mc.player.getZ();

        // Compute normalized forward direction toward currentMineTarget (if any) and look vector
        double targetDirX = 0.0, targetDirZ = 0.0;
        boolean hasTargetDir = false;
        if (currentMineTarget != null) {
            double tdx = (currentMineTarget.getX() + 0.5) - px;
            double tdz = (currentMineTarget.getZ() + 0.5) - pz;
            double tLenSq = tdx * tdx + tdz * tdz;
            if (tLenSq > 0.25) {
                double inv = 1.0 / Math.sqrt(tLenSq);
                targetDirX = tdx * inv;
                targetDirZ = tdz * inv;
                hasTargetDir = true;
            }
        }
        Vec3 look = mc.player.getLookAngle();
        double lookLenSq = look.x * look.x + look.z * look.z;
        double lookX = lookLenSq > 1e-4 ? look.x / Math.sqrt(lookLenSq) : 0.0;
        double lookZ = lookLenSq > 1e-4 ? look.z / Math.sqrt(lookLenSq) : 0.0;
        boolean hasMoveHeading = (moveHeadingX * moveHeadingX + moveHeadingZ * moveHeadingZ) > 0.25;

        AABB playerBox = mc.player.getBoundingBox().inflate(0.22);
        int placedThisTick = 0;
        int prevSlot = mc.player.getInventory().getSelectedSlot();
        boolean switchedSlot = false;

        Iterator<BlockPos> it = backfillQueue.iterator();
        while (it.hasNext() && placedThisTick < 2) {
            BlockPos pos = it.next();
            long key = pos.asLong();
            double dSq = pos.distToCenterSqr(eye);
            if (dSq > 64.0) { // > 8 blocks away: expired
                it.remove();
                backfillQueuedSet.remove(key);
                backfillDugAtMs.remove(key);
                backfillRetryAfterMs.remove(key);
                backfillAttempts.remove(key);
                continue;
            }
            if (!mc.level.isLoaded(pos)) continue;
            BlockState st = mc.level.getBlockState(pos);
            if (!st.isAir() && !st.canBeReplaced()) {
                // Confirmed sealed solid!
                it.remove();
                backfillQueuedSet.remove(key);
                backfillDugAtMs.remove(key);
                backfillRetryAfterMs.remove(key);
                backfillAttempts.remove(key);
                continue;
            }
            // Never plug freshly-dug blocks in front of the player (wait >= 600ms after digging)
            long dugAt = backfillDugAtMs.get(key);
            if (dugAt > 0L && (nowMs - dugAt) < 600L) continue;

            // Safe reach window: >= 1.8 blocks from eye and <= 4.4 blocks
            if (dSq < 1.8 * 1.8 || dSq > 4.4 * 4.4) continue;
            if (nowMs < backfillRetryAfterMs.get(key)) continue;

            // Never place right on/adjacent to currentMineTarget
            if (currentMineTarget != null && pos.distSqr(currentMineTarget) <= 2.25) continue;

            // Strict behind-the-player check: NEVER place blocks ahead of our movement, look, or target direction
            double bdx = (pos.getX() + 0.5) - px;
            double bdz = (pos.getZ() + 0.5) - pz;
            double bLenSq = bdx * bdx + bdz * bdz;
            if (bLenSq > 0.25) {
                double invB = 1.0 / Math.sqrt(bLenSq);
                double bx = bdx * invB;
                double bz = bdz * invB;
                if (hasMoveHeading && (bx * moveHeadingX + bz * moveHeadingZ) > -0.20) continue;
                if (hasTargetDir && (bx * targetDirX + bz * targetDirZ) > -0.15) continue;
                if (!hasMoveHeading && lookLenSq > 1e-4 && (bx * lookX + bz * lookZ) > -0.15) continue;
            }

            AABB blockBox = new AABB(pos);
            if (playerBox.intersects(blockBox)) continue;
            // Only skip if a valuable enabled ore drop is inside; junk stone/deepslate drops do not block placement
            if (hasValuableOreDropInside(blockBox, enabled)) continue;

            // Find a solid neighbor face to place against (vanilla anti-cheat safe, no air-place)
            BlockPos supportPos = null;
            Direction placeFace = null;
            for (Direction d : Direction.values()) {
                BlockPos nb = pos.relative(d);
                BlockState ns = mc.level.getBlockState(nb);
                if (!ns.isAir() && !ns.canBeReplaced()) {
                    supportPos = nb;
                    placeFace = d.getOpposite();
                    break;
                }
            }
            if (supportPos == null) continue;

            if (!switchedSlot && prevSlot != fillerSlot) {
                mc.player.getInventory().setSelectedSlot(fillerSlot);
                mc.getConnection().send(new ServerboundSetCarriedItemPacket(fillerSlot));
                switchedSlot = true;
            }
            Vec3 hitVec = Vec3.atCenterOf(supportPos).add(
                    placeFace.getStepX() * 0.5,
                    placeFace.getStepY() * 0.5,
                    placeFace.getStepZ() * 0.5
            );
            BlockHitResult hit = new BlockHitResult(hitVec, placeFace, supportPos, false);
            mc.getConnection().send(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, hit, 0));
            mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
            placedThisTick++;

            int tries = backfillAttempts.get(key) + 1;
            if (tries >= 3) {
                it.remove();
                backfillQueuedSet.remove(key);
                backfillDugAtMs.remove(key);
                backfillRetryAfterMs.remove(key);
                backfillAttempts.remove(key);
            } else {
                backfillAttempts.put(key, tries);
                backfillRetryAfterMs.put(key, nowMs + 200L);
            }
        }

        if (switchedSlot) {
            mc.player.getInventory().setSelectedSlot(prevSlot);
            mc.getConnection().send(new ServerboundSetCarriedItemPacket(prevSlot));
        }
    }

    private boolean tickDirectReachMine(BlockPos target, long nowMs) {
        if (target == null || mc.player == null || mc.level == null || mc.getConnection() == null) return false;
        if (!mc.level.isLoaded(target)) {
            resetDirectMineState(false);
            return false;
        }
        if (mc.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(target)) > DIRECT_MINE_REACH_SQ) {
            resetDirectMineState(true);
            return false;
        }

        BlockState state = mc.level.getBlockState(target);
        if (state.isAir() || !state.getFluidState().isEmpty() || state.getDestroySpeed(mc.level, target) < 0.0F) {
            enqueueBackfillPos(target);
            resetDirectMineState(false);
            return false;
        }

        if (directMinePos == null || !directMinePos.equals(target)) {
            resetDirectMineState(true);
            if (BaritoneTimerBridge.isBaritonePathingNow()) {
                BaritoneBridge.execute("cancel");
            }
            directMinePos = target.immutable();
            directMineDir = pickExposedFace(directMinePos);
            directMineProgress = 0.0F;
            directMineStarted = false;
            directMinePostStopTicks = 0;
            currentMineTarget = directMinePos;
            currentMineTargetExposed = true;
            mineTargetStartMs = nowMs;
            seedMineActive = true;
        }

        selectBestToolForBlock(state);
        float step = state.getDestroyProgress(mc.player, mc.level, directMinePos);

        if (!directMineStarted) {
            mc.getConnection().send(new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK, directMinePos, directMineDir));
            mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
            directMineStarted = true;
            directMineProgress = step;
            if (mc.player.getAbilities().instabuild || directMineProgress >= 1.0F) {
                mc.getConnection().send(new ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, directMinePos, directMineDir));
                directMineProgress = 1.0F;
            }
        } else if (directMineProgress < 1.0F) {
            directMineProgress += step;
            if (directMineProgress >= 1.0F) {
                mc.getConnection().send(new ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, directMinePos, directMineDir));
                mc.player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
            }
        } else {
            directMinePostStopTicks++;
            if (directMinePostStopTicks == 6) {
                mc.getConnection().send(new ServerboundPlayerActionPacket(
                        ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, directMinePos, directMineDir));
            } else if (directMinePostStopTicks >= 18) {
                directMineStarted = false;
                directMineProgress = 0.0F;
                directMinePostStopTicks = 0;
            }
        }
        return true;
    }

    private void tickBaritoneSeedMine() {
        if (SeedManager.getCurrentSeed() == null) return;
        if (!BaritoneBridge.isBaritoneLoaded()) return;

        long nowMs = System.currentTimeMillis();
        Set<OreKind> enabled = getEnabledOres();

        // Background tunnel backfill (runs safely behind player when not direct-mining or collecting drops)
        tickTunnelBackfill(enabled, nowMs);

        // 1. Highest priority: Direct Reach-Mine any exposed real ore within 4.2 blocks
        if (mineExposedOres.get()) {
            BlockPos reachable = findNearestExposedRealOre(enabled, DIRECT_MINE_REACH_SQ);
            if (reachable != null) {
                postDirectMineWaitTicks = 4;
                currentPickupEntityId = -1;
                long elapsed = (currentMineTarget != null && currentMineTarget.equals(reachable))
                        ? (nowMs - mineTargetStartMs) : 0L;
                if (elapsed >= mineTimeoutSec.get() * 1000L) {
                    visitedMinePositions.add(reachable.asLong());
                    resetDirectMineState(true);
                    currentMineTarget = null;
                    currentMineTargetExposed = false;
                } else if (tickDirectReachMine(reachable, nowMs)) {
                    return;
                }
            } else if (directMinePos != null) {
                BlockPos prevDirect = directMinePos;
                enqueueBackfillPos(prevDirect);
                resetDirectMineState(true);
                if (currentMineTarget != null && currentMineTarget.equals(prevDirect)) {
                    currentMineTarget = null;
                    currentMineTargetExposed = false;
                }
                postDirectMineWaitTicks = 4;
            }
        }

        // Brief settle pause after finishing Direct Reach-Mine so server ItemEntity drop packets arrive
        // (prevents sprinting away before drops spawn and eliminates cancel/goto chat spam)
        if (postDirectMineWaitTicks > 0) {
            postDirectMineWaitTicks--;
            return;
        }

        // 2. Second priority: Collect nearby dropped ore/gem items before walking to the next vein
        if (pickupMinedOres.get()) {
            if (currentPickupEntityId >= 0) {
                Entity e = mc.level.getEntity(currentPickupEntityId);
                long elapsed = nowMs - pickupStartMs;
                boolean pickedUpOrGone = !(e instanceof ItemEntity ie) || !ie.isAlive() || ie.getItem().isEmpty();
                boolean timedOut = elapsed >= 5000L;
                boolean stalled = elapsed >= 2500L && !BaritoneTimerBridge.isBaritonePathingNow();
                if (pickedUpOrGone || timedOut || stalled) {
                    if (!pickedUpOrGone) {
                        ignoredDropEntityIds.add(currentPickupEntityId);
                        if (ignoredDropEntityIds.size() > 256) ignoredDropEntityIds.clear();
                    }
                    currentPickupEntityId = -1;
                    currentMineTarget = null;
                    currentMineTargetExposed = false;
                } else {
                    return;
                }
            }

            ItemEntity drop = findNearestDroppedOre(enabled, pickupOreRadius.get());
            if (drop != null) {
                BlockPos dropPos = drop.blockPosition();
                currentPickupEntityId = drop.getId();
                pickupStartMs = nowMs;
                currentMineTarget = dropPos.immutable();
                currentMineTargetExposed = true;
                mineTargetStartMs = nowMs;
                seedMineActive = true;
                BaritoneBridge.execute("goto " + dropPos.getX() + " " + dropPos.getY() + " " + dropPos.getZ());
                return;
            }
        }

        // 3. Check current Baritone pathing target
        if (currentMineTarget != null) {
            boolean doneOrAir = !mc.level.isLoaded(currentMineTarget);
            boolean confirmedNotOre = false;
            if (!doneOrAir) {
                BlockState targetState = mc.level.getBlockState(currentMineTarget);
                doneOrAir = targetState.isAir() || !targetState.getFluidState().isEmpty();
                if (!doneOrAir && isExposedToAirOrTransparent(currentMineTarget)) {
                    if (matchesEnabledOre(targetState, enabled)) {
                        currentMineTargetExposed = true;
                    } else {
                        confirmedNotOre = true;
                    }
                }
            }

            long elapsed = nowMs - mineTargetStartMs;
            boolean timedOut = elapsed >= mineTimeoutSec.get() * 1000L;
            boolean idleTooLong = elapsed >= 3500L && !BaritoneTimerBridge.isBaritonePathingNow();

            if (doneOrAir || confirmedNotOre || timedOut || idleTooLong) {
                visitedMinePositions.add(currentMineTarget.asLong());
                if (visitedMinePositions.size() > 4096) {
                    visitedMinePositions.clear();
                }
                currentMineTarget = null;
                currentMineTargetExposed = false;
            } else if (!currentMineTargetExposed && mineExposedOres.get() && (++exposedPreemptTick % 4 == 0)) {
                double maxR = exposedOreRadius.get();
                BlockPos exposed = findNearestExposedRealOre(enabled, maxR * maxR);
                if (exposed != null && !exposed.equals(currentMineTarget)) {
                    currentMineTarget = exposed;
                    currentMineTargetExposed = true;
                    mineTargetStartMs = nowMs;
                    seedMineActive = true;
                    BaritoneBridge.execute("goto " + exposed.getX() + " " + exposed.getY() + " " + exposed.getZ());
                }
                return;
            } else {
                return;
            }
        }

        // 4. Pick next Baritone target: exposed real ore first, then nearest simulated seed ore
        BlockPos next = null;
        boolean nextExposed = false;
        if (mineExposedOres.get()) {
            double maxR = exposedOreRadius.get();
            next = findNearestExposedRealOre(enabled, maxR * maxR);
            nextExposed = next != null;
        }
        if (next == null) {
            next = findNearestSimulatedOre();
        }
        if (next == null) return;

        currentMineTarget = next.immutable();
        currentMineTargetExposed = nextExposed;
        mineTargetStartMs = nowMs;
        seedMineActive = true;
        BaritoneBridge.execute("goto " + next.getX() + " " + next.getY() + " " + next.getZ());
    }

    // --- 3. Xaero Map Structures ---
    private Set<StructureKind> getEnabledStructures(DimensionKind dim) {
        EnumSet<StructureKind> set = EnumSet.noneOf(StructureKind.class);
        if (dim == DimensionKind.OVERWORLD) {
            if (markSpawnPoint.get()) set.add(StructureKind.SPAWN_POINT);
            if (markSlimeChunk.get()) set.add(StructureKind.SLIME_CHUNK);
            if (markVillage.get()) set.add(StructureKind.VILLAGE);
            if (markTrialChambers.get()) set.add(StructureKind.TRIAL_CHAMBERS);
            if (markAncientCity.get()) set.add(StructureKind.ANCIENT_CITY);
            if (markStronghold.get()) set.add(StructureKind.STRONGHOLD);
            if (markDesertPyramid.get()) set.add(StructureKind.DESERT_PYRAMID);
            if (markIgloo.get()) set.add(StructureKind.IGLOO);
            if (markSwampHut.get()) set.add(StructureKind.SWAMP_HUT);
            if (markJungleTemple.get()) set.add(StructureKind.JUNGLE_TEMPLE);
            if (markMonument.get()) set.add(StructureKind.MONUMENT);
            if (markMansion.get()) set.add(StructureKind.MANSION);
            if (markOutpost.get()) set.add(StructureKind.PILLAGER_OUTPOST);
            if (markMineshaft.get()) set.add(StructureKind.MINESHAFT);
            if (markShipwreck.get()) set.add(StructureKind.SHIPWRECK);
            if (markOceanRuins.get()) set.add(StructureKind.OCEAN_RUINS);
            if (markBuriedTreasure.get()) set.add(StructureKind.BURIED_TREASURE);
            if (markTrailRuins.get()) set.add(StructureKind.TRAIL_RUINS);
            if (markRuinedPortal.get()) set.add(StructureKind.RUINED_PORTAL);
            if (markAmethystGeode.get()) set.add(StructureKind.AMETHYST_GEODE);
            if (markDesertWell.get()) set.add(StructureKind.DESERT_WELL);
            if (markFossil.get()) set.add(StructureKind.FOSSIL);
        } else if (dim == DimensionKind.NETHER) {
            if (markNetherFortress.get()) set.add(StructureKind.NETHER_FORTRESS);
            if (markBastion.get()) set.add(StructureKind.BASTION_REMNANT);
        } else if (dim == DimensionKind.END) {
            if (markEndCity.get()) set.add(StructureKind.END_CITY);
        }
        return set;
    }

    private void tickXaeroMapStructures() {
        Long seedObj = SeedManager.getCurrentSeed();
        if (seedObj == null) return;

        if (!XaeroWaypointBridge.isAvailable()) {
            if (!warnedNoXaero) {
                warnedNoXaero = true;
                mc.player.sendSystemMessage(Component.literal("§c[Seed] Xaero's Minimap not detected; unable to display structure markers."));
            }
            return;
        }

        DimensionKind dim = StructureSimEngine.resolveDimension(mc.level.dimension());
        if (dim == null) return;

        // Wait until Xaero's Minimap has an active world container (avoids respawn/rejoin/dimension-switch race!)
        int curBucketId = XaeroWaypointBridge.getCurrentBucketIdentity();
        if (curBucketId == 0) {
            mapDirty = true;
            return;
        }

        long nowMs = System.currentTimeMillis();
        int px = mc.player.getBlockX();
        int pz = mc.player.getBlockZ();
        boolean movedFar = mapLastCenterX == Integer.MIN_VALUE
                || Math.abs(px - mapLastCenterX) >= 256
                || Math.abs(pz - mapLastCenterZ) >= 256;
        boolean bucketSwitched = curBucketId != mapLastBucketId;
        boolean contextChanged = !seedObj.equals(mapLastSeed) || dim != mapLastDimension || bucketSwitched;

        if (!mapDirty && !movedFar && !contextChanged) return;
        if (mapInFlight) return;
        if (!contextChanged && !movedFar && nowMs < mapRetryAfterMs) return;

        mapDirty = false;
        mapInFlight = true;
        mapLastSeed = seedObj;
        mapLastDimension = dim;
        mapLastCenterX = px;
        mapLastCenterZ = pz;
        mapLastBucketId = curBucketId;

        final long seed = seedObj;
        final WorldType wt = worldType.get();
        final int radius = structureRadius.get();
        final boolean wmOnly = worldMapOnly.get();
        final Set<StructureKind> enabled = getEnabledStructures(dim);
        final int gen = mapGeneration.get();

        SEED_SIM_POOL.submit(() -> {
            try {
                List<PredictedStructure> found = StructureSimEngine.findStructuresInRadius(
                        seed, dim, wt, px, pz, radius, enabled
                );
                mc.execute(() -> {
                    mapInFlight = false;
                    if (!isActive() || !mapStructuresEnabled.get() || gen != mapGeneration.get() || mc.level == null) return;
                    // Verify dimension & Xaero container did not switch while background thread was computing
                    DimensionKind liveDim = StructureSimEngine.resolveDimension(mc.level.dimension());
                    int liveBucket = XaeroWaypointBridge.getCurrentBucketIdentity();
                    if (liveDim != dim || liveBucket == 0 || liveBucket != curBucketId) {
                        mapLastBucketId = 0;
                        mapDirty = true;
                        mapRetryAfterMs = System.currentTimeMillis() + 500L;
                        return;
                    }
                    List<PredictedStructure> filtered = new ArrayList<>(found.size());
                    BlockPos.MutableBlockPos biomePos = new BlockPos.MutableBlockPos();
                    for (int i = 0, n = found.size(); i < n; i++) {
                        PredictedStructure ps = found.get(i);
                        if (mc.level.getChunkSource().getChunkNow(ps.chunkX(), ps.chunkZ()) != null) {
                            int checkY = ps.blockY();
                            if (StructureSimEngine.isSurfaceStructure(ps.kind())) {
                                int surfY = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, ps.blockX(), ps.blockZ());
                                if (surfY > mc.level.getMinY()) {
                                    checkY = surfY;
                                }
                            }
                            biomePos.set(ps.blockX(), checkY, ps.blockZ());
                            ResourceKey<Biome> biome = mc.level.getBiome(biomePos).unwrapKey().orElse(null);
                            if (!StructureSimEngine.isBiomeValidForStructure(ps.kind(), biome)) {
                                continue;
                            }
                        }
                        filtered.add(ps);
                    }
                    int synced = XaeroWaypointBridge.syncMarkers(filtered, wmOnly);
                    lastMapMarkerCount = synced;
                    if (synced == 0 && !filtered.isEmpty()) {
                        // Xaero container wasn't ready yet — retry shortly
                        mapLastBucketId = 0;
                        mapDirty = true;
                        mapRetryAfterMs = System.currentTimeMillis() + 1000L;
                    }
                });
            } catch (Throwable t) {
                DiagnosticLog.warnOnce("seed-module:xaero-scan", "Background structure scan failed", t);
                mc.execute(() -> mapInFlight = false);
            }
        });
    }

    @Override
    public WWidget getWidget(GuiTheme theme) {
        WHorizontalList row = theme.horizontalList();
        WButton startStopBtn = row.add(theme.button(seedMineRunning ? "Stop" : "Start")).expandX().widget();
        startStopBtn.action = () -> {
            if (seedMineRunning) {
                stopBaritoneSeedMine(true);
                startStopBtn.set("Start");
            } else {
                startBaritoneSeedMine();
                startStopBtn.set(seedMineRunning ? "Stop" : "Start");
            }
        };
        return row;
    }

    @Override
    public String getInfoString() {
        if (baritoneSeedMine.get() && seedMineRunning && currentMineTarget != null) {
            return "Mine";
        }
        if (mapStructuresEnabled.get() && lastMapMarkerCount > 0) {
            return "Map " + lastMapMarkerCount;
        }
        return oreEspEnabled.get() ? "Ore" : "Active";
    }
}
