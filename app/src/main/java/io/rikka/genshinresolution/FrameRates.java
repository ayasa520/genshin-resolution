package io.rikka.genshinresolution;

import java.util.Arrays;

/** The two conditional Android targetFrameRate profiles in the 7.3 performance block. */
final class FrameRates {
    static final int BEFORE_FIRST = 10172, SECOND = 61534, LENGTH = 282;
    static final int START = 24033, END = 28014, REFERENCES_END = 35747;
    static final String ENABLE = "android-fps-7.3.layout", DISABLE = "android-fps-7.3-default.layout";

    // The UI and the value dictionary select their profiles by the same condition.
    // Shorter keys ("high" and "default45") free 9 and 4 bytes for a fifth entry.
    // The condition, default profile and existing indices stay intact.
    private static final int[] UI = {0x8f,0x92,0xe3,0xdb,0x17,0x53,0x04,0x10,0x8c,0x8e,0xc4,0xdf,0x17,0x5e,0xfd};
    private static final int[] HIGH = {0x86,0x92,0xe6,0xd6,0x1d,0x59};
    private static final int[] TARGET = {0x6d,0x49,0xc5,0xd8,0x75,0x0f,0x62,0x5a,0x65,0x16,0xe6,0xc4,0x75,0x00,0x6b};
    private static final int[] EXTRA = {0x69,0x49,0xc4,0xd3,0x72,0x0c,0x7b,0x53,0x25,0x17,0x95};
    private static final int[] COST_5 = {0xce,0x8f,0xd4,0x07};
    private static final int[] LABEL_120 = {0xf4,0x10,0x3a,0x21,0x84};
    private static final int[] FPS_120 = {0xc7,0x6c,0x09,0x86};

    private static boolean at(int[] data, int offset, int... expected) {
        return Arrays.equals(data, offset, offset + expected.length, expected, 0, expected.length);
    }

    // Return the option's presence, independently of the player's selected frame rate.
    // Unknown tables can still be used for resolution changes.
    static Boolean detect(int[] data, int start) {
        int second = start + SECOND;
        if (start < 0 || second + LENGTH > data.length ||
                !Arrays.equals(data, start, start + LENGTH, data, second, second + LENGTH)) return null;
        boolean on = at(data, start + 84, HIGH);
        int cost = start + (on ? 124 : 133), labels = start + (on ? 148 : 153);
        int values = start + (on ? 258 : 262);
        if (!at(data, start + 84, on ? HIGH : UI) || !at(data, start + 213, on ? EXTRA : TARGET)
                || !at(data, cost, on ? 0x6b : 0x6a, 0x5f, 0xe6, 0xe6)
                || !at(data, labels, on ? 0xde : 0xdd, 0x13, 0xaf, 0x74)
                || !at(data, values, on ? 0xcb : 0xca, 0x27, 0x77, 0x0e)
                || !Arrays.equals(data, start + 72, start + 84, data, labels + 4, labels + 16)
                || !at(data, labels + 16, 0xf5, 0x10, 0x3d, 0x24)) return null;
        int[] rates = {24, 30, 60, 45};
        for (int i = 0; i < rates.length; i++) {
            int bits = Float.floatToIntBits(rates[i]) ^ 0xc4f96cc7;
            if (PerfTable.word(data, values + 4 + i * 4) != bits) return null;
        }
        if (on && (!at(data, cost + 20, COST_5) || !at(data, labels + 20, LABEL_120)
                || !at(data, values + 20, FPS_120))) return null;
        return on;
    }

    static void change(int[] data, int start, boolean enable) {
        // Keep both profiles the same size so other serialized fields never move.
        int[] src = Arrays.copyOfRange(data, start, start + LENGTH);
        int[] ui = enable ? HIGH : UI, target = enable ? EXTRA : TARGET;
        System.arraycopy(ui, 0, data, start + 84, ui.length);
        System.arraycopy(src, enable ? 99 : 90, data, start + (enable ? 90 : 99), 54);
        data[start + (enable ? 124 : 133)] = enable ? 0x6b : 0x6a;
        System.arraycopy(src, enable ? 153 : 148, data, start + (enable ? 148 : 153), 20);
        data[start + (enable ? 148 : 153)] = enable ? 0xde : 0xdd;
        System.arraycopy(target, 0, data, start + 213, target.length);
        System.arraycopy(src, enable ? 228 : 224, data, start + (enable ? 224 : 228), 54);
        data[start + (enable ? 258 : 262)] = enable ? 0xcb : 0xca;
        if (enable) {
            System.arraycopy(COST_5, 0, data, start + 144, COST_5.length);
            System.arraycopy(LABEL_120, 0, data, start + 168, LABEL_120.length);
            System.arraycopy(FPS_120, 0, data, start + 278, FPS_120.length);
        }
        System.arraycopy(data, start, data, start + SECOND, LENGTH);
    }

    // Later LZ4 matches also use these strings and floats as their dictionary.
    // Work in decoded coordinates since the token offsets differ across releases.
    static int shift(int source, boolean enable) {
        if (source >= (enable ? 99 : 90) && source < (enable ? 133 : 124)) return enable ? 9 : -9;
        if (source >= (enable ? 157 : 152) && source < (enable ? 173 : 168)) return enable ? 5 : -5;
        if (source >= (enable ? 228 : 224) && source < (enable ? 281 : 277)) return enable ? 4 : -4;
        return 0;
    }
}
