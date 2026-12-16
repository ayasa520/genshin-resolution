package io.rikka.genshinresolution;

import android.system.Os;
import android.system.ErrnoException;
import android.system.OsConstants;
import android.util.Xml;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class UnityOutput {
    private static final Pattern SIZE = Pattern.compile(
            "(?:Calculate backbuffer size, display = [0-9]+x[0-9]+, screen = |Use display size as backbuffer size, )(\\d+)x(\\d+)"
            + "|Vulkan AdjustPrimarySwapChain:[^\\n]*?w: (\\d+), h: (\\d+)");

    static String processIds(String game) throws Exception {
        return GradeWorker.command("sh", "-c", "pidof \"$1\" || [ \"$?\" -eq 1 ]", "pidof", game);
    }

    static List<String> gamePids(String game, int uid) throws Exception {
        String listing = processIds(game);
        List<String> pids = new ArrayList<>();
        for (String pid : listing.split("\\s+")) {
            if (!pid.matches("[0-9]+")) continue;
            try {
                if (Os.stat("/proc/" + pid).st_uid == uid) pids.add(pid);
            } catch (ErrnoException e) {
                // The game can exit between pidof and the UID check.
                if (e.errno != OsConstants.ENOENT) throw e;
            }
        }
        return pids;
    }

    static String runtimeLog(String pid, int limit) throws Exception {
        return GradeWorker.command("sh", "-c", """
                set -o pipefail
                timeout 3 logcat -d --pid="$1" -v threadtime -s Unity:I |
                    awk '/backbuffer size|Vulkan AdjustPrimarySwapChain/' | tail -n "$2"
                """, "unity-output", pid, Integer.toString(limit));
    }

    static String read(String game, String user, int uid) throws InterruptedException {
        File data = new File("/data/user/" + user, game);
        try {
            for (String pid : gamePids(game, uid)) {
                Matcher match = SIZE.matcher(runtimeLog(pid, 10));
                String reading = "";
                while (match.find()) {
                    int group = match.group(1) == null ? 3 : 1;
                    if (!match.group(group).equals("0") && !match.group(group + 1).equals("0"))
                        reading = "当前输出分辨率\n" + match.group(group) + " × " + match.group(group + 1) + " px";
                }
                if (!reading.isEmpty()) return reading;
            }
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception ignored) {
            // The saved output is also available after the process exits.
        }
        if (Os.getuid() == 2000) return "暂无运行日志（读取历史记录需 Root）";
        File prefs = new File(data, "shared_prefs/" + game + ".v2.playerprefs.xml");
        try (FileInputStream file = new FileInputStream(prefs)) {
            XmlPullParser xml = Xml.newPullParser();
            xml.setInput(file, "UTF-8");
            int width = 0, height = 0;
            for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
                if (event != XmlPullParser.START_TAG || !"int".equals(xml.getName())) continue;
                String key = xml.getAttributeValue(null, "name");
                if ("Screenmanager%20Resolution%20Width".equals(key))
                    width = Integer.parseInt(xml.getAttributeValue(null, "value"));
                if ("Screenmanager%20Resolution%20Height".equals(key))
                    height = Integer.parseInt(xml.getAttributeValue(null, "value"));
                if (width > 0 && height > 0) return "上次输出分辨率\n"
                        + width + " × " + height + " px";
            }
        } catch (IOException | XmlPullParserException | NumberFormatException ignored) {
            // A fresh installation may have no saved dimensions yet.
        }
        return "暂无分辨率记录";
    }
}
