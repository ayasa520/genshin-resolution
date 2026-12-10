package io.rikka.genshinresolution;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import org.json.JSONObject;
import rikka.shizuku.Shizuku;
import java.io.IOException;
import java.nio.channels.FileLock;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class ShizukuGateway {
    private static final Object LOCK = new Object();

    static JSONObject execute(Context context, String game, int user, String action, int width, int height)
            throws Exception {
        if (OutputDiagnostics.ACTION.equals(action)) {
            return executeWorker(context, game, user, action, width, height, null);
        }
        // Hold the backup inode lock in the app domain: SELinux denies file:lock on app_data_file to shell.
        synchronized (LOCK) {
            try (ParcelFileDescriptor backup = PixelBackup.open(context.getDataDir(), game);
                 ParcelFileDescriptor.AutoCloseOutputStream lockStream =
                         new ParcelFileDescriptor.AutoCloseOutputStream(
                                 ParcelFileDescriptor.dup(backup.getFileDescriptor()));
                 FileLock ignored = lockStream.getChannel().lock()) {
                return executeWorker(context, game, user, action, width, height, backup);
            }
        }
    }

    private static JSONObject executeWorker(Context context, String game, int user, String action,
                                            int width, int height, ParcelFileDescriptor backup)
            throws Exception {
        CompletableFuture<IFileWorker> connected = new CompletableFuture<>();
        ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                connected.complete(IFileWorker.Stub.asInterface(binder));
            }
            @Override public void onServiceDisconnected(ComponentName name) {
                connected.completeExceptionally(new IOException("Shizuku 已断开，请重新读取配置"));
            }
        };
        Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(new ComponentName(context, ShizukuFileService.class))
                .daemon(false).processNameSuffix("file_worker").tag("pixels-" + UUID.randomUUID())
                .version((int) context.getPackageManager().getPackageInfo(context.getPackageName(), 0).getLongVersionCode());
        Shizuku.bindUserService(args, connection);
        try {
            IFileWorker worker = connected.get(20, TimeUnit.SECONDS);
            return new JSONObject(worker.execute(game, user, action, width, height, backup));
        } catch (RemoteException e) {
            throw new IOException("Shizuku 文件服务已断开，请重新读取配置确认状态", e);
        } catch (TimeoutException e) {
            throw new IOException("Shizuku 文件服务连接超时", e);
        } finally {
            try { Shizuku.unbindUserService(args, connection, true); }
            catch (RuntimeException e) { android.util.Log.w("ShizukuGateway", "unbindUserService", e); }
        }
    }
}
