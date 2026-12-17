package com.addon4lert.seed;

import com.addon4lert.util.DiagnosticLog;

import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.BiomeTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSpawnFinder;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Exact MC 1.18–26.3 structure & feature predictor from the 64-bit world seed,
 * supporting Default / Amplified / LargeBiomes with vanilla MultiNoiseBiomeSource & TheEndBiomeSource filtering.
 */
public final class StructureSimEngine {
    private static final long MULT = 0x5DEECE66DL;
    private static final long ADD = 0xBL;
    private static final long MASK = (1L << 48) - 1L;
    private static final long REGION_X_MULT = 341873128712L;
    private static final long REGION_Z_MULT = 132897987541L;

    public enum DimensionKind {
        OVERWORLD,
        NETHER,
        END
    }

    public enum WorldType {
        Default,
        Amplified,
        LargeBiomes
    }

    public enum PlacementType {
        RANDOM_SPREAD,
        BURIED_TREASURE,
        SPAWN_POINT,
        SLIME_CHUNK,
        STRONGHOLD,
        MINESHAFT,
        AMETHYST_GEODE,
        DESERT_WELL,
        FOSSIL
    }

    public enum StructureKind {
        SPAWN_POINT("Spawn Point", "SP", "WHITE", DimensionKind.OVERWORLD, PlacementType.SPAWN_POINT, 1, 0, 0, false, 70),
        SLIME_CHUNK("Slime Chunk", "SL", "GREEN", DimensionKind.OVERWORLD, PlacementType.SLIME_CHUNK, 1, 0, 0, false, 30),
        VILLAGE("Village", "V", "GREEN", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 34, 8, 10387312, false, 70),
        TRIAL_CHAMBERS("Trial Chambers", "TC", "GOLD", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 34, 12, 94251327, false, -20),
        ANCIENT_CITY("Ancient City", "AC", "DARK_AQUA", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 24, 8, 20083232, false, -51),
        STRONGHOLD("Stronghold", "SH", "DARK_PURPLE", DimensionKind.OVERWORLD, PlacementType.STRONGHOLD, 1, 0, 0, false, 20),
        DESERT_PYRAMID("Desert Pyramid", "DP", "YELLOW", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 32, 8, 14357617, false, 68),
        IGLOO("Igloo", "IG", "AQUA", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 32, 8, 14357618, false, 70),
        SWAMP_HUT("Swamp Hut", "WH", "DARK_GREEN", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 32, 8, 14357620, false, 66),
        JUNGLE_TEMPLE("Jungle Temple", "JT", "GREEN", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 32, 8, 14357619, false, 72),
        MONUMENT("Ocean Monument", "OM", "BLUE", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 32, 5, 10387313, true, 58),
        MANSION("Woodland Mansion", "WM", "DARK_RED", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 80, 20, 10387319, true, 75),
        PILLAGER_OUTPOST("Pillager Outpost", "PO", "GRAY", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 32, 8, 165745296, false, 72),
        MINESHAFT("Mineshaft", "MS", "GOLD", DimensionKind.OVERWORLD, PlacementType.MINESHAFT, 1, 0, 0, false, 20),
        SHIPWRECK("Shipwreck", "SW", "DARK_BLUE", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 24, 4, 165745295, false, 56),
        OCEAN_RUINS("Ocean Ruins", "OR", "AQUA", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 20, 8, 14357621, false, 50),
        BURIED_TREASURE("Buried Treasure", "BT", "YELLOW", DimensionKind.OVERWORLD, PlacementType.BURIED_TREASURE, 1, 0, 10387320, false, 62),
        RUINED_PORTAL("Ruined Portal", "RP", "DARK_PURPLE", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 40, 15, 34222645, false, 66),
        TRAIL_RUINS("Trail Ruins", "TR", "GOLD", DimensionKind.OVERWORLD, PlacementType.RANDOM_SPREAD, 34, 8, 83469867, false, 64),
        AMETHYST_GEODE("Amethyst Geode", "AG", "PURPLE", DimensionKind.OVERWORLD, PlacementType.AMETHYST_GEODE, 1, 0, 0, false, 0),
        DESERT_WELL("Desert Well", "DW", "YELLOW", DimensionKind.OVERWORLD, PlacementType.DESERT_WELL, 1, 0, 0, false, 68),
        FOSSIL("Fossil", "FO", "WHITE", DimensionKind.OVERWORLD, PlacementType.FOSSIL, 1, 0, 0, false, 30),
        NETHER_FORTRESS("Nether Fortress", "NF", "RED", DimensionKind.NETHER, PlacementType.RANDOM_SPREAD, 27, 4, 30084232, false, 80),
        BASTION_REMNANT("Bastion Remnant", "BR", "DARK_GRAY", DimensionKind.NETHER, PlacementType.RANDOM_SPREAD, 27, 4, 30084232, false, 80),
        END_CITY("End City", "EC", "PURPLE", DimensionKind.END, PlacementType.RANDOM_SPREAD, 20, 11, 10387313, true, 64);

        public final String displayName;
        public final String symbol;
        public final String xaeroColorName;
        public final DimensionKind dimension;
        public final PlacementType placementType;
        public final int spacing;
        public final int separation;
        public final int salt;
        public final boolean triangular;
        public final int defaultY;

        StructureKind(String displayName, String symbol, String xaeroColorName, DimensionKind dimension,
                      PlacementType placementType, int spacing, int separation, int salt,
                      boolean triangular, int defaultY) {
            this.displayName = displayName;
            this.symbol = symbol;
            this.xaeroColorName = xaeroColorName;
            this.dimension = dimension;
            this.placementType = placementType;
            this.spacing = spacing;
            this.separation = separation;
            this.salt = salt;
            this.triangular = triangular;
            this.defaultY = defaultY;
        }
    }

    public record PredictedStructure(StructureKind kind, int blockX, int blockY, int blockZ, int chunkX, int chunkZ) {
        public String markerId() {
            return kind.name().toLowerCase() + "_" + chunkX + "_" + chunkZ;
        }
    }

    private record BiomeContext(
            long seed,
            WorldType worldType,
            BiomeSource source,
            BiomeResolver resolver,
            Climate.Sampler sampler,
            RandomState randomState,
            NoiseGeneratorSettings noiseSettings,
            HolderLookup.Provider provider,
            AtomicReference<BlockPos> cachedSpawnPos
    ) {
        ResourceKey<Biome> sampleBiome(int blockX, int blockY, int blockZ) {
            return resolver.getNoiseBiome(blockX >> 2, blockY >> 2, blockZ >> 2)
                    .unwrapKey().orElse(null);
        }

        /**
         * Samples the Overworld surface biome by stepping up out of underground cave depth
         * (Climate.TargetPoint.depth() > 0 means underground; mountain biomes live at higher Y).
         */
        ResourceKey<Biome> sampleSurfaceBiome(int blockX, int blockZ) {
            int qx = blockX >> 2;
            int qz = blockZ >> 2;
            int y = 64;
            Climate.TargetPoint tp = sampler.sample(qx, y >> 2, qz);
            long depth = tp.depth();
            if (depth > 0L) {
                // depth is quantized by 10000L; ~128 blocks per 1.0 depth unit
                int estY = Math.min(220, Math.max(64, 64 + (int) ((depth * 128L) / 10000L)));
                y = estY;
                for (int step = 0; step < 3; step++) {
                    ResourceKey<Biome> b = resolver.getNoiseBiome(qx, y >> 2, qz).unwrapKey().orElse(null);
                    if (b != Biomes.DRIPSTONE_CAVES && b != Biomes.LUSH_CAVES && b != Biomes.DEEP_DARK) {
                        return b;
                    }
                    y = Math.min(256, y + 32);
                }
            }
            ResourceKey<Biome> b = resolver.getNoiseBiome(qx, y >> 2, qz).unwrapKey().orElse(null);
            if (b == Biomes.DRIPSTONE_CAVES || b == Biomes.LUSH_CAVES || b == Biomes.DEEP_DARK) {
                return resolver.getNoiseBiome(qx, 128 >> 2, qz).unwrapKey().orElse(null);
            }
            return b;
        }

        BlockPos getOrFindSpawnPosition() {
            BlockPos existing = cachedSpawnPos.get();
            if (existing != null) return existing;
            BlockPos computed = NoiseSpawnFinder.findSpawnPosition(
                    noiseSettings.spawnTarget(),
                    randomState.samplersWithContext(SamplerContext.EMPTY_UNCACHED));
            cachedSpawnPos.compareAndSet(null, computed);
            return cachedSpawnPos.get();
        }
    }

    private static final Object BIOME_CACHE_LOCK = new Object();
    private static volatile HolderLookup.Provider cachedVanillaProvider = null;
    private static final Map<DimensionKind, BiomeContext> BIOME_CTX_CACHE = new EnumMap<>(DimensionKind.class);
    private static long cachedStrongholdSeed = Long.MIN_VALUE;
    private static WorldType cachedStrongholdWorldType = null;
    private static List<ChunkPos> cachedStrongholds = null;

    private StructureSimEngine() {}

    private static BiomeContext getBiomeContext(long worldSeed, DimensionKind dim, WorldType worldType) {
        WorldType effectiveType = (dim == DimensionKind.OVERWORLD && worldType != null) ? worldType : WorldType.Default;
        synchronized (BIOME_CACHE_LOCK) {
            BiomeContext existing = BIOME_CTX_CACHE.get(dim);
            if (existing != null && existing.seed() == worldSeed && existing.worldType() == effectiveType) {
                return existing;
            }
            try {
                HolderLookup.Provider provider = cachedVanillaProvider;
                if (provider == null) {
                    provider = VanillaRegistries.createWorldLookup();
                    cachedVanillaProvider = provider;
                }
                HolderGetter<NormalNoise> noises = provider.lookupOrThrow(Registries.NOISE);
                HolderLookup.RegistryLookup<NoiseGeneratorSettings> noiseSettingsLookup = provider.lookupOrThrow(Registries.NOISE_SETTINGS);
                NoiseGeneratorSettings ns;
                BiomeSource bs;
                if (dim == DimensionKind.OVERWORLD) {
                    ResourceKey<NoiseGeneratorSettings> noiseKey = switch (effectiveType) {
                        case Amplified -> NoiseGeneratorSettings.AMPLIFIED;
                        case LargeBiomes -> NoiseGeneratorSettings.LARGE_BIOMES;
                        case Default -> NoiseGeneratorSettings.OVERWORLD;
                    };
                    ns = noiseSettingsLookup.getOrThrow(noiseKey).value();
                    bs = MultiNoiseBiomeSource.createFromPreset(
                            provider.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                                    .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
                } else if (dim == DimensionKind.NETHER) {
                    ns = noiseSettingsLookup.getOrThrow(NoiseGeneratorSettings.NETHER).value();
                    bs = MultiNoiseBiomeSource.createFromPreset(
                            provider.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                                    .getOrThrow(MultiNoiseBiomeSourceParameterLists.NETHER));
                } else {
                    ns = noiseSettingsLookup.getOrThrow(NoiseGeneratorSettings.END).value();
                    bs = TheEndBiomeSource.create(provider.lookupOrThrow(Registries.BIOME));
                }
                RandomState rs = RandomState.create(noises, worldSeed, ns);
                Climate.Sampler sampler = rs.createClimateSampler(SamplerContext.EMPTY_UNCACHED);
                BiomeResolver resolver = bs.createResolver(sampler);
                BiomeContext ctx = new BiomeContext(worldSeed, effectiveType, bs, resolver, sampler, rs, ns, provider, new AtomicReference<>());
                BIOME_CTX_CACHE.put(dim, ctx);
                return ctx;
            } catch (Throwable t) {
                DiagnosticLog.warnOnce("structure-sim:biome-ctx:" + dim, "Failed to initialize biome context for " + dim, t);
                return null;
            }
        }
    }

    private static List<ChunkPos> getStrongholds(long worldSeed, WorldType worldType, BiomeContext ctx) {
        WorldType wt = worldType != null ? worldType : WorldType.Default;
        synchronized (BIOME_CACHE_LOCK) {
            if (cachedStrongholds != null && cachedStrongholdSeed == worldSeed && cachedStrongholdWorldType == wt) {
                return cachedStrongholds;
            }
            List<ChunkPos> result = new ArrayList<>(128);
            try {
                HolderSet<Biome> preferred = ctx != null
                        ? ctx.provider().lookupOrThrow(Registries.BIOME).getOrThrow(BiomeTags.STRONGHOLD_BIASED_TO)
                        : null;
                RandomSource rng = RandomSource.create();
                rng.setSeed(worldSeed);
                double angle = rng.nextDouble() * Math.PI * 2.0;
                int ring = 0;
                int countInRing = 0;
                int spread = 3;
                int distance = 32;
                int total = 128;

                for (int i = 0; i < total; i++) {
                    double dist = (double) (4 * distance + distance * ring * 6)
                            + (rng.nextDouble() - 0.5) * (double) distance * 2.5;
                    int cx = (int) Math.round(Math.cos(angle) * dist);
                    int cz = (int) Math.round(Math.sin(angle) * dist);
                    if (ctx != null && preferred != null) {
                        var pair = ctx.source().findBiomeHorizontal(
                                (cx << 4) + 8, 0, (cz << 4) + 8, 112,
                                preferred::contains, rng, ctx.randomState());
                        if (pair != null) {
                            BlockPos found = pair.getFirst();
                            cx = found.getX() >> 4;
                            cz = found.getZ() >> 4;
                        }
                    }
                    result.add(new ChunkPos(cx, cz));
                    angle += (Math.PI * 2.0) / (double) spread;
                    if (++countInRing == spread) {
                        ring++;
                        countInRing = 0;
                        spread += 2 * spread / (ring + 1);
                        spread = Math.min(spread, total - i);
                        angle += rng.nextDouble() * Math.PI * 2.0;
                    }
                }
            } catch (Throwable t) {
                DiagnosticLog.warnOnce("structure-sim:strongholds", "Failed to compute stronghold positions", t);
            }
            cachedStrongholdSeed = worldSeed;
            cachedStrongholdWorldType = wt;
            cachedStrongholds = result;
            return result;
        }
    }

    private static boolean isAnyOcean(ResourceKey<Biome> biome) {
        return biome == Biomes.OCEAN || biome == Biomes.DEEP_OCEAN
                || biome == Biomes.COLD_OCEAN || biome == Biomes.DEEP_COLD_OCEAN
                || biome == Biomes.FROZEN_OCEAN || biome == Biomes.DEEP_FROZEN_OCEAN
                || biome == Biomes.LUKEWARM_OCEAN || biome == Biomes.DEEP_LUKEWARM_OCEAN
                || biome == Biomes.WARM_OCEAN;
    }

    private static boolean isOceanOrRiver(ResourceKey<Biome> biome) {
        return isAnyOcean(biome) || biome == Biomes.RIVER || biome == Biomes.FROZEN_RIVER;
    }

    private static boolean isBadlands(ResourceKey<Biome> biome) {
        return biome == Biomes.BADLANDS || biome == Biomes.ERODED_BADLANDS || biome == Biomes.WOODED_BADLANDS;
    }

    /**
     * Checks whether a biome can actually generate the predicted structure in vanilla MC 26.3.
     */
    public static boolean isBiomeValidForStructure(StructureKind kind, ResourceKey<Biome> biome) {
        if (kind == null || biome == null) return true;
        return switch (kind) {
            case VILLAGE -> biome == Biomes.PLAINS || biome == Biomes.DESERT || biome == Biomes.SAVANNA
                    || biome == Biomes.TAIGA || biome == Biomes.SNOWY_PLAINS || biome == Biomes.MEADOW;
            case DESERT_PYRAMID, DESERT_WELL -> biome == Biomes.DESERT;
            case JUNGLE_TEMPLE -> biome == Biomes.JUNGLE || biome == Biomes.BAMBOO_JUNGLE;
            case SWAMP_HUT -> biome == Biomes.SWAMP;
            case IGLOO -> biome == Biomes.SNOWY_PLAINS || biome == Biomes.SNOWY_TAIGA || biome == Biomes.SNOWY_SLOPES;
            case MANSION -> biome == Biomes.DARK_FOREST;
            case ANCIENT_CITY -> biome == Biomes.DEEP_DARK;
            case TRIAL_CHAMBERS -> biome != Biomes.DEEP_DARK;
            case MONUMENT -> biome == Biomes.DEEP_OCEAN || biome == Biomes.DEEP_COLD_OCEAN
                    || biome == Biomes.DEEP_FROZEN_OCEAN || biome == Biomes.DEEP_LUKEWARM_OCEAN;
            case PILLAGER_OUTPOST -> biome == Biomes.PLAINS || biome == Biomes.DESERT || biome == Biomes.SAVANNA
                    || biome == Biomes.TAIGA || biome == Biomes.SNOWY_PLAINS || biome == Biomes.MEADOW
                    || biome == Biomes.GROVE || biome == Biomes.SNOWY_SLOPES || biome == Biomes.JAGGED_PEAKS
                    || biome == Biomes.FROZEN_PEAKS || biome == Biomes.STONY_PEAKS || biome == Biomes.CHERRY_GROVE;
            case BURIED_TREASURE -> biome == Biomes.BEACH || biome == Biomes.SNOWY_BEACH;
            case SHIPWRECK -> isAnyOcean(biome) || biome == Biomes.BEACH || biome == Biomes.SNOWY_BEACH;
            case OCEAN_RUINS -> isAnyOcean(biome);
            case TRAIL_RUINS -> biome == Biomes.TAIGA || biome == Biomes.SNOWY_TAIGA
                    || biome == Biomes.OLD_GROWTH_PINE_TAIGA || biome == Biomes.OLD_GROWTH_SPRUCE_TAIGA
                    || biome == Biomes.OLD_GROWTH_BIRCH_FOREST || biome == Biomes.JUNGLE;
            case FOSSIL -> biome == Biomes.DESERT || biome == Biomes.SWAMP || biome == Biomes.MANGROVE_SWAMP;
            case BASTION_REMNANT -> biome != Biomes.BASALT_DELTAS;
            case END_CITY -> biome == Biomes.END_HIGHLANDS || biome == Biomes.END_MIDLANDS;
            case SPAWN_POINT, SLIME_CHUNK, STRONGHOLD, MINESHAFT, AMETHYST_GEODE, RUINED_PORTAL, NETHER_FORTRESS -> true;
        };
    }

    public static boolean isSurfaceStructure(StructureKind kind) {
        return switch (kind) {
            case VILLAGE, DESERT_PYRAMID, IGLOO, SWAMP_HUT, JUNGLE_TEMPLE,
                 MANSION, PILLAGER_OUTPOST, SHIPWRECK, BURIED_TREASURE,
                 TRAIL_RUINS, DESERT_WELL -> true;
            default -> false;
        };
    }

    private static boolean passesNoiseBiomeCheck(BiomeContext ctx, StructureKind kind, int bx, int bz) {
        if (ctx == null) return true;
        if (kind == StructureKind.RUINED_PORTAL || kind == StructureKind.NETHER_FORTRESS
                || kind == StructureKind.SPAWN_POINT || kind == StructureKind.SLIME_CHUNK
                || kind == StructureKind.STRONGHOLD || kind == StructureKind.MINESHAFT
                || kind == StructureKind.AMETHYST_GEODE) {
            return true;
        }
        ResourceKey<Biome> centerBiome;
        if (kind == StructureKind.ANCIENT_CITY) {
            centerBiome = ctx.sampleBiome(bx, -51, bz);
        } else if (kind == StructureKind.TRIAL_CHAMBERS) {
            centerBiome = ctx.sampleBiome(bx, -20, bz);
        } else if (kind.dimension == DimensionKind.OVERWORLD && isSurfaceStructure(kind)) {
            centerBiome = ctx.sampleSurfaceBiome(bx, bz);
        } else {
            centerBiome = ctx.sampleBiome(bx, 64, bz);
        }
        if (!isBiomeValidForStructure(kind, centerBiome)) {
            return false;
        }
        // Vanilla JigsawStructure (Village) validates the biome at the start chunk corner (minBlockX, surfaceY, minBlockZ).
        if (kind == StructureKind.VILLAGE) {
            int startX = bx & ~15;
            int startZ = bz & ~15;
            ResourceKey<Biome> startBiome = ctx.sampleSurfaceBiome(startX, startZ);
            if (!isBiomeValidForStructure(kind, startBiome)) {
                return false;
            }
            // Also reject if surface depth is deep underwater (ocean/river basin where jigsaw pieces cannot anchor)
            Climate.TargetPoint tpStart = ctx.sampler().sample(startX >> 2, 64 >> 2, startZ >> 2);
            if (tpStart.depth() < -3500L) {
                return false;
            }
        }
        // Vanilla OceanMonumentStructure requires all biomes within 29 blocks to be Ocean or River
        if (kind == StructureKind.MONUMENT) {
            if (!isOceanOrRiver(ctx.sampleBiome(bx + 29, 64, bz))
                    || !isOceanOrRiver(ctx.sampleBiome(bx - 29, 64, bz))
                    || !isOceanOrRiver(ctx.sampleBiome(bx, 64, bz + 29))
                    || !isOceanOrRiver(ctx.sampleBiome(bx, 64, bz - 29))
                    || !isOceanOrRiver(ctx.sampleBiome(bx + 20, 64, bz + 20))
                    || !isOceanOrRiver(ctx.sampleBiome(bx - 20, 64, bz - 20))
                    || !isOceanOrRiver(ctx.sampleBiome(bx + 20, 64, bz - 20))
                    || !isOceanOrRiver(ctx.sampleBiome(bx - 20, 64, bz + 20))) {
                return false;
            }
        }
        return true;
    }

    private static boolean passesPillagerOutpostFrequency(long worldSeed, int cx, int cz) {
        int rx = cx >> 4;
        int rz = cz >> 4;
        WorldgenRandom rng = new WorldgenRandom(new LegacyRandomSource(0L));
        rng.setSeed((long) (rx ^ (rz << 4)) ^ worldSeed);
        rng.nextInt();
        return rng.nextInt(5) == 0;
    }

    private static boolean hasVillageWithinChunks(long seed48, int cx, int cz, int chunkRadius) {
        int spacing = StructureKind.VILLAGE.spacing;
        int bound = spacing - StructureKind.VILLAGE.separation;
        int salt = StructureKind.VILLAGE.salt;
        int minRx = Math.floorDiv(cx - chunkRadius, spacing);
        int maxRx = Math.floorDiv(cx + chunkRadius, spacing);
        int minRz = Math.floorDiv(cz - chunkRadius, spacing);
        int maxRz = Math.floorDiv(cz + chunkRadius, spacing);
        for (int rx = minRx; rx <= maxRx; rx++) {
            for (int rz = minRz; rz <= maxRz; rz++) {
                long s = (((long) rx * REGION_X_MULT + (long) rz * REGION_Z_MULT + seed48 + salt) ^ MULT) & MASK;
                long[] r1 = nextInt(s, bound);
                long[] r2 = nextInt(r1[0], bound);
                int vx = rx * spacing + (int) r1[1];
                int vz = rz * spacing + (int) r2[1];
                if (Math.abs(vx - cx) <= chunkRadius && Math.abs(vz - cz) <= chunkRadius) {
                    return true;
                }
            }
        }
        return false;
    }

    public static DimensionKind resolveDimension(ResourceKey<Level> dim) {
        if (dim == Level.OVERWORLD) return DimensionKind.OVERWORLD;
        if (dim == Level.NETHER) return DimensionKind.NETHER;
        if (dim == Level.END) return DimensionKind.END;
        return null;
    }

    public static List<PredictedStructure> findStructuresInRadius(
            long worldSeed,
            DimensionKind dimension,
            int centerX,
            int centerZ,
            int radiusBlocks,
            Set<StructureKind> enabledKinds
    ) {
        return findStructuresInRadius(worldSeed, dimension, WorldType.Default, centerX, centerZ, radiusBlocks, enabledKinds);
    }

    /**
     * Predicts candidate structure & feature positions within {@code radiusBlocks} of {@code (centerX, centerZ)}
     * for all enabled kinds in the given dimension & world type.
     */
    public static List<PredictedStructure> findStructuresInRadius(
            long worldSeed,
            DimensionKind dimension,
            WorldType worldType,
            int centerX,
            int centerZ,
            int radiusBlocks,
            Set<StructureKind> enabledKinds
    ) {
        List<PredictedStructure> out = new ArrayList<>();
        if (dimension == null || enabledKinds == null || enabledKinds.isEmpty()) return out;

        BiomeContext biomeCtx = getBiomeContext(worldSeed, dimension, worldType);
        long seed48 = worldSeed & MASK;
        int minChunkX = (centerX - radiusBlocks) >> 4;
        int maxChunkX = (centerX + radiusBlocks) >> 4;
        int minChunkZ = (centerZ - radiusBlocks) >> 4;
        int maxChunkZ = (centerZ + radiusBlocks) >> 4;
        long radiusSq = (long) radiusBlocks * (long) radiusBlocks;

        for (StructureKind kind : enabledKinds) {
            if (kind.dimension != dimension) continue;

            switch (kind.placementType) {
                case SPAWN_POINT -> {
                    if (biomeCtx != null) {
                        BlockPos sp = biomeCtx.getOrFindSpawnPosition();
                        if (sp != null) {
                            out.add(new PredictedStructure(kind, sp.getX(), kind.defaultY, sp.getZ(), sp.getX() >> 4, sp.getZ() >> 4));
                        }
                    }
                }
                case STRONGHOLD -> {
                    List<ChunkPos> strongholds = getStrongholds(worldSeed, worldType, biomeCtx);
                    for (ChunkPos cp : strongholds) {
                        int bx = (cp.x() << 4) + 4;
                        int bz = (cp.z() << 4) + 4;
                        long dx = bx - centerX;
                        long dz = bz - centerZ;
                        if (dx * dx + dz * dz <= radiusSq) {
                            out.add(new PredictedStructure(kind, bx, kind.defaultY, bz, cp.x(), cp.z()));
                        }
                    }
                }
                case SLIME_CHUNK -> {
                    int capRad = Math.min(radiusBlocks, 256);
                    int sMinCx = (centerX - capRad) >> 4;
                    int sMaxCx = (centerX + capRad) >> 4;
                    int sMinCz = (centerZ - capRad) >> 4;
                    int sMaxCz = (centerZ + capRad) >> 4;
                    long capSq = (long) capRad * (long) capRad;
                    for (int cx = sMinCx; cx <= sMaxCx; cx++) {
                        for (int cz = sMinCz; cz <= sMaxCz; cz++) {
                            if (WorldgenRandom.seedSlimeChunk(cx, cz, worldSeed, 987234911L).nextInt(10) == 0) {
                                int bx = (cx << 4) + 8;
                                int bz = (cz << 4) + 8;
                                long dx = bx - centerX;
                                long dz = bz - centerZ;
                                if (dx * dx + dz * dz <= capSq) {
                                    out.add(new PredictedStructure(kind, bx, kind.defaultY, bz, cx, cz));
                                }
                            }
                        }
                    }
                }
                case MINESHAFT -> {
                    int capRad = Math.min(radiusBlocks, 600);
                    int mMinCx = (centerX - capRad) >> 4;
                    int mMaxCx = (centerX + capRad) >> 4;
                    int mMinCz = (centerZ - capRad) >> 4;
                    int mMaxCz = (centerZ + capRad) >> 4;
                    long capSq = (long) capRad * (long) capRad;
                    WorldgenRandom rng = new WorldgenRandom(new LegacyRandomSource(0L));
                    for (int cx = mMinCx; cx <= mMaxCx; cx++) {
                        for (int cz = mMinCz; cz <= mMaxCz; cz++) {
                            int bx = (cx << 4) + 8;
                            int bz = (cz << 4) + 8;
                            long dx = bx - centerX;
                            long dz = bz - centerZ;
                            if (dx * dx + dz * dz > capSq) continue;
                            rng.setLargeFeatureSeed(worldSeed, cx, cz);
                            double roll = rng.nextDouble();
                            boolean hit = roll < 0.004
                                    || (roll < 0.01 && biomeCtx != null && isBadlands(biomeCtx.sampleSurfaceBiome(bx, bz)));
                            if (hit) {
                                out.add(new PredictedStructure(kind, bx, kind.defaultY, bz, cx, cz));
                            }
                        }
                    }
                }
                case AMETHYST_GEODE -> {
                    int capRad = Math.min(radiusBlocks, 400);
                    int gMinCx = (centerX - capRad) >> 4;
                    int gMaxCx = (centerX + capRad) >> 4;
                    int gMinCz = (centerZ - capRad) >> 4;
                    int gMaxCz = (centerZ + capRad) >> 4;
                    long capSq = (long) capRad * (long) capRad;
                    WorldgenRandom rng = new WorldgenRandom(new XoroshiroRandomSource(0L));
                    for (int cx = gMinCx; cx <= gMaxCx; cx++) {
                        for (int cz = gMinCz; cz <= gMaxCz; cz++) {
                            long decSeed = rng.setDecorationSeed(worldSeed, cx << 4, cz << 4);
                            rng.setFeatureSeed(decSeed, 0, 2); // LOCAL_MODIFICATIONS step=2, index=0 (amethyst_geode)
                            if (rng.nextFloat() < (1.0F / 24.0F)) {
                                int bx = (cx << 4) + rng.nextInt(16);
                                int bz = (cz << 4) + rng.nextInt(16);
                                int by = -58 + rng.nextInt(89);
                                long dx = bx - centerX;
                                long dz = bz - centerZ;
                                if (dx * dx + dz * dz <= capSq) {
                                    out.add(new PredictedStructure(kind, bx, by, bz, cx, cz));
                                }
                            }
                        }
                    }
                }
                case DESERT_WELL -> {
                    int capRad = Math.min(radiusBlocks, 1200);
                    int wMinCx = (centerX - capRad) >> 4;
                    int wMaxCx = (centerX + capRad) >> 4;
                    int wMinCz = (centerZ - capRad) >> 4;
                    int wMaxCz = (centerZ + capRad) >> 4;
                    long capSq = (long) capRad * (long) capRad;
                    WorldgenRandom rng = new WorldgenRandom(new XoroshiroRandomSource(0L));
                    for (int cx = wMinCx; cx <= wMaxCx; cx++) {
                        for (int cz = wMinCz; cz <= wMaxCz; cz++) {
                            int bx = (cx << 4) + 8;
                            int bz = (cz << 4) + 8;
                            long dx = bx - centerX;
                            long dz = bz - centerZ;
                            if (dx * dx + dz * dz > capSq) continue;
                            if (!passesNoiseBiomeCheck(biomeCtx, kind, bx, bz)) continue;
                            long decSeed = rng.setDecorationSeed(worldSeed, cx << 4, cz << 4);
                            rng.setFeatureSeed(decSeed, 0, 4); // SURFACE_STRUCTURES step=4, index=0
                            if (rng.nextFloat() < (1.0F / 1000.0F)) {
                                out.add(new PredictedStructure(kind, bx, kind.defaultY, bz, cx, cz));
                            }
                        }
                    }
                }
                case FOSSIL -> {
                    int capRad = Math.min(radiusBlocks, 600);
                    int fMinCx = (centerX - capRad) >> 4;
                    int fMaxCx = (centerX + capRad) >> 4;
                    int fMinCz = (centerZ - capRad) >> 4;
                    int fMaxCz = (centerZ + capRad) >> 4;
                    long capSq = (long) capRad * (long) capRad;
                    WorldgenRandom rng = new WorldgenRandom(new XoroshiroRandomSource(0L));
                    for (int cx = fMinCx; cx <= fMaxCx; cx++) {
                        for (int cz = fMinCz; cz <= fMaxCz; cz++) {
                            int bx = (cx << 4) + 8;
                            int bz = (cz << 4) + 8;
                            long dx = bx - centerX;
                            long dz = bz - centerZ;
                            if (dx * dx + dz * dz > capSq) continue;
                            if (!passesNoiseBiomeCheck(biomeCtx, kind, bx, bz)) continue;
                            long decSeed = rng.setDecorationSeed(worldSeed, cx << 4, cz << 4);
                            rng.setFeatureSeed(decSeed, 0, 3); // UNDERGROUND_STRUCTURES step=3
                            if (rng.nextFloat() < (1.0F / 64.0F)) {
                                out.add(new PredictedStructure(kind, bx, kind.defaultY, bz, cx, cz));
                            }
                        }
                    }
                }
                case BURIED_TREASURE -> {
                    int btRad = Math.min(radiusBlocks, 1200);
                    int btMinCx = (centerX - btRad) >> 4;
                    int btMaxCx = (centerX + btRad) >> 4;
                    int btMinCz = (centerZ - btRad) >> 4;
                    int btMaxCz = (centerZ + btRad) >> 4;
                    long btRadSq = (long) btRad * (long) btRad;
                    for (int cx = btMinCx; cx <= btMaxCx; cx++) {
                        for (int cz = btMinCz; cz <= btMaxCz; cz++) {
                            long s = (((long) cx * REGION_X_MULT + (long) cz * REGION_Z_MULT + seed48 + kind.salt) ^ MULT) & MASK;
                            s = (s * MULT + ADD) & MASK;
                            if (((s >>> 24) * 5.9604645E-8F) < 0.01F) {
                                int bx = (cx << 4) + 9;
                                int bz = (cz << 4) + 9;
                                long dx = bx - centerX;
                                long dz = bz - centerZ;
                                if (dx * dx + dz * dz <= btRadSq && passesNoiseBiomeCheck(biomeCtx, kind, bx, bz)) {
                                    out.add(new PredictedStructure(kind, bx, kind.defaultY, bz, cx, cz));
                                }
                            }
                        }
                    }
                }
                case RANDOM_SPREAD -> {
                    int minRx = Math.floorDiv(minChunkX, kind.spacing);
                    int maxRx = Math.floorDiv(maxChunkX, kind.spacing);
                    int minRz = Math.floorDiv(minChunkZ, kind.spacing);
                    int maxRz = Math.floorDiv(maxChunkZ, kind.spacing);
                    int bound = kind.spacing - kind.separation;
                    if (bound <= 0) continue;

                    for (int rx = minRx; rx <= maxRx; rx++) {
                        for (int rz = minRz; rz <= maxRz; rz++) {
                            long s = (((long) rx * REGION_X_MULT + (long) rz * REGION_Z_MULT + seed48 + kind.salt) ^ MULT) & MASK;
                            int ox;
                            int oz;
                            if (kind.triangular) {
                                long[] r1 = nextInt(s, bound);
                                long[] r2 = nextInt(r1[0], bound);
                                ox = (int) ((r1[1] + r2[1]) >>> 1);
                                long[] r3 = nextInt(r2[0], bound);
                                long[] r4 = nextInt(r3[0], bound);
                                oz = (int) ((r3[1] + r4[1]) >>> 1);
                                s = r4[0];
                            } else {
                                long[] r1 = nextInt(s, bound);
                                ox = (int) r1[1];
                                long[] r2 = nextInt(r1[0], bound);
                                oz = (int) r2[1];
                                s = r2[0];
                            }

                            int cx = rx * kind.spacing + ox;
                            int cz = rz * kind.spacing + oz;

                            if (kind == StructureKind.PILLAGER_OUTPOST) {
                                if (!passesPillagerOutpostFrequency(worldSeed, cx, cz)) continue;
                                if (hasVillageWithinChunks(seed48, cx, cz, 10)) continue;
                            }

                            if (kind == StructureKind.NETHER_FORTRESS || kind == StructureKind.BASTION_REMNANT) {
                                WorldgenRandom pickRng = new WorldgenRandom(new LegacyRandomSource(0L));
                                pickRng.setLargeFeatureSeed(worldSeed, cx, cz);
                                boolean isFortress = pickRng.nextInt(5) < 2;
                                // In vanilla MC 1.18-26.3, if Bastion is rolled in BASALT_DELTAS it fails biome check
                                // and ChunkGenerator falls back to Fortress.
                                if (!isFortress && biomeCtx != null) {
                                    ResourceKey<Biome> nb = biomeCtx.sampleBiome((cx << 4) + 8, 64, (cz << 4) + 8);
                                    if (nb == Biomes.BASALT_DELTAS) {
                                        isFortress = true;
                                    }
                                }
                                if (kind == StructureKind.NETHER_FORTRESS && !isFortress) continue;
                                if (kind == StructureKind.BASTION_REMNANT && isFortress) continue;
                            }

                            if (kind == StructureKind.END_CITY && ((long) cx * cx + (long) cz * cz) < 4096L) {
                                continue;
                            }

                            int bx = (cx << 4) + 8;
                            int bz = (cz << 4) + 8;
                            long dx = bx - centerX;
                            long dz = bz - centerZ;
                            if (dx * dx + dz * dz <= radiusSq && passesNoiseBiomeCheck(biomeCtx, kind, bx, bz)) {
                                out.add(new PredictedStructure(kind, bx, kind.defaultY, bz, cx, cz));
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    private static long[] nextInt(long s, int bound) {
        if ((bound & (bound - 1)) == 0) {
            s = (s * MULT + ADD) & MASK;
            return new long[]{s, (bound * (s >>> 17)) >> 31};
        }
        int bits;
        int val;
        do {
            s = (s * MULT + ADD) & MASK;
            bits = (int) (s >>> 17);
            val = bits % bound;
        } while (bits - val + (bound - 1) < 0);
        return new long[]{s, val};
    }
}
