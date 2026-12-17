package com.addon4lert.seed;


import com.addon4lert.util.DiagnosticLog;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.data.worldgen.placement.OrePlacements;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Set;

/**
 * Exact MC 1.18–26.3 seed-based ore vein simulator (Xoroshiro128++ + VanillaRegistries biome feature indices).
 * Simulates Overworld & Nether ores per chunk asynchronously with zero server-level dependency.
 */
public final class OreSimEngine {
    public enum OreKind {
        DIAMOND("Diamond"),
        ANCIENT_DEBRIS("Ancient Debris"),
        EMERALD("Emerald"),
        GOLD("Gold"),
        IRON("Iron"),
        REDSTONE("Redstone"),
        LAPIS("Lapis"),
        COPPER("Copper"),
        COAL("Coal"),
        NETHER_GOLD("Nether Gold"),
        NETHER_QUARTZ("Nether Quartz");

        public final String displayName;

        OreKind(String displayName) {
            this.displayName = displayName;
        }
    }

    private record OreSpec(
            OreKind kind,
            int count,
            int rarity,          // 0 = use count; >0 = 1-in-rarity chance per chunk
            int minY,
            int maxY,
            boolean triangle,
            int veinSize,
            boolean scattered    // true for Ancient Debris (ScatteredOreFeature)
    ) {}

    private record BiomeOreEntry(int featureIndex, OreSpec spec) {}

    private static final int ORE_STEP_INDEX = GenerationStep.Decoration.UNDERGROUND_ORES.ordinal(); // 6
    private static final Map<ResourceKey<PlacedFeature>, OreSpec> KNOWN_ORE_SPECS = new HashMap<>();
    private static volatile Map<ResourceKey<Biome>, List<BiomeOreEntry>> biomeOreTable = null;
    private static final Object INIT_LOCK = new Object();

    private static final class SimWorkspace {
        final WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
        final EnumMap<OreKind, LongOpenHashSet> seenByKind = new EnumMap<>(OreKind.class);
        double[] spheres = new double[128];

        LongOpenHashSet getClearedSeen(OreKind kind) {
            LongOpenHashSet set = seenByKind.get(kind);
            if (set == null) {
                set = new LongOpenHashSet(64);
                seenByKind.put(kind, set);
            } else if (set.size() > 4096) {
                set = new LongOpenHashSet(64);
                seenByKind.put(kind, set);
            } else {
                set.clear();
            }
            return set;
        }

        double[] ensureSpheres(int needed) {
            if (needed > spheres.length) {
                spheres = new double[Math.max(needed, spheres.length << 1)];
            }
            return spheres;
        }
    }

    private static final ThreadLocal<SimWorkspace> WORKSPACE = ThreadLocal.withInitial(SimWorkspace::new);

    static {
        // Overworld Diamonds (MC 1.20.2–26.3 exact parameters)
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_DIAMOND,        new OreSpec(OreKind.DIAMOND, 7, 0, -144, 16, true, 4, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_DIAMOND_MEDIUM, new OreSpec(OreKind.DIAMOND, 2, 0, -64, -4, false, 8, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_DIAMOND_LARGE,  new OreSpec(OreKind.DIAMOND, 1, 9, -144, 16, true, 12, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_DIAMOND_BURIED, new OreSpec(OreKind.DIAMOND, 4, 0, -144, 16, true, 8, false));

        // Overworld Iron
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_IRON_UPPER,  new OreSpec(OreKind.IRON, 90, 0, 80, 384, true, 9, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_IRON_MIDDLE, new OreSpec(OreKind.IRON, 10, 0, -24, 56, true, 9, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_IRON_SMALL,  new OreSpec(OreKind.IRON, 10, 0, -64, 72, false, 4, false));

        // Overworld Gold
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_GOLD,       new OreSpec(OreKind.GOLD, 4, 0, -64, 32, true, 9, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_GOLD_LOWER, new OreSpec(OreKind.GOLD, 1, 0, -64, -48, false, 9, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_GOLD_EXTRA, new OreSpec(OreKind.GOLD, 50, 0, 32, 256, false, 9, false));

        // Overworld Emerald
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_EMERALD, new OreSpec(OreKind.EMERALD, 100, 0, -16, 480, true, 3, false));

        // Overworld Redstone
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_REDSTONE,       new OreSpec(OreKind.REDSTONE, 4, 0, -64, 15, false, 8, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_REDSTONE_LOWER, new OreSpec(OreKind.REDSTONE, 8, 0, -96, -32, true, 8, false));

        // Overworld Lapis
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_LAPIS,        new OreSpec(OreKind.LAPIS, 2, 0, -32, 32, true, 7, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_LAPIS_BURIED, new OreSpec(OreKind.LAPIS, 4, 0, -64, 64, false, 7, false));

        // Overworld Coal
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_COAL_UPPER, new OreSpec(OreKind.COAL, 30, 0, 136, 320, false, 17, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_COAL_LOWER, new OreSpec(OreKind.COAL, 20, 0, 0, 192, true, 17, false));

        // Overworld Copper
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_COPPER,       new OreSpec(OreKind.COPPER, 16, 0, -16, 112, true, 10, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_COPPER_LARGE, new OreSpec(OreKind.COPPER, 16, 0, -16, 112, true, 20, false));

        // Nether Ancient Debris (ScatteredOreFeature)
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_ANCIENT_DEBRIS_LARGE, new OreSpec(OreKind.ANCIENT_DEBRIS, 1, 0, 8, 24, true, 3, true));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_ANCIENT_DEBRIS_SMALL, new OreSpec(OreKind.ANCIENT_DEBRIS, 1, 0, 8, 119, false, 2, true));

        // Nether Gold & Quartz
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_GOLD_NETHER,   new OreSpec(OreKind.NETHER_GOLD, 10, 0, 10, 117, false, 10, false));
        KNOWN_ORE_SPECS.put(OrePlacements.ORE_QUARTZ_NETHER, new OreSpec(OreKind.NETHER_QUARTZ, 16, 0, 10, 117, false, 14, false));
    }

    private OreSimEngine() {}

    private static Map<ResourceKey<Biome>, List<BiomeOreEntry>> getBiomeOreTable() {
        Map<ResourceKey<Biome>, List<BiomeOreEntry>> cached = biomeOreTable;
        if (cached != null) return cached;
        synchronized (INIT_LOCK) {
            if (biomeOreTable != null) return biomeOreTable;
            Map<ResourceKey<Biome>, List<BiomeOreEntry>> table = new HashMap<>();
            try {
                HolderLookup.Provider provider = VanillaRegistries.createWorldLookup();
                HolderLookup.RegistryLookup<Biome> biomeLookup = provider.lookupOrThrow(Registries.BIOME);
                biomeLookup.listElements().forEach(biomeHolder -> {
                    List<HolderSet<PlacedFeature>> steps = biomeHolder.value().getGenerationSettings().features();
                    if (ORE_STEP_INDEX >= steps.size()) return;
                    HolderSet<PlacedFeature> oreStep = steps.get(ORE_STEP_INDEX);
                    List<BiomeOreEntry> entries = new ArrayList<>();
                    for (int idx = 0; idx < oreStep.size(); idx++) {
                        Holder<PlacedFeature> pf = oreStep.get(idx);
                        var keyOpt = pf.unwrapKey();
                        if (keyOpt.isPresent()) {
                            OreSpec spec = KNOWN_ORE_SPECS.get(keyOpt.get());
                            if (spec != null) {
                                entries.add(new BiomeOreEntry(idx, spec));
                            }
                        }
                    }
                    if (!entries.isEmpty()) {
                        table.put(biomeHolder.key(), entries);
                    }
                });
            } catch (Throwable t) {
            DiagnosticLog.warnOnce("OreSimEngine:catch-1", "Handled exception in OreSimEngine", t);
        }
            biomeOreTable = table;
            return table;
        }
    }

    /**
     * Simulates all enabled ores in the given chunk using MC 26.3's exact Xoroshiro128++ decoration seed math.
     */
    public static Map<OreKind, List<BlockPos>> simulateChunk(
            long worldSeed,
            int chunkX,
            int chunkZ,
            ResourceKey<Biome> biomeKey,
            Set<OreKind> enabledOres,
            int minWorldY,
            int maxWorldY
    ) {
        return simulateChunk(worldSeed, chunkX, chunkZ, biomeKey, enabledOres, minWorldY, maxWorldY, maxWorldY);
    }

    public static Map<OreKind, List<BlockPos>> simulateChunk(
            long worldSeed,
            int chunkX,
            int chunkZ,
            ResourceKey<Biome> biomeKey,
            Set<OreKind> enabledOres,
            int minWorldY,
            int maxWorldY,
            int maxTerrainY
    ) {
        Map<OreKind, List<BlockPos>> result = new EnumMap<>(OreKind.class);
        if (biomeKey == null || enabledOres == null || enabledOres.isEmpty()) return result;

        List<BiomeOreEntry> entries = getBiomeOreTable().get(biomeKey);
        if (entries == null || entries.isEmpty()) return result;

        int blockX = chunkX << 4;
        int blockZ = chunkZ << 4;

        SimWorkspace ws = WORKSPACE.get();
        WorldgenRandom random = ws.random;
        long decorationSeed = random.setDecorationSeed(worldSeed, blockX, blockZ);

        for (BiomeOreEntry entry : entries) {
            OreSpec spec = entry.spec();
            if (!enabledOres.contains(spec.kind())) continue;

            random.setFeatureSeed(decorationSeed, entry.featureIndex(), ORE_STEP_INDEX);

            int attempts;
            if (spec.rarity() > 0) {
                if (random.nextFloat() >= 1.0F / (float) spec.rarity()) {
                    continue;
                }
                attempts = 1;
            } else {
                attempts = spec.count();
            }

            List<BlockPos> bucket = result.computeIfAbsent(spec.kind(), k -> new ArrayList<>());
            LongOpenHashSet seen = ws.getClearedSeen(spec.kind());
            for (int i = 0; i < attempts; i++) {
                int x = blockX + random.nextInt(16);
                int z = blockZ + random.nextInt(16);
                int y = sampleHeight(random, spec.minY(), spec.maxY(), spec.triangle());

                if (spec.scattered()) {
                    simulateScatteredOre(random, x, y, z, spec.veinSize(), bucket, seen, minWorldY, maxWorldY);
                } else {
                    simulateStandardOreVein(ws, random, x, y, z, spec.veinSize(), bucket, seen, minWorldY, maxWorldY, maxTerrainY);
                }
            }
        }
        return result;
    }

    private static int sampleHeight(RandomSource random, int minY, int maxY, boolean triangle) {
        if (maxY <= minY) return minY;
        if (!triangle) {
            return Mth.randomBetweenInclusive(random, minY, maxY);
        }
        int range = maxY - minY;
        int half1 = range / 2;
        int half2 = range - half1;
        // Exact MC 26.3 TrapezoidHeight order: half2 first, then half1
        return minY + Mth.randomBetweenInclusive(random, 0, half2) + Mth.randomBetweenInclusive(random, 0, half1);
    }

    private static void simulateScatteredOre(RandomSource random, int ox, int oy, int oz, int maxCount,
                                             List<BlockPos> out, LongOpenHashSet seen, int minWorldY, int maxWorldY) {
        int count = random.nextInt(maxCount + 1);
        for (int i = 0; i < count; i++) {
            int range = Math.min(i, 7);
            int dx = randomOffset(random, range);
            int dy = randomOffset(random, range);
            int dz = randomOffset(random, range);
            int py = oy + dy;
            if (py >= minWorldY && py <= maxWorldY) {
                int px = ox + dx;
                int pz = oz + dz;
                if (seen.add(BlockPos.asLong(px, py, pz))) {
                    out.add(new BlockPos(px, py, pz));
                }
            }
        }
    }

    private static int randomOffset(RandomSource random, int range) {
        return Math.round((random.nextFloat() - random.nextFloat()) * (float) range);
    }

    private static void simulateStandardOreVein(SimWorkspace ws, RandomSource random, int ox, int oy, int oz, int size,
                                                List<BlockPos> out, LongOpenHashSet seen,
                                                int minWorldY, int maxWorldY, int maxTerrainY) {
        float angle = random.nextFloat() * (float) Math.PI;
        float spread = (float) size / 8.0F;
        int radiusPad = Mth.ceil(((float) size / 16.0F * 2.0F + 1.0F) / 2.0F);
        double sinA = Math.sin(angle) * (double) spread;
        double cosA = Math.cos(angle) * (double) spread;
        double x0 = (double) ox + sinA;
        double x1 = (double) ox - sinA;
        double z0 = (double) oz + cosA;
        double z1 = (double) oz - cosA;
        double y0 = oy + random.nextInt(3) - 2;
        double y1 = oy + random.nextInt(3) - 2;

        // Vanilla OreFeature.place() returns false before doPlace() if the entire vein box is above OCEAN_FLOOR_WG
        int boxMinX = ox - Mth.ceil(spread) - radiusPad;
        int boxMinY = oy - 2 - radiusPad;
        int boxMinZ = oz - Mth.ceil(spread) - radiusPad;
        if (boxMinY > maxTerrainY) {
            return;
        }

        // Exact MC 26.3 OreFeature.doPlace() 3D sphere generation (consumes all `size` nextDouble() calls)
        double[] spheres = ws.ensureSpheres(size * 4);
        for (int k = 0; k < size; k++) {
            float t = (float) k / (float) size;
            double px = Mth.lerp(t, x0, x1);
            double py = Mth.lerp(t, y0, y1);
            double pz = Mth.lerp(t, z0, z1);
            double scale = random.nextDouble() * (double) size / 16.0;
            double radius = ((double) (Mth.sin((float) Math.PI * t) + 1.0F) * scale + 1.0) / 2.0;
            spheres[k * 4] = px;
            spheres[k * 4 + 1] = py;
            spheres[k * 4 + 2] = pz;
            spheres[k * 4 + 3] = radius;
        }

        if (oy + 2 + radiusPad < minWorldY || boxMinY > maxWorldY) {
            return;
        }

        // Cull spheres completely enclosed by another sphere (vanilla optimization)
        for (int i = 0; i < size - 1; i++) {
            if (spheres[i * 4 + 3] <= 0.0) continue;
            for (int j = i + 1; j < size; j++) {
                if (spheres[j * 4 + 3] <= 0.0) continue;
                double dx = spheres[i * 4] - spheres[j * 4];
                double dy = spheres[i * 4 + 1] - spheres[j * 4 + 1];
                double dz = spheres[i * 4 + 2] - spheres[j * 4 + 2];
                double dr = spheres[i * 4 + 3] - spheres[j * 4 + 3];
                if (dr * dr > dx * dx + dy * dy + dz * dz) {
                    if (dr > 0.0) {
                        spheres[j * 4 + 3] = -1.0;
                    } else {
                        spheres[i * 4 + 3] = -1.0;
                    }
                }
            }
        }

        // Rasterize exact 3D spheres matching vanilla OreFeature.doPlace()
        for (int k = 0; k < size; k++) {
            double r = spheres[k * 4 + 3];
            if (r < 0.0) continue;
            double sx = spheres[k * 4];
            double sy = spheres[k * 4 + 1];
            double sz = spheres[k * 4 + 2];
            int minBx = Math.max(Mth.floor(sx - r), boxMinX);
            int minBy = Math.max(Mth.floor(sy - r), boxMinY);
            int minBz = Math.max(Mth.floor(sz - r), boxMinZ);
            int maxBx = Math.max(Mth.floor(sx + r), minBx);
            int maxBy = Math.max(Mth.floor(sy + r), minBy);
            int maxBz = Math.max(Mth.floor(sz + r), minBz);

            for (int bx = minBx; bx <= maxBx; bx++) {
                double dx = ((double) bx + 0.5 - sx) / r;
                if (dx * dx >= 1.0) continue;
                for (int by = minBy; by <= maxBy; by++) {
                    if (by < minWorldY || by > maxWorldY) continue;
                    double dy = ((double) by + 0.5 - sy) / r;
                    if (dx * dx + dy * dy >= 1.0) continue;
                    for (int bz = minBz; bz <= maxBz; bz++) {
                        double dz = ((double) bz + 0.5 - sz) / r;
                        if (dx * dx + dy * dy + dz * dz < 1.0) {
                            if (seen.add(BlockPos.asLong(bx, by, bz))) {
                                out.add(new BlockPos(bx, by, bz));
                            }
                        }
                    }
                }
            }
        }
    }

    public static ResourceKey<Biome> getChunkBiomeKey(Level level, int chunkX, int chunkZ) {
        if (level == null) return null;
        int sampleY = level.getMinY() < 0 ? -32 : Math.max(level.getMinY() + 16, 0);
        BlockPos samplePos = new BlockPos((chunkX << 4) + 8, sampleY, (chunkZ << 4) + 8);
        return level.getBiome(samplePos).unwrapKey().orElse(null);
    }
}
