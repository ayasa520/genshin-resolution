package io.rikka.genshinresolution;

import android.os.ParcelFileDescriptor;
import org.json.JSONObject;

public final class ShizukuFileService extends IFileWorker.Stub {
    @Override public synchronized String execute(String game, int user, String action, int width, int height,
                                                 ParcelFileDescriptor backup) {
        try (ParcelFileDescriptor state = backup) {
            return PixelWorker.execute(game, Integer.toString(user), action, width, height, state).toString();
        } catch (Exception e) {
            android.util.Log.w("GenshinFileService", action, e);
            return "{\"error\":" + JSONObject.quote(e.toString()) + "}";
        }
    }

    @Override public synchronized void destroy() {
        System.exit(0);
    }
}
