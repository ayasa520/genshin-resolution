package io.rikka.genshinresolution;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

final class BackbufferCopies {
    private static final File PARENT = BackbufferMount.inInitNamespace(new File("/data/local"));
    private static final File DIRECTORY = new File(PARENT, "io.rikka.genshinresolution");
    private static final File LEGACY = new File(PARENT, "tmp/io.rikka.genshinresolution");
    private static final File MIGRATED = new File(DIRECTORY, "legacy");
    private static final String TAG = "GenshinFileService";

    final File lock = new File(DIRECTORY, "mounts.lock");

    private BackbufferCopies() {}

    static BackbufferCopies open(boolean create) throws IOException, ErrnoException {
        if (!create && statIfPresent(DIRECTORY) == null && !isPrivateDirectory(statIfPresent(LEGACY)))
            return null;
        StructStat parent = Os.lstat(PARENT.getPath());
        if (!OsConstants.S_ISDIR(parent.st_mode) || parent.st_uid != 0 || (parent.st_mode & 0022) != 0)
            throw unsafeDirectory(PARENT);
        try {
            Os.mkdir(DIRECTORY.getPath(), 0700);
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.EEXIST) throw e;
        }
        if (!isPrivateDirectory(Os.lstat(DIRECTORY.getPath()))) throw unsafeDirectory(DIRECTORY);
        return new BackbufferCopies();
    }

    private static IOException unsafeDirectory(File path) {
        return new IOException("输出分辨率副本目录不受 Root 独占保护：" + path);
    }

    private static StructStat statIfPresent(File path) throws ErrnoException {
        try {
            return Os.lstat(path.getPath());
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) return null;
            throw e;
        }
    }

    private static boolean isPrivateDirectory(StructStat stat) {
        return stat != null && OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == 0
                && (stat.st_mode & 07777) == 0700;
    }

    void migrateLegacy() {
        try {
            if (statIfPresent(MIGRATED) != null || !isPrivateDirectory(statIfPresent(LEGACY))) return;
            // Move the directory itself into the protected parent before opening any
            // entries. The shell can rename entries in /data/local/tmp, so validate
            // the moved directory again after the rename. Active binds keep their inode.
            Os.rename(LEGACY.getPath(), MIGRATED.getPath());
            if (!isPrivateDirectory(Os.lstat(MIGRATED.getPath()))) throw unsafeDirectory(MIGRATED);
        } catch (IOException | ErrnoException e) {
            Log.w(TAG, "Could not migrate the old Backbuffer copy directory", e);
        }
    }

    private static void listCopies(File directory, String game, List<File> copies)
            throws IOException, ErrnoException {
        File[] entries = directory.listFiles((dir, name) -> name.startsWith(game + "-") && name.endsWith(".so"));
        if (entries == null) throw new IOException("读取输出分辨率副本目录失败：" + directory);
        for (File entry : entries) {
            StructStat stat = statIfPresent(entry);
            if (stat != null && OsConstants.S_ISREG(stat.st_mode)) copies.add(entry);
        }
    }

    List<File> forGame(String game) throws IOException, ErrnoException {
        List<File> copies = new ArrayList<>();
        listCopies(DIRECTORY, game, copies);
        if (isPrivateDirectory(statIfPresent(MIGRATED))) listCopies(MIGRATED, game, copies);
        return copies;
    }

    File create(String game) throws IOException {
        return File.createTempFile(game + "-", ".so", DIRECTORY);
    }

    void cleanUnused(String game) {
        try {
            Set<String> sourceNames = BackbufferMount.Mounts.read().sourceNames();
            for (File copy : forGame(game)) {
                // Keep a copy referenced by any mount in PID 1, even at an old install
                // path. Unlink only after the mount has been detached or has disappeared.
                if (!sourceNames.contains(copy.getName())) Files.deleteIfExists(copy.toPath());
            }
        } catch (IOException | ErrnoException e) {
            Log.w(TAG, "Could not clean up Backbuffer copies for " + game, e);
        }
    }
}
