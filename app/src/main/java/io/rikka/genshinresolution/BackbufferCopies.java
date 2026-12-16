package io.rikka.genshinresolution;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

final class BackbufferCopies {
    private static final File PARENT = BackbufferMount.inInitNamespace(new File("/data/local"));
    private static final File DIRECTORY = new File(PARENT, "io.rikka.genshinresolution");
    private static final String TAG = "GenshinFileService";

    final File lock = new File(DIRECTORY, "mounts.lock");

    private BackbufferCopies() {}

    static BackbufferCopies open(boolean create) throws IOException, ErrnoException {
        if (!create && statIfPresent(DIRECTORY) == null) return null;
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

    List<File> forGame(String game) throws IOException, ErrnoException {
        List<File> copies = new ArrayList<>();
        File[] entries = DIRECTORY.listFiles((dir, name) -> name.startsWith(game + "-") && name.endsWith(".so"));
        if (entries == null) throw new IOException("读取输出分辨率副本目录失败");
        for (File entry : entries) {
            if (OsConstants.S_ISREG(Os.lstat(entry.getPath()).st_mode)) copies.add(entry);
        }
        return copies;
    }

    // The digest identifies the installed library, not a fixed list of supported builds.
    static String prefix(String game, File original) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(original.toPath())) {
            byte[] buffer = new byte[256 * 1024];
            for (int n; (n = input.read(buffer)) > 0;) digest.update(buffer, 0, n);
        }
        return game + "-" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest()) + "-";
    }

    File create(String prefix) throws IOException {
        return File.createTempFile(prefix, ".so", DIRECTORY);
    }

    File newView() throws IOException {
        return Files.createTempDirectory(DIRECTORY.toPath(), "original-").toFile();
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
