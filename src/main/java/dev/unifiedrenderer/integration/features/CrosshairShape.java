package dev.unifiedrenderer.integration.features;

import java.util.ArrayList;

/**
 * The shapes as boxes of whole pixels, none of which overlap: where two did, an inverting crosshair would show the picture
 * behind it again. A line gets as many pixels as the window has, even or odd, or it could not lie exactly in the middle.
 */
public final class CrosshairShape {
    private CrosshairShape() {}

    /** Left, top, right and bottom of each box in a window of this size. */
    public static int[] boxes(String shape, int size, int thickness, int gap, int width, int height) {
        int w = like(size, width), h = like(size, height);
        double lineX = Math.min(like(thickness, width), w) / 2., lineY = Math.min(like(thickness, height), h) / 2., line = thickness * .7;
        boolean dotted = shape.endsWith("and dot");
        double hole = (dotted ? Math.max(gap, 3 * thickness) : gap) / 2., radius = size / 2.;
        Inside inside = switch (shape) {
            case "Plus", "Plus and dot" -> (x, y) -> (Math.abs(x) < lineX || Math.abs(y) < lineY) && Math.max(Math.abs(x), Math.abs(y)) > hole;
            case "Cross" -> (x, y) -> Math.abs(Math.abs(x) - Math.abs(y)) <= line && Math.max(Math.abs(x), Math.abs(y)) > hole;
            case "Arrow" -> (x, y) -> y >= 0 && Math.abs(Math.abs(x) - y) <= line;
            case "Dot" -> (x, y) -> Math.hypot(x, y) <= radius;
            case "Circle", "Circle and dot" -> (x, y) -> Math.hypot(x, y) <= radius && Math.hypot(x, y) > radius - thickness;
            case "Square" -> (x, y) -> Math.max(Math.abs(x), Math.abs(y)) > radius - thickness;
            default -> null;
        };
        if (inside == null) return new int[0];
        var boxes = new ArrayList<int[]>();
        rows(boxes, (width - w) / 2, (height - h) / 2, w, h, dotted ? (x, y) -> Math.abs(x) < lineX && Math.abs(y) < lineY || inside.at(x, y) : inside);
        // A gap as large as the crosshair would leave nothing.
        if (boxes.isEmpty() && gap > 0) return boxes(shape, size, thickness, 0, width, height);
        var result = new int[boxes.size() * 4];
        for (int i = 0; i < boxes.size(); i++) System.arraycopy(boxes.get(i), 0, result, i * 4, 4);
        return result;
    }

    private static int like(int length, int window) { return Math.max(length + (length + window & 1), 1); }

    private interface Inside { boolean at(double x, double y); }

    /** Each stretch of a row that belongs to the shape; equal ones below each other become one box. */
    private static void rows(ArrayList<int[]> boxes, int x, int y, int w, int h, Inside inside) {
        var open = new ArrayList<int[]>();
        for (int row = 0; row < h; row++) {
            var now = new ArrayList<int[]>();
            for (int from = 0; from < w; from++) {
                if (!inside.at(from + .5 - w / 2., row + .5 - h / 2.)) continue;
                int to = from + 1;
                while (to < w && inside.at(to + .5 - w / 2., row + .5 - h / 2.)) to++;
                int left = x + from, right = x + to, bottom = y + row;
                var above = open.stream().filter(box -> box[0] == left && box[2] == right && box[3] == bottom).findFirst();
                if (above.isPresent()) {
                    above.get()[3]++;
                    now.add(above.get());
                } else {
                    var box = new int[]{left, bottom, right, bottom + 1};
                    boxes.add(box);
                    now.add(box);
                }
                from = to;
            }
            open = now;
        }
    }
}
