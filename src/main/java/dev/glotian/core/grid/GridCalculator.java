package dev.glotian.core.grid;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class GridCalculator {

    public record Box(String shardId, double minX, double maxX, double minZ, double maxZ) {
    }

    private GridCalculator() {
    }

    public static List<Box> squareLayout(double size, int across) {
        double edge = -size * across / 2.0;
        List<Box> boxes = new ArrayList<>(across * across);
        for (int row = 0; row < across; row++) {
            for (int column = 0; column < across; column++) {
                double minX = edge + column * size;
                double minZ = edge + row * size;
                boxes.add(new Box("shard-" + (row * across + column + 1), minX, minX + size, minZ, minZ + size));
            }
        }
        return boxes;
    }

    public static String toYaml(List<Box> boxes, double netherRatio) {
        StringBuilder out = new StringBuilder("grid:\n  auto-scale-nether: true\n  nether-ratio: "
                + netherRatio + "\n  worlds:\n");
        append(out, "world", boxes, 1.0);
        append(out, "world_nether", boxes, netherRatio);
        append(out, "world_the_end", boxes, 1.0);
        return out.toString();
    }

    private static void append(StringBuilder out, String world, List<Box> boxes, double divide) {
        out.append("    ").append(world).append(":\n");
        for (Box box : boxes) {
            out.append("      ").append(box.shardId()).append(":\n")
                    .append(String.format(Locale.ROOT,
                            "        minX: %.1f%n        maxX: %.1f%n        minZ: %.1f%n        maxZ: %.1f%n",
                            box.minX() / divide, box.maxX() / divide, box.minZ() / divide, box.maxZ() / divide));
        }
    }
}
