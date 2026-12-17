package com.addon4lert.rngenchant;

public final class LcgMath {
    public static final long MULTIPLIER = 0x5DEECE66DL;
    public static final long ADDEND = 0xBL;
    public static final long MASK = (1L << 48) - 1;

    private static final long[] STEP_4 = computeStep(4L);
    public static final long STEP_4_MULT = STEP_4[0];
    public static final long STEP_4_ADD = STEP_4[1];

    private LcgMath() {
    }

    public static long initSeed(long seed) {
        return (seed ^ MULTIPLIER) & MASK;
    }

    public static long nextSeed(long state) {
        return (state * MULTIPLIER + ADDEND) & MASK;
    }

    public static long advance4(long state) {
        return (state * STEP_4_MULT + STEP_4_ADD) & MASK;
    }

    public static int nextSignedInt(long state) {
        return (int) (state >>> 16);
    }

    /**
     * Precomputes the affine LCG step parameters {@code {mult, add}} for advancing by {@code steps}.
     */
    public static long[] computeStep(long steps) {
        long mult = MULTIPLIER;
        long add = ADDEND;
        long accMult = 1L;
        long accAdd = 0L;
        long k = steps;
        while (k > 0) {
            if ((k & 1L) != 0L) {
                accMult = (accMult * mult) & MASK;
                accAdd = (accAdd * mult + add) & MASK;
            }
            add = ((mult + 1L) * add) & MASK;
            mult = (mult * mult) & MASK;
            k >>>= 1;
        }
        return new long[]{accMult, accAdd};
    }

    public static long advance(long state, long steps) {
        if (steps == 4L) {
            return advance4(state);
        }
        if (steps == 1L) {
            return nextSeed(state);
        }
        long[] step = computeStep(steps);
        return (state * step[0] + step[1]) & MASK;
    }

    public static boolean matchesCosts(int enchantmentSeed, int bookshelves, int c0, int c1, int c2) {
        int bs = Math.min(bookshelves, 15);
        int halfBs = bs >> 1;
        int bsBound = bs + 1;
        long s = initSeed(enchantmentSeed);

        for (int slot = 0; slot < 3; slot++) {
            s = nextSeed(s);
            int r1 = (int) ((8L * (s >>> 17)) >> 31);

            int r2;
            if ((bsBound & bs) == 0) {
                s = nextSeed(s);
                r2 = (int) ((bsBound * (s >>> 17)) >> 31);
            } else {
                int bits, val;
                do {
                    s = nextSeed(s);
                    bits = (int) (s >>> 17);
                    val = bits % bsBound;
                } while (bits - val + bs < 0);
                r2 = val;
            }

            int base = r1 + 1 + halfBs + r2;
            int cost;
            if (slot == 0) {
                cost = Math.max(base / 3, 1);
            } else if (slot == 1) {
                cost = base * 2 / 3 + 1;
            } else {
                cost = Math.max(base, bs * 2);
            }
            if (cost < slot + 1) {
                cost = 0;
            }
            int expected = (slot == 0) ? c0 : (slot == 1 ? c1 : c2);
            if (cost != expected) {
                return false;
            }
        }
        return true;
    }
}
