package com.addon4lert.rngenchant;

import net.minecraft.util.Mth;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class ItemDropRngCrackerTest {

    private static double quantize(double v) {
        double clamped = Mth.clamp(v, -3.9, 3.9);
        return ((int) (clamped * 8000.0)) / 8000.0;
    }

    private static ItemDropRngCracker.DropSample[] simulateDrops(long initialState, int count, Random rotRng) {
        long s = initialState & LcgMath.MASK;
        ItemDropRngCracker.DropSample[] samples = new ItemDropRngCracker.DropSample[count];
        for (int i = 0; i < count; i++) {
            float xRot = (rotRng.nextFloat() * 180.0F) - 90.0F;
            float yRot = (rotRng.nextFloat() * 360.0F) - 180.0F;
            float f8 = Mth.sin(xRot * (float) (Math.PI / 180.0));
            float f2 = Mth.cos(xRot * (float) (Math.PI / 180.0));
            float f3 = Mth.sin(yRot * (float) (Math.PI / 180.0));
            float f4 = Mth.cos(yRot * (float) (Math.PI / 180.0));

            s = LcgMath.nextSeed(s);
            float f5 = (s >>> 24) * 5.9604645E-8F * (float) (Math.PI * 2);
            s = LcgMath.nextSeed(s);
            float f6 = 0.02F * ((s >>> 24) * 5.9604645E-8F);
            s = LcgMath.nextSeed(s);
            float r3 = (s >>> 24) * 5.9604645E-8F;
            s = LcgMath.nextSeed(s);
            float r4 = (s >>> 24) * 5.9604645E-8F;

            double vx = quantize((double) (-f3 * f2 * 0.3F) + Math.cos((double) f5) * (double) f6);
            double vy = quantize((double) (-f8 * 0.3F + 0.1F + (r3 - r4) * 0.1F));
            double vz = quantize((double) (f4 * f2 * 0.3F) + Math.sin((double) f5) * (double) f6);
            samples[i] = new ItemDropRngCracker.DropSample(vx, vy, vz, xRot, yRot);
        }
        return samples;
    }

    @Test
    void cracksExactSeedAcross50RandomStatesWith10Drops() {
        Random seedGen = new Random(20261211L);
        Random rotRng = new Random(99991L);
        int cracked = 0;
        int total = 50;

        for (int trial = 0; trial < total; trial++) {
            long startState = seedGen.nextLong() & LcgMath.MASK;
            ItemDropRngCracker.DropSample[] samples = simulateDrops(startState, 10, rotRng);
            Long result = ItemDropRngCracker.crackSeedAfterDrops(samples);
            long expectedAfter = LcgMath.advance(startState, 40L);
            if (result != null && result == expectedAfter) {
                cracked++;
            }
        }
        assertTrue(cracked >= 48, "Expected >= 48/50 exact cracks with 212-bit LLL, got " + cracked + "/" + total);
    }

    @Test
    void cracksEdgeCaseSeeds() {
        long[] edgeStates = {
                0L,
                1L,
                LcgMath.MASK,
                1L << 47,
                (1L << 47) - 1L,
                0x5DEECE66DL
        };
        Random rotRng = new Random(12345L);
        for (long state : edgeStates) {
            ItemDropRngCracker.DropSample[] samples = simulateDrops(state, 10, rotRng);
            Long cracked = ItemDropRngCracker.crackSeedAfterDrops(samples);
            assertNotNull(cracked, "Failed to crack edge state " + Long.toHexString(state));
            assertEquals(LcgMath.advance(state, 40L), cracked.longValue());
        }
    }

    @Test
    void returnsNullForTooFewSamples() {
        assertNull(ItemDropRngCracker.crackSeedAfterDrops(null));
        assertNull(ItemDropRngCracker.crackSeedAfterDrops(new ItemDropRngCracker.DropSample[7]));
    }
}
