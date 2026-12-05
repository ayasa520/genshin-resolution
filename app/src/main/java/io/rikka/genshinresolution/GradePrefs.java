package io.rikka.genshinresolution;

import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;

final class GradePrefs {
    private static final int RESOLUTION = 2;
    private static final String OPEN = "<string name=\"GENERAL_DATA\">";
    private static final String CLOSE = "</string>";
    final String version;
    final int position;
    final JSONObject item;
    private final String xml;
    private final int spanStart, spanEnd;
    private final JSONObject perf;
    private final JSONArray items;

    GradePrefs(String xml) throws Exception {
        this.xml = xml;
        int tag = xml.indexOf(OPEN);
        if (tag < 0) throw new IOException("未找到 GENERAL_DATA，请先在游戏内保存图像设置");
        int valueStart = tag + OPEN.length();
        int valueEnd = xml.indexOf(CLOSE, valueStart);
        if (valueEnd < 0) throw new IOException("游戏偏好文件不完整");
        String encoded = xml.substring(valueStart, valueEnd);
        String general = Uri.decode(encoded);
        JSONObject data = new JSONObject(general);
        String active = data.getString("globalPerfData");
        perf = new JSONObject(active);
        version = new JSONObject(data.getString("graphicsData")).getString("volatileVersion");
        if (!version.matches("[A-Za-z0-9_]*Android7\\.2\\.0")) {
            throw new IOException("当前画质配置不属于已适配的 Android 7.2.0");
        }
        // Keep unrelated settings, including opaque JSON strings, byte-for-byte after URL decoding.
        String key = "\"globalPerfData\"";
        int keyAt = general.indexOf(key);
        if (keyAt < 0 || keyAt != general.lastIndexOf(key)) throw new IOException("无法定位画质配置");
        int p = general.indexOf(':', keyAt + key.length()) + 1;
        while (p < general.length() && Character.isWhitespace(general.charAt(p))) p++;
        int perfStart = p;
        if (p >= general.length() || general.charAt(p++) != '"') throw new IOException("画质配置格式异常");
        while (p < general.length()) {
            char c = general.charAt(p++);
            if (c == '\\') p++;
            else if (c == '"') break;
        }
        String encodedPerf = Uri.encode(general.substring(perfStart, p));
        int at = encoded.indexOf(encodedPerf);
        if (at < 0 || !Uri.decode(encoded.substring(0, at)).equals(general.substring(0, perfStart)))
            throw new IOException("无法定位已编码的画质配置");
        spanStart = valueStart + at;
        spanEnd = spanStart + encodedPerf.length();
        items = perf.getJSONArray("saveItems");
        int found = -1;
        for (int i = 0; i < items.length(); i++) {
            if (items.getJSONObject(i).getInt("entryType") == RESOLUTION) {
                if (found >= 0) throw new IOException("存在多个渲染精度设置");
                found = i;
            }
        }
        position = found;
        item = found < 0 ? null : items.getJSONObject(found);
    }

    int grade() throws Exception { return item == null ? 0 : item.getInt("index") + 1; }

    JSONObject withGrade(int grade) throws Exception {
        JSONObject next = item == null ? new JSONObject() : new JSONObject(item.toString());
        return next.put("entryType", RESOLUTION).put("index", grade - 1).put("itemVersion", version);
    }

    String replace(JSONObject replacement) throws Exception {
        if (replacement == null) {
            if (position >= 0) items.remove(position);
        } else if (position < 0) {
            items.put(replacement);
        } else {
            items.put(position, replacement);
        }
        String updated = Uri.encode(JSONObject.quote(perf.toString()));
        return xml.substring(0, spanStart) + updated + xml.substring(spanEnd);
    }
}
