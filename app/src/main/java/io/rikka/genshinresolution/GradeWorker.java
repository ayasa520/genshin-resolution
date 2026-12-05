package io.rikka.genshinresolution;

import android.system.Os;
import org.json.JSONObject;
import java.io.*;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

public final class GradeWorker {
    static final List<String> GAMES = List.of("com.miHoYo.GenshinImpact", "com.miHoYo.Yuanshen",
            "com.miHoYo.ys.bilibili");
    private static final String PREFIX = "GENSHIN_RESULT ";
    private final File prefs, directory;
    private final String pkg, user;

    GradeWorker(String pkg, String user) throws IOException {
        if (!GAMES.contains(pkg) || !user.matches("[0-9]+")) throw new IOException("游戏或 Android 用户无效");
        this.pkg = pkg;
        this.user = user;
        File base = new File("/data/user", user);
        prefs = new File(base, pkg + "/shared_prefs/" + pkg + ".v2.playerprefs.xml");
        directory = new File(base, "io.rikka.genshinresolution");
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private GradePrefs load() throws Exception {
        if (new File(prefs + ".bak").exists())
            throw new IOException("原神有待恢复的偏好备份，请打开游戏后重新检测");
        if (!prefs.isFile()) throw new IOException("请先在所选游戏内保存一次图像设置");
        return new GradePrefs(read(prefs));
    }

    int selectedGrade() throws Exception {
        return load().grade();
    }

    static String command(String... args) throws Exception {
        Process proc = new ProcessBuilder(args).redirectErrorStream(true).start();
        StringBuilder message = new StringBuilder();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) message.append(line).append('\n');
        }
        if (proc.waitFor() != 0) throw new IOException("命令执行失败：" + args[0] + " " + message);
        return message.toString().trim();
    }

    private static int gradeCount() throws IOException {
        try (BufferedReader mem = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String line;
            while ((line = mem.readLine()) != null) {
                if (line.startsWith("MemTotal:")) {
                    long mib = Long.parseLong(line.trim().split("\\s+")[1]) / 1024;
                    return mib <= 6500 ? 4 : 5;
                }
            }
        }
        throw new IOException("未能读取设备内存");
    }

    private static void writeSynced(File file, String content) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
    }

    private void commit(String xml) throws Exception {
        File temp = File.createTempFile(".genshin-grade-", ".tmp", prefs.getParentFile());
        try {
            String attrs = command("getenforce").equals("Disabled") ? "mo" : "moc";
            command("cp", "--preserve=" + attrs, prefs.getPath(), temp.getPath());
            writeSynced(temp, xml);
            Os.rename(temp.getPath(), prefs.getPath());
        } finally { temp.delete(); }
    }

    private JSONObject run(String[] args) throws Exception {
        String action = args[2];
        if (!List.of("status", "apply", "restore").contains(action)) throw new IOException("无效操作");
        int requested = action.equals("apply") ? Integer.parseInt(args[3]) : 0;
        int count = gradeCount();
        if (action.equals("apply") && (requested < 1 || requested > count))
            throw new IOException("超出当前设备的档位范围");
        try (RandomAccessFile lockFile = new RandomAccessFile(new File(directory, pkg + ".lock"), "rw");
             FileLock lock = lockFile.getChannel().lock()) {
            GradePrefs doc = load();
            File original = new File(directory, pkg + "-" + doc.version + ".json");
            boolean changed = false;
            if (!action.equals("status")) {
                if (action.equals("restore") && !original.exists()) throw new IOException("没有待恢复的档位");
                if (action.equals("apply") && doc.grade() == requested) return status(doc, count, original, false);
                command("am", "force-stop", "--user", user, pkg);
                String version = doc.version;
                doc = load();
                if (!doc.version.equals(version)) throw new IOException("游戏配置版本已变化，请重新读取");
                JSONObject replacement;
                if (action.equals("apply")) {
                    if (!original.exists()) {
                        JSONObject backup = new JSONObject().put("original", doc.item == null ? JSONObject.NULL : doc.item);
                        File staged = File.createTempFile("grade-original-", ".tmp", directory);
                        try {
                            writeSynced(staged, backup.toString());
                            Os.rename(staged.getPath(), original.getPath());
                        } finally { staged.delete(); }
                    }
                    replacement = doc.withGrade(requested);
                } else {
                    JSONObject saved = new JSONObject(read(original));
                    if (!saved.has("original")) throw new IOException("原始档位记录不完整");
                    replacement = saved.isNull("original") ? null : saved.getJSONObject("original");
                }
                String updated = doc.replace(replacement);
                commit(updated);
                doc = load();
                int expected = replacement == null ? 0 : replacement.getInt("index") + 1;
                if (doc.grade() != expected) throw new IOException("写入后读取的档位不一致");
                if (action.equals("restore")) Files.delete(original.toPath());
                changed = true;
            }
            return status(doc, count, original, changed);
        }
    }

    private static JSONObject status(GradePrefs doc, int count, File backup, boolean changed) throws Exception {
        return new JSONObject().put("grade", doc.grade()).put("count", count)
                .put("restore", backup.exists()).put("changed", changed).put("version", doc.version);
    }

    public static void main(String[] args) {
        try {
            if (Os.getuid() != 0) throw new IOException("需要 Root 授权");
            JSONObject result = new GradeWorker(args[0], args[1]).run(args);
            System.out.println(PREFIX + result);
        } catch (Exception e) {
            System.out.println(PREFIX + "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}");

        }
    }
}
