package io.rikka.genshinresolution;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

final class BackbufferMount {
    private static final String INIT_ROOT = "/proc/1/root";
    private static final File DIRECTORY = new File(INIT_ROOT, "data/local/tmp/io.rikka.genshinresolution");

    private final String game;
    private final File installed;
    final File library;
    final File lock;

    BackbufferMount(String game, File installed) throws ErrnoException {
        this.game = game;
        this.installed = installed;
        library = inInitNamespace(installed);
        lock = new File(DIRECTORY, game + ".lock");
        try {
            Os.mkdir(DIRECTORY.getPath(), 0700);
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.EEXIST) throw e;
        }
    }

    static File inInitNamespace(File file) {
        return new File(INIT_ROOT + file.getPath());
    }

    File currentCopy() throws IOException, ErrnoException {
        StructStat visible = Os.stat(library.getPath());
        File[] copies = DIRECTORY.listFiles((dir, name) -> name.startsWith(game + "-") && name.endsWith(".so"));
        if (copies == null) throw new IOException("读取输出分辨率临时目录失败");
        File current = null;
        for (File copy : copies) {
            StructStat candidate = Os.stat(copy.getPath());
            if (candidate.st_dev == visible.st_dev && candidate.st_ino == visible.st_ino) {
                current = copy;
            } else {
                // A device restart or package update can leave the previous copy on disk.
                Files.delete(copy.toPath());
            }
        }
        if (current == null && visible.st_dev != Os.stat(library.getParent()).st_dev)
            throw new IOException("原神的程序库已被其他工具挂载，请先解除该挂载");
        return current;
    }

    File newCopy() throws IOException {
        return File.createTempFile(game + "-", ".so", DIRECTORY);
    }

    private void bind(File source) throws Exception {
        GradeWorker.command("/system/bin/nsenter", "-t", "1", "-m", "--",
                "/system/bin/mount", "-o", "bind", source.getPath(), installed.getPath());
    }

    private void unmount() throws Exception {
        // A running game can keep its existing library mapping until it restarts.
        GradeWorker.command("/system/bin/nsenter", "-t", "1", "-m", "--",
                "/system/bin/umount", "-l", installed.getPath());
    }

    void replace(File source, File previous) throws Exception {
        if (previous != null) unmount();
        try {
            bind(source);
        } catch (Exception e) {
            if (previous != null) {
                try { bind(previous); }
                catch (Exception rollback) { e.addSuppressed(rollback); }
            }
            throw e;
        }
    }

    void restore(File previous) throws Exception {
        unmount();
        Files.delete(previous.toPath());
    }
}
