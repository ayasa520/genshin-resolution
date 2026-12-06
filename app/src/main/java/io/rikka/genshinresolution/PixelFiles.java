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
    private final File retained;
    private final int gameUid;
    private final boolean shell;

    PixelFiles(File gameFiles, int gameUid) {
        this.gameUid = gameUid;
        shell = Os.getuid() == 2000;
        asset = new File(gameFiles, PerfTable72.PATH);
        retained = new File(asset.getParentFile(), ".genshin-resolution.24230448.original");
    }

    static final class State {
        final Set<String> sizes;
        final boolean canRestore, changed, isDefault, repairAccess;
        State(PerfTable72 table, boolean canRestore, boolean changed, boolean repairAccess) throws IOException {
            sizes = table.sizes();
            isDefault = table.isDefault();
            this.canRestore = canRestore;
            this.changed = changed;
            this.repairAccess = repairAccess;
        }
    }

    private byte[] packet(File file, PerfTable72.Profile profile) throws IOException {
        if (!file.isFile()) throw new IOException("未找到支持的 7.2 游戏资源，请确认已下载游戏数据");
        if (file.length() != profile.archive()) throw new IOException("游戏资源版本不匹配");
        byte[] bytes = new byte[profile.packet()];
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            input.seek(profile.offset());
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

    private File referenceForAccess() throws ErrnoException {
        if (Os.stat(asset.getPath()).st_uid != 0) return asset;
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
        // Recover a shell service interrupted between retaining the game inode and installing its copy.
        if (!asset.exists() && retained.isFile()) Os.rename(retained.getPath(), asset.getPath());
        if (!asset.isFile()) throw new IOException("未找到支持的 7.2 游戏资源，请确认已下载游戏数据");
        PerfTable72.Profile profile = PerfTable72.Profile.forArchive(asset.length());
        long stamp = asset.lastModified();
        byte[] before = packet(asset, profile);
        PerfTable72 table = new PerfTable72(profile, before);
        byte[] backup = PixelBackup.read(fd, before);
        File reference = shell ? asset : referenceForAccess();
        boolean repair = !reference.equals(asset);
        if (action.equals("status")) return new State(table, backup != null, false, repair);
        if (action.equals("repairAccess")) {
            if (repair) commit(profile, before, before, stamp, reference, false);
            return new State(table, backup != null, repair, false);
        }
        boolean restore = action.equals("restore");
        boolean defaults = action.equals("defaults");
        boolean resetting = restore || defaults;
        if (!resetting && !action.equals("apply")) throw new IOException("未知的文件操作");
        if (backup != null && !table.matchesOutsideTable(new PerfTable72(profile, backup)))
            throw new IOException("游戏资源已变化，与备份不属于同一份配置");
        if (restore && backup == null) throw new IOException("还没有可恢复的修改");
        byte[] after;
        if (restore) {
            after = backup;
        } else if (defaults) {
            after = backup != null && new PerfTable72(profile, backup).isDefault()
                    ? backup : table.defaults(loadLayout(profile.defaultLayout()));
        } else {
            after = table.resize(width, height, loadLayout(profile.resizeLayout()));
        }
        boolean changed = !Arrays.equals(before, after);
        if (changed || repair || resetting && retained.exists()) {
            boolean firstEdit = !resetting && changed && backup == null;
            if (firstEdit) {
                PixelBackup.store(fd, before);
                backup = before;
            }
            try {
                commit(profile, before, after, stamp, reference, resetting);
            } catch (IOException | ErrnoException e) {
                if (firstEdit && asset.exists() && Arrays.equals(packet(asset, profile), before))
                    PixelBackup.store(fd, new byte[0]);
                throw e;
            }
        }
        if (resetting) PixelBackup.store(fd, new byte[0]);
        return new State(new PerfTable72(profile, after), !resetting && backup != null, changed, false);
    }

    private void move(File from, File to) throws IOException {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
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

    private void commit(PerfTable72.Profile profile, byte[] before, byte[] after, long stamp, File reference,
                        boolean restore) throws IOException, ErrnoException {
        File temp = new File(asset.getParentFile(), ".genshin-resolution.tmp");
        try {
            try (java.io.InputStream source = Files.newInputStream(asset.toPath())) {
                Files.copy(source, temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            if (!Arrays.equals(packet(temp, profile), before)) throw new IOException("游戏正在更新资源，请稍后重试");
            try (RandomAccessFile output = new RandomAccessFile(temp, "rw")) {
                output.seek(profile.offset());
                output.write(after);
                output.getFD().sync();
            }
            if (!Arrays.equals(packet(temp, profile), after)) throw new IOException("写入的分辨率表与目标不一致");
            File access = retained.isFile() ? retained : reference;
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
            if (asset.lastModified() != stamp || !Arrays.equals(packet(asset, profile), before))
                throw new IOException("游戏正在更新资源，请稍后重试");
            if (restore && retained.isFile() && sameBytes(temp, retained)) {
                move(retained, asset);
                return;
            }
            if (shell && !retained.exists()) move(asset, retained);
            try {
                move(temp, asset);
            } catch (IOException e) {
                if (!asset.exists() && retained.isFile()) move(retained, asset);
                throw e;
            }
            if (restore) Files.deleteIfExists(retained.toPath());
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }
}
