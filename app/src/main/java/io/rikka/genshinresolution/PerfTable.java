package io.rikka.genshinresolution;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

/** 7.3 AndroidPerf. Only the LZ4 sequences between two common token boundaries are replaced. */
final class PerfTable {
    static final String PATH = "AssetBundles/blocks/00/24230448.blk";
    static final String RESIZE = "android-perf-7.3.layout", DEFAULT = "android-perf-7.3-default.layout";
    static final int EDIT_BYTES = FrameRates.REFERENCES_END - FrameRates.START;
    static final int RESIZE_BYTES = 6619;
    private static final int BLOCK = 131072, DICTIONARY = 65535;
    private static final int BIAS = 0x4a596539, ROW = 0x8100af9d;
    // The first two lower grades are invariant, including after applying a custom size.
    private static final byte[] ANCHOR = {
            0x39, 0x65, (byte) 0xcc, (byte) 0x8e, 0x39, 0x65, 0x60, (byte) 0x8e,
            8, 0, 2, 20, 0, 19, (byte) 0xe0, 20, 0, 23, (byte) 0xe0, 20, 0
    };
    // Start decoding at a complete token before the table, leaving the opaque prefix intact.
    private static final int HISTORY = 28113, EDIT_START = HISTORY + 33;
    static final int RESIZE_OFFSET = EDIT_START - FrameRates.START;
    private static final int[] FOURTH = {1440, 0, 0, 0, 1620, 1520, 1620, 1520, 1620};
    private static final int[] DEFAULT_W = {1620, 1620, 1520, 1440, 1620, 1520, 1920, 1920, 1920};
    private static final int[] DEFAULT_H = {840, 840, 840, 720, 840, 840, 1080, 1080, 1080};
    // Offsets relative to the first highest grade. The second copy shares LZ4 references.
    private static final int[] ROWS = {0, 469, 894, 1041, 1267, 1448, 1910, 2078, 2471,
            61534, 61871, 62355, 62502, 62702, 62895, 63199, 63512, 63790};

    final long offset;
    final Boolean fps120;
    private final byte[] window;
    private final int[] raw;
    private final int first;

    static PerfTable open(File file) throws IOException {
        if (!file.isFile()) throw new IOException("未找到 7.3 游戏资源，请先在游戏中下载数据");
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long start = locate(input) - HISTORY;
            if (start < 0 || start + FrameRates.REFERENCES_END > input.length()) throw formatError();
            byte[] window = new byte[(int) Math.min(BLOCK, input.length() - start)];
            input.seek(start);
            input.readFully(window);
            return new PerfTable(start + FrameRates.START, window);
        }
    }

    // Search in bounded chunks. A hot update can move the stream, change the archive
    // length and change the end of the block without touching the rendering settings.
    private static long locate(RandomAccessFile input) throws IOException {
        int[] skip = new int[256];
        Arrays.fill(skip, ANCHOR.length);
        int last = ANCHOR.length - 1;
        for (int i = 0; i < last; i++) skip[ANCHOR[i] & 255] = last - i;
        byte[] buf = new byte[256 * 1024];
        long found = -1;
        int kept = 0;
        for (int n; (n = input.read(buf, kept, buf.length - kept)) > 0;) {
            int length = kept + n;
            for (int i = last; i < length; i += skip[buf[i] & 255]) {
                if (buf[i] == ANCHOR[last] && Arrays.equals(buf, i - last, i + 1, ANCHOR, 0, ANCHOR.length)) {
                    if (found >= 0) throw new IOException("游戏资源中存在多份候选分辨率表，未写入");
                    found = input.getFilePointer() - length + i - last;
                }
            }
            kept = Math.min(last, length);
            System.arraycopy(buf, length - kept, buf, 0, kept);
        }
        if (found < 0) throw formatError();
        return found;
    }

    private PerfTable(long offset, byte[] window) throws IOException {
        this(offset, window, 0, false);
    }

    private PerfTable(long offset, byte[] window, int relocateUntil, boolean enable) throws IOException {
        this.offset = offset;
        this.window = window;
        Decoded decoded = decode(window, relocateUntil, enable);
        raw = decoded.values;
        first = decoded.first;
        fps120 = FrameRates.detect(raw, first - FrameRates.BEFORE_FIRST);
        for (int i = 0; i < ROWS.length; i++) {
            int fourth = FOURTH[i % FOURTH.length];
            int at = first + ROWS[i];
            int lower = at - 20 * (fourth == 0 ? 3 : 4);
            checkRow(lower, 972, 540);
            checkRow(lower + 20, 1080, 540);
            checkRow(lower + 40, 1280, 640);
            if (fourth != 0) checkRow(lower + 60, fourth, fourth == 1440 ? 720 : 840);
            checkRow(at, pixels(at), pixels(at + 4));
            if (word(raw, at + 16) == ROW) throw formatError();
            if (i >= FOURTH.length) {
                int other = first + ROWS[i - FOURTH.length];
                if (!Arrays.equals(raw, at, at + 16, raw, other, other + 16)) throw formatError();
            }
        }
        // The helper changes all groups together. An unfamiliar mix of values
        // may be a new set of official defaults, which we cannot safely restore.
        if (!isDefault() && sizes().size() != 1) throw formatError();
    }

    byte[] packet() {
        return Arrays.copyOfRange(window, FrameRates.START, FrameRates.REFERENCES_END);
    }

    PerfTable withPacket(byte[] bytes) throws IOException {
        if (bytes.length != EDIT_BYTES) throw formatError();
        byte[] copy = window.clone();
        System.arraycopy(bytes, 0, copy, FrameRates.START, EDIT_BYTES);
        return new PerfTable(offset, copy);
    }

    private static IOException formatError() {
        return new IOException("游戏资源与支持的 7.3 分辨率表不匹配");
    }

    static int word(int[] data, int at) {
        return data[at] | data[at + 1] << 8 | data[at + 2] << 16 | data[at + 3] << 24;
    }

    private int pixels(int at) throws IOException {
        float value = Float.intBitsToFloat(word(raw, at) - BIAS);
        if (!(value >= 1 && value <= (1 << 24)) || value != (int) value) throw formatError();
        return (int) value;
    }

    private void checkRow(int at, int w, int h) throws IOException {
        if (word(raw, at - 4) != ROW || pixels(at) != w || pixels(at + 4) != h
                || pixels(at + 8) != w || pixels(at + 12) != h) throw formatError();
    }

    Set<String> sizes() throws IOException {
        Set<String> result = new LinkedHashSet<>();
        for (int row : ROWS) result.add(pixels(first + row) + " × " + pixels(first + row + 4));
        return result;
    }

    boolean isDefault() throws IOException {
        for (int i = 0; i < DEFAULT_W.length; i++) {
            int at = first + ROWS[i];
            if (pixels(at) != DEFAULT_W[i] || pixels(at + 4) != DEFAULT_H[i]) return false;
        }
        return true;
    }

    PerfTable defaults(byte[] layout) throws IOException {
        return update(DEFAULT_W, DEFAULT_H, layout);
    }

    boolean matchesOutsideTable(PerfTable other) {
        if (offset != other.offset || first != other.first || raw.length != other.raw.length) return false;
        int[] expected = raw;
        if (fps120 != other.fps120) {
            if (fps120 == null || other.fps120 == null) return false;
            expected = raw.clone();
            FrameRates.change(expected, first - FrameRates.BEFORE_FIRST, other.fps120);
        }
        int previous = 0;
        for (int row : ROWS) {
            int at = first + row;
            if (!Arrays.equals(expected, previous, at, other.raw, previous, at)) return false;
            previous = at + 16;
        }
        return Arrays.equals(expected, previous, raw.length, other.raw, previous, raw.length);
    }

    PerfTable resize(int width, int height, byte[] layout) throws IOException {
        if (width < 1 || height < 1 || Math.max(width, height) > (1 << 24))
            throw new IOException("宽高须为 1 至 16777216 之间的整数");
        return update(new int[]{width}, new int[]{height}, layout);
    }

    private PerfTable update(int[] widths, int[] heights, byte[] layout) throws IOException {
        int[] result = raw.clone();
        for (int i = 0; i < ROWS.length; i++) {
            int at = first + ROWS[i], group = i % widths.length;
            putPixels(result, at, widths[group]);
            putPixels(result, at + 4, heights[group]);
            putPixels(result, at + 8, widths[group]);
            putPixels(result, at + 12, heights[group]);
        }
        if (Arrays.equals(result, raw)) return this;
        byte[] copy = window.clone();
        encode(layout, result, copy, EDIT_START, RESIZE_BYTES, first - 18, first + 30525);
        // The resolution layouts reference the stock frame-rate table.
        int relocateUntil = Boolean.TRUE.equals(fps120) ? EDIT_START + RESIZE_BYTES : 0;
        return verified(copy, result, relocateUntil, true);
    }

    PerfTable frameRate(boolean enable, byte[] layout) throws IOException {
        if (fps120 == null) throw new IOException("未识别当前帧率表，未写入游戏文件");
        if (enable == fps120) return this;
        int[] result = raw.clone();
        int start = first - FrameRates.BEFORE_FIRST;
        FrameRates.change(result, start, enable);
        byte[] copy = window.clone();
        encode(layout, result, copy, FrameRates.START, FrameRates.END - FrameRates.START,
                start + 67, start + 9755);
        return verified(copy, result, FrameRates.REFERENCES_END, enable);
    }

    private PerfTable verified(byte[] copy, int[] result, int relocateUntil, boolean enable) throws IOException {
        PerfTable edited = new PerfTable(offset, copy, relocateUntil, enable);
        if (!Arrays.equals(result, edited.raw))
            throw new IOException("当前资源的压缩布局与已支持的配置不同，未写入游戏文件");
        return edited;
    }

    private static void encode(byte[] layout, int[] result, byte[] out, int start, int length,
                               int decoded, int expectedEnd) throws IOException {
        // The layout carries commands only. Leave the installed tail in place, even
        // when a hot update changes its length and the final LZ4 match.
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(layout))) {
            int encoded = start;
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
                out[encoded++] = in.readByte();
                out[encoded++] = in.readByte();
                int match = (token & 15) + 4;
                if (match == 19) {
                    int n;
                    do { n = in.readUnsignedByte(); out[encoded++] = (byte) n; match += n; } while (n == 255);
                }
                decoded += match;
            }
            if (encoded != start + length || decoded != expectedEnd) throw formatError();
        } catch (IndexOutOfBoundsException badLayout) { throw formatError(); }
    }

    private static void putPixels(int[] values, int at, int pixels) {
        int bits = Float.floatToRawIntBits(pixels) + BIAS;
        for (int i = 0; i < 4; i++) values[at + i] = (bits >>> (i * 8)) & 255;
    }

    private record Decoded(int[] values, int first) {}

    private static Decoded decode(byte[] encoded, int relocateUntil, boolean enable) throws IOException {
        // Distinct negative values stand for all possible references into the
        // unparsed prefix. Re-encoding must preserve every such reference.
        int[] out = new int[DICTIONARY + BLOCK];
        for (int i = 0; i < DICTIONARY; i++) out[i] = i - DICTIONARY;
        int pos = 0, end = DICTIONARY, lowest = end, first = -1;
        boolean boundary = false;
        try {
            while (pos < encoded.length) {
                if ((pos > EDIT_START && first < 0) || (pos > EDIT_START + RESIZE_BYTES && !boundary))
                    throw formatError();
                if (pos == EDIT_START) first = end + 18;
                if (pos == EDIT_START + RESIZE_BYTES) boundary = first > 0 && end == first + 30525;
                int token = encoded[pos++] & 255;
                int literals = token >>> 4;
                if (literals == 15) {
                    int n;
                    do { n = encoded[pos++] & 255; literals += n; } while (n == 255);
                }
                for (int i = 0; i < literals; i++) out[end++] = encoded[pos++] & 255;
                // Both 7.3 streams terminate with five literal bytes following the
                // final long match. The match length varies between hot updates.
                if (boundary && end - literals >= first + ROWS[ROWS.length - 1] + 20) {
                    if (token != 0x50 || end < BLOCK || lowest < end - BLOCK) throw formatError();
                    return new Decoded(Arrays.copyOfRange(out, end - BLOCK, end), first - (end - BLOCK));
                }
                int distance = (encoded[pos++] & 255) | (encoded[pos++] & 255) << 8;
                if (distance == 0) throw formatError();
                if (first >= 0 && pos <= relocateUntil) {
                    int source = end - distance - (first - FrameRates.BEFORE_FIRST);
                    distance += FrameRates.shift(source, enable);
                    if (distance <= 0 || distance > DICTIONARY) throw formatError();
                    encoded[pos - 2] = (byte) distance;
                    encoded[pos - 1] = (byte) (distance >>> 8);
                }
                lowest = Math.min(lowest, end - distance);
                int length = (token & 15) + 4;
                if (length == 19) {
                    int n;
                    do { n = encoded[pos++] & 255; length += n; } while (n == 255);
                }
                for (int i = 0; i < length; i++) { out[end] = out[end - distance]; end++; }
            }
        } catch (IndexOutOfBoundsException invalid) { throw formatError(); }
        throw formatError();
    }
}
