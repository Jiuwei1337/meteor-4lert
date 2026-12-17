package com.addon4lert.rngenchant;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class LcgMathTest {

    @Test
    void initAndNextSeedMatchJavaUtilRandom() {
        long[] seeds = {0L, 1L, 42L, -123456789L, Long.MAX_VALUE, Long.MIN_VALUE, 0xDEADBEEFCAFEBABEL};
        for (long seed : seeds) {
            Random jRandom = new Random(seed);
            long state = LcgMath.initSeed(seed);
            for (int i = 0; i < 16; i++) {
                state = LcgMath.nextSeed(state);
                assertEquals(jRandom.nextInt(), LcgMath.nextSignedInt(state),
                        "Mismatch at step " + i + " for seed " + seed);
            }
        }
    }

    @Test
    void advanceMatchesRepeatedNextSeed() {
        long start = 0x123456789ABCL & LcgMath.MASK;
        long s = start;
        for (int step = 0; step <= 64; step++) {
            assertEquals(s, LcgMath.advance(start, step), "Mismatch at step " + step);
            s = LcgMath.nextSeed(s);
        }
        assertEquals(LcgMath.advance(start, 4L), LcgMath.advance4(start));
    }

    @Test
    void advanceHandlesLargeStepCounts() {
        long start = 0xABCDEF012345L & LcgMath.MASK;
        long stepped = start;
        for (int i = 0; i < 1000; i++) {
            stepped = LcgMath.nextSeed(stepped);
        }
        assertEquals(stepped, LcgMath.advance(start, 1000L));
    }

    @Test
    void matchesCostsAgreesWithVanillaFormula() {
        // Verify matchesCosts matches Java's Random with the same enchantmentSeed and bookshelves
        int[] bookshelfCounts = {0, 7, 15, 20};
        for (int bs : bookshelfCounts) {
            int effBs = Math.min(bs, 15);
            for (int seed = 100; seed < 120; seed++) {
                Random r = new Random(seed);
                int[] costs = new int[3];
                for (int slot = 0; slot < 3; slot++) {
                    int r1 = r.nextInt(8);
                    int r2 = r.nextInt(effBs + 1);
                    int base = r1 + 1 + (effBs >> 1) + r2;
                    int c = switch (slot) {
                        case 0 -> Math.max(base / 3, 1);
                        case 1 -> base * 2 / 3 + 1;
                        default -> Math.max(base, effBs * 2);
                    };
                    costs[slot] = c < slot + 1 ? 0 : c;
                }
                assertTrue(LcgMath.matchesCosts(seed, bs, costs[0], costs[1], costs[2]));
                assertFalse(LcgMath.matchesCosts(seed, bs, costs[0] + 1, costs[1], costs[2]));
            }
        }
    }
}
