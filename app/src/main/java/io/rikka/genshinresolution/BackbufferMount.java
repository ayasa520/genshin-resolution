package io.rikka.genshinresolution;

import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class BackbufferMount {
    private static final String INIT_ROOT = "/proc/1/root";
    private static final File MOUNTINFO = new File("/proc/1/mountinfo");

    record Mounts(Set<String> targets, Set<String> sourceNames) {
        static Mounts read() throws IOException {
            Set<String> targets = new HashSet<>();
            Set<String> sources = new HashSet<>();
            for (String line : Files.readAllLines(MOUNTINFO.toPath())) {
                String[] fields = line.split(" ", 6);
                if (fields.length != 6) throw new IOException("无法读取原神程序库的挂载状态");
                // Include hidden mounts too. Looking up just the destination inode would
                // only see the top layer and could unlink a live copy under another mount.
                sources.add(fields[3].substring(fields[3].lastIndexOf('/') + 1));
                targets.add(fields[4]);
            }
            return new Mounts(targets, sources);
        }
    }

    @FunctionalInterface
    interface Readback<T> {
        T read() throws Exception;
    }

    private final File installed;
    private final String mountTarget;
    final File library;

    BackbufferMount(File installed) {
        this.installed = installed;
        library = inInitNamespace(installed);
        mountTarget = installed.getPath().replace("\\", "\\134").replace(" ", "\\040")
                .replace("\t", "\\011").replace("\n", "\\012");
    }

    static File inInitNamespace(File file) {
        return new File(INIT_ROOT + file.getPath());
    }

    private static boolean sameFile(StructStat first, StructStat second) {
        return first.st_dev == second.st_dev && first.st_ino == second.st_ino;
    }

    private boolean isMounted() throws IOException {
        return Mounts.read().targets.contains(mountTarget);
    }

    File currentCopy(List<File> copies) throws IOException, ErrnoException {
        StructStat visible = Os.stat(library.getPath());
        if (isMounted()) {
            for (File copy : copies) {
                if (sameFile(visible, Os.lstat(copy.getPath()))) return copy;
            }
        } else if (visible.st_dev == Os.stat(library.getParent()).st_dev) {
            return null;
        }
        throw new IOException("原神的程序库已被其他工具挂载，请先解除该挂载");
    }

    private void requireVisible(File expected) throws IOException, ErrnoException {
        StructStat visible = Os.stat(library.getPath());
        boolean mounted = isMounted();
        if (expected != null) {
            if (mounted && sameFile(visible, Os.lstat(expected.getPath()))) return;
        } else if (!mounted && visible.st_dev == Os.stat(library.getParent()).st_dev) {
            return;
        }
        String source = expected == null ? "原始程序库" : expected.getPath();
        throw new IOException("原神程序库挂载校验失败，目标：" + installed + "，预期来源：" + source
                + "，实际设备号/inode：" + visible.st_dev + "/" + visible.st_ino);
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

    <T> T replace(File previous, File next, Readback<T> readback) throws Exception {
        requireVisible(previous);
        try {
            if (previous != null) {
                unmount();
                requireVisible(null);
            }
            if (next != null) bind(next);

            // A successful command only confirms the syscall. Verify the mount and read
            // the actual library through PID 1's view before committing the new state.
            requireVisible(next);
            T result = readback.read();
            requireVisible(next);
            return result;
        } catch (Exception failure) {
            try {
                rollback(previous, next);
            } catch (Exception rollback) {
                failure.addSuppressed(rollback);
                Log.e("GenshinFileService", "Backbuffer mount rollback failed for " + installed, failure);
                throw new IOException("操作失败，且无法恢复之前的程序库挂载：" + failure.getMessage(), failure);
            }
            throw failure;
        }
    }

    private void rollback(File previous, File next) throws Exception {
        StructStat visible = Os.stat(library.getPath());
        if (isMounted()) {
            if (previous != null && sameFile(visible, Os.lstat(previous.getPath()))) return;
            // Another tool may have changed the target while we were working. Only
            // detach a mount when we can identify it as the one from this transaction.
            requireVisible(next);
            unmount();
        }
        requireVisible(null);
        if (previous != null) {
            bind(previous);
            requireVisible(previous);
        }
    }
}
