package com.addon4lert.util;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SafePathFinderTest {

    @Test
    void buildTickBatchesRespectsStepLimitAndVanillaDisplacementBudget() {
        Vec3 start = new Vec3(0.5, 64.0, 0.5);
        List<Vec3> waypoints = List.of(
                new Vec3(0.5, 76.0, 0.5),   // pure vertical +12
                new Vec3(30.5, 76.0, 0.5),  // pure horizontal +30 X
                new Vec3(30.5, 76.0, -15.5) // pure horizontal -16 Z
        );

        List<List<Vec3>> batches = SafePathFinder.buildTickBatches(start, waypoints, 4, 8.0, false);
        assertFalse(batches.isEmpty());

        Vec3 prev = start;
        for (List<Vec3> batch : batches) {
            assertTrue(batch.size() >= 1 && batch.size() <= 4, "Batch size out of bounds: " + batch.size());
            Vec3 batchOrigin = prev;
            for (int i = 0; i < batch.size(); i++) {
                Vec3 pt = batch.get(i);
                assertTrue(prev.distanceTo(pt) <= 8.0 + 1e-6, "Hop exceeded maxStep: " + prev.distanceTo(pt));
                // Check strict orthogonal segment (pure Y or pure XZ, never 3D diagonal)
                double dy = Math.abs(pt.y - prev.y);
                double dh = Math.hypot(pt.x - prev.x, pt.z - prev.z);
                assertFalse(dy > 1e-4 && dh > 1e-4, "Unexpected 3D diagonal step from " + prev + " to " + pt);
                prev = pt;
            }
            double totalDispSq = prev.distanceToSqr(batchOrigin);
            assertTrue(totalDispSq <= 94.0 * batch.size() + 1e-6,
                    "Batch exceeded vanilla displacement budget: " + totalDispSq);
        }
        assertEquals(0.0, prev.distanceTo(waypoints.get(waypoints.size() - 1)), 1e-6);
    }

    @Test
    void buildTickBatchesClampsDownwardNoFallSteps() {
        Vec3 start = new Vec3(10.5, 100.0, 10.5);
        List<Vec3> waypoints = List.of(new Vec3(10.5, 80.0, 10.5)); // 20-block vertical drop

        List<List<Vec3>> batches = SafePathFinder.buildTickBatches(start, waypoints, 5, 9.0, true);
        Vec3 prev = start;
        for (List<Vec3> batch : batches) {
            for (Vec3 pt : batch) {
                double drop = prev.y - pt.y;
                assertTrue(drop <= SafePathFinder.NO_FALL_MAX_DOWN_STEP + 1e-6,
                        "Downward step exceeded NO_FALL_MAX_DOWN_STEP: " + drop);
                prev = pt;
            }
        }
        assertEquals(80.0, prev.y, 1e-6);
    }

    @Test
    void reversePathReturnsExactInverseEndingAtOrigin() {
        Vec3 origin = new Vec3(0.0, 64.0, 0.0);
        List<Vec3> outbound = List.of(
                new Vec3(0.0, 70.0, 0.0),
                new Vec3(8.0, 70.0, 0.0),
                new Vec3(8.0, 70.0, 8.0)
        );
        List<Vec3> reversed = SafePathFinder.reversePath(origin, outbound);
        assertEquals(List.of(
                new Vec3(8.0, 70.0, 0.0),
                new Vec3(0.0, 70.0, 0.0),
                origin
        ), reversed);
    }
}
