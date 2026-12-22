package sample.fabric.util;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.Vec3;

public final class Rays {
    private Rays() {}

    /** Walks the voxel grid along the ray (Amanatides and Woo). */
    public static BlockPos firstSolid(BlockGetter level, Vec3 from, Vec3 direction, double range) {
        Vec3 d = direction.normalize();
        int x = floor(from.x), y = floor(from.y), z = floor(from.z);
        int sx = d.x > 0 ? 1 : -1, sy = d.y > 0 ? 1 : -1, sz = d.z > 0 ? 1 : -1;
        double tx = next(from.x, d.x, x, sx), ty = next(from.y, d.y, y, sy), tz = next(from.z, d.z, z, sz);
        double dx = Math.abs(1 / d.x), dy = Math.abs(1 / d.y), dz = Math.abs(1 / d.z);
        for (double t = 0; t <= range; ) {
            BlockPos p = new BlockPos(x, y, z);
            if (!level.getBlockState(p).isAir()) return p;
            if (tx < ty && tx < tz) {
                x += sx;
                t = tx;
                tx += dx;
            } else if (ty < tz) {
                y += sy;
                t = ty;
                ty += dy;
            } else {
                z += sz;
                t = tz;
                tz += dz;
            }
        }
        return null;
    }

    private static double next(double at, double d, int cell, int step) {
        return d == 0 ? Double.POSITIVE_INFINITY : (cell + (step > 0 ? 1 : 0) - at) / d;
    }

    private static int floor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }
}
