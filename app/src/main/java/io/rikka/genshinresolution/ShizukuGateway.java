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
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class ShizukuGateway {
    static JSONObject execute(Context context, String game, int user, String action, int width, int height)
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
        try (ParcelFileDescriptor backup = PixelBackup.open(context.getDataDir(), game)) {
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
}
