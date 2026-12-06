package io.rikka.genshinresolution;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.channels.FileLock;
import java.nio.file.Files;

/** Both authorization methods lock the same app-private backup inode. */
final class PixelBackup {
    static ParcelFileDescriptor open(File home, String game) throws Exception {
        File state = new File(home, "renderResolution-" + game + ".bak");
        FileDescriptor created = null;
        try {
            // SELinux denies file:link on app_data_file to untrusted_app; create atomically with O_EXCL.
            created = Os.open(state.getPath(),
                    OsConstants.O_RDWR | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_CLOEXEC, 0600);
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.EEXIST) throw e;
        }
        if (created != null) {
            try {
                if (Os.getuid() == 0) applyPrivateAccess(home, state);
                File old = new File(home, "pixel-backups/" + game + "/24230448.original");
                if (old.isFile()) {
                    try (ParcelFileDescriptor.AutoCloseOutputStream lockStream =
                                 new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(created));
                         FileLock ignored = lockStream.getChannel().lock()) {
                        byte[] previous = Files.readAllBytes(old.toPath());
                        new PerfTable72(PerfTable72.Profile.forPacket(previous.length), previous);
                        store(created, previous);
                    } catch (java.nio.file.NoSuchFileException ignored) {
                        // No outstanding edit from version 0.7.
                    }
                }
                return ParcelFileDescriptor.dup(created);
            } catch (Exception e) {
                Files.deleteIfExists(state.toPath());
                throw e;
            } finally {
                Os.close(created);
            }
        }
        if (Os.getuid() == 0) applyPrivateAccess(home, state);
        return ParcelFileDescriptor.open(state, ParcelFileDescriptor.MODE_READ_WRITE);
    }

    private static void applyPrivateAccess(File home, File target) throws ErrnoException {
        StructStat owner = Os.stat(home.getPath());
        Os.chown(target.getPath(), owner.st_uid, owner.st_gid);
        Os.chmod(target.getPath(), 0600);
        byte[] context;
        try {
            context = Os.getxattr(home.getPath(), "security.selinux");
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.ENODATA || e.errno == OsConstants.ENOTSUP) return;
            throw e;
        }
        Os.setxattr(target.getPath(), "security.selinux", context, 0);
    }

    static byte[] read(FileDescriptor fd, byte[] installed) throws Exception {
        long size = Os.fstat(fd).st_size;
        if (size == 0) return null;
        if (size > installed.length) throw new IOException("3D 渲染分辨率备份长度不匹配");
        byte[] bytes = new byte[(int) size];
        int pos = 0;
        while (pos < bytes.length) {
            int n = Os.pread(fd, bytes, pos, bytes.length - pos, pos);
            if (n <= 0) throw new IOException("无法读取 3D 渲染分辨率备份");
            pos += n;
        }
        if (size < installed.length) {
            // Writes to the game start only after a complete, synced backup.
            if (!java.util.Arrays.equals(bytes, 0, pos, installed, 0, pos))
                throw new IOException("备份不完整，且游戏资源已变化");
            store(fd, new byte[0]);
            return null;
        }
        return bytes;
    }

    static void store(FileDescriptor fd, byte[] bytes) throws Exception {
        int pos = 0;
        while (pos < bytes.length) {
            int n = Os.pwrite(fd, bytes, pos, bytes.length - pos, pos);
            if (n <= 0) throw new IOException("无法保存 renderResolution 备份");
            pos += n;
        }
        Os.ftruncate(fd, bytes.length);
        Os.fsync(fd);
    }
}
