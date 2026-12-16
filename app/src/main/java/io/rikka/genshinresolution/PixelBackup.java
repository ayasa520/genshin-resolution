package io.rikka.genshinresolution;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;

/** Both authorization methods lock the same app-private backup inode. */
final class PixelBackup {
    static ParcelFileDescriptor open(File home, String game) throws Exception {
        File state = new File(home, "renderResolution-7.3-" + game + ".bak");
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

    // The file identity belongs only to this backup. It is never compared
    // against a list of known game versions. Exclude just the editable tokens.
    private static final int DIGEST = 32;

    private static byte[] identity(File file, long offset, int length) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            hash.update(ByteBuffer.allocate(16).putLong(input.length()).putLong(offset).array());
            byte[] buf = new byte[256 * 1024];
            for (long left = offset; left > 0;) {
                int count = (int) Math.min(buf.length, left);
                input.readFully(buf, 0, count);
                hash.update(buf, 0, count);
                left -= count;
            }
            input.seek(offset + length);
            for (int n; (n = input.read(buf)) > 0;) hash.update(buf, 0, n);
        }
        return hash.digest();
    }

    static boolean isLegacy(FileDescriptor fd) throws ErrnoException {
        return Os.fstat(fd).st_size == DIGEST + PerfTable.RESIZE_BYTES;
    }

    static byte[] read(FileDescriptor fd, File asset, PerfTable table) throws Exception {
        long size = Os.fstat(fd).st_size;
        // Version 1.1 backed up only the resolution sequences.
        boolean legacy = size == DIGEST + PerfTable.RESIZE_BYTES;
        if (!legacy && size != DIGEST + PerfTable.EDIT_BYTES) return null;
        byte[] bytes = new byte[(int) size];
        int pos = 0;
        while (pos < bytes.length) {
            int n = Os.pread(fd, bytes, pos, bytes.length - pos, pos);
            if (n <= 0) throw new IOException("无法读取 3D 渲染分辨率备份");
            pos += n;
        }
        int skip = legacy ? PerfTable.RESIZE_OFFSET : 0;
        byte[] hash = identity(asset, table.offset + skip, bytes.length - DIGEST);
        if (!Arrays.equals(bytes, 0, DIGEST, hash, 0, DIGEST)) return null;
        byte[] packet = table.packet();
        System.arraycopy(bytes, DIGEST, packet, skip, bytes.length - DIGEST);
        return packet;
    }

    static void store(FileDescriptor fd, File asset, PerfTable table) throws Exception {
        byte[] bytes = ByteBuffer.allocate(DIGEST + PerfTable.EDIT_BYTES)
                .put(identity(asset, table.offset, PerfTable.EDIT_BYTES)).put(table.packet()).array();
        Os.ftruncate(fd, 0);
        int pos = 0;
        while (pos < bytes.length) {
            int n = Os.pwrite(fd, bytes, pos, bytes.length - pos, pos);
            if (n <= 0) throw new IOException("无法保存 renderResolution 备份");
            pos += n;
        }
        Os.fsync(fd);
    }

    static void clear(FileDescriptor fd) throws ErrnoException {
        Os.ftruncate(fd, 0);
        Os.fsync(fd);
    }
}
