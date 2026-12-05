package io.rikka.genshinresolution;

import java.util.ArrayList;
import java.util.List;

final class ResolutionPresets {
    record Preset(int width, int height, boolean isNative) {}

    private static final int[] ANCHORS = {
            540, 600, 720, 840, 900, 960, 1080, 1200, 1260, 1440, 1568, 1600, 1680, 1800, 1920, 2048, 2160, 2560
    };

    private static int even(double value) {
        return Math.max(2, (int) (Math.round(value / 2.0) * 2L));
    }

    static List<Preset> forScreen(int screenWidth, int screenHeight, boolean backbuffer) {
        int sw = Math.max(screenWidth, screenHeight);
        int sh = Math.min(screenWidth, screenHeight);
        List<Preset> result = new ArrayList<>();
        if (sw <= 0 || sh <= 0) return result;

        double aspect = (double) sw / sh;
        double rawFloor;
        if (!backbuffer) {
            if (sh <= 1150) {
                rawFloor = 720.0;
            } else {
                rawFloor = Math.min(Math.sqrt(1360800.0 / aspect), 960.0);
                if (aspect > 1.58) rawFloor = Math.min(rawFloor, 840.0);
            }
        } else {
            rawFloor = Math.sqrt(2073600.0 / aspect);
            if (aspect > 1.58) rawFloor = Math.min(rawFloor, 1080.0);
        }

        double maxNonNative = sh * 0.91;
        List<Integer> validAnchors = new ArrayList<>();
        for (int anchor : ANCHORS) {
            if (anchor <= maxNonNative) validAnchors.add(anchor);
        }
        if (validAnchors.isEmpty()) {
            result.add(new Preset(sw, sh, true));
            return result;
        }

        int floorH = closest(validAnchors, rawFloor);
        double span = (double) sh / floorH;
        int total = span >= 2.05 ? 5
                : span >= 1.50 ? 4
                : span >= 1.22 ? 3
                : span >= 1.08 ? 2 : 1;

        List<Integer> heights = new ArrayList<>();
        heights.add(floorH);
        if (total >= 3) {
            for (int i = 1; i < total - 1; i++) {
                double target = floorH + (sh - floorH) * ((double) i / (total - 1));
                int prev = heights.get(heights.size() - 1);
                List<Integer> candidates = new ArrayList<>();
                for (int anchor : validAnchors) {
                    if (anchor > prev + sh * 0.06 && anchor < maxNonNative) candidates.add(anchor);
                }
                if (!candidates.isEmpty()) heights.add(closest(candidates, target));
            }
        }

        for (int h : heights) {
            if (h < sh * 0.94) result.add(new Preset(even(h * aspect), h, false));
        }
        result.add(new Preset(sw, sh, true));
        return result;
    }

    private static int closest(List<Integer> values, double target) {
        int best = values.get(0);
        double bestDiff = Math.abs(best - target);
        for (int i = 1; i < values.size(); i++) {
            int candidate = values.get(i);
            double diff = Math.abs(candidate - target);
            if (diff < bestDiff) {
                best = candidate;
                bestDiff = diff;
            }
        }
        return best;
    }
}
