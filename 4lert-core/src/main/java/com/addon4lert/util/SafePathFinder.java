package com.addon4lert.util;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Shared collision-free 3D pathfinding (bounded A* + line-of-sight smoothing)
 * with full slab/non-full-block height support, pooled search workspaces, and target-keyed caching.
 */
public final class SafePathFinder {
    private static final int[][] DIRS_6 = {
            {1, 0, 0}, {-1, 0, 0},
            {0, 0, 1}, {0, 0, -1},
            {0, 1, 0}, {0, -1, 0}
    };

    private static final int MAX_EXPANDED_CAP = 4096;
    private static final int MIN_EXPANDED_CAP = 32;
    public static final double NO_FALL_MAX_DOWN_STEP = 2.9;
    private static final int CACHE_SIZE = 16;
    private static final long CACHE_TTL_MS = 180L;

    /** Zero-allocation primitive binary min-heap keyed by A* f-score. */
    private static final class PrimitiveOpenHeap {
        private long[] keys;
        private int[] gs;
        private int[] fs;
        private int size = 0;

        PrimitiveOpenHeap(int initialCapacity) {
            int cap = Math.max(16, initialCapacity);
            this.keys = new long[cap];
            this.gs = new int[cap];
            this.fs = new int[cap];
        }

        void clear() {
            size = 0;
        }

        int capacity() {
            return keys.length;
        }

        boolean isEmpty() {
            return size == 0;
        }

        int size() {
            return size;
        }

        void push(long key, int g, int f) {
            int i = size;
            if (i >= keys.length) {
                int nextCap = keys.length << 1;
                keys = Arrays.copyOf(keys, nextCap);
                gs = Arrays.copyOf(gs, nextCap);
                fs = Arrays.copyOf(fs, nextCap);
            }
            size = i + 1;
            while (i > 0) {
                int p = (i - 1) >>> 1;
                if (fs[p] <= f) break;
                keys[i] = keys[p];
                gs[i] = gs[p];
                fs[i] = fs[p];
                i = p;
            }
            keys[i] = key;
            gs[i] = g;
            fs[i] = f;
        }

        long peekKey() { return keys[0]; }
        int peekG() { return gs[0]; }

        void pop() {
            int last = --size;
            if (last <= 0) return;
            long k = keys[last];
            int g = gs[last];
            int f = fs[last];
            int i = 0;
            int half = last >>> 1;
            while (i < half) {
                int child = (i << 1) + 1;
                int right = child + 1;
                if (right < last && fs[right] < fs[child]) {
                    child = right;
                }
                if (f <= fs[child]) break;
                keys[i] = keys[child];
                gs[i] = gs[child];
                fs[i] = fs[child];
                i = child;
            }
            keys[i] = k;
            gs[i] = g;
            fs[i] = f;
        }
    }

    private static final class CachedPathEntry {
        int levelIdentity;
        long gameTime;
        long setbackSeq;
        long createdMs;
        int qFromX, qFromY, qFromZ;
        int qToX, qToY, qToZ;
        int maxRadius;
        int maxNodes;
        List<Vec3> waypoints;
    }

    private static final class SearchWorkspace {
        PrimitiveOpenHeap openF = new PrimitiveOpenHeap(256);
        PrimitiveOpenHeap openB = new PrimitiveOpenHeap(256);
        Long2IntOpenHashMap gF = new Long2IntOpenHashMap(256);
        Long2IntOpenHashMap gB = new Long2IntOpenHashMap(256);
        Long2LongOpenHashMap parentF = new Long2LongOpenHashMap(256);
        Long2LongOpenHashMap parentB = new Long2LongOpenHashMap(256);
        Long2ByteOpenHashMap dirF = new Long2ByteOpenHashMap(256);
        Long2ByteOpenHashMap dirB = new Long2ByteOpenHashMap(256);
        Long2DoubleOpenHashMap standCache = new Long2DoubleOpenHashMap(512);
        final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos floorCursor = new BlockPos.MutableBlockPos();
        final CachedPathEntry[] cache = new CachedPathEntry[CACHE_SIZE];
        int cacheWriteIdx = 0;

        SearchWorkspace() {
            gF.defaultReturnValue(Integer.MAX_VALUE);
            gB.defaultReturnValue(Integer.MAX_VALUE);
            dirF.defaultReturnValue((byte) -1);
            dirB.defaultReturnValue((byte) -1);
            standCache.defaultReturnValue(Double.NaN);
            for (int i = 0; i < CACHE_SIZE; i++) {
                cache[i] = new CachedPathEntry();
            }
        }

        void resetForSearch() {
            if (openF.capacity() > 16384) openF = new PrimitiveOpenHeap(256);
            else openF.clear();
            if (openB.capacity() > 16384) openB = new PrimitiveOpenHeap(256);
            else openB.clear();

            if (gF.size() > 8192) {
                gF = new Long2IntOpenHashMap(256);
                gF.defaultReturnValue(Integer.MAX_VALUE);
            } else {
                gF.clear();
            }
            if (gB.size() > 8192) {
                gB = new Long2IntOpenHashMap(256);
                gB.defaultReturnValue(Integer.MAX_VALUE);
            } else {
                gB.clear();
            }
            if (parentF.size() > 8192) parentF = new Long2LongOpenHashMap(256);
            else parentF.clear();
            if (parentB.size() > 8192) parentB = new Long2LongOpenHashMap(256);
            else parentB.clear();
            if (dirF.size() > 8192) {
                dirF = new Long2ByteOpenHashMap(256);
                dirF.defaultReturnValue((byte) -1);
            } else {
                dirF.clear();
            }
            if (dirB.size() > 8192) {
                dirB = new Long2ByteOpenHashMap(256);
                dirB.defaultReturnValue((byte) -1);
            } else {
                dirB.clear();
            }
            if (standCache.size() > 16384) {
                standCache = new Long2DoubleOpenHashMap(512);
                standCache.defaultReturnValue(Double.NaN);
            } else {
                standCache.clear();
            }
        }
    }

    private static final ThreadLocal<SearchWorkspace> WORKSPACE = ThreadLocal.withInitial(SearchWorkspace::new);
    private static volatile long cacheEpoch = 0L;

    private SafePathFinder() {}

    public static void invalidateCache() {
        cacheEpoch++;
    }

    public static boolean isPathCompletelyClear(Minecraft mc, Vec3 from, Vec3 to) {
        if (mc == null || mc.player == null || mc.level == null || from == null || to == null) return false;
        Vec3 delta = to.subtract(from);
        double dist = delta.length();
        if (dist < 0.05) return true;

        AABB baseBox = mc.player.getBoundingBox().move(from.subtract(mc.player.position()));
        boolean hasDrop = delta.y < -0.05;
        AABB yBox = hasDrop ? baseBox.inflate(0.02, 0.0, 0.02) : baseBox;

        if (Math.abs(delta.y) > 1e-4) {
            if (!isAxisLineClear(mc, yBox, 0.0, 0.0, 0.0, 0.0, delta.y, 0.0)) {
                return false;
            }
        }

        double curY = delta.y;
        boolean hasX = Math.abs(delta.x) > 1e-4;
        boolean hasZ = Math.abs(delta.z) > 1e-4;
        if (hasX && hasZ) {
            if (Math.abs(delta.x) >= Math.abs(delta.z)) {
                if (!isAxisLineClear(mc, baseBox, 0.0, curY, 0.0, delta.x, 0.0, 0.0)) return false;
                if (!isAxisLineClear(mc, baseBox, delta.x, curY, 0.0, 0.0, 0.0, delta.z)) return false;
            } else {
                if (!isAxisLineClear(mc, baseBox, 0.0, curY, 0.0, 0.0, 0.0, delta.z)) return false;
                if (!isAxisLineClear(mc, baseBox, 0.0, curY, delta.z, delta.x, 0.0, 0.0)) return false;
            }
            if (!isAxisLineClear(mc, baseBox, 0.0, curY, 0.0, delta.x, 0.0, delta.z)) return false;
        } else if (hasX) {
            if (!isAxisLineClear(mc, baseBox, 0.0, curY, 0.0, delta.x, 0.0, 0.0)) return false;
        } else if (hasZ) {
            if (!isAxisLineClear(mc, baseBox, 0.0, curY, 0.0, 0.0, 0.0, delta.z)) return false;
        }
        return true;
    }

    private static boolean isAxisLineClear(Minecraft mc, AABB baseBox,
                                           double ox, double oy, double oz,
                                           double dx, double dy, double dz) {
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-4) return true;
        int samples = Math.max(2, Mth.ceil(len / 0.25));
        for (int i = 1; i <= samples; i++) {
            double t = (double) i / samples;
            AABB swept = baseBox.move(ox + dx * t, oy + dy * t, oz + dz * t);
            if (!mc.level.noCollision(mc.player, swept)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Computes the exact standable Y coordinate inside {@code pos} (supporting bottom slabs, snow layers,
     * carpets, etc. via VoxelShape max Y), or {@link Double#NaN} if the player hitbox cannot safely fit.
     */
    public static double getStandableY(Level level, BlockPos pos, boolean requireFloor) {
        return getStandableY(level, pos.getX(), pos.getY(), pos.getZ(), requireFloor, WORKSPACE.get().cursor);
    }

    public static double getStandableY(Level level, int x, int y, int z, boolean requireFloor, BlockPos.MutableBlockPos cursor) {
        if (y <= level.getMinY() + 1 || y >= level.getMaxY() - 2) return Double.NaN;
        cursor.set(x, y, z);
        BlockState feet = level.getBlockState(cursor);
        if (feet.getFluidState().is(FluidTags.LAVA) || feet.is(Blocks.FIRE) || feet.is(Blocks.SOUL_FIRE)) {
            return Double.NaN;
        }
        VoxelShape feetShape = feet.getCollisionShape(level, cursor);

        cursor.set(x, y + 1, z);
        BlockState head = level.getBlockState(cursor);
        if (head.getFluidState().is(FluidTags.LAVA)) return Double.NaN;

        double standY;
        boolean hasExactFloor;
        if (feetShape.isEmpty()) {
            standY = y;
            cursor.set(x, y - 1, z);
            BlockState below = level.getBlockState(cursor);
            if (below.getFluidState().is(FluidTags.LAVA) || below.is(Blocks.MAGMA_BLOCK) || below.is(Blocks.CACTUS)) {
                return Double.NaN;
            }
            VoxelShape belowShape = below.getCollisionShape(level, cursor);
            hasExactFloor = !belowShape.isEmpty() && belowShape.max(Direction.Axis.Y) >= 0.98;
        } else {
            double maxY = feetShape.max(Direction.Axis.Y);
            if (maxY <= 0.0 || maxY > 0.99) return Double.NaN;
            if (feet.is(Blocks.MAGMA_BLOCK) || feet.is(Blocks.CACTUS)) return Double.NaN;
            standY = y + maxY;
            hasExactFloor = true;
        }

        if (requireFloor && !hasExactFloor) return Double.NaN;

        double cx = x + 0.5;
        double cz = z + 0.5;
        AABB playerBox = new AABB(cx - 0.3, standY + 0.01, cz - 0.3, cx + 0.3, standY + 1.81, cz + 0.3);
        if (!level.noCollision(playerBox)) return Double.NaN;

        return standY;
    }

    public static boolean isSafeAirCell(Level level, BlockPos pos) {
        return !Double.isNaN(getStandableY(level, pos, false));
    }

    /**
     * Exact ground check directly beneath {@code standPos} without allocating Vec3 on hot loops.
     */
    public static boolean hasSolidFloor(Level level, double x, double y, double z) {
        if (level == null) return false;
        double fracY = y - Math.floor(y);
        if (fracY < 0.02) {
            BlockPos.MutableBlockPos mpos = WORKSPACE.get().floorCursor;
            mpos.set(Mth.floor(x), Mth.floor(y) - 1, Mth.floor(z));
            BlockState below = level.getBlockState(mpos);
            if (below.isCollisionShapeFullBlock(level, mpos)) {
                return true;
            }
        }
        AABB feetCheck = new AABB(
                x - 0.28, y - 0.06, z - 0.28,
                x + 0.28, y + 0.01, z + 0.28
        );
        return !level.noCollision(feetCheck);
    }

    public static boolean hasSolidFloor(Level level, Vec3 standPos) {
        if (level == null || standPos == null) return false;
        return hasSolidFloor(level, standPos.x, standPos.y, standPos.z);
    }

    public static boolean hasSolidFloor(Level level, BlockPos pos) {
        return hasSolidFloor(level, pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
    }

    public static List<Vec3> findPath(Minecraft mc, Vec3 from, Vec3 to, int maxRadius, int maxExpandedNodes) {
        List<Vec3> wps = findOrthogonalWaypoints(mc, from, to, maxRadius, maxExpandedNodes);
        return wps.isEmpty() ? null : wps;
    }

    private static int quantizeCoord(double v) {
        return (int) Math.round(v * 8.0);
    }

    public static List<Vec3> findOrthogonalWaypoints(Minecraft mc, Vec3 from, Vec3 to,
                                                     int maxRadius, int maxExpandedNodes) {
        if (mc == null || mc.player == null || mc.level == null || from == null || to == null) return List.of();

        int cappedMaxNodes = Math.min(MAX_EXPANDED_CAP, Math.max(MIN_EXPANDED_CAP, maxExpandedNodes));

        // Fast-path ONLY when strictly same-Y (pure horizontal) OR strictly same-XZ (pure vertical) and clear
        boolean sameY = Math.abs(to.y - from.y) < 0.08;
        boolean sameXZ = Math.hypot(to.x - from.x, to.z - from.z) < 0.08;
        if ((sameY || sameXZ) && isPathCompletelyClear(mc, from, to)) {
            return List.of(to);
        }
        if (from.distanceTo(to) > maxRadius + 6.0) {
            return List.of();
        }

        Level level = mc.level;
        SearchWorkspace ws = WORKSPACE.get();
        int levelId = System.identityHashCode(level);
        long gameTime = level.getGameTime();
        long epoch = cacheEpoch;
        long nowMs = System.nanoTime() / 1_000_000L;
        int qfx = quantizeCoord(from.x), qfy = quantizeCoord(from.y), qfz = quantizeCoord(from.z);
        int qtx = quantizeCoord(to.x), qty = quantizeCoord(to.y), qtz = quantizeCoord(to.z);

        for (int i = 0; i < CACHE_SIZE; i++) {
            CachedPathEntry e = ws.cache[i];
            if (e.waypoints != null
                    && e.setbackSeq == epoch
                    && e.levelIdentity == levelId
                    && e.maxRadius == maxRadius
                    && e.maxNodes == cappedMaxNodes
                    && e.qFromX == qfx && e.qFromY == qfy && e.qFromZ == qfz
                    && e.qToX == qtx && e.qToY == qty && e.qToZ == qtz
                    && (nowMs - e.createdMs) <= CACHE_TTL_MS
                    && Math.abs(gameTime - e.gameTime) <= 3L) {
                return e.waypoints;
            }
        }

        int startX = Mth.floor(from.x);
        int startY = Mth.floor(from.y);
        int startZ = Mth.floor(from.z);
        int goalX = Mth.floor(to.x);
        int goalY = Mth.floor(to.y);
        int goalZ = Mth.floor(to.z);

        long startKey = BlockPos.asLong(startX, startY, startZ);
        long goalKey = BlockPos.asLong(goalX, goalY, goalZ);

        if (startKey == goalKey) {
            Vec3 vCorner = new Vec3(from.x, to.y, from.z);
            Vec3 hCorner = new Vec3(to.x, from.y, to.z);
            if (isPathCompletelyClear(mc, from, vCorner) && isPathCompletelyClear(mc, vCorner, to)) {
                return List.of(vCorner, to);
            }
            if (isPathCompletelyClear(mc, from, hCorner) && isPathCompletelyClear(mc, hCorner, to)) {
                return List.of(hCorner, to);
            }
            return List.of();
        }

        int pad = 6;
        int minX = Math.min(startX, goalX) - pad;
        int maxX = Math.max(startX, goalX) + pad;
        int minY = Math.max(level.getMinY() + 2, Math.min(startY, goalY) - 3);
        int maxY = Math.min(level.getMaxY() - 3, Math.max(startY, goalY) + 4);
        int minZ = Math.min(startZ, goalZ) - pad;
        int maxZ = Math.max(startZ, goalZ) + pad;

        ws.resetForSearch();
        PrimitiveOpenHeap openF = ws.openF;
        PrimitiveOpenHeap openB = ws.openB;
        Long2IntOpenHashMap gF = ws.gF;
        Long2IntOpenHashMap gB = ws.gB;
        Long2LongOpenHashMap parentF = ws.parentF;
        Long2LongOpenHashMap parentB = ws.parentB;
        Long2ByteOpenHashMap dirF = ws.dirF;
        Long2ByteOpenHashMap dirB = ws.dirB;
        Long2DoubleOpenHashMap standCache = ws.standCache;
        BlockPos.MutableBlockPos cursor = ws.cursor;

        gF.put(startKey, 0);
        parentF.put(startKey, startKey);
        standCache.put(startKey, from.y);
        int h0 = (((Math.abs(startX - goalX) + Math.abs(startZ - goalZ)) * 10 + Math.abs(startY - goalY) * 11) * 5) / 4;
        openF.push(startKey, 0, h0);

        gB.put(goalKey, 0);
        parentB.put(goalKey, goalKey);
        standCache.put(goalKey, to.y);
        openB.push(goalKey, 0, h0);

        final int TURN_PENALTY = 6;
        long meetKey = Long.MIN_VALUE;
        int expanded = 0;

        while (!openF.isEmpty() && !openB.isEmpty() && expanded < cappedMaxNodes) {
            boolean expandForward = openF.size() <= openB.size();
            PrimitiveOpenHeap openCur = expandForward ? openF : openB;
            Long2IntOpenHashMap gCur = expandForward ? gF : gB;
            Long2IntOpenHashMap gOther = expandForward ? gB : gF;
            Long2LongOpenHashMap parentCur = expandForward ? parentF : parentB;
            Long2ByteOpenHashMap dirCur = expandForward ? dirF : dirB;
            int targetX = expandForward ? goalX : startX;
            int targetY = expandForward ? goalY : startY;
            int targetZ = expandForward ? goalZ : startZ;

            long curKey = openCur.peekKey();
            int curG = openCur.peekG();
            openCur.pop();
            if (curG > gCur.get(curKey)) continue;

            if (gOther.get(curKey) != Integer.MAX_VALUE) {
                meetKey = curKey;
                break;
            }

            expanded++;
            int cx = BlockPos.getX(curKey);
            int cy = BlockPos.getY(curKey);
            int cz = BlockPos.getZ(curKey);
            byte prevDir = dirCur.get(curKey);

            for (int dIdx = 0; dIdx < DIRS_6.length; dIdx++) {
                int[] d = DIRS_6[dIdx];
                int nx = cx + d[0];
                int ny = cy + d[1];
                int nz = cz + d[2];
                if (nx < minX || nx > maxX || ny < minY || ny > maxY || nz < minZ || nz > maxZ) continue;

                long nextKey = BlockPos.asLong(nx, ny, nz);
                int minPossibleStep = (d[1] != 0) ? 11 : 10;
                if (prevDir != -1 && prevDir != dIdx) {
                    minPossibleStep += TURN_PENALTY;
                }
                if (curG + minPossibleStep >= gCur.get(nextKey)) continue;

                double sy = standCache.get(nextKey);
                if (Double.isNaN(sy)) {
                    if (nextKey == startKey) {
                        sy = from.y;
                    } else if (nextKey == goalKey) {
                        sy = to.y;
                    } else {
                        sy = getStandableY(level, nx, ny, nz, false, cursor);
                        if (Double.isNaN(sy)) {
                            standCache.put(nextKey, Double.NEGATIVE_INFINITY);
                            continue;
                        }
                    }
                    standCache.put(nextKey, sy);
                } else if (sy == Double.NEGATIVE_INFINITY) {
                    continue;
                }

                int stepCost;
                if (d[1] != 0) {
                    stepCost = 11;
                } else {
                    boolean floorBelow = hasSolidFloor(level, nx + 0.5, sy, nz + 0.5);
                    stepCost = floorBelow ? 10 : 22;
                }
                if (prevDir != -1 && prevDir != dIdx) {
                    stepCost += TURN_PENALTY;
                }
                int ng = curG + stepCost;
                if (ng >= gCur.get(nextKey)) continue;

                gCur.put(nextKey, ng);
                parentCur.put(nextKey, curKey);
                dirCur.put(nextKey, (byte) dIdx);

                if (gOther.get(nextKey) != Integer.MAX_VALUE) {
                    meetKey = nextKey;
                    break;
                }

                int h = (((Math.abs(nx - targetX) + Math.abs(nz - targetZ)) * 10 + Math.abs(ny - targetY) * 11) * 5) / 4;
                openCur.push(nextKey, ng, ng + h);
            }
            if (meetKey != Long.MIN_VALUE) break;
        }

        List<Vec3> result;
        if (meetKey == Long.MIN_VALUE) {
            result = List.of();
        } else {
            List<Vec3> raw = new ArrayList<>();
            long cur = meetKey;
            while (cur != startKey) {
                int x = BlockPos.getX(cur);
                int y = BlockPos.getY(cur);
                int z = BlockPos.getZ(cur);
                double sy = standCache.get(cur);
                if (Double.isNaN(sy) || sy == Double.NEGATIVE_INFINITY) sy = y;
                raw.add(new Vec3(x + 0.5, sy, z + 0.5));
                cur = parentF.get(cur);
            }
            Collections.reverse(raw);

            cur = parentB.get(meetKey);
            while (cur != meetKey && cur != goalKey) {
                int x = BlockPos.getX(cur);
                int y = BlockPos.getY(cur);
                int z = BlockPos.getZ(cur);
                double sy = standCache.get(cur);
                if (Double.isNaN(sy) || sy == Double.NEGATIVE_INFINITY) sy = y;
                raw.add(new Vec3(x + 0.5, sy, z + 0.5));
                long next = parentB.get(cur);
                if (next == cur) break;
                cur = next;
            }
            if (meetKey != goalKey) {
                raw.add(to);
            } else if (!raw.isEmpty()) {
                raw.set(raw.size() - 1, to);
            } else {
                raw.add(to);
            }

            List<Vec3> orthoRaw = new ArrayList<>(raw.size() + 4);
            Vec3 prev = from;
            boolean failedOrtho = false;
            for (Vec3 pt : raw) {
                boolean dY = Math.abs(pt.y - prev.y) >= 0.08;
                boolean dXZ = Math.hypot(pt.x - prev.x, pt.z - prev.z) >= 0.08;
                if (dY && dXZ) {
                    Vec3 vCorner = new Vec3(prev.x, pt.y, prev.z);
                    Vec3 hCorner = new Vec3(pt.x, prev.y, pt.z);
                    if (isPathCompletelyClear(mc, prev, vCorner) && isPathCompletelyClear(mc, vCorner, pt)) {
                        orthoRaw.add(vCorner);
                    } else if (isPathCompletelyClear(mc, prev, hCorner) && isPathCompletelyClear(mc, hCorner, pt)) {
                        orthoRaw.add(hCorner);
                    } else {
                        failedOrtho = true;
                        break;
                    }
                }
                orthoRaw.add(pt);
                prev = pt;
            }

            if (failedOrtho) {
                result = List.of();
            } else {
                List<Vec3> smoothed = new ArrayList<>();
                Vec3 curAnchor = from;
                int idx = 0;
                boolean failedSmooth = false;
                while (idx < orthoRaw.size()) {
                    int farthest = idx;
                    for (int j = orthoRaw.size() - 1; j > idx; j--) {
                        Vec3 cand = orthoRaw.get(j);
                        boolean horizOk = Math.abs(cand.y - curAnchor.y) < 0.08;
                        boolean vertOk = Math.hypot(cand.x - curAnchor.x, cand.z - curAnchor.z) < 0.08;
                        if ((horizOk || vertOk) && isPathCompletelyClear(mc, curAnchor, cand)) {
                            farthest = j;
                            break;
                        }
                    }
                    Vec3 chosen = orthoRaw.get(farthest);
                    if (!isPathCompletelyClear(mc, curAnchor, chosen)) {
                        failedSmooth = true;
                        break;
                    }
                    smoothed.add(chosen);
                    curAnchor = chosen;
                    idx = farthest + 1;
                }
                result = failedSmooth ? List.of() : List.copyOf(smoothed);
            }
        }

        CachedPathEntry slot = ws.cache[ws.cacheWriteIdx];
        ws.cacheWriteIdx = (ws.cacheWriteIdx + 1) % CACHE_SIZE;
        slot.levelIdentity = levelId;
        slot.gameTime = gameTime;
        slot.setbackSeq = epoch;
        slot.createdMs = nowMs;
        slot.qFromX = qfx; slot.qFromY = qfy; slot.qFromZ = qfz;
        slot.qToX = qtx; slot.qToY = qty; slot.qToZ = qtz;
        slot.maxRadius = maxRadius;
        slot.maxNodes = cappedMaxNodes;
        slot.waypoints = result;

        return result;
    }

    /**
     * Subdivides collision-free waypoints into per-packet steps (<= maxStep) and packs them
     * into vanilla-safe per-tick batches (<= maxPacketsPerTick, batch distSq <= 82 * packetCount).
     */
    public static List<List<Vec3>> buildTickBatches(Vec3 start, List<Vec3> waypoints, int maxPacketsPerTick, double maxStep) {
        return buildTickBatches(start, waypoints, maxPacketsPerTick, maxStep, false);
    }

    public static List<List<Vec3>> buildTickBatches(Vec3 start, List<Vec3> waypoints, int maxPacketsPerTick, double maxStep, boolean clampDownwardNoFall) {
        int cap = Math.max(1, Math.min(5, maxPacketsPerTick));
        double stepLim = Math.max(1.5, Math.min(9.6, maxStep));

        List<Vec3> packets = new ArrayList<>();
        Vec3 prev = start;
        for (Vec3 wp : waypoints) {
            double dist = prev.distanceTo(wp);
            if (dist < 0.05) continue;
            int steps = Math.max(1, Mth.ceil(dist / stepLim));
            if (clampDownwardNoFall && wp.y < prev.y - 0.05) {
                double dyAbs = prev.y - wp.y;
                int downSteps = Math.max(1, Mth.ceil(dyAbs / NO_FALL_MAX_DOWN_STEP));
                if (downSteps > steps) steps = downSteps;
            }
            for (int i = 1; i <= steps; i++) {
                double t = (double) i / steps;
                packets.add(new Vec3(
                        Mth.lerp(t, prev.x, wp.x),
                        Mth.lerp(t, prev.y, wp.y),
                        Mth.lerp(t, prev.z, wp.z)
                ));
            }
            prev = wp;
        }

        List<List<Vec3>> batches = new ArrayList<>();
        Vec3 batchOrigin = start;
        List<Vec3> curBatch = new ArrayList<>(cap);
        for (Vec3 pkt : packets) {
            int nextCount = curBatch.size() + 1;
            double totalDispSq = pkt.distanceToSqr(batchOrigin);
            double allowedSq = 94.0 * nextCount;
            if (!curBatch.isEmpty() && (nextCount > cap || totalDispSq > allowedSq)) {
                batches.add(curBatch);
                batchOrigin = curBatch.get(curBatch.size() - 1);
                curBatch = new ArrayList<>(cap);
            }
            curBatch.add(pkt);
        }
        if (!curBatch.isEmpty()) {
            batches.add(curBatch);
        }
        return batches;
    }

    /**
     * 6-neighbor orthogonal 3D A* subdivided into hops <= maxStep.
     */
    public static List<Vec3> findOrthogonalHops(Minecraft mc, Vec3 from, Vec3 to, double maxStep,
                                                int maxRadius, int maxExpandedNodes) {
        return findOrthogonalHops(mc, from, to, maxStep, maxRadius, maxExpandedNodes, false);
    }

    public static List<Vec3> findOrthogonalHops(Minecraft mc, Vec3 from, Vec3 to, double maxStep,
                                                int maxRadius, int maxExpandedNodes, boolean clampDownwardNoFall) {
        double stepLim = Math.max(1.2, Math.min(100.0, maxStep));
        List<Vec3> wps = findOrthogonalWaypoints(mc, from, to, maxRadius, maxExpandedNodes);
        if (wps.isEmpty()) return List.of();
        return subdivideHops(from, wps, stepLim, clampDownwardNoFall);
    }

    private static List<Vec3> subdivideHops(Vec3 start, List<Vec3> waypoints, double maxStep, boolean clampDownwardNoFall) {
        List<Vec3> hops = new ArrayList<>();
        Vec3 prev = start;
        for (Vec3 wp : waypoints) {
            double dist = prev.distanceTo(wp);
            if (dist < 0.08) continue;
            int count = Math.max(1, Mth.ceil(dist / maxStep));
            if (clampDownwardNoFall && wp.y < prev.y - 0.05) {
                double dyAbs = prev.y - wp.y;
                int downSteps = Math.max(1, Mth.ceil(dyAbs / NO_FALL_MAX_DOWN_STEP));
                if (downSteps > count) count = downSteps;
            }
            for (int i = 1; i <= count; i++) {
                double t = (double) i / count;
                hops.add(new Vec3(
                        Mth.lerp(t, prev.x, wp.x),
                        Mth.lerp(t, prev.y, wp.y),
                        Mth.lerp(t, prev.z, wp.z)
                ));
            }
            prev = wp;
        }
        return hops;
    }

    public static List<Vec3> reversePath(Vec3 originalStart, List<Vec3> outboundWaypoints) {
        List<Vec3> rev = new ArrayList<>(outboundWaypoints.size());
        for (int i = outboundWaypoints.size() - 2; i >= 0; i--) {
            rev.add(outboundWaypoints.get(i));
        }
        rev.add(originalStart);
        return rev;
    }
}
