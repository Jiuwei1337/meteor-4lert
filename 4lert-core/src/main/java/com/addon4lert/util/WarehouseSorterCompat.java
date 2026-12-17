package com.addon4lert.util;

import java.lang.reflect.Method;

/**
 * Optional zero-dependency bridge to the standalone {@code warehouse_sorter.jar} mod.
 * Allows Baritone+ timer and PacketMine to yield cleanly when AutoWarehouseSorter is running.
 */
public final class WarehouseSorterCompat {
    private static boolean resolved = false;
    private static Method isSorterActiveMethod = null;

    private WarehouseSorterCompat() {}

    public static boolean isSorterActive() {
        if (!resolved) {
            resolved = true;
            try {
                Class<?> cls = Class.forName("com.warehousesorter.util.WarehouseTimerController");
                isSorterActiveMethod = cls.getMethod("isSorterActive");
            } catch (Throwable ignored) {
                isSorterActiveMethod = null;
            }
        }
        if (isSorterActiveMethod == null) return false;
        try {
            return Boolean.TRUE.equals(isSorterActiveMethod.invoke(null));
        } catch (Throwable ignored) {
            return false;
        }
    }
}
