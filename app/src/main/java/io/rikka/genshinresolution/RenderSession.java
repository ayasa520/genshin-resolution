package io.rikka.genshinresolution;

import android.util.AtomicFile;
import org.json.JSONObject;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** Restores system settings owned by the 0.4 GLES editor on an in-place upgrade. */
final class RenderSession {
    private static final String[] KEYS = {
        "gpu_debug_layer_app", "gpu_debug_layers_gles", "gpu_debug_app", "enable_gpu_debug_layers"
    };

    static boolean active(File home, String pkg) throws Exception {
        return state(home, pkg) != null;
    }

    private static JSONObject state(File home, String pkg) throws Exception {
        AtomicFile file = new AtomicFile(new File(home, "render-session.json"));
        if (!file.getBaseFile().exists()) return null;
        JSONObject s = new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
        return pkg.equals(s.optString("game")) ? s : null;
    }

    static void close(File home, File files, String pkg) throws Exception {
        try (RandomAccessFile lockFile = new RandomAccessFile(new File(home, "render.lock"), "rw");
             FileLock lock = lockFile.getChannel().lock()) {
            JSONObject saved = state(home, pkg);
            if (saved == null) return;
            String[] applied = {"io.rikka.genshinresolution", "libGenshinResolution.so", pkg, "1"};
            boolean owned = "null".equals(GradeWorker.command("settings", "get", "global", "gpu_debug_layers"));
            for (int i = 0; i < KEYS.length; i++) {
                String current = GradeWorker.command("settings", "get", "global", KEYS[i]);
                owned &= current.equals(applied[i]) || current.equals(saved.getString(KEYS[i]));
            }
            if (owned) {
                for (int i = KEYS.length - 1; i >= 0; i--) {
                    String value = saved.getString(KEYS[i]);
                    if (value.equals("null")) GradeWorker.command("settings", "delete", "global", KEYS[i]);
                    else GradeWorker.command("settings", "put", "global", KEYS[i], value);
                }
            }
            if (saved.has("desktopOriginal") && Arrays.asList(GradeWorker.command("wm", "size").split("\\R"))
                    .contains("Override size: " + saved.optString("desktopApplied")))
                GradeWorker.command("wm", "size", saved.getString("desktopOriginal"));
            new AtomicFile(new File(files, "genshin-resolution.txt")).delete();
            Files.deleteIfExists(new File(files, "genshin-resolution-report.txt").toPath());
            new AtomicFile(new File(home, "render-session.json")).delete();
        }
    }

    private RenderSession() {}
}
