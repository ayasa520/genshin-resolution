package io.rikka.genshinresolution;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Set;

final class PixelFiles {
    private final File asset;
    private final File retained, temp;
    private final int gameUid;
    private final boolean shell;

    PixelFiles(File gameFiles, int gameUid) {
        this.gameUid = gameUid;
        shell = Os.getuid() == 2000;
        asset = new File(gameFiles, PerfTable.PATH);
        temp = new File(asset.getParentFile(), ".genshin-resolution.tmp");
        retained = new File(asset.getParentFile(), ".genshin-resolution.7.3.24230448.original");
    }

    static final class State {
        final Set<String> sizes;
        final Boolean fps120;
        final boolean canRestore, changed, isDefault, repairAccess;
        State(PerfTable table, boolean canRestore, boolean changed, boolean repairAccess) throws IOException {
            sizes = table.sizes();
            fps120 = table.fps120;
            isDefault = table.isDefault();
            this.canRestore = canRestore;
            this.changed = changed;
            this.repairAccess = repairAccess;
        }
    }

    private static byte[] packet(File file, long offset) throws IOException {
        byte[] bytes = new byte[PerfTable.EDIT_BYTES];
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            input.seek(offset);
            input.readFully(bytes);
        }
        return bytes;
    }

    private static byte[] loadLayout(String name) throws IOException {
        try (InputStream in = PixelFiles.class.getResourceAsStream("/assets/" + name)) {
            if (in == null) throw new IOException("无法读取助手安装包中的 " + name);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] block = new byte[8192];
            for (int n; (n = in.read(block)) != -1;) bytes.write(block, 0, n);
            return bytes.toByteArray();
        }
    }

    private File referenceForAccess(boolean hasOriginal) throws ErrnoException {
        int owner = Os.stat(asset.getPath()).st_uid;
        if (owner != 0 && (owner != 2000 || hasOriginal)) return asset;
        File[] neighbors = asset.getParentFile().listFiles((dir, name) -> name.endsWith(".blk"));
        if (neighbors != null) for (File neighbor : neighbors) {
            if (Os.stat(neighbor.getPath()).st_uid == gameUid) return neighbor;
        }
        return asset;
    }

    static void copyAccess(File reference, File target) throws ErrnoException {
        StructStat attributes = Os.stat(reference.getPath());
        Os.chown(target.getPath(), attributes.st_uid, attributes.st_gid);
        Os.chmod(target.getPath(), attributes.st_mode & 07777);
        byte[] context;
        try {
            context = Os.getxattr(reference.getPath(), "security.selinux");
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENODATA || e.errno == OsConstants.ENOTSUP) return;
            throw e;
        }
        Os.setxattr(target.getPath(), "security.selinux", context, 0);
    }

    State run(String action, int width, int height, ParcelFileDescriptor backupFd, boolean lockBackup) throws Exception {
        FileDescriptor fd = backupFd.getFileDescriptor();
        if (!lockBackup) return runLocked(action, width, height, fd);
        try (ParcelFileDescriptor.AutoCloseOutputStream stream =
                     new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(fd));
             FileLock ignored = stream.getChannel().lock()) {
            return runLocked(action, width, height, fd);
        }
    }

    private State runLocked(String action, int width, int height, FileDescriptor fd) throws Exception {
        PerfTable table = PerfTable.open(asset);
        byte[] before = table.packet();
        // A freshly delivered default table supersedes any previous edit. The
        // server can even repack just these tokens, leaving the outer hash intact.
        boolean stock = table.isDefault() && !Boolean.TRUE.equals(table.fps120);
        byte[] backup = stock ? null : PixelBackup.read(fd, asset, table);
        PerfTable saved = backup == null ? null : table.withPacket(backup);
        if (saved != null && !table.matchesOutsideTable(saved))
            throw new IOException("备份与当前资源不匹配，未写入");
        // An update can replace the game file without removing our hidden copy,
        // even when old and new archives have exactly the same length.
        boolean hasOriginal = !stock && retained.isFile() && retained.length() == asset.length();
        File reference = shell ? asset : referenceForAccess(hasOriginal);
        boolean repair = !reference.equals(asset);
        if (action.equals("status")) return new State(table, saved != null, false, repair);
        if (action.equals("repairAccess")) {
            if (repair) commit(table.offset, before, reference, false, hasOriginal);
            return new State(table, saved != null, repair, false);
        }
        boolean restore = action.equals("restore");
        PerfTable result;
        if (restore) {
            if (saved == null) throw new IOException("当前游戏资源没有可恢复的修改");
            result = saved;
        } else if (action.equals("defaults")) {
            result = table.defaults(loadLayout(PerfTable.DEFAULT));
        } else if (action.equals("enable120") || action.equals("disable120")) {
            boolean enable = action.equals("enable120");
            result = table.frameRate(enable, loadLayout(enable ? FrameRates.ENABLE : FrameRates.DISABLE));
        } else if (action.equals("apply")) {
            result = table.resize(width, height, loadLayout(PerfTable.RESIZE));
        } else {
            throw new IOException("未知的文件操作");
        }
        // Keep the shared backup until the last independent option is reset.
        boolean resetting = restore || (result.isDefault() && !Boolean.TRUE.equals(result.fps120));
        if (resetting && !restore && saved != null && saved.isDefault() && saved.fps120 == result.fps120)
            result = saved;
        byte[] after = result.packet();
        boolean changed = !Arrays.equals(before, after);
        if (changed || repair || resetting && hasOriginal) {
            if (!resetting && changed && (saved == null || PixelBackup.isLegacy(fd))) {
                if (saved == null) saved = table;
                PixelBackup.store(fd, asset, saved);
            }
            commit(table.offset, after, reference, resetting, hasOriginal);
        }
        if (resetting) {
            PixelBackup.clear(fd);
            Files.deleteIfExists(retained.toPath());
        }
        return new State(result, !resetting && saved != null, changed, false);
    }

    private void move(File from, File to) throws IOException {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    // Shell cannot chown a new file back to the game. Keep the original
    // inode even for root edits so another authorization can restore it.
    private boolean linkOriginal() throws ErrnoException {
        if (shell || retained.exists()) return false;
        try {
            Os.link(asset.getPath(), retained.getPath());
            return true;
        } catch (ErrnoException e) {
            // Some storage providers only allow renaming.
            if (e.errno == OsConstants.EPERM || e.errno == OsConstants.EACCES
                    || e.errno == OsConstants.EOPNOTSUPP || e.errno == OsConstants.EXDEV) return false;
            throw e;
        }
    }

    private static boolean sameBytes(File a, File b) throws IOException {
        if (a.length() != b.length()) return false;
        try (DataInputStream first = new DataInputStream(Files.newInputStream(a.toPath()));
             DataInputStream second = new DataInputStream(Files.newInputStream(b.toPath()))) {
            byte[] left = new byte[65536], right = new byte[left.length];
            long remaining = a.length();
            while (remaining > 0) {
                int n = (int) Math.min(remaining, left.length);
                first.readFully(left, 0, n);
                second.readFully(right, 0, n);
                if (!Arrays.equals(left, 0, n, right, 0, n)) return false;
                remaining -= n;
            }
            return true;
        }
    }

    private void commit(long offset, byte[] after, File reference, boolean restore,
                        boolean originalAvailable) throws IOException, ErrnoException {
        try {
            try (InputStream source = Files.newInputStream(asset.toPath())) {
                Files.copy(source, temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            try (RandomAccessFile output = new RandomAccessFile(temp, "rw")) {
                output.seek(offset);
                output.write(after);
                output.getFD().sync();
            }
            if (!Arrays.equals(packet(temp, offset), after)) throw new IOException("写入的分辨率表与目标不一致");
            if (restore && originalAvailable && sameBytes(temp, retained)) {
                move(retained, asset);
                return;
            }
            File access = originalAvailable ? retained : reference;
            if (shell) {
                StructStat attributes = Os.stat(access.getPath());
                int mode = attributes.st_mode & 0777;
                StructStat tempAttributes = Os.stat(temp.getPath());
                boolean sameOwner = tempAttributes.st_uid == gameUid;
                if (!sameOwner) {
                    // Android/data/<game> is scoped to the game. Preserve its read/write access
                    // to a shell-owned copy until the original inode is restored.
                    mode |= (mode >> 6) & 6;
                }
                if ((tempAttributes.st_mode & 0777) != mode) {
                    try {
                        Os.chmod(temp.getPath(), mode);
                    } catch (ErrnoException e) {
                        if (!sameOwner || (e.errno != OsConstants.EPERM && e.errno != OsConstants.EOPNOTSUPP)) throw e;
                    }
                }
            } else {
                copyAccess(access, temp);
            }
            boolean retain = !restore && reference.equals(asset) && !originalAvailable;
            boolean linked = retain && linkOriginal();
            if (retain && !linked) move(asset, retained);
            try {
                move(temp, asset);
            } catch (IOException e) {
                if (linked) Files.deleteIfExists(retained.toPath());
                else if (retain && !asset.exists()) move(retained, asset);
                throw e;
            }
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }
}
