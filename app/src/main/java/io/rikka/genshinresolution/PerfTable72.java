package io.rikka.genshinresolution;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

/** Pixel tables in the 7.2 AndroidPerf resource. Offsets refer to the decoded LZ4 block. */
final class PerfTable72 {
    static final String PATH = "AssetBundles/blocks/00/24230448.blk";
    private static final int BLOCK = 131072, MASK = 0xd2bd1d2e, ROW = 0xd6511d25;
    private static final int[] FOURTH = {1440, 0, 0, 0, 1620, 1520, 1620, 1520, 1620};
    private static final int[] DEFAULT_W = {1620, 1620, 1520, 1440, 1620, 1520, 1920, 1920, 1920};
    private static final int[] DEFAULT_H = {840, 840, 840, 720, 840, 840, 1080, 1080, 1080};

    record Profile(long archive, long offset, int packet, int tokenStart, int rawStart,
                   int[] top, String resizeLayout, String defaultLayout) {
        static Profile forArchive(long length) throws IOException {
            if (length == GLOBAL.archive) return GLOBAL;
            if (length == CN.archive) return CN;
            throw new IOException("游戏资源版本不匹配");
        }

        static Profile forPacket(int length) throws IOException {
            if (length == GLOBAL.packet) return GLOBAL;
            if (length == CN.packet) return CN;
            throw formatError();
        }
    }

    // First complete token after the archive-specific 128-byte encrypted prefix.
    static final Profile GLOBAL = new Profile(
            139142563L, 26248812L, 39030, 130, 138,
            new int[]{75130, 75585, 75994, 76141, 76367, 76548, 76996, 77164, 77524},
            "android-perf-7.2.layout", "android-perf-7.2-default.layout"
    );

    static final Profile CN = new Profile(
            139134667L, 26252414L, 38271, 128, 131,
            new int[]{73162, 73617, 74026, 74173, 74399, 74580, 75028, 75196, 75556},
            "android-perf-7.2-cn.layout", "android-perf-7.2-cn-default.layout"
    );

    private final Profile profile;
    private final byte[] packet;
    private final int[] raw;

    PerfTable72(Profile profile, byte[] packet) throws IOException {
        this.profile = profile;
        this.packet = packet;
        raw = decode(profile, packet);
        for (int i = 0; i < profile.top.length; i++) {
            int first = profile.top[i] - 20 * (FOURTH[i] == 0 ? 3 : 4);
            checkRow(first, 972, 540);
            checkRow(first + 20, 1080, 540);
            checkRow(first + 40, 1280, 640);
            if (FOURTH[i] != 0) checkRow(first + 60, FOURTH[i], FOURTH[i] == 1440 ? 720 : 840);
            int offset = profile.top[i];
            checkRow(offset, pixels(offset), pixels(offset + 4));
            if (word(raw, offset + 16) == ROW) throw formatError();
        }
    }

    private static IOException formatError() {
        return new IOException("游戏资源与支持的 7.2 分辨率表不匹配");
    }

    private static int word(int[] data, int at) {
        return data[at] | data[at + 1] << 8 | data[at + 2] << 16 | data[at + 3] << 24;
    }

    private int pixels(int at) throws IOException {
        float value = Float.intBitsToFloat(word(raw, at) ^ MASK);
        if (!(value >= 1 && value <= (1 << 24)) || value != (int) value) throw formatError();
        return (int) value;
    }

    private void checkRow(int at, int w, int h) throws IOException {
        if (word(raw, at - 4) != ROW || pixels(at) != w || pixels(at + 4) != h
                || pixels(at + 8) != w || pixels(at + 12) != h) throw formatError();
    }

    Set<String> sizes() throws IOException {
        Set<String> result = new LinkedHashSet<>();
        for (int at : profile.top) result.add(pixels(at) + " × " + pixels(at + 4));
        return result;
    }

    boolean isDefault() throws IOException {
        for (int i = 0; i < profile.top.length; i++)
            if (pixels(profile.top[i]) != DEFAULT_W[i] || pixels(profile.top[i] + 4) != DEFAULT_H[i]) return false;
        return true;
    }

    byte[] defaults(byte[] layout) throws IOException {
        return update(DEFAULT_W, DEFAULT_H, layout);
    }

    boolean matchesOutsideTable(PerfTable72 other) {
        if (profile != other.profile) return false;
        if (!Arrays.equals(Arrays.copyOf(packet, profile.tokenStart), Arrays.copyOf(other.packet, profile.tokenStart)))
            return false;
        int previous = 0;
        for (int at : profile.top) {
            if (!Arrays.equals(raw, previous, at, other.raw, previous, at)) return false;
            previous = at + 16;
        }
        return Arrays.equals(raw, previous, BLOCK, other.raw, previous, BLOCK);
    }

    byte[] resize(int width, int height, byte[] layout) throws IOException {
        if (width < 1 || height < 1 || Math.max(width, height) > (1 << 24))
            throw new IOException("宽高须为 1 至 16777216 之间的整数");
        int[] widths = new int[profile.top.length], heights = new int[profile.top.length];
        Arrays.fill(widths, width);
        Arrays.fill(heights, height);
        return update(widths, heights, layout);
    }

    private byte[] update(int[] widths, int[] heights, byte[] layout) throws IOException {
        int[] result = raw.clone();
        for (int i = 0; i < profile.top.length; i++) {
            int at = profile.top[i];
            putPixels(result, at, widths[i]);
            putPixels(result, at + 4, heights[i]);
            putPixels(result, at + 8, widths[i]);
            putPixels(result, at + 12, heights[i]);
        }
        if (Arrays.equals(result, raw)) return packet;
        // Layout contains only LZ4 commands. Every literal comes from the installed game.
        byte[] out = packet.clone();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(layout))) {
            int encoded = in.readInt(), decoded = in.readInt();
            if (encoded < profile.tokenStart || encoded >= profile.packet
                    || decoded < profile.rawStart || decoded >= profile.top[0]) throw formatError();
            while (in.available() > 0) {
                int token = in.readUnsignedByte();
                out[encoded++] = (byte) token;
                int count = token >>> 4;
                if (count == 15) {
                    int n;
                    do { n = in.readUnsignedByte(); out[encoded++] = (byte) n; count += n; } while (n == 255);
                }
                for (int i = 0; i < count; i++) {
                    int value = result[decoded++];
                    if (value < 0) throw formatError();
                    out[encoded++] = (byte) value;
                }
                if (in.available() == 0) break;
                out[encoded++] = in.readByte();
                out[encoded++] = in.readByte();
                int match = (token & 15) + 4;
                if (match == 19) {
                    int n;
                    do { n = in.readUnsignedByte(); out[encoded++] = (byte) n; match += n; } while (n == 255);
                }
                decoded += match;
            }
            if (decoded != BLOCK || encoded != profile.packet) throw formatError();
            if (!Arrays.equals(result, decode(profile, out)))
                throw new IOException("当前资源的压缩布局与已支持的配置不同，未写入游戏文件");
        } catch (IndexOutOfBoundsException badLayout) { throw formatError(); }
        return out;
    }

    private static void putPixels(int[] values, int at, int pixels) {
        int bits = Float.floatToRawIntBits(pixels) ^ MASK;
        for (int i = 0; i < 4; i++) values[at + i] = (bits >>> (i * 8)) & 255;
    }

    private static int[] decode(Profile profile, byte[] encoded) throws IOException {
        if (encoded.length != profile.packet) throw formatError();
        int[] out = new int[BLOCK];
        for (int i = 0; i < profile.rawStart; i++) out[i] = -i - 1;
        int pos = profile.tokenStart, end = profile.rawStart;
        try {
            while (pos < encoded.length) {
                int token = encoded[pos++] & 255;
                int literals = token >>> 4;
                if (literals == 15) {
                    int n;
                    do { n = encoded[pos++] & 255; literals += n; } while (n == 255);
                }
                for (int i = 0; i < literals; i++) out[end++] = encoded[pos++] & 255;
                if (pos == encoded.length) break;
                int distance = (encoded[pos++] & 255) | (encoded[pos++] & 255) << 8;
                if (distance == 0 || distance > end) throw formatError();
                int length = (token & 15) + 4;
                if (length == 19) {
                    int n;
                    do { n = encoded[pos++] & 255; length += n; } while (n == 255);
                }
                for (int i = 0; i < length; i++) { out[end] = out[end - distance]; end++; }
            }
        } catch (IndexOutOfBoundsException invalid) { throw formatError(); }
        if (end != BLOCK) throw formatError();
        return out;
    }
}
