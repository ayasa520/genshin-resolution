package io.rikka.genshinresolution;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileLock;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONObject;

/** Backbuffer dimensions in the ARM64 players. CN and Bilibili share a library. */
final class OutputBudget {
    private static final int IMMEDIATE = 0xffff << 5;
    private record Size(int width, int height) {
        String pixels() { return width + " × " + height + " px"; }
    }

    private interface Location {
        Size defaults();
        Size read(RandomAccessFile source) throws IOException;
        void write(RandomAccessFile output, Size size) throws IOException;
    }

    private record Constant(long offset, Size defaults) implements Location {
        @Override public Size read(RandomAccessFile source) throws IOException {
            source.seek(offset);
            int w = Integer.reverseBytes(source.readInt()), h = Integer.reverseBytes(source.readInt());
            if (w < 1 || w > 65535 || h < 1 || h > 65535 || (long) w * h > Integer.MAX_VALUE)
                throw new IOException("无法识别 Backbuffer Size 常量");
            return new Size(w, h);
        }

        @Override public void write(RandomAccessFile output, Size size) throws IOException {
            put(output, offset, size.width);
            put(output, offset + 4, size.height);
        }
    }

    private record Site(long offset, int widthIndex, int heightIndex, int[] instructions) implements Location {
        @Override public Size defaults() {
            return new Size((instructions[widthIndex] & IMMEDIATE) >>> 5,
                    (instructions[heightIndex] & IMMEDIATE) >>> 5);
        }

        @Override public Size read(RandomAccessFile source) throws IOException {
            source.seek(offset);
            int width = 0, height = 0;
            for (int i = 0; i < instructions.length; i++) {
                int word = Integer.reverseBytes(source.readInt());
                int mask = i == widthIndex || i == heightIndex ? ~IMMEDIATE : -1;
                if ((word & mask) != (instructions[i] & mask))
                    throw new IOException("游戏版本不匹配，无法识别 Backbuffer Size");
                if (i == widthIndex) width = (word & IMMEDIATE) >>> 5;
                if (i == heightIndex) height = (word & IMMEDIATE) >>> 5;
            }
            return new Size(width, height);
        }

        @Override public void write(RandomAccessFile output, Size size) throws IOException {
            put(output, offset + widthIndex * 4L, (instructions[widthIndex] & ~IMMEDIATE) | (size.width << 5));
            put(output, offset + heightIndex * 4L, (instructions[heightIndex] & ~IMMEDIATE) | (size.height << 5));
        }
    }

    private record Arguments(long offset, int page, int load) {}

    private record Profile(int[] afterLimits, Constant standard, Location tablet, Site resolutionOld,
                           Arguments newArguments, Arguments oldArguments) {
        Settings defaults() {
            return new Settings(standard.defaults(), tablet.defaults(), resolutionOld.defaults(), null, null);
        }
    }

    private static final Profile GLOBAL = new Profile(
            new int[]{1280, 720, 0x0a3d70a3, 0, 0, 2},
            new Constant(0x004b8160L, new Size(1920, 1080)),
            new Site(0x0ca48414L, 0, 2, new int[]{
                    0xd2814008, 0x3dc05920, 0xf2c0b408, 0xf900097f,
                    0xf801c168, 0xb900197f, 0x3d800160, 0xf84107fe, 0xd65f03c0
            }),
            new Site(0x0dd7eaf4L, 2, 3, new int[]{
                    0xa9bf7ffe, 0x910023e0, 0x5280f001, 0x52808702,
                    0x94c6116d, 0xf94007e8, 0xf003fce9, 0x91028129,
                    0xf900013f, 0xf800c128, 0xb900093f, 0xf84107fe, 0xd65f03c0
            }),
            new Arguments(0x0ca49208L, 0xb00491c8, 0x39605508),
            new Arguments(0x0dd7e8c0L, 0xf003f848, 0x394dd908)
    );

    // The CN 7.3 initializer loads both limits with one LDR Q. Its remaining
    // MOV/MOVK pair builds 1280 x 720 and must stay untouched.
    private static final Profile CN = new Profile(
            new int[]{0x3f800000, 0x3f000000, 0x3f800000, 0, 0, 0x3f800000},
            new Constant(0x004b2848L, new Size(1920, 1080)),
            new Constant(0x004b2840L, new Size(2560, 1440)),
            new Site(0x0e8fa72cL, 2, 3, new int[]{
                    0xa9bf7ffe, 0x910023e0, 0x5280f001, 0x52808702,
                    0x9496cd2d, 0xf94007e8, 0x90039f69, 0x911d8129,
                    0xf900013f, 0xf800c128, 0xb900093f, 0xf84107fe, 0xd65f03c0
            }),
            new Arguments(0x0c850038L, 0xb0049fc8, 0x39631108),
            new Arguments(0x0e8fa4f8L, 0xb0039d68, 0x39619508)
    );

    private static final int HEIGHT_FROM_ARGUMENT = 0x2a0103e2;
    private static final int WIDTH_FROM_ARGUMENT = 0x2a0003e1;
    private static final int HEIGHT_IMMEDIATE = 0x52800002;
    private static final int WIDTH_IMMEDIATE = 0x52800001;

    private static IOException unsupported() {
        return new IOException("当前程序库与已适配的 7.3.0 ARM64 结构不匹配");
    }

    // Match the ARM64 library by the words next to the limits, independent of its build ID.
    private static Profile profileFor(RandomAccessFile source) throws IOException {
        byte[] bytes = new byte[20];
        source.readFully(bytes);
        ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (header.getInt(0) != 0x464c457f || header.get(4) != 2 || header.get(5) != 1
                || header.getShort(16) != 3 || header.getShort(18) != 183) throw unsupported();
        profiles:
        for (Profile profile : new Profile[]{GLOBAL, CN}) {
            source.seek(profile.standard.offset + 8);
            for (int word : profile.afterLimits) {
                if (Integer.reverseBytes(source.readInt()) != word) continue profiles;
            }
            return profile;
        }
        throw unsupported();
    }

    // Both backbuffer setters receive width and height in w0/w1 and forward them in w1/w2.
    private static Size readArguments(RandomAccessFile source, Arguments site) throws IOException {
        source.seek(site.offset - 4);
        if (Integer.reverseBytes(source.readInt()) != site.page) throw unsupported();
        int h = Integer.reverseBytes(source.readInt()), w = Integer.reverseBytes(source.readInt());
        if (Integer.reverseBytes(source.readInt()) != site.load
                || Integer.reverseBytes(source.readInt()) != 0x7100051f) throw unsupported();
        if (h == HEIGHT_FROM_ARGUMENT && w == WIDTH_FROM_ARGUMENT) return null;
        if ((h & ~IMMEDIATE) != HEIGHT_IMMEDIATE || (w & ~IMMEDIATE) != WIDTH_IMMEDIATE)
            throw new IOException("无法识别 Backbuffer Size 参数位置");
        return new Size((w & IMMEDIATE) >>> 5, (h & IMMEDIATE) >>> 5);
    }

    private static void put(RandomAccessFile output, long offset, int value) throws IOException {
        output.seek(offset);
        output.writeInt(Integer.reverseBytes(value));
    }

    private static void writeArguments(RandomAccessFile output, Arguments site, Size size) throws IOException {
        put(output, site.offset, size == null ? HEIGHT_FROM_ARGUMENT : HEIGHT_IMMEDIATE | (size.height << 5));
        put(output, site.offset + 4, size == null ? WIDTH_FROM_ARGUMENT : WIDTH_IMMEDIATE | (size.width << 5));
    }

    private record Settings(Size standard, Size tablet, Size resolutionOld, Size newArguments, Size oldArguments) {
        JSONObject state(Profile profile, boolean changed, boolean incremental) throws Exception {
            return new JSONObject().put("width", tablet.width).put("height", tablet.height)
                    .put("standardWidth", standard.width).put("standardHeight", standard.height)
                    .put("resolutionOldWidth", resolutionOld.width).put("resolutionOldHeight", resolutionOld.height)
                    .put("newArguments", newArguments == null ? "由游戏传入" : newArguments.pixels())
                    .put("oldArguments", oldArguments == null ? "由游戏传入" : oldArguments.pixels())
                    .put("default", equals(profile.defaults())).put("changed", changed)
                    .put("incremental", incremental);
        }
    }

    private record Reading(Profile profile, Settings settings) {}

    private static Reading read(File library) throws IOException {
        try (RandomAccessFile source = new RandomAccessFile(library, "r")) {
            Profile profile = profileFor(source);
            Settings settings = new Settings(profile.standard.read(source), profile.tablet.read(source),
                    profile.resolutionOld.read(source),
                    readArguments(source, profile.newArguments), readArguments(source, profile.oldArguments));
            Size standard = settings.standard;
            if (!settings.equals(profile.defaults())
                    && !settings.equals(target(profile, true, standard.width, standard.height))) throw unsupported();
            return new Reading(profile, settings);
        }
    }

    private static boolean isIncrementalInstall(File directory) throws Exception {
        // Inspect the parent: the file itself may be a bind from ordinary storage.
        String type = GradeWorker.command("/system/bin/stat", "-f", "-c", "%t", directory.getPath());
        if (!type.matches("[0-9a-fA-F]+")) throw new IOException("无法识别游戏安装文件系统");
        return type.equalsIgnoreCase("5346434e49") || type.equalsIgnoreCase("46434e49");
    }

    private static boolean isAccessDenied(Exception error) {
        if (error instanceof AccessDeniedException) return true;
        Throwable cause = error instanceof ErrnoException ? error : error.getCause();
        return cause instanceof ErrnoException e
                && (e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM);
    }

    private static Settings target(Profile profile, boolean apply, int width, int height) {
        if (!apply) return profile.defaults();
        Size size = new Size(width, height);
        return new Settings(size, size, size, size, size);
    }

    private static void patch(File library, File temp, Reading before, Settings next) throws Exception {
        Profile profile = before.profile;
        try (InputStream input = Files.newInputStream(library.toPath())) {
            Files.copy(input, temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        try (RandomAccessFile output = new RandomAccessFile(temp, "rw")) {
            profile.standard.write(output, next.standard);
            profile.tablet.write(output, next.tablet);
            profile.resolutionOld.write(output, next.resolutionOld);
            writeArguments(output, profile.newArguments, next.newArguments);
            writeArguments(output, profile.oldArguments, next.oldArguments);
            output.getFD().sync();
        }
        Reading verified = read(temp);
        if (verified.profile != profile || !next.equals(verified.settings))
            throw new IOException("写入的 Backbuffer Size 与目标不一致");
        PixelFiles.copyAccess(library, temp);
    }

    private static void cleanOutputCopies(String pkg) {
        if (Os.getuid() != 0) return;
        try {
            BackbufferCopies copies = BackbufferCopies.open(false);
            if (copies == null) return;
            try (RandomAccessFile guard = new RandomAccessFile(copies.lock, "rw");
                 FileLock lock = guard.getChannel().lock()) {
                copies.cleanUnused(pkg);
            }
        } catch (IOException | ErrnoException e) {
            Log.w("GenshinFileService", "Unable to open the Backbuffer copy directory for cleanup", e);
        }
    }

    private static JSONObject runIncremental(String pkg, File installed, String action, int width, int height)
            throws Exception {
        boolean inspect = action.equals("status");
        BackbufferMount mount = new BackbufferMount(installed);
        BackbufferCopies copies = BackbufferCopies.open(!inspect);
        if (copies == null) return status(installed, true);
        try (RandomAccessFile guard = new RandomAccessFile(copies.lock, "rw");
             FileLock lock = guard.getChannel().lock()) {
            File previous = mount.currentCopy(copies.forGame(pkg));
            try {
                if (inspect && previous == null) return status(installed, true);
                if (action.equals("restoreOutput")) {
                    mount.detach(previous);
                    Reading base = read(mount.library);
                    return base.settings.state(base.profile, previous != null, true);
                }
                try (ParcelFileDescriptor fd = mount.openOriginal(copies, previous)) {
                    File original = new File("/proc/self/fd/" + fd.getFd());
                    String prefix = BackbufferCopies.prefix(pkg, original);
                    boolean stale = previous != null && !previous.getName().startsWith(prefix);
                    if (inspect) {
                        if (stale) return new JSONObject().put("incremental", true).put("stale", true);
                        return status(installed, true);
                    }
                    Reading base = read(original);
                    Settings next = target(base.profile, true, width, height);
                    if (previous != null && !stale && read(mount.library).settings.equals(next))
                        return next.state(base.profile, false, true);
                    File temp = copies.create(prefix);
                    patch(original, temp, base, next);
                    mount.replace(previous, temp);
                    return next.state(base.profile, true, true);
                }
            } finally {
                copies.cleanUnused(pkg);
            }
        }
    }

    private static JSONObject updateFile(File library, boolean apply, int width, int height) throws Exception {
        File directory = library.getParentFile();
        // Android shares the installed native library between Android users.
        try (RandomAccessFile guard = new RandomAccessFile(new File(directory, ".genshin-output.lock"), "rw");
             FileLock lock = guard.getChannel().lock()) {
            Reading before = read(library);
            Settings next = target(before.profile, apply, width, height);
            if (before.settings.equals(next)) return next.state(before.profile, false, false);
            File temp = new File(directory, ".genshin-output.tmp");
            try {
                patch(library, temp, before, next);
                Files.move(temp.toPath(), library.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return next.state(before.profile, true, false);
            } finally {
                Files.deleteIfExists(temp.toPath());
            }
        }
    }

    private static File requireLibrary(String pkg, String user) throws Exception {
        String listing = GradeWorker.command("pm", "path", "--user", user, pkg);
        for (String line : listing.split("\\R")) {
            if (line.startsWith("package:") && line.endsWith("/base.apk")) {
                File library = new File(new File(line.substring(8)).getParentFile(), "lib/arm64/libyuanshen.so");
                if (library.isFile()) return library;
            }
        }
        throw new IOException("安装目录中没有可编辑的 ARM64 程序文件");
    }

    private static JSONObject status(File library, boolean incremental) throws Exception {
        if (incremental && Os.getuid() == 0) library = BackbufferMount.inInitNamespace(library);
        Reading reading = read(library);
        return reading.settings.state(reading.profile, false, incremental);
    }

    static JSONObject inspect(String pkg, String user) throws Exception {
        File library = requireLibrary(pkg, user);
        return status(library, isIncrementalInstall(library.getParentFile()));
    }

    static JSONObject run(String pkg, String user, String action, int width, int height) throws Exception {
        File library = requireLibrary(pkg, user);
        boolean incremental = isIncrementalInstall(library.getParentFile());
        if (action.equals("status")) {
            if (incremental && Os.getuid() == 0) return runIncremental(pkg, library, action, width, height);
            cleanOutputCopies(pkg);
            return status(library, incremental);
        }
        boolean apply = action.equals("applyOutput");
        if (apply) {
            if (width < 1 || width > 65535 || height < 1 || height > 65535 || (long) width * height > Integer.MAX_VALUE)
                throw new IOException("宽高须在 1 至 65535 之间，且像素总数须在 32 位整数范围内");
        } else if (!action.equals("restoreOutput")) {
            throw new IOException("未知的 Backbuffer Size 操作");
        }
        try {
            if (incremental) return runIncremental(pkg, library, action, width, height);
            cleanOutputCopies(pkg);
            return updateFile(library, apply, width, height);
        } catch (IOException | ErrnoException e) {
            if (!isAccessDenied(e)) throw e;
            Log.w("GenshinFileService", action, e);
            throw new IOException("当前 Root 配置无法修改原神程序库。请在 Root 管理器中为本应用使用默认配置。", e);
        }
    }
}
