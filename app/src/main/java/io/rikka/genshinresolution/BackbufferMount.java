package io.rikka.genshinresolution;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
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

    private static void bind(File source, File destination) throws Exception {
        GradeWorker.command("/system/bin/nsenter", "-t", "1", "-m", "--",
                "/system/bin/mount", "-o", "bind", source.getPath(), destination.getPath());
    }

    private static void unmount(File destination) throws Exception {
        GradeWorker.command("/system/bin/nsenter", "-t", "1", "-m", "--",
                "/system/bin/umount", "-l", destination.getPath());
    }

    void detach(File previous) throws Exception {
        if (previous != null) unmount(installed);
    }

    ParcelFileDescriptor openOriginal(BackbufferCopies copies, File previous) throws Exception {
        if (previous == null) return ParcelFileDescriptor.open(library, ParcelFileDescriptor.MODE_READ_ONLY);
        // A non-recursive directory bind exposes the IncFS inode underneath the
        // mounted copy. Hold that inode open and detach the directory BEFORE
        // binding anything else: IncFS propagates child mounts between peers.
        File view = copies.newView();
        try {
            bind(installed.getParentFile(), view);
            try {
                File source = new File(view, installed.getName());
                if (Os.stat(source.getPath()).st_dev != Os.stat(library.getParent()).st_dev)
                    throw new IOException("无法读取增量安装的原始程序库");
                return ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY);
            } finally {
                unmount(view);
            }
        } finally {
            Files.deleteIfExists(view.toPath());
        }
    }

    void replace(File previous, File next) throws Exception {
        detach(previous);
        bind(next, installed);
        if (!sameFile(Os.stat(library.getPath()), Os.stat(next.getPath())))
            throw new IOException("输出分辨率副本挂载未生效");
    }
}
