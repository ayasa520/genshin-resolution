package io.rikka.genshinresolution;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.json.JSONObject;

/** Backbuffer dimensions in the 7.2.0 ARM64 players (Global, Official CN, and Bilibili). */
final class OutputBudget72 {
    private static final int IMMEDIATE = 0xffff << 5;
    private record Size(int width, int height) {
        String pixels() { return width + " × " + height + " px"; }
    }

    private record Site(long offset, int widthIndex, int heightIndex, int[] instructions) {
        Size defaults() {
            return new Size((instructions[widthIndex] & IMMEDIATE) >>> 5,
                    (instructions[heightIndex] & IMMEDIATE) >>> 5);
        }

        Size read(RandomAccessFile source) throws IOException {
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

        void write(RandomAccessFile output, Size size) throws IOException {
            output.seek(offset + widthIndex * 4L);
            output.writeInt(Integer.reverseBytes((instructions[widthIndex] & ~IMMEDIATE) | (size.width << 5)));
            output.seek(offset + heightIndex * 4L);
            output.writeInt(Integer.reverseBytes((instructions[heightIndex] & ~IMMEDIATE) | (size.height << 5)));
        }
    }

    private record Profile(long libraryBytes, long standard, Site tablet, Site resolutionOld,
                           long newArguments, long oldArguments) {
        Settings defaults() {
            return new Settings(new Size(1920, 1080), tablet.defaults(), resolutionOld.defaults(), null, null);
        }
    }

    private static final Profile GLOBAL = new Profile(
            359775816L,
            0x004a4c50L,
            new Site(0x09684ef4L, 0, 2, new int[]{
                    0xd2814008, 0x3dc31520, 0xf2c0b408, 0xf900097f,
                    0xf801c168, 0xb900197f, 0x3d800160, 0xf84107fe
            }),
            new Site(0x08a34fb0L, 2, 3, new int[]{
                    0xa9bf7ffe, 0x910023e0, 0x5280f001, 0x52808702,
                    0x9478bfd2, 0xf94007e8, 0xb0066d69, 0x910d2129,
                    0xb900113f, 0xa9007d28, 0xf84107fe, 0xd65f03c0
            }),
            0x09683decL,
            0x08a34d7cL
    );

    private static final Profile CN = new Profile(
            359989320L,
            0x004a5460L,
            new Site(0x09454348L, 0, 2, new int[]{
                    0xd2814008, 0x3dc11920, 0xf2c0b408, 0xb900217f,
                    0xa9017d68, 0x3d800160, 0xf84107fe, 0xd65f03c0
            }),
            new Site(0x084d4388L, 2, 3, new int[]{
                    0xa9bf7ffe, 0x910023e0, 0x5280f001, 0x52808702,
                    0x950cd0a7, 0xf94007e8, 0xb0069a09, 0x9116a129,
                    0xb900113f, 0xa9007d28, 0xf84107fe, 0xd65f03c0
            }),
            0x09454378L,
            0x084d4154L
    );

    private static final int HEIGHT_FROM_ARGUMENT = 0x2a0103e2;
    private static final int WIDTH_FROM_ARGUMENT = 0x2a0003e1;
    private static final int HEIGHT_IMMEDIATE = 0x52800002;
    private static final int WIDTH_IMMEDIATE = 0x52800001;

    private static Profile profileFor(long length) throws IOException {
        if (length == GLOBAL.libraryBytes) return GLOBAL;
        if (length == CN.libraryBytes) return CN;
        throw new IOException("当前程序文件不属于已适配的 7.2 ARM64 版本");
    }

    // Both backbuffer setters receive width and height in w0/w1 and forward them in w1/w2.
    private static Size readArguments(RandomAccessFile source, long offset) throws IOException {
        source.seek(offset);
        int h = Integer.reverseBytes(source.readInt()), w = Integer.reverseBytes(source.readInt());
        if (h == HEIGHT_FROM_ARGUMENT && w == WIDTH_FROM_ARGUMENT) return null;
        if ((h & ~IMMEDIATE) != HEIGHT_IMMEDIATE || (w & ~IMMEDIATE) != WIDTH_IMMEDIATE)
            throw new IOException("无法识别 Backbuffer Size 参数位置");
        return new Size((w & IMMEDIATE) >>> 5, (h & IMMEDIATE) >>> 5);
    }

    private static void writeArguments(RandomAccessFile output, long offset, Size size) throws IOException {
        output.seek(offset);
        output.writeInt(Integer.reverseBytes(size == null ? HEIGHT_FROM_ARGUMENT : HEIGHT_IMMEDIATE | (size.height << 5)));
        output.writeInt(Integer.reverseBytes(size == null ? WIDTH_FROM_ARGUMENT : WIDTH_IMMEDIATE | (size.width << 5)));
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
            Profile profile = profileFor(source.length());
            source.seek(profile.standard);
            Size standard = new Size(Integer.reverseBytes(source.readInt()), Integer.reverseBytes(source.readInt()));
            Settings settings = new Settings(standard, profile.tablet.read(source), profile.resolutionOld.read(source),
                    readArguments(source, profile.newArguments), readArguments(source, profile.oldArguments));
            return new Reading(profile, settings);
        }
    }

    private static boolean isIncrementalInstall(File directory) throws Exception {
        try {
            String type = GradeWorker.command("/system/bin/stat", "-f", "-c", "%t", directory.getPath());
            return type.equals("5346434e49"); // INCFS_MAGIC_NUMBER
        } catch (IOException e) {
            Log.w("GenshinFileService", "Unable to identify the installation filesystem", e);
            return false;
        }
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
        try (InputStream source = Files.newInputStream(library.toPath())) {
            Files.copy(source, temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        Profile profile = before.profile;
        Reading copied = read(temp);
        if (copied.profile != profile || !before.settings.equals(copied.settings))
            throw new IOException("程序文件已更新，请重新读取");
        try (RandomAccessFile output = new RandomAccessFile(temp, "rw")) {
            output.seek(profile.standard);
            output.writeInt(Integer.reverseBytes(next.standard.width));
            output.writeInt(Integer.reverseBytes(next.standard.height));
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
                copies.migrateLegacy();
                copies.cleanUnused(pkg);
            }
        } catch (IOException | ErrnoException e) {
            Log.w("GenshinFileService", "Unable to open the Backbuffer copy directory for cleanup", e);
        }
    }

    private static JSONObject updateIncremental(String pkg, String user, File installed, boolean apply, int width,
                                                int height) throws Exception {
        BackbufferMount mount = new BackbufferMount(installed);
        BackbufferCopies copies = BackbufferCopies.open(true);
        try (RandomAccessFile guard = new RandomAccessFile(copies.lock, "rw");
             FileLock lock = guard.getChannel().lock()) {
            // The installation and mount are shared by Android users. Keep migration,
            // staging and cleanup under the same lock so no worker can collect a copy
            // while another worker is preparing it or needs it for rollback.
            copies.migrateLegacy();
            copies.cleanUnused(pkg);
            File previous = mount.currentCopy(copies.forGame(pkg));
            Reading before = read(mount.library);
            if (!apply && previous == null) return before.settings.state(before.profile, false, true);
            try {
                if (apply) {
                    Settings next = target(before.profile, true, width, height);
                    if (before.settings.equals(next)) return next.state(before.profile, false, true);
                    File temp = copies.create(pkg);
                    patch(mount.library, temp, before, next);
                    Reading verified = mount.replace(previous, temp, () -> {
                        Reading visible = readMountedLibrary(pkg, user, installed, mount);
                        if (visible.profile != before.profile || !next.equals(visible.settings))
                            throw new IOException("挂载后的 Backbuffer Size 与目标不一致");
                        return visible;
                    });
                    return verified.settings.state(verified.profile, true, true);
                }
                Reading restored = mount.replace(previous, null, () -> readMountedLibrary(pkg, user, installed, mount));
                return restored.settings.state(restored.profile, true, true);
            } finally {
                copies.cleanUnused(pkg);
            }
        }
    }

    private static Reading readMountedLibrary(String pkg, String user, File installed, BackbufferMount mount)
            throws Exception {
        // Package Manager does not take our lock and can switch code paths during
        // the copy. Treat a mount at a retired installation path as a failed write.
        if (!installed.equals(findLibrary(pkg, user))) throw new IOException("原神安装位置已更新，请重新读取");
        return read(mount.library);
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

    private static File findLibrary(String pkg, String user) throws Exception {
        String listing = GradeWorker.command("pm", "path", "--user", user, pkg);
        for (String line : listing.split("\\R")) {
            if (line.startsWith("package:") && line.endsWith("/base.apk")) {
                return new File(new File(line.substring(8)).getParentFile(), "lib/arm64/libyuanshen.so");
            }
        }
        return null;
    }

    private static File requireLibrary(String pkg, String user) throws Exception {
        File library = findLibrary(pkg, user);
        if (library == null || !library.isFile()) throw new IOException("安装目录中没有可编辑的 ARM64 程序文件");
        return library;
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
            if (incremental) return updateIncremental(pkg, user, library, apply, width, height);
            cleanOutputCopies(pkg);
            return updateFile(library, apply, width, height);
        } catch (IOException | ErrnoException e) {
            if (!isAccessDenied(e)) throw e;
            Log.w("GenshinFileService", action, e);
            throw new IOException("当前 Root 配置无法修改原神程序库。请在 Root 管理器中为本应用使用默认配置。", e);
        }
    }
}
