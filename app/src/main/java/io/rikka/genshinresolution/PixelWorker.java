package io.rikka.genshinresolution;

import android.os.ParcelFileDescriptor;
import android.system.Os;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;

public final class PixelWorker {
    static final String PREFIX = "GENSHIN_PIXELS ";

    static JSONObject execute(String pkg, String user, String action, int width, int height,
                              ParcelFileDescriptor backup) throws Exception {
        int uid = Os.getuid();
        boolean shell = uid == 2000;
        if (uid != 0 && !shell) throw new IOException("需要 Root 或 Shizuku 授权");
        if (!GradeWorker.GAMES.contains(pkg) || !user.matches("[0-9]+")) throw new IOException("无效的游戏或用户");
        if (!Arrays.asList("status", "apply", "defaults", "restore", "applyOutput", "restoreOutput",
                "repairAccess", "closeLegacy", OutputDiagnostics.ACTION).contains(action)) throw new IOException("未知操作");
        boolean outputAction = action.equals("applyOutput") || action.equals("restoreOutput");
        boolean diagnostic = OutputDiagnostics.ACTION.equals(action);
        if (shell && (outputAction || action.equals("repairAccess") || action.equals("closeLegacy")))
            throw new IOException("此操作需要 Root 或以 Root 启动的 Shizuku");
        if (shell && !diagnostic && !action.equals("status") &&
                !GradeWorker.command("sh", "-c", "pidof " + pkg + " || true").isEmpty())
            throw new IOException("请先退出原神，再通过 Shizuku（ADB）写入或恢复 renderResolution");
        JSONObject result = new JSONObject().put("uid", uid);
        int gameUid = -1;
        String packages = GradeWorker.command("pm", "list", "packages", "--user", user, "-U", pkg);
        String prefix = "package:" + pkg + " uid:";
        for (String line : packages.split("\\R")) {
            if (line.startsWith(prefix)) gameUid = Integer.parseInt(line.substring(prefix.length()).trim());
        }
        if (gameUid < 0) throw new IOException("所选 Android 用户未安装该游戏");
        if (diagnostic) return result.put("diagnostics", OutputDiagnostics.collect(pkg, user, gameUid));
        if (action.equals("status")) {
            result.put("output", UnityOutput.read(pkg, user, gameUid));
            if (!shell) {
                try { result.put("grade", new GradeWorker(pkg, user).selectedGrade()); }
                catch (InterruptedException e) { throw e; }
                catch (Exception ignored) { /* The game may not have saved graphics preferences yet. */ }
            }
        }
        try {
            result.put("outputBudget", OutputBudget72.run(pkg, user, outputAction ? action : "status", width, height));
        } catch (Exception e) {
            if (outputAction) throw e;
            android.util.Log.w("GenshinFileService", "outputBudget", e);
            result.put("budgetError", String.valueOf(e.getMessage()));
        }
        try {
            readScene(pkg, user, outputAction ? "status" : action, width, height, gameUid, backup, result);
        } catch (Exception e) {
            if (!action.equals("status") && !outputAction) throw e;
            android.util.Log.w("GenshinFileService", "readScene", e);
            result.put("sceneError", String.valueOf(e.getMessage()));
        }
        return result;
    }

    private static void readScene(String pkg, String user, String action, int width, int height,
                                  int gameUid, ParcelFileDescriptor suppliedBackup, JSONObject result) throws Exception {
        File home = new File("/data/user/" + user, "io.rikka.genshinresolution");
        boolean shell = Os.getuid() == 2000;
        File files = new File("/storage/emulated/" + user + "/Android/data/" + pkg, "files");
        boolean legacy = !shell && RenderSession.active(home, pkg);
        if (action.equals("closeLegacy")) {
            RenderSession.close(home, files, pkg);
            action = "status";
            legacy = false;
        }
        File media = shell ? files : new File("/data/media/" + user + "/Android/data/" + pkg, "files");
        if (!new File(media, PerfTable72.PATH).isFile()) {
            File[] volumes = new File(shell ? "/storage" : "/mnt/expand").listFiles();
            if (volumes != null) for (File volume : volumes) {
                File candidate = shell ? new File(volume, "Android/data/" + pkg + "/files")
                        : new File(volume, "media/" + user + "/Android/data/" + pkg + "/files");
                if (new File(candidate, PerfTable72.PATH).isFile()) { media = candidate; break; }
            }
        }
        boolean lockBackup = suppliedBackup == null;
        try (ParcelFileDescriptor fd = lockBackup ? PixelBackup.open(home, pkg)
                : ParcelFileDescriptor.dup(suppliedBackup.getFileDescriptor())) {
            PixelFiles.State state = new PixelFiles(media, gameUid).run(action, width, height, fd, lockBackup);
            result.put("sizes", new JSONArray(state.sizes)).put("default", state.isDefault)
                    .put("restore", state.canRestore).put("changed", state.changed)
                    .put("legacy", legacy).put("repairAccess", state.repairAccess)
                    .put("sceneWritable", !shell || new File(media, PerfTable72.PATH).getParentFile().canWrite());
        }
    }

    public static void main(String[] args) {
        try {
            int w = args.length > 3 ? Integer.parseInt(args[3]) : 0;
            int h = args.length > 4 ? Integer.parseInt(args[4]) : 0;
            System.out.println(PREFIX + execute(args[0], args[1], args[2], w, h, null));
        } catch (Exception e) {
            System.out.println(PREFIX + "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}");
        }
    }
}
