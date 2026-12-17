package com.addon4lert.rngenchant;

import net.minecraft.util.Mth;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cracks the exact 48-bit player.random (LegacyRandomSource) seed from dropped item
 * velocities using exact BigInteger basis arithmetic + 212-bit (MathContext(64)) BigDecimal Gram-Schmidt
 * LLL lattice reduction and Babai's nearest plane.
 */
public final class ItemDropRngCracker {
    private static final long MULT = LcgMath.MULTIPLIER;
    private static final long ADD = LcgMath.ADDEND;
    private static final long MASK = LcgMath.MASK;
    private static final long MOD = 1L << 48;

    private static final MathContext MC = new MathContext(64, RoundingMode.HALF_EVEN); // 64 digits (~212 bits)
    private static final BigDecimal HALF = new BigDecimal("0.5");
    private static final BigDecimal LOVASZ_DELTA = new BigDecimal("0.99");

    private static final Map<Integer, ReducedLattice> LATTICE_CACHE = new ConcurrentHashMap<>();

    private record ReducedLattice(
            int n,
            int shift,
            long modReduced,
            long maskReduced,
            long inv0,
            BigInteger[][] basis,
            BigDecimal[][] ortho,
            BigDecimal[] normSq
    ) {}

    private ItemDropRngCracker() {
    }

    public record DropSample(double vx, double vy, double vz, float xRot, float yRot) {
    }

    private static long[] lcgStep(int steps) {
        long m = 1L;
        long a = 0L;
        for (int i = 0; i < steps; i++) {
            m = (m * MULT) & MASK;
            a = (a * MULT + ADD) & MASK;
        }
        return new long[]{m, a};
    }

    private static double quantize(double v) {
        double clamped = Mth.clamp(v, -3.9, 3.9);
        return ((int) (clamped * 8000.0)) / 8000.0;
    }

    private static void computeGramSchmidt(
            BigInteger[][] basis,
            BigDecimal[][] ortho,
            BigDecimal[][] mu,
            BigDecimal[] normSq
    ) {
        int n = basis.length;
        for (int i = 0; i < n; i++) {
            for (int k = 0; k < n; k++) {
                ortho[i][k] = new BigDecimal(basis[i][k]);
            }
            for (int j = 0; j < i; j++) {
                BigDecimal dot = BigDecimal.ZERO;
                for (int k = 0; k < n; k++) {
                    dot = dot.add(new BigDecimal(basis[i][k]).multiply(ortho[j][k], MC), MC);
                }
                BigDecimal m = normSq[j].signum() > 0 ? dot.divide(normSq[j], MC) : BigDecimal.ZERO;
                if (mu != null) {
                    mu[i][j] = m;
                }
                for (int k = 0; k < n; k++) {
                    ortho[i][k] = ortho[i][k].subtract(m.multiply(ortho[j][k], MC), MC);
                }
            }
            BigDecimal ns = BigDecimal.ZERO;
            for (int k = 0; k < n; k++) {
                ns = ns.add(ortho[i][k].multiply(ortho[i][k], MC), MC);
            }
            normSq[i] = ns;
        }
    }

    private static void lllExact(BigInteger[][] basis, BigDecimal[][] ortho, BigDecimal[] normSq) {
        int n = basis.length;
        BigDecimal[][] mu = new BigDecimal[n][n];
        computeGramSchmidt(basis, ortho, mu, normSq);

        int k = 1;
        while (k < n) {
            for (int j = k - 1; j >= 0; j--) {
                if (mu[k][j].abs().compareTo(HALF) > 0) {
                    BigInteger q = mu[k][j].setScale(0, RoundingMode.HALF_EVEN).toBigIntegerExact();
                    if (q.signum() != 0) {
                        for (int c = 0; c < n; c++) {
                            basis[k][c] = basis[k][c].subtract(q.multiply(basis[j][c]));
                        }
                        computeGramSchmidt(basis, ortho, mu, normSq);
                    }
                }
            }
            BigDecimal muSq = mu[k][k - 1].multiply(mu[k][k - 1], MC);
            BigDecimal lhs = normSq[k];
            BigDecimal rhs = LOVASZ_DELTA.subtract(muSq, MC).multiply(normSq[k - 1], MC);
            if (lhs.compareTo(rhs) >= 0) {
                k++;
            } else {
                BigInteger[] tmp = basis[k];
                basis[k] = basis[k - 1];
                basis[k - 1] = tmp;
                computeGramSchmidt(basis, ortho, mu, normSq);
                k = Math.max(k - 1, 1);
            }
        }
    }

    private static ReducedLattice getOrBuildLattice(int n) {
        return LATTICE_CACHE.computeIfAbsent(n, ItemDropRngCracker::buildReducedLattice);
    }

    private static ReducedLattice buildReducedLattice(int n) {
        long[] coeff = new long[n];
        for (int i = 0; i < n; i++) {
            long[] p3 = lcgStep(4 * i + 3);
            long[] p4 = lcgStep(4 * i + 4);
            coeff[i] = (p3[0] - p4[0]) & MASK;
        }

        int shift = Long.numberOfTrailingZeros(coeff[0]);
        long modReduced = MOD >>> shift;
        long maskReduced = modReduced - 1;

        long[] cRed = new long[n];
        for (int i = 0; i < n; i++) {
            cRed[i] = coeff[i] >>> shift;
        }

        long inv0 = BigInteger.valueOf(cRed[0]).modInverse(BigInteger.valueOf(modReduced)).longValue();
        long[] a = new long[n];
        for (int i = 0; i < n; i++) {
            a[i] = (cRed[i] * inv0) & maskReduced;
        }

        BigInteger[][] basis = new BigInteger[n][n];
        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                basis[r][c] = BigInteger.ZERO;
            }
        }
        basis[0][0] = BigInteger.ONE;
        BigInteger bigM = BigInteger.valueOf(modReduced);
        for (int i = 1; i < n; i++) {
            basis[0][i] = BigInteger.valueOf(a[i]);
            basis[i][i] = bigM;
        }

        BigDecimal[][] ortho = new BigDecimal[n][n];
        BigDecimal[] normSq = new BigDecimal[n];
        lllExact(basis, ortho, normSq);

        return new ReducedLattice(n, shift, modReduced, maskReduced, inv0, basis, ortho, normSq);
    }

    /**
     * Returns the 48-bit player.random state AFTER all samples have been dropped,
     * or null if cracking failed.
     */
    public static Long crackSeedAfterDrops(DropSample[] samples) {
        if (samples == null || samples.length < 8) {
            return null;
        }
        int n = samples.length;
        ReducedLattice lattice = getOrBuildLattice(n);

        long[] target = new long[n];
        for (int i = 0; i < n; i++) {
            DropSample sample = samples[i];
            float f8 = Mth.sin(sample.xRot() * (float) (Math.PI / 180.0));
            double baseVy = -f8 * 0.3F + 0.1F;
            double dy = sample.vy() - baseVy;

            long[] p3 = lcgStep(4 * i + 3);
            long[] p4 = lcgStep(4 * i + 4);
            long constDiff = (p3[1] - p4[1]) & MASK;

            double diffFrac = dy * 10.0;
            if (diffFrac < 0.0) {
                diffFrac += 1.0;
            }
            long approxVal = (long) Math.rint(diffFrac * (double) MOD);
            target[i] = (approxVal - constDiff) & MASK;
        }

        BigDecimal[] b = new BigDecimal[n];
        BigDecimal[] w = new BigDecimal[n];
        for (int i = 0; i < n; i++) {
            b[i] = BigDecimal.valueOf(target[i] >>> lattice.shift());
            w[i] = b[i];
        }

        BigInteger[][] basis = lattice.basis();
        BigDecimal[][] ortho = lattice.ortho();
        BigDecimal[] normSq = lattice.normSq();

        for (int i = n - 1; i >= 0; i--) {
            if (normSq[i].signum() <= 0) continue;
            BigDecimal dot = BigDecimal.ZERO;
            for (int k = 0; k < n; k++) {
                dot = dot.add(w[k].multiply(ortho[i][k], MC), MC);
            }
            BigInteger q = dot.divide(normSq[i], MC).setScale(0, RoundingMode.HALF_EVEN).toBigIntegerExact();
            if (q.signum() != 0) {
                BigDecimal qDec = new BigDecimal(q);
                for (int k = 0; k < n; k++) {
                    w[k] = w[k].subtract(qDec.multiply(new BigDecimal(basis[i][k]), MC), MC);
                }
            }
        }

        long y0Base = b[0].subtract(w[0], MC).setScale(0, RoundingMode.HALF_EVEN).toBigIntegerExact().longValue();
        long maskM = lattice.maskReduced();
        long inv0 = lattice.inv0();
        int shift = lattice.shift();

        // Check exact Babai solution first, then immediate +/-2 lattice-rounding neighborhood as fallback
        int[] offsets = {0, -1, 1, -2, 2};
        for (int delta : offsets) {
            long y0 = (y0Base + delta) & maskM;
            long s0Low = (y0 * inv0) & maskM;
            for (int top = 0; top < (1 << shift); top++) {
                long cand = s0Low | (((long) top) << (48 - shift));
                if (verifyCandidate(cand, samples)) {
                    return LcgMath.advance(cand, 4L * n);
                }
            }
        }
        return null;
    }

    private static boolean verifyCandidate(long s0, DropSample[] samples) {
        long s = s0;
        for (DropSample sample : samples) {
            float f8 = Mth.sin(sample.xRot() * (float) (Math.PI / 180.0));
            float f2 = Mth.cos(sample.xRot() * (float) (Math.PI / 180.0));
            float f3 = Mth.sin(sample.yRot() * (float) (Math.PI / 180.0));
            float f4 = Mth.cos(sample.yRot() * (float) (Math.PI / 180.0));

            s = LcgMath.nextSeed(s);
            float f5 = (s >>> 24) * 5.9604645E-8F * (float) (Math.PI * 2);
            s = LcgMath.nextSeed(s);
            float f6 = 0.02F * ((s >>> 24) * 5.9604645E-8F);
            s = LcgMath.nextSeed(s);
            float r3 = (s >>> 24) * 5.9604645E-8F;
            s = LcgMath.nextSeed(s);
            float r4 = (s >>> 24) * 5.9604645E-8F;

            double px = quantize((double) (-f3 * f2 * 0.3F) + Math.cos((double) f5) * (double) f6);
            double py = quantize((double) (-f8 * 0.3F + 0.1F + (r3 - r4) * 0.1F));
            double pz = quantize((double) (f4 * f2 * 0.3F) + Math.sin((double) f5) * (double) f6);

            if (Math.abs(px - sample.vx()) > 2.5e-4
                    || Math.abs(py - sample.vy()) > 2.5e-4
                    || Math.abs(pz - sample.vz()) > 2.5e-4) {
                return false;
            }
        }
        return true;
    }
}
