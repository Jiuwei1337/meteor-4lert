package com.addon4lert.seed;

import net.minecraft.core.BlockPos;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biomes;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SeedEnginesTest {

    @BeforeAll
    static void bootstrapMc() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void oreSimIsDeterministicAtFarCoordinates() {
        long seed = 1234567890123456789L;
        int farChunkX = 32000; // x = 512,000 blocks out
        int farChunkZ = -32000; // z = -512,000 blocks out
        EnumSet<OreSimEngine.OreKind> ores = EnumSet.of(OreSimEngine.OreKind.DIAMOND);

        Map<OreSimEngine.OreKind, List<BlockPos>> run1 = OreSimEngine.simulateChunk(
                seed, farChunkX, farChunkZ, Biomes.PLAINS, ores, -64, 320, 80);
        Map<OreSimEngine.OreKind, List<BlockPos>> run2 = OreSimEngine.simulateChunk(
                seed, farChunkX, farChunkZ, Biomes.PLAINS, ores, -64, 320, 80);

        assertEquals(run1, run2, "Ore simulation must be deterministic");
        List<BlockPos> diamonds = run1.getOrDefault(OreSimEngine.OreKind.DIAMOND, List.of());
        assertFalse(diamonds.isEmpty(), "Expected diamond veins in standard Plains chunk");
        for (BlockPos pos : diamonds) {
            assertTrue(pos.getY() >= -64 && pos.getY() <= 16, "Diamond Y out of range: " + pos.getY());
            assertTrue(Math.abs(pos.getX() - (farChunkX << 4)) <= 32, "Diamond X drifted too far: " + pos);
            assertTrue(Math.abs(pos.getZ() - (farChunkZ << 4)) <= 32, "Diamond Z drifted too far: " + pos);
        }
    }

    @Test
    void structureSimBiomeFilteringWorksAtFarCoordinates() {
        long seed = 1234567890123456789L;
        // Test at 512,000 x 512,000 blocks out
        List<StructureSimEngine.PredictedStructure> villages = StructureSimEngine.findStructuresInRadius(
                seed,
                StructureSimEngine.DimensionKind.OVERWORLD,
                StructureSimEngine.WorldType.Default,
                512_000,
                512_000,
                2000,
                EnumSet.of(StructureSimEngine.StructureKind.VILLAGE)
        );
        // Should not throw, and all returned villages should be within 2000 blocks
        assertNotNull(villages);
        for (StructureSimEngine.PredictedStructure s : villages) {
            long dx = s.blockX() - 512_000L;
            long dz = s.blockZ() - 512_000L;
            assertTrue(dx * dx + dz * dz <= 2000L * 2000L);
        }
        System.out.println("Villages found within 2000m of (512000, 512000): " + villages.size());
    }
}
